package com.turkvid.player

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.net.Uri
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastOptions
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.OptionsProvider
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.SessionProvider
import com.google.android.gms.cast.framework.media.CastMediaOptions
import com.google.android.gms.common.images.WebImage

class CastOptionsProvider : OptionsProvider {
    override fun getCastOptions(context: Context): CastOptions = CastOptions.Builder()
        .setReceiverApplicationId(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID)
        .setCastMediaOptions(CastMediaOptions.Builder().setNotificationOptions(null).build())
        .build()

    override fun getAdditionalSessionProviders(context: Context): List<SessionProvider>? = null
}

// Oynatılan yayını aynı ağdaki Chromecast / Android TV cihazına gönderir.
// info: adres -> (ad, logo); live: oynayan yayın canlı mı
class Caster(
    private val activity: Activity,
    private val player: Player,
    private val info: (String) -> Pair<String, String?>,
    private val live: () -> Boolean,
    private val headers: () -> Map<String, String>
) {
    private var relay: Relay? = null
    private val power by lazy {
        (activity.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager)
            .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "beyiptv:cast").apply { setReferenceCounted(false) }
    }
    @Suppress("DEPRECATION")
    private val wifi by lazy {
        (activity.applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager)
            .createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "beyiptv:cast")
            .apply { setReferenceCounted(false) }
    }

    // Yayın telefon üzerinden aktarılıyor; uygulama arka planda da çalışmalı.
    val relaying get() = relay != null

    fun stopRelay() {
        val old = relay ?: return
        relay = null
        old.stop()
        if (power.isHeld) power.release()
        if (wifi.isHeld) wifi.release()
    }

    fun end() {
        context?.sessionManager?.endCurrentSession(true)
        stopRelay()
    }
    private var context: CastContext? = null

    private val session get() = context?.sessionManager?.currentCastSession?.takeIf { it.isConnected }

    private fun toast(text: String) = Toast.makeText(activity, text, Toast.LENGTH_LONG).show()

    private val sessions = object : SessionManagerListener<CastSession> {
        override fun onSessionStarted(s: CastSession, id: String) = send()
        override fun onSessionResumed(s: CastSession, suspended: Boolean) {}
        override fun onSessionEnding(s: CastSession) {
            // Film / dizi telefonda TV'de kalınan yerden devam edebilsin.
            val at = s.remoteMediaClient?.approximateStreamPosition ?: 0L
            if (!live() && at > 0) player.seekTo(at)
        }
        override fun onSessionEnded(s: CastSession, error: Int) {
            stopRelay()
            player.prepare()
        }
        override fun onSessionStartFailed(s: CastSession, error: Int) = toast("Cihaza bağlanılamadı ($error)")
        override fun onSessionStarting(s: CastSession) {}
        override fun onSessionResuming(s: CastSession, id: String) {}
        override fun onSessionResumeFailed(s: CastSession, error: Int) {}
        override fun onSessionSuspended(s: CastSession, reason: Int) {}
    }

    private val events = object : Player.Listener {
        // Yayın TV'deyken kanal / bölüm değişirse yenisi de TV'ye gider.
        override fun onMediaItemTransition(item: MediaItem?, reason: Int) {
            if (session != null && item != null) send()
        }
        // Yayın TV'deyken oynat düğmesi TV'yi duraklatır / devam ettirir.
        override fun onPlayWhenReadyChanged(play: Boolean, reason: Int) {
            val s = session ?: return
            if (play) {
                player.pause()
                s.remoteMediaClient?.togglePlayback()
            }
        }
    }

    // Aynı anda iki bağlantı açılmasın diye (IPTV sınırı) telefondaki oynatıcı durdurulur.
    private fun send() {
        android.os.Handler(activity.mainLooper).post {
            val client = session?.remoteMediaClient ?: return@post
            val item = player.currentMediaItem ?: return@post
            var url = item.mediaId
            if (!url.startsWith("http")) return@post toast("Telefondaki dosyalar yayınlanamaz")
            val isLive = live()
            // Chromecast ham .ts canlı yayını açamaz; Xtream sunucuları .m3u8 de verir.
            if (url.contains("/live/") && url.endsWith(".ts")) url = url.removeSuffix(".ts") + ".m3u8"
            val path = (Uri.parse(url).lastPathSegment ?: "").lowercase()
            val type = when {
                path.endsWith(".m3u8") || item.localConfiguration?.mimeType == MimeTypes.APPLICATION_M3U8 -> "application/x-mpegURL"
                path.endsWith(".mkv") -> "video/x-matroska"
                path.endsWith(".webm") -> "video/webm"
                path.endsWith(".ts") -> "video/mp2t"
                else -> "video/mp4"
            }
            stopRelay()
            // .m3u8 ve bilinen dosyalar doğrudan gider; uzantısız linkler telefon üzerinden aktarılır.
            if (path.contains('.')) return@post load(item, url, type, isLive)
            val sent = headers()
            kotlin.concurrent.thread {
                val made = runCatching {
                    val r = Relay(sent)
                    runCatching { Triple(r, r.address(url), r.typeOf(url)) }.onFailure { r.stop() }.getOrThrow()
                }.getOrNull()
                android.os.Handler(activity.mainLooper).post {
                    // Bu arada başka videoya geçildiyse eskisi gönderilmez.
                    if (player.currentMediaItem?.mediaId != item.mediaId) { made?.first?.stop(); return@post }
                    if (made == null) return@post toast("Yayın aktarılamadı; telefon ve TV aynı Wi-Fi'de olmalı")
                    stopRelay()
                    relay = made.first
                    power.acquire(6 * 3600_000L)
                    wifi.acquire()
                    load(item, made.second, made.third, isLive)
                }
            }
        }
    }

    private fun load(item: MediaItem, url: String, type: String, isLive: Boolean) {
        val client = session?.remoteMediaClient ?: return
        val (name, logo) = info(item.mediaId)
        val meta = MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE)
        meta.putString(MediaMetadata.KEY_TITLE, name)
        if (!logo.isNullOrEmpty()) meta.addImage(WebImage(Uri.parse(logo)))
        val media = MediaInfo.Builder(url)
            .setStreamType(if (isLive) MediaInfo.STREAM_TYPE_LIVE else MediaInfo.STREAM_TYPE_BUFFERED)
            .setContentType(type)
            .setMetadata(meta)
            .build()
        val request = MediaLoadRequestData.Builder().setMediaInfo(media).setAutoplay(true)
        if (!isLive) request.setCurrentTime(maxOf(0L, player.currentPosition))
        client.load(request.build()).setResultCallback {
            if (!it.status.isSuccess) toast("TV bu yayını açamadı")
        }
        player.pause()
        player.stop()
    }

    // Yayınla düğmesi
    fun open() {
        if (context == null) {
            context = runCatching { CastContext.getSharedInstance(activity.applicationContext) }.getOrNull()
            val c = context ?: return toast("Bu cihazda Google Play Hizmetleri yok, yayınlanamıyor")
            c.sessionManager.addSessionManagerListener(sessions, CastSession::class.java)
            player.addListener(events)
        }
        val current = session
        if (current != null) {
            AlertDialog.Builder(activity).setTitle(current.castDevice?.friendlyName ?: "Yayın")
                .setItems(arrayOf("Oynat / Duraklat", "Bu videoyu tekrar gönder", "Yayını durdur")) { _, i ->
                    when (i) {
                        0 -> current.remoteMediaClient?.togglePlayback()
                        1 -> send()
                        else -> context?.sessionManager?.endCurrentSession(true)
                    }
                }.show()
            return
        }
        val router = MediaRouter.getInstance(activity)
        val selector = MediaRouteSelector.Builder().addControlCategory(
            CastMediaControlIntent.categoryForCast(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID)).build()
        val routes = ArrayList<MediaRouter.RouteInfo>()
        val names = ArrayAdapter<String>(activity, android.R.layout.simple_list_item_1)
        fun refresh() {
            routes.clear()
            routes.addAll(router.routes.filter { !it.isDefault && it.matchesSelector(selector) })
            names.clear()
            names.addAll(routes.map { it.name })
        }
        val found = object : MediaRouter.Callback() {
            override fun onRouteAdded(r: MediaRouter, route: MediaRouter.RouteInfo) = refresh()
            override fun onRouteRemoved(r: MediaRouter, route: MediaRouter.RouteInfo) = refresh()
            override fun onRouteChanged(r: MediaRouter, route: MediaRouter.RouteInfo) = refresh()
        }
        router.addCallback(selector, found, MediaRouter.CALLBACK_FLAG_REQUEST_DISCOVERY)
        refresh()
        AlertDialog.Builder(activity).setTitle("Cihaz aranıyor…")
            .setAdapter(names) { _, i -> routes.getOrNull(i)?.select() }
            .setNegativeButton("Kapat", null)
            .setOnDismissListener { router.removeCallback(found) }
            .show()
    }
}
