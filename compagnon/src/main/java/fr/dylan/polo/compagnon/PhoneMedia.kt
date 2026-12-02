package fr.dylan.polo.compagnon

import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.view.KeyEvent
import org.json.JSONObject
import java.io.ByteArrayOutputStream

/**
 * La musique du téléphone (Spotify, YouTube Music, Deezer…), pilotée depuis l'autoradio
 * comme le fait Android Auto : l'appli joue sur le téléphone, en arrière-plan, et le son
 * part dans la voiture par le Bluetooth. Rien à ouvrir.
 */
object PhoneMedia {
    private var app: Context? = null
    private var onChange: ((JSONObject) -> Unit)? = null
    private var msm: MediaSessionManager? = null
    private var controller: MediaController? = null
    private var listening = false
    private val main = Handler(Looper.getMainLooper())
    private var artKey: String? = null
    private var art: String? = null

    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { pick(it) }
    private val callback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) = push()
        override fun onMetadataChanged(metadata: MediaMetadata?) = push()
        override fun onSessionDestroyed() { controller = null; refresh() }
    }

    fun start(ctx: Context, onChange: (JSONObject) -> Unit) {
        app = ctx.applicationContext
        this.onChange = onChange
        main.post { refresh() }
    }

    fun stop() {
        main.post {
            try { msm?.removeOnActiveSessionsChangedListener(sessionsListener) } catch (e: Exception) {}
            listening = false
            controller?.unregisterCallback(callback)
            controller = null
        }
    }

    private fun comp(c: Context) = ComponentName(c, NotifListener::class.java)

    private fun sessions(): List<MediaController> {
        val c = app ?: return emptyList()
        return try {
            val m = msm ?: (c.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager).also { msm = it }
            if (!listening) { m.addOnActiveSessionsChangedListener(sessionsListener, comp(c), main); listening = true }
            m.getActiveSessions(comp(c))
        } catch (e: Exception) { emptyList() }
    }

    private fun refresh() = pick(sessions())

    private fun pick(list: List<MediaController>?) {
        val best = list?.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING } ?: list?.firstOrNull()
        if (best?.sessionToken != controller?.sessionToken) {
            controller?.unregisterCallback(callback)
            controller = best
            best?.registerCallback(callback, main)
        }
        push()
    }

    private fun push() { onChange?.invoke(state()) }

    fun state(): JSONObject {
        val o = JSONObject()
        val c = controller ?: return o.put("active", false)
        val md = c.metadata
        val st = c.playbackState
        var pos = st?.position ?: 0L
        if (st != null && st.state == PlaybackState.STATE_PLAYING && st.lastPositionUpdateTime > 0) {
            pos += ((SystemClock.elapsedRealtime() - st.lastPositionUpdateTime) * st.playbackSpeed).toLong()
        }
        return o.put("active", true)
            .put("app", c.packageName)
            .put("appName", label(c.packageName))
            .put("title", md?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: "")
            .put("artist", md?.getString(MediaMetadata.METADATA_KEY_ARTIST)
                ?: md?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST) ?: "")
            .put("album", md?.getString(MediaMetadata.METADATA_KEY_ALBUM) ?: "")
            .put("duration", md?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L)
            .put("position", pos)
            .put("playing", st?.state == PlaybackState.STATE_PLAYING)
            .put("art", artFor(md) ?: JSONObject.NULL)
    }

    private fun label(pkg: String): String {
        val pm = app?.packageManager ?: return pkg
        return try { pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString() } catch (e: Exception) { pkg }
    }

    private fun artFor(md: MediaMetadata?): String? {
        if (md == null) return null
        val key = (md.getString(MediaMetadata.METADATA_KEY_TITLE) ?: "") + "|" + (md.getString(MediaMetadata.METADATA_KEY_ALBUM) ?: "")
        if (key == artKey) return art
        val bmp = md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: md.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: md.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
        artKey = key
        art = bmp?.let {
            val bos = ByteArrayOutputStream()
            Bitmap.createScaledBitmap(it, 256, 256, true).compress(Bitmap.CompressFormat.JPEG, 80, bos)
            "data:image/jpeg;base64," + Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
        }
        return art
    }

    /**
     * Touche « lecture » comme celle du volant : si aucune appli de musique n'est ouverte,
     * Android relance la dernière utilisée (Spotify…) en arrière-plan.
     */
    private fun mediaKey(code: Int) {
        val am = app?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
    }

    fun command(cmd: String, m: JSONObject) = main.post {
        val tc = controller?.transportControls
        try {
            when (cmd) {
                "play" -> if (tc != null) tc.play() else mediaKey(KeyEvent.KEYCODE_MEDIA_PLAY)
                "pause" -> if (tc != null) tc.pause() else mediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE)
                "next" -> if (tc != null) tc.skipToNext() else mediaKey(KeyEvent.KEYCODE_MEDIA_NEXT)
                "previous" -> if (tc != null) tc.skipToPrevious() else mediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                "seek" -> tc?.seekTo(m.optLong("ms"))
                "search" -> search(m.optString("query"), m.optJSONArray("pkgs"))
            }
        } catch (e: Exception) {
        }
    }

    /** « Mets du Daft Punk » : lancé dans l'appli de musique du téléphone, sans l'afficher. */
    private fun search(query: String, pkgs: org.json.JSONArray?) {
        val list = sessions()
        val wanted = (0 until (pkgs?.length() ?: 0)).map { pkgs!!.optString(it) }
        val canSearch = { c: MediaController -> ((c.playbackState?.actions ?: 0L) and PlaybackState.ACTION_PLAY_FROM_SEARCH) != 0L }
        val target = wanted.firstNotNullOfOrNull { p -> list.firstOrNull { it.packageName == p } }
            ?: list.firstOrNull(canSearch)
        if (target != null) {
            target.transportControls.playFromSearch(query, Bundle())
            return
        }
        // aucune appli de musique ouverte : on relance la dernière, puis on refait la recherche
        mediaKey(KeyEvent.KEYCODE_MEDIA_PLAY)
        main.postDelayed({
            val again = sessions()
            val t = wanted.firstNotNullOfOrNull { p -> again.firstOrNull { it.packageName == p } } ?: again.firstOrNull()
            try { t?.transportControls?.playFromSearch(query, Bundle()) } catch (e: Exception) {}
        }, 3000)
    }
}
