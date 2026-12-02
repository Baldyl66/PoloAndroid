package fr.dylan.polo.compagnon

import android.util.Base64
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Internet de l'autoradio par la liaison Bluetooth : l'autoradio demande d'ouvrir une connexion
 * (« open »), le téléphone la fait avec son propre Internet et relaie les octets dans les deux sens.
 * Plus besoin de partage de connexion.
 */
class Tunnels(private val sendNow: (JSONObject) -> Boolean) {

    private val socks = ConcurrentHashMap<Int, Socket>()
    private val pool = Executors.newCachedThreadPool()

    fun open(id: Int, host: String, port: Int) {
        pool.execute {
            val s = Socket()
            try {
                s.connect(InetSocketAddress(host, port), 15_000)
                s.tcpNoDelay = true
            } catch (e: Exception) {
                try { s.close() } catch (x: Exception) {}
                sendNow(JSONObject().put("t", "opened").put("id", id).put("ok", false))
                return@execute
            }
            socks[id] = s
            if (!sendNow(JSONObject().put("t", "opened").put("id", id).put("ok", true))) { close(id); return@execute }
            val buf = ByteArray(16 * 1024)
            try {
                val input = s.getInputStream()
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    val msg = JSONObject().put("t", "data").put("id", id)
                        .put("b", Base64.encodeToString(buf, 0, n, Base64.NO_WRAP))
                    if (!sendNow(msg)) break
                }
            } catch (e: Exception) {
            }
            if (socks.remove(id) != null) sendNow(JSONObject().put("t", "close").put("id", id))
            try { s.close() } catch (e: Exception) {}
        }
    }

    fun data(id: Int, b64: String) {
        val s = socks[id] ?: return
        try {
            s.getOutputStream().write(Base64.decode(b64, Base64.NO_WRAP))
        } catch (e: Exception) {
            close(id)
            sendNow(JSONObject().put("t", "close").put("id", id))
        }
    }

    fun close(id: Int) {
        try { socks.remove(id)?.close() } catch (e: Exception) {}
    }

    fun closeAll() {
        socks.keys.toList().forEach { close(it) }
        pool.shutdownNow()
    }
}
