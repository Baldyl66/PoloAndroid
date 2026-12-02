package fr.dylan.polo

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Base64
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Internet de Polo sans partage de connexion.
 * Toute l'appli (page web et Gemini) passe par ce petit relais local :
 *  - si l'autoradio a déjà Internet (Wi-Fi, partage de connexion…), il se connecte directement ;
 *  - sinon, il fait passer la connexion par le Bluetooth, via Polo Compagnon sur le téléphone.
 */
object NetRelay {
    const val PORT = 47801

    private var app: Context? = null
    @Volatile private var server: ServerSocket? = null
    private val nextId = AtomicInteger(1)

    private class Pipe(val client: Socket) {
        val opened = CountDownLatch(1)
        @Volatile var ok = false
    }
    private val pipes = ConcurrentHashMap<Int, Pipe>()

    fun start(ctx: Context) {
        app = ctx.applicationContext
        // Gemini et les autres appels faits en Kotlin passent aussi par le relais
        System.setProperty("http.proxyHost", "127.0.0.1")
        System.setProperty("http.proxyPort", PORT.toString())
        System.setProperty("https.proxyHost", "127.0.0.1")
        System.setProperty("https.proxyPort", PORT.toString())
        System.setProperty("http.nonProxyHosts", "localhost|127.*")
        if (server != null) return
        val s = try {
            ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(InetAddress.getLoopbackAddress(), PORT)) }
        } catch (e: Exception) { return }
        server = s
        Thread({
            while (server === s) {
                val c = try { s.accept() } catch (e: Exception) { null } ?: break
                Thread({ handle(c) }, "polo-relay").apply { isDaemon = true; start() }
            }
        }, "polo-relay-accept").apply { isDaemon = true; start() }
    }

    fun stop() {
        try { server?.close() } catch (e: Exception) {}
        server = null
        closeAll()
    }

    private fun directInternet(): Boolean {
        val cm = app?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    // ===================== une connexion de l'appli =====================

    private fun readHeader(input: InputStream): String? {
        val bos = ByteArrayOutputStream()
        var last4 = 0
        while (bos.size() < 64 * 1024) {
            val b = input.read()
            if (b < 0) return null
            bos.write(b)
            last4 = (last4 shl 8) or b
            if (last4 == 0x0d0a0d0a) return String(bos.toByteArray(), Charsets.ISO_8859_1)
        }
        return null
    }

    private fun handle(client: Socket) {
        try {
            client.tcpNoDelay = true
            val input = client.getInputStream()
            val out = client.getOutputStream()
            val header = readHeader(input) ?: return client.close()
            val lines = header.split("\r\n")
            val parts = lines[0].split(" ")
            if (parts.size < 3) return client.close()
            val method = parts[0]
            val host: String
            val port: Int
            var firstBytes: ByteArray? = null
            if (method.equals("CONNECT", true)) {
                val i = parts[1].lastIndexOf(':')
                host = if (i > 0) parts[1].substring(0, i) else parts[1]
                port = if (i > 0) parts[1].substring(i + 1).toIntOrNull() ?: 443 else 443
            } else {
                val uri = try { URI(parts[1]) } catch (e: Exception) { return client.close() }
                host = uri.host ?: return client.close()
                port = if (uri.port > 0) uri.port else 80
                val path = (uri.rawPath?.ifEmpty { "/" } ?: "/") + (uri.rawQuery?.let { "?$it" } ?: "")
                // une seule requête par connexion : plus simple et sans risque de mélanger deux sites
                val sb = StringBuilder("$method $path ${parts[2]}\r\n")
                for (l in lines.drop(1)) {
                    if (l.isEmpty()) continue
                    val k = l.substringBefore(':').trim().lowercase()
                    if (k == "proxy-connection" || k == "connection" || k == "proxy-authorization" || k == "keep-alive") continue
                    sb.append(l).append("\r\n")
                }
                sb.append("Connection: close\r\n\r\n")
                firstBytes = sb.toString().toByteArray(Charsets.ISO_8859_1)
            }

            if (directInternet()) direct(client, input, out, host, port, method, firstBytes)
            else viaPhone(client, input, out, host, port, method, firstBytes)
        } catch (e: Exception) {
        }
        try { client.close() } catch (e: Exception) {}
    }

    private fun fail(out: OutputStream) {
        try {
            out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            out.flush()
        } catch (e: Exception) {}
    }

    private fun direct(client: Socket, input: InputStream, out: OutputStream, host: String, port: Int, method: String, first: ByteArray?) {
        val up = Socket()
        try { up.connect(InetSocketAddress(host, port), 15_000); up.tcpNoDelay = true } catch (e: Exception) {
            try { up.close() } catch (x: Exception) {}
            return fail(out)
        }
        if (method.equals("CONNECT", true)) { out.write("HTTP/1.1 200 Connection established\r\n\r\n".toByteArray()); out.flush() }
        else up.getOutputStream().write(first!!)
        val t = Thread({ copy(up.getInputStream(), out); try { client.shutdownOutput() } catch (e: Exception) {} }, "polo-relay-down")
            .apply { isDaemon = true; start() }
        copy(input, up.getOutputStream())
        try { up.shutdownOutput() } catch (e: Exception) {}
        t.join(60_000)
        try { up.close() } catch (e: Exception) {}
    }

    private fun copy(i: InputStream, o: OutputStream) {
        val buf = ByteArray(16 * 1024)
        try {
            while (true) {
                val n = i.read(buf); if (n < 0) break
                o.write(buf, 0, n); o.flush()
            }
        } catch (e: Exception) {}
    }

    private fun viaPhone(client: Socket, input: InputStream, out: OutputStream, host: String, port: Int, method: String, first: ByteArray?) {
        if (!CompanionLink.isUp()) return fail(out)
        val id = nextId.getAndIncrement()
        val pipe = Pipe(client)
        pipes[id] = pipe
        try {
            if (!CompanionLink.relay(JSONObject().put("t", "open").put("id", id).put("host", host).put("port", port))) return fail(out)
            if (!pipe.opened.await(20, TimeUnit.SECONDS) || !pipe.ok) return fail(out)
            if (method.equals("CONNECT", true)) { synchronized(out) { out.write("HTTP/1.1 200 Connection established\r\n\r\n".toByteArray()); out.flush() } }
            else sendData(id, first!!, first.size)
            val buf = ByteArray(16 * 1024)
            while (pipes.containsKey(id)) {
                val n = try { input.read(buf) } catch (e: Exception) { -1 }
                if (n < 0) break
                if (!sendData(id, buf, n)) break
            }
        } finally {
            if (pipes.remove(id) != null) CompanionLink.relay(JSONObject().put("t", "close").put("id", id))
        }
    }

    private fun sendData(id: Int, b: ByteArray, n: Int) =
        CompanionLink.relay(JSONObject().put("t", "data").put("id", id).put("b", Base64.encodeToString(b, 0, n, Base64.NO_WRAP)))

    // ===================== réponses du téléphone =====================

    fun onPhone(m: JSONObject) {
        val id = m.optInt("id")
        val p = pipes[id] ?: return
        when (m.optString("t")) {
            "opened" -> { p.ok = m.optBoolean("ok"); p.opened.countDown() }
            "data" -> try {
                val o = p.client.getOutputStream()
                synchronized(o) { o.write(Base64.decode(m.optString("b"), Base64.NO_WRAP)); o.flush() }
            } catch (e: Exception) { drop(id) }
            "close" -> drop(id)
        }
    }

    private fun drop(id: Int) {
        val p = pipes.remove(id) ?: return
        p.opened.countDown()
        try { p.client.close() } catch (e: Exception) {}
    }

    /** Liaison avec le téléphone coupée : on ferme tout ce qui passait par elle. */
    fun closeAll() { pipes.keys.toList().forEach { drop(it) } }
}
