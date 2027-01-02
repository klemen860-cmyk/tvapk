package com.turkvid.player

import android.content.pm.ActivityInfo
import android.app.*
import android.content.*
import android.content.ClipboardManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.util.LruCache
import java.util.concurrent.Executors
import android.net.Uri
import android.graphics.drawable.StateListDrawable
import android.provider.Settings
import androidx.media3.ui.AspectRatioFrameLayout
import android.os.*
import android.provider.OpenableColumns
import android.text.*
import android.view.*
import android.widget.*
import androidx.media3.common.*
import androidx.media3.datasource.*
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import org.json.*
import java.io.File
import java.net.*
import java.security.MessageDigest
import kotlin.concurrent.thread

data class Ch(val name: String, val url: String, val group: String, val ua: String? = null, val ref: String? = null, val logo: String? = null, val imdb: String? = null, val rating: Double = 0.0, val sub: String? = null)

val HLS_SITES = setOf("dosyaload.com", "vidmixi.com")
const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"
const val LOCAL = "YEREL DOSYALAR"
const val ALL = "Tümü"
const val RECENT = "Son izlenen"
const val FAVS = "★ FAVORİLER"
const val RESUME = "İzlemeye devam et"

// Yarım kalan film / bölüm: kendi başına oynatılabilecek kadar bilgi saklanır.
private class Watch(val ch: Ch, val pos: Long, val dur: Long, val list: Int, val show: String)

// Bölüm adından dizi adı, sezon ve bölüm numarası: "Ad S01 E02", "Ad 1. Sezon 2. Bölüm", "Ad 5. Bölüm".
data class Ep(val show: String, val season: Int, val number: Int, val title: String)

private val episodePatterns = listOf(
    "(?<![\\p{L}\\d])S(\\d{1,3})[ ._-]*EP?[ ._-]?(\\d{1,4})",
    "(?<!\\d)(\\d{1,3}) *\\.? *Sezon *[-:|]? *(\\d{1,4}) *\\.? *B[öo]l[üu]m",
    "(?<!\\p{L})Sezon *(\\d{1,3}) *[-:|]? *B[öo]l[üu]m *(\\d{1,4})",
    "(?<!\\d)()(\\d{1,4}) *\\. *B[öo]l[üu]m",
    "(?<!\\p{L})()B[öo]l[üu]m *(\\d{1,4})",
).map { Regex(it, RegexOption.IGNORE_CASE) }

// Bölüm adına eklenen puan yazısı: "IMDb ⭐8.1", "(IMDB: 7,9)", "★ 8"
private val scoreText = Regex("[ \\-|(\\[]*(IMDb *:? *[⭐★]?\uFE0F?|[⭐★]\uFE0F?) *\\d{1,2}([.,]\\d)?(/10)?[)\\]]?", RegexOption.IGNORE_CASE)

// Düzenli ifadeler TV'de yavaş: önce basit bir harf taraması yapılır.
private fun hasSeasonCode(s: String): Boolean {
    for (i in 0 until s.length - 1) if ((s[i] == 'S' || s[i] == 's') && s[i + 1].isDigit()) return true
    return false
}

fun episodeOf(raw: String): Ep? {
    if (!hasSeasonCode(raw) && !raw.contains("sezon", true) && !raw.contains("lüm", true) &&
        !raw.contains("lum", true)) return null
    val name = raw.replace(scoreText, "")
    val m = episodePatterns.firstNotNullOfOrNull { it.find(name) } ?: return null
    val show = name.substring(0, m.range.first).trim(' ', '-', '_', '.', '|', ':', '(', '[')
    if (show == "") return null
    val title = name.substring(m.range.last + 1).trim(' ', '-', '_', '.', '|', ':', ')', ']')
    return Ep(show, m.groupValues[1].toIntOrNull() ?: 1, m.groupValues[2].toInt(), title)
}

private val scoreNumber = Regex("\\d{1,2}([.,]\\d)?")
private val prefixText = Regex("^\\s*(TR|EN|DE|FR|NL|AR|US|UK|4K)\\s*[:|\\-]\\s*")
private val yearMark = Regex("[(\\[](?:19|20)\\d\\d[)\\]]")
private val prefixes = setOf("TR", "EN", "DE", "FR", "NL", "AR", "US", "UK", "4K")
private fun attribute(line: String, key: String): String? {
    val at = line.indexOf(key)
    if (at < 0) return null
    val from = at + key.length
    val to = line.indexOf('"', from)
    return if (to < 0) null else line.substring(from, to).ifBlank { null }
}

private fun mayHaveImdb(line: String): Boolean {
    var i = line.indexOf("tt")
    while (i >= 0) {
        if (i + 2 < line.length && line[i + 2].isDigit()) return true
        i = line.indexOf("tt", i + 1)
    }
    return false
}

private val imdbInUrl = Regex("(?<![A-Za-z0-9])tt\\d{7,9}(?![A-Za-z0-9])")

// "TR: Düşler Ülkesi (2019) Dublaj | IMDb ⭐7.0" -> "Düşler Ülkesi (2019)" ve 7.0
private fun filmName(raw: String): Pair<String, Double> {
    val scored = raw.contains('⭐') || raw.contains('★') || raw.contains("imdb", true)
    val found = if (scored) scoreText.find(raw) else null
    val score = found?.let { scoreNumber.find(it.value)?.value }
        ?.replace(',', '.')?.toDoubleOrNull()?.takeIf { it <= 10 } ?: 0.0
    var t = if (found != null) raw.removeRange(found.range) else raw
    if (t.trimStart().take(2).uppercase(java.util.Locale.ROOT) in prefixes) t = t.replace(prefixText, "")
    val year = if (t.indexOf('(') >= 0 || t.indexOf('[') >= 0) yearMark.find(t) else null
    val head = year?.let { t.substring(0, it.range.first).trimEnd(' ', '\t', '|', '-') }.orEmpty()
    val name = if (year != null && head != "") "$head (${year.value.substring(1, 5)})" else t.trim(' ', '|', '-')
    return name.ifBlank { raw } to score
}

// Hazır liste kaydı. writeUTF 64 KB üstü metinde hata verir (ör. gömülü resimli logo), bu yüzden uzunluk + bayt yazılır.
private fun writeList(to: File, stamp: String, list: List<Ch>) {
    val part = File(to.path + ".part")
    java.io.DataOutputStream(part.outputStream().buffered(1 shl 16)).use { d ->
        fun put(s: String?) {
            val bytes = (s ?: "").toByteArray()
            d.writeInt(bytes.size)
            d.write(bytes)
        }
        put(stamp)
        d.writeInt(list.size)
        for (c in list) {
            for (v in listOf(c.name, c.url, c.group, c.ua, c.ref, c.logo, c.imdb)) put(v)
            d.writeDouble(c.rating)
            put(c.sub)
        }
    }
    to.delete()
    check(part.renameTo(to))
}

private fun readList(from: File, stamp: String): List<Ch> =
    java.io.DataInputStream(from.inputStream().buffered(1 shl 16)).use { d ->
        var buffer = ByteArray(1024)
        fun text(): String {
            val n = d.readInt()
            if (n > buffer.size) buffer = ByteArray(n)
            d.readFully(buffer, 0, n)
            return String(buffer, 0, n)
        }
        fun opt() = text().ifEmpty { null }
        check(text() == stamp)
        List(d.readInt()) { Ch(text(), text(), text(), opt(), opt(), opt(), opt(), d.readDouble(), opt()) }
    }

// "TR: Film Adı (2024) 1080p Dublaj" gibi adlardan TMDb'de denenecek (ad, yıl) çiftleri.
private val noise = Regex("(?<![\\p{L}\\d])(4K|UHD|FHD|HD|SD|2160p|1080p|720p|480p|WEB-?DL|WEBRip|BluRay|HDRip|x26[45]|HEVC|" +
    "T[üÜ]rk[çÇ]e|Dublaj|Altyaz[ıi]l?[ıi]?|TR)(?![\\p{L}\\d])", RegexOption.IGNORE_CASE)

fun searchTitles(name: String): List<Pair<String, String?>> {
    var t = name.replace(Regex("^\\s*(TR|EN|DE|FR|NL|AR|US|UK|4K)\\s*[:|\\-]\\s*"), "").substringBefore("|")
    if (!t.contains(' ')) t = t.replace('.', ' ').replace('_', ' ')
    val inside = Regex("[(\\[]((?:19|20)\\d\\d)[)\\]]").find(t)?.groupValues?.get(1)
    t = t.replace(Regex("\\([^)]*\\)|\\[[^\\]]*\\]"), " ").replace(noise, " ")
        .replace(Regex("\\s+"), " ").trim(' ', '-', ':', '.', '_')
    if (t == "") return listOf()
    if (inside != null) {
        // "Poldi (2026) Belgesel": yıldan sonraki tür yazısı aramayı bozmasın.
        val head = name.replace(Regex("^\\s*(TR|EN|DE|FR|NL|AR|US|UK|4K)\\s*[:|\\-]\\s*"), "")
            .split(Regex("[(\\[]$inside[)\\]]"))[0].replace(Regex("\\([^)]*\\)|\\[[^\\]]*\\]"), " ")
            .replace(noise, " ").replace(Regex("\\s+"), " ").trim(' ', '-', ':', '.', '_', '|')
        return listOf(head to inside, t to inside, t to null).filter { it.first != "" }.distinct()
    }
    val last = Regex("^(.+?)[ \\-]+((?:19|20)\\d\\d)$").find(t) ?: return listOf(t to null)
    return listOf(last.groupValues[1] to last.groupValues[2], t to null)
}

// Aynı bölümün tekrar eden kayıtlarından adı en sade olanı bırakır.
// Adında farklı bir açıklama (Dublaj, Altyazılı...) olanlar ayrı kalır.
fun uniqueEpisodes(list: List<Ch>): List<Ch> = list.sortedBy { it.name.length }
    .distinctBy { c -> episodeOf(c.name)?.let { "${it.season}|${it.number}|${it.title.lowercase()}" } ?: c.url }
    .sortedWith(compareBy({ episodeOf(it.name)?.season ?: 1 }, { episodeOf(it.name)?.number ?: 0 }))

private class Kept(val all: List<Ch>, val byTab: Map<Int, List<Ch>>?,
    val meta: Map<String, Pair<Double, Long>>, val tab: Int)

class MainActivity : Activity() {
    companion object { private var pending: Pair<List<Ch>, Ch>? = null
        private var kept: Kept? = null     // tema değişince oynatmayı sürdür
        // Afiş belleği: tema değişse de silinmez.
        private val images = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 6).toInt()) {
            override fun sizeOf(key: String, value: Bitmap) = value.byteCount
        } }
    private val failed = HashMap<String, Long>()      // inemeyen afiş -> zamanı
    private val posterDir by lazy { File(cacheDir, "posters").apply { mkdirs() } }
    private val pool = Executors.newFixedThreadPool(4)
    private val loading = HashSet<String>()
    private lateinit var player: ExoPlayer
    private lateinit var view: PlayerView
    private lateinit var panel: LinearLayout
    private lateinit var search: EditText
    private lateinit var count: TextView
    private lateinit var now: TextView
    private lateinit var audioButton: ImageView
    private lateinit var list: BaseAdapter
    private lateinit var grid: GridView
    private lateinit var header: LinearLayout
    private lateinit var tabs: LinearLayout
    private lateinit var selector: LinearLayout
    private lateinit var picker: ScrollView
    private lateinit var title: TextView
    private lateinit var brand: ImageView
    private lateinit var back: TextView
    private var eps: List<Ch>? = null
    private var series: Ch? = null
    private var homeSpot: Spot? = null        // geri dönünce listede kalınan yerler
    private var playSpot: Spot? = null
    private var tapped: Ch? = null            // listede en son seçilen
    private lateinit var find: View
    private lateinit var gear: View
    private lateinit var dots: View
    private lateinit var details: ScrollView
    private lateinit var heart: ImageView
    private var showInfo: Boolean? = null
    private var infoUrl: String? = null
    @Volatile private var meta = mapOf<String, Pair<Double, Long>>()
    private val prefs by lazy { getSharedPreferences("turkvid", MODE_PRIVATE) }
    private var all = listOf<Ch>()
    private var rows = listOf<Ch?>()          // null: geri satırı; url boş: kategori
    private var group: String? = null
    private var tab = 3
    private var queue = listOf<Ch>()
    private var lineup = listOf<Ch>()         // oynatmanın başlatıldığı listenin tamamı
    private var allEps = listOf<Ch>()         // açık dizinin bütün sezonları
    private var full = false
    @Volatile private var headers = mapOf("User-Agent" to UA)
    @Volatile private var ownRef = false      // Referer listede elle verilmiş mi
    private val tried = HashMap<String, MutableSet<String>>()

    override fun onCreate(state: Bundle?) {
        setTheme(if (prefs.getBoolean("light", false)) R.style.AppLight
            else R.style.AppDark)
        super.onCreate(state)
        window.navigationBarColor = 0x99000000.toInt()     // alttaki çubuk: saydam siyah, beyaz ikonlar
        val web = DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(true)
        val http = ResolvingDataSource.Factory(web) { follow(it) }
        player = ExoPlayer.Builder(this)
            .setLoadControl(androidx.media3.exoplayer.DefaultLoadControl.Builder()
                .setBufferDurationsMs(15000, 50000, 700, 2000).build())
            .setMediaSourceFactory(DefaultMediaSourceFactory(DefaultDataSource.Factory(this, http))).build()
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setPreferredAudioLanguages("tr", "tur").build()
        player.addListener(object : Player.Listener {
            override fun onPositionDiscontinuity(o: Player.PositionInfo, n: Player.PositionInfo, reason: Int) {
                if (reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION) seen(o.mediaItem?.mediaId, true)
                if (o.mediaItemIndex != n.mediaItemIndex) save(o.mediaItem,
                    if (reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION) 0 else o.positionMs)
            }
            override fun onMediaItemTransition(item: MediaItem?, reason: Int) {
                failure.visibility = View.GONE
                useHeaders(item?.mediaId)
                resetBars()
                showPlaying(item?.mediaId)
                val pos = prefs.getLong("pos:" + item?.mediaId, 0)
                if (pos > 0) player.seekTo(pos)
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                // Yükleme uzun sürse de oynatma başlayınca kontroller kapanır.
                // Canlıda yükleme beklenmez: başlamış gizlenme süresi işlemeye devam eder.
                if (!isLive() || !player.playWhenReady) {
                    controls.removeCallbacks(hide)
                    if (isPlaying) controls.postDelayed(hide, hideDelay())
                }
                updateControls()
            }
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_BUFFERING || state == Player.STATE_READY) failure.visibility = View.GONE
                if (state == Player.STATE_READY) player.currentMediaItem?.let { item ->
                    again.remove(item.mediaId)
                    item.localConfiguration?.mimeType?.let { prefs.edit().putString(typeKey(item.mediaId), it).apply() }
                }
                if (state == Player.STATE_ENDED) {
                    val url = player.currentMediaItem?.mediaId
                    seen(url, true)
                    prefs.edit().remove("pos:$url").apply()
                    unwatch(url)
                }
            }
            override fun onTracksChanged(tracks: Tracks) {
                audioButton.alpha = if (audioTracks().size > 1) 1f else 0.4f
                autoSubtitle(tracks)
            }
            override fun onVideoSizeChanged(size: VideoSize) { view.post { applyScale() } }
            override fun onPlayerError(error: PlaybackException) {
                // İlk denemenin hatası gösterilir; sonraki denemeler başka türle olduğu için yanıltır.
                if (tried[player.currentMediaItem?.mediaId].isNullOrEmpty()) {
                    val http = error.cause as? androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException
                    failure.text = "Oynatılamadı\n" +
                        (http?.let { "Sunucu hatası ${it.responseCode}" } ?: error.errorCodeName)
                    // Teşhis: adreslerin yalnızca sunucu ve ilk bölümü (kullanıcı adı / şifre yazılmaz).
                    fun short(u: Uri) = "${u.host}/${u.pathSegments.firstOrNull() ?: ""}"
                    val listed = player.currentMediaItem?.mediaId?.let { short(Uri.parse(it)) }
                    failure.append("\nListe: $listed" + (http?.let {
                        "\nHata veren: ${short(it.dataSpec.uri)}\nReferer: " +
                            Uri.parse(it.dataSpec.httpRequestHeaders["Referer"] ?: "").host
                    } ?: ""))
                }
                retry(error.errorCode)
            }
        })

        // Arka planda: arama gelince veya kulaklık çıkınca durur, ekran kapalıyken yayın kesilmez.
        player.setAudioAttributes(androidx.media3.common.AudioAttributes.DEFAULT, true)
        player.setHandleAudioBecomingNoisy(true)
        player.setWakeMode(androidx.media3.common.C.WAKE_MODE_NETWORK)
        if (!tv && backgroundPlay && android.os.Build.VERSION.SDK_INT >= 33)
            requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 77)

        view = PlayerView(this)
        view.player = player
        view.useController = false            // kontroller aşağıda: buildControls()
        view.keepScreenOn = true
        buildControls()
        view.post(barScan)
        view.addOnLayoutChangeListener { _, l, t, right, b, ol, ot, oright, ob ->
            if (right - l != oright - ol || b - t != ob - ot) view.post { applyScale() }
        }
        turns.enable()

        val root = column()
        root.setBackgroundColor(bg)
        header = LinearLayout(this)
        header.gravity = Gravity.CENTER_VERTICAL
        back = icon("←") { goBack() }
        title = label("", 22f, fg)
        title.setSingleLine()
        title.setPadding(dp(10), 0, 0, 0)
        title.ellipsize = TextUtils.TruncateAt.END
        header.addView(back)
        brand = ImageView(this)
        brand.setImageResource(R.drawable.ic_launcher)
        header.addView(brand, LinearLayout.LayoutParams(dp(40), dp(40)).apply { leftMargin = dp(12) })
        header.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
        find = barIcon(R.drawable.ic_search)
        find.setOnClickListener {
            val open = search.visibility != View.VISIBLE
            if (open) openSearch() else closeSearch()
        }
        gear = barIcon(R.drawable.ic_gear)
        gear.setOnClickListener { settings() }
        dots = barIcon(R.drawable.ic_dots)
        dots.setOnClickListener { options(dots) }
        header.addView(find)
        header.addView(gear)
        header.addView(dots)
        root.addView(header, LinearLayout.LayoutParams(-1, dp(64)))
        view.visibility = View.GONE
        root.addView(view, LinearLayout.LayoutParams(-1, resources.displayMetrics.widthPixels * 9 / 16))
        panel = column()
        root.addView(panel, LinearLayout.LayoutParams(-1, 0, 1f))

        now = label("", 16f, accent)
        now.setPadding(dp(16), dp(10), dp(16), dp(10))
        now.visibility = View.GONE
        panel.addView(now)
        search = EditText(this)
        search.hint = "Ara"
        search.setSingleLine()
        search.visibility = View.GONE
        search.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) = render()
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
        panel.addView(search)
        // Liste seçici: sekmelerin üstünde; açılan liste içeriğin üzerine gelir.
        selector = LinearLayout(this)
        panel.addView(selector, LinearLayout.LayoutParams(-1, -2))
        val stage = FrameLayout(this)
        val body = column()
        backdrop = ImageView(this)
        backdrop.setImageResource(R.drawable.backdrop)
        backdrop.scaleType = ImageView.ScaleType.CENTER_CROP
        backdrop.alpha = 0.18f          // soluk: büyüt = daha belirgin
        stage.addView(body, FrameLayout.LayoutParams(-1, -1))
        picker = ScrollView(this)
        picker.visibility = View.GONE
        picker.isFillViewport = true
        picker.setBackgroundColor((if (light) 0xB3F2F2F5 else 0xC01E1E26).toInt())
        stage.addView(picker, FrameLayout.LayoutParams(-1, -1))
        tabs = LinearLayout(this)
        body.addView(tabs)
        count = label("", 14f, dim)
        count.gravity = Gravity.CENTER
        body.addView(count)

        list = object : BaseAdapter() {
            override fun getCount() = rows.size
            override fun getItem(position: Int): Any = position
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View = cell(rows[position]!!)
        }
        grid = GridView(this)
        grid.horizontalSpacing = dp(10)
        grid.verticalSpacing = dp(10)
        grid.adapter = list
        grid.setOnItemClickListener { _, _, i, _ -> tap(rows[i]) }
        grid.setOnItemLongClickListener { _, _, i, _ -> rows[i]?.takeIf { it.url != "" }?.let { menu(it) }; true }
        grid.selector = ring()
        grid.setDrawSelectorOnTop(true)
        body.addView(grid, LinearLayout.LayoutParams(-1, 0, 1f))
        details = ScrollView(this)
        details.visibility = View.GONE
        body.addView(details, LinearLayout.LayoutParams(-1, 0, 1f))
        panel.addView(stage, LinearLayout.LayoutParams(-1, 0, 1f))
        // Resim tüm ekranı (çentik tarafı dahil) kaplar; içerik kenarlardan içeride kalır.
        val screen = FrameLayout(this)
        screen.setBackgroundColor(bg)
        screen.addView(backdrop, FrameLayout.LayoutParams(-1, -1))
        root.setBackgroundColor(0)
        screen.addView(root, FrameLayout.LayoutParams(-1, -1))
        screen.setOnApplyWindowInsetsListener { _, insets -> screen.post { fit() }; insets }
        setContentView(screen)
        immersive()
        overscan(false)

        // Tema değişiminde liste dosyadan tekrar okunmaz.
        pool.execute { runCatching { trimPosters() } }
        val old = kept
        kept = null
        if (old != null) {
            all = old.all
            meta = old.meta
            tab = old.tab
            old.byTab?.let { byTab = it; cached = all }
        } else {
            loadingList = true
            val splash = View(this)
            splash.setBackgroundResource(R.drawable.launch)
            splash.isClickable = true
            val statusColor = window.statusBarColor
            val navColor = window.navigationBarColor
            window.statusBarColor = 0xFF111217.toInt()
            window.navigationBarColor = 0xFF111217.toInt()
            addContentView(splash, ViewGroup.LayoutParams(-1, -1))
            val id = active
            starting = true
            val opened = SystemClock.elapsedRealtime()
            thread {
                val found = runCatching { load(File(filesDir, listFile(id))) }.getOrDefault(listOf())
                runCatching { readMeta() }
                // Açılış logosu en az 3 sn görünür.
                Thread.sleep(maxOf(0L, 3000L - (SystemClock.elapsedRealtime() - opened)))
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    starting = false
                    loadingList = false
                    if (all.isEmpty() && id == active) all = found
                    render()
                    (splash.parent as ViewGroup).removeView(splash)
                    window.statusBarColor = statusColor
                    window.navigationBarColor = navColor
                    focusGrid(0)
                    refreshMeta()
                    checkUpdate(false)
                    val saved = File(filesDir, listFile())
                    if (saved.exists() && System.currentTimeMillis() - saved.lastModified() > 24 * 60 * 60 * 1000L) updateList(false)
                }
            }
        }
        lastSide = resources.configuration.orientation
        render()
        pending?.let { (q, c) -> pending = null; play(c, q) }
    }

    private val yellow = 0xFFE6D435.toInt()
    private lateinit var controls: FrameLayout
    private lateinit var bar: LinearLayout
    private lateinit var infoRow: LinearLayout
    private lateinit var thumb: ImageView
    private lateinit var videoName: TextView
    private lateinit var videoGroup: TextView
    private lateinit var position: TextView
    private lateinit var quality: TextView
    private lateinit var seek: SeekBar
    private lateinit var playSmall: ImageView
    private lateinit var playBig: ImageView
    private lateinit var fullButton: ImageView
    private val caster by lazy {
        Caster(this, player, { url -> queue.firstOrNull { it.url == url }.let { (it?.name ?: "") to it?.logo } }, { isLive() }, { headers.toMap() })
    }
    private lateinit var scaleButton: ImageView
    private lateinit var lockButton: ImageView
    private var rotationLocked = false
    private var dragging = false

    private val tick = object : Runnable {
        override fun run() {
            updateControls()
            controls.postDelayed(this, 500)
        }
    }
    private val hide = Runnable {
        if (!dragging && (player.isPlaying || isLive() && player.playWhenReady)) controls.visibility = View.GONE
    }
    private fun hideDelay() = if (isLive()) 1000L else if (tv) 3000L else 2000L

    private fun showControls() {
        controls.visibility = View.VISIBLE
        controls.removeCallbacks(hide)
        controls.postDelayed(hide, hideDelay())
        updateControls()
    }

    private lateinit var hint: TextView
    private lateinit var failure: TextView
    private val audio by lazy { getSystemService(AUDIO_SERVICE) as AudioManager }
    private val hideHint = Runnable { hint.visibility = View.GONE }

    private fun showHint(text: String, side: Int = Gravity.CENTER_HORIZONTAL) {
        hint.text = text
        hint.layoutParams = FrameLayout.LayoutParams(-2, -2, side or Gravity.CENTER_VERTICAL).apply {
            setMargins(dp(72), 0, dp(72), 0)
        }
        hint.visibility = View.VISIBLE
        hint.removeCallbacks(hideHint)
        hint.postDelayed(hideHint, 900)
    }

    private fun jump(seconds: Int) {
        val length = player.duration
        if (length <= 0 || player.isCurrentMediaItemLive) return showHint("Canlı yayında sarılamaz")
        player.seekTo((player.currentPosition + seconds * 1000L).coerceIn(0L, length))
        if (seconds > 0) showHint("+$seconds sn.  »", Gravity.RIGHT)
        else showHint("«  -${-seconds} sn.", Gravity.LEFT)
        updateControls()
    }

    private fun brightness(): Float {
        val own = window.attributes.screenBrightness
        return if (own >= 0) own
            else Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128) / 255f
    }

    private fun setBrightness(value: Float) {
        window.attributes = window.attributes.apply { screenBrightness = value }
    }

    // Önceki / sonraki kanal, film veya bölüm; listenin sonundan başa döner.
    private fun zap(step: Int) {
        val url = player.currentMediaItem?.mediaId ?: return
        val current = queue.firstOrNull { it.url == url } ?: return
        val type = kind(current)
        // Dizide tüm sezonlar sırayla gezilir.
        val source = if (type == 2 && allEps.any { it.url == url }) allEps else lineup
        val items = source.filter { kind(it) == type }
        val i = items.indexOfFirst { it.url == url }
        if (i < 0 || items.size < 2) return
        val next = items[(i + step + items.size) % items.size]
        if (eps != null && source === allEps) {
            val season = episodeOf(next.name)?.season ?: 1
            if (eps.orEmpty().none { it.url == next.url })
                eps = allEps.filter { (episodeOf(it.name)?.season ?: 1) == season }
        }
        play(next, items)
        controls.visibility = View.GONE
        if (type == 3) showChannel(next)
    }

    // Kanal değiştirirken sağ üstte logo ve ad 2 sn görünür.
    private lateinit var badge: LinearLayout
    private lateinit var badgeLogo: ImageView
    private lateinit var badgeName: TextView
    private val hideBadge = Runnable { badge.visibility = View.GONE }

    private fun showChannel(c: Ch) {
        badgeName.text = c.name.replace(scoreText, "").trim()
        badgeLogo.visibility = if (c.logo.isNullOrEmpty()) View.GONE else View.VISIBLE
        badgeLogo.setImageDrawable(null)
        poster(badgeLogo, c.logo)
        badgeLogo.setBackgroundColor(0)
        badge.visibility = View.VISIBLE
        badge.removeCallbacks(hideBadge)
        badge.postDelayed(hideBadge, 2000)
    }

    // Film ve dizide: Türkçe ses varsa altyazı kapalı, yoksa açık gelir.
    // Her videoda bir kez uygulanır; CC düğmesinden yapılan seçim korunur.
    private var subtitleFor: String? = null

    private fun autoSubtitle(tracks: Tracks) {
        val url = player.currentMediaItem?.mediaId ?: return
        if (tracks.groups.isEmpty() || url == subtitleFor) return
        subtitleFor = url
        val b = player.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
        if (!isLive()) {
            val turkishWords = Regex("t[üu]rk[çc]e|dublaj|turkish", RegexOption.IGNORE_CASE)
            fun turkish(f: Format) = f.language?.substringBefore('-') in listOf("tr", "tur") ||
                turkishWords.containsMatchIn(f.label ?: "")
            val sounds = audioTracks()
            val sound = sounds.firstOrNull { (g, i) -> turkish(g.getTrackFormat(i)) }
            // Ses dili hiç belirtilmemişse videonun adına bakılır.
            val name = queue.firstOrNull { it.url == url }?.name?.lowercase() ?: ""
            val unknown = sounds.all { (g, i) -> g.getTrackFormat(i).language.let { it == null || it == "und" } }
            val named = unknown && ("dublaj" in name || "türkçe" in name && "altyaz" !in name)
            if (sound != null || named) {
                b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                if (sound != null && !sound.first.isTrackSelected(sound.second))
                    b.setOverrideForType(TrackSelectionOverride(sound.first.mediaTrackGroup, sound.second))
            } else {
                val texts = tracksOf(C.TRACK_TYPE_TEXT)
                fun find(vararg codes: String) = texts.firstOrNull { (g, i) ->
                    g.getTrackFormat(i).language?.substringBefore('-') in codes
                }
                val pick = find("tr", "tur")
                    ?: texts.firstOrNull { (g, i) -> turkishWords.containsMatchIn(g.getTrackFormat(i).label ?: "") }
                    ?: find("en", "eng") ?: texts.firstOrNull()
                if (pick != null) b.setOverrideForType(TrackSelectionOverride(pick.first.mediaTrackGroup, pick.second))
            }
        }
        // Listede altyazı linki olan videolarda (dublaj olsa da) varsayılan "Türkçe Forced" altyazıdır.
        if (queue.firstOrNull { it.url == url }?.sub != null || all.any { it.url == url && it.sub != null }) {
            tracksOf(C.TRACK_TYPE_TEXT).firstOrNull { (g, i) -> g.getTrackFormat(i).label == "Türkçe Forced" }?.let { (g, i) ->
                b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                b.setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, i))
            }
        }
        player.trackSelectionParameters = b.build()
    }

    // Tam ekranda: solda yukarı/aşağı parlaklık, sağda ses. Çift dokunma her boyutta 15 sn sarar.
    private val gestures = object : GestureDetector.SimpleOnGestureListener() {
        private var swipe = 0              // 0: belli değil, 1: parlaklık, 2: ses, 3: yok say, 4: kanal
        private var start = 0f

        override fun onDown(e: MotionEvent): Boolean {
            swipe = 0
            return true
        }

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            if (controls.visibility == View.VISIBLE) controls.visibility = View.GONE else showControls()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (e.x < view.width * 0.4f) jump(-15) else if (e.x > view.width * 0.6f) jump(15)
            return true
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            if (e1 == null || e2.pointerCount > 1) return false
            val up = e1.y - e2.y
            if (swipe == 0) {
                // Üst kenardan çekme bildirim paneline aittir.
                swipe = if (full && e1.y < dp(32)) 3
                    else if (Math.abs(up) < Math.abs(e2.x - e1.x)) {
                        // Yan kenardan çekme geri hareketine aittir.
                        if (full && (e1.x < dp(32) || e1.x > view.width - dp(32))) 3 else 4
                    } else if (!full) 3              // parlaklık ve ses yalnız tam ekranda
                    else if (e1.x < view.width / 2) 1 else 2
                start = if (swipe == 1) brightness()
                    else audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat()
            }
            if (swipe == 4) {
                val across = e2.x - e1.x
                if (Math.abs(across) > view.width * 0.15f) {
                    swipe = 3                        // bir kaydırmada tek kanal
                    zap(if (across < 0) 1 else -1)
                }
                return true
            }
            val change = up / (view.height * 0.8f)
            if (swipe == 1) {
                val value = (start + change).coerceIn(0.01f, 1f)
                setBrightness(value)
                showHint("Parlaklık %${Math.round(value * 100)}")
            } else if (swipe == 2) {
                val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                val value = Math.round(start + change * max).coerceIn(0, max)
                audio.setStreamVolume(AudioManager.STREAM_MUSIC, value, 0)
                showHint("Ses %${value * 100 / max}")
            }
            return true
        }
    }

    // Tam ekran oynatıcı: altta bilgi kutusu, ortada oynat, sağda ölçeklendirme.
    private fun buildControls() {
        fun button(icon: Int, action: () -> Unit) = control(icon).apply {
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setOnClickListener { action(); showControls() }
        }
        fun time() = label("", 12f, yellow)

        controls = FrameLayout(this)
        controls.visibility = View.GONE
        bar = column()
        bar.background = GradientDrawable().apply { setColor(0); cornerRadius = dp(6).toFloat() }
        bar.setPadding(dp(8), dp(6), dp(8), dp(2))
        bar.isClickable = true

        infoRow = LinearLayout(this)
        infoRow.gravity = Gravity.CENTER_VERTICAL
        infoRow.setPadding(dp(16), 0, dp(16), 0)     // yazı ilerleme çubuğunun başında
        thumb = ImageView(this)
        thumb.scaleType = ImageView.ScaleType.FIT_CENTER
        infoRow.addView(thumb, LinearLayout.LayoutParams(dp(30), dp(30)).apply { rightMargin = dp(8) })
        val names = column()
        names.setPadding(0, 0, 0, 0)
        videoName = label("", 15f, 0xFFEEEEEE.toInt())
        videoName.setSingleLine()
        videoName.ellipsize = TextUtils.TruncateAt.END
        videoName.setShadowLayer(6f, 0f, 0f, 0xFF000000.toInt())
        videoGroup = time()
        videoGroup.setSingleLine()
        names.addView(videoName)
        infoRow.addView(names, LinearLayout.LayoutParams(0, -2, 1f))
        bar.addView(infoRow)

        val line = LinearLayout(this)
        line.gravity = Gravity.CENTER_VERTICAL
        position = label("", 14f, 0xFFFFFFFF.toInt())      // "13:50 / 46:18"
        position.setSingleLine()
        position.setShadowLayer(6f, 0f, 0f, 0xFF000000.toInt())
        position.setPadding(dp(4), 0, 0, 0)
        seek = SeekBar(this)
        seek.max = 1000
        seek.progressTintList = ColorStateList.valueOf(yellow)
        seek.thumbTintList = ColorStateList.valueOf(yellow)
        seek.progressBackgroundTintList = ColorStateList.valueOf(0xFF8E8E96.toInt())
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, value: Int, user: Boolean) {
                if (user && player.duration > 0) position.text = timeText(player.duration * value / 1000, player.duration)
            }
            override fun onStartTrackingTouch(s: SeekBar) { dragging = true }
            override fun onStopTrackingTouch(s: SeekBar) {
                dragging = false
                if (player.duration > 0) player.seekTo(player.duration * s.progress / 1000)
                showControls()
            }
        })
        seek.setOnKeyListener { _, code, e ->
            val step = if (code == KeyEvent.KEYCODE_DPAD_LEFT) -15
                else if (code == KeyEvent.KEYCODE_DPAD_RIGHT) 15 else 0
            if (step != 0 && e.action == KeyEvent.ACTION_DOWN) jump(step)
            step != 0
        }
        line.addView(seek, LinearLayout.LayoutParams(0, dp(36), 1f))
        bar.addView(line)

        val buttons = LinearLayout(this)
        buttons.gravity = Gravity.CENTER_VERTICAL
        fun add(v: View) = buttons.addView(v, LinearLayout.LayoutParams(dp(44), dp(44)))
        playSmall = button(R.drawable.ic_play) { playPause() }
        add(playSmall)
        buttons.addView(position, LinearLayout.LayoutParams(-2, -2))
        buttons.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        if (!tv) add(button(R.drawable.ic_cast) { caster.open() })      // favorinin solunda
        heart = button(R.drawable.ic_heart) { toggleFav() }
        add(heart)
        audioButton = button(R.drawable.ic_headset) { if (audioTracks().isNotEmpty()) chooseAudio() }
        audioButton.alpha = 0.4f
        add(audioButton)
        add(button(R.drawable.ic_cc) { chooseSubtitle() })
        // Dişli: görüntü kalitesi ve hız; üstündeki sarı etiket seçili kaliteyi gösterir.
        val gearBox = FrameLayout(this)
        gearBox.addView(button(R.drawable.ic_settings_solid) { videoMenu() }, FrameLayout.LayoutParams(-1, -1))
        quality = label("Otomatik", 9f, 0xFF000000.toInt())
        quality.setTypeface(null, 1)
        quality.setSingleLine()
        quality.setPadding(dp(4), 0, dp(4), 0)
        quality.background = shape(0xFFFFC107.toInt(), 7)
        gearBox.addView(quality, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        add(gearBox)
        fullButton = button(R.drawable.ic_full) { fullscreen(!full) }
        add(fullButton)
        bar.addView(buttons)
        controls.addView(bar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))

        playBig = button(R.drawable.ic_play) { playPause() }
        controls.addView(playBig, FrameLayout.LayoutParams(dp(64), dp(64), Gravity.CENTER))
        scaleButton = button(R.drawable.ic_scale) { chooseScale() }
        scaleButton.setPadding(dp(6), dp(6), dp(6), dp(6))
        controls.addView(scaleButton)
        lockButton = button(R.drawable.ic_lock_open) { toggleRotationLock() }
        lockButton.contentDescription = "Döndürme kilidi"
        controls.addView(lockButton, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.START or Gravity.CENTER_VERTICAL)
            .apply { leftMargin = dp(20) })
        if (!tv) {
            val exit = TextView(this)
            exit.text = "←"
            exit.textSize = 30f
            exit.gravity = Gravity.CENTER
            exit.setTextColor(0xFFFFFFFF.toInt())
            exit.setShadowLayer(6f, 0f, 0f, 0xFF000000.toInt())
            exit.contentDescription = "Geri"
            exit.setOnClickListener { closePlayer() }
            controls.addView(exit, FrameLayout.LayoutParams(dp(56), dp(56), Gravity.TOP or Gravity.START).apply {
                setMargins(dp(8), dp(8), 0, 0)
            })
        }

        // Dokunma ve kaydırma hareketleri; kontroller açıkken de çalışır.
        val detector = GestureDetector(this, gestures)
        val touch = View(this)
        touch.setOnTouchListener { _, e -> detector.onTouchEvent(e) }
        controls.setOnTouchListener { _, e -> detector.onTouchEvent(e) }
        view.addView(touch, FrameLayout.LayoutParams(-1, -1))
        view.addView(controls, FrameLayout.LayoutParams(-1, -1))
        badge = LinearLayout(this)
        // Arka plansız: logo üstte, kanal adı altında.
        badge.orientation = LinearLayout.VERTICAL
        badge.gravity = Gravity.CENTER_HORIZONTAL
        badge.visibility = View.GONE
        badgeName = label("", 18f, 0xFFFFFFFF.toInt())
        badgeName.setSingleLine()
        badgeName.ellipsize = TextUtils.TruncateAt.END
        badgeName.maxWidth = dp(200)
        badgeName.gravity = Gravity.CENTER
        badgeName.setPadding(dp(4), dp(4), dp(4), dp(4))
        badgeName.setShadowLayer(8f, 0f, 2f, 0xFF000000.toInt())      // açık görüntüde de okunsun
        badgeLogo = ImageView(this)
        badgeLogo.scaleType = ImageView.ScaleType.FIT_CENTER
        badge.addView(badgeLogo, LinearLayout.LayoutParams(dp(64), dp(64)))
        badge.addView(badgeName, LinearLayout.LayoutParams(-2, -2))
        view.addView(badge, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply {
            setMargins(0, dp(20), dp(24), 0)
        })
        hint = label("", 18f, 0xFFFFFFFF.toInt())
        hint.background = GradientDrawable().apply { setColor(0xCC222228.toInt()); cornerRadius = dp(8).toFloat() }
        hint.setPadding(dp(18), dp(10), dp(18), dp(10))
        hint.visibility = View.GONE
        hint.gravity = Gravity.CENTER
        hint.maxLines = 2
        view.addView(hint, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        failure = label("Oynatılamadı", 14f, 0xFFFFFFFF.toInt())
        failure.gravity = Gravity.CENTER
        failure.visibility = View.GONE
        view.addView(failure, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        layoutControls()
        controls.post(tick)
    }

    // Dikey ekrandaki küçük oynatıcıda bilgi satırı ve orta düğme gizlenir.
    private fun layoutControls() {
        infoRow.visibility = View.VISIBLE
        playBig.visibility = View.GONE
        val side = if (full) dp(20) else dp(6)
        (bar.layoutParams as FrameLayout.LayoutParams).setMargins(side, 0, side, if (full) dp(16) else dp(4))
        scaleButton.layoutParams = FrameLayout.LayoutParams(dp(48), dp(48),
            Gravity.END or if (full) Gravity.BOTTOM else Gravity.TOP).apply {
            setMargins(0, dp(6), if (full) dp(28) else dp(6), if (full) dp(112) else 0)
        }
        lockButton.visibility = if (full && !tv) View.VISIBLE else View.GONE
        lockButton.setImageResource(if (rotationLocked) R.drawable.ic_lock else R.drawable.ic_lock_open)
        fullButton.setImageResource(if (full) R.drawable.ic_full_exit else R.drawable.ic_full)
        // Dikey ekranda süre yazısı sığsın diye düğmeler biraz daralır.
        val buttons = playSmall.parent as LinearLayout
        for (i in 0 until buttons.childCount) buttons.getChildAt(i).let {
            if (it !== position && it.layoutParams.height > 1) {
                it.layoutParams.width = dp(if (full) 48 else 32)
                // Dar düğmede simge küçülmesin diye yan boşluk da azalır.
                val icon = it as? ImageView ?: (it as? FrameLayout)?.getChildAt(0) as? ImageView
                val side = dp(if (full) 10 else 4)
                icon?.setPadding(side, icon.paddingTop, side, icon.paddingBottom)
            }
        }
        if (tv) fullButton.visibility = View.GONE
        bar.requestLayout()
    }

    private fun clock(ms: Long): String {
        val s = maxOf(0L, ms) / 1000
        return String.format("%02d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
    }

    // Bir saatten kısa videoda "13:50", uzunsa "1:13:50".
    private fun shortClock(ms: Long): String {
        val t = maxOf(0L, ms) / 1000
        return if (t >= 3600) String.format("%d:%02d:%02d", t / 3600, t / 60 % 60, t % 60)
            else String.format("%02d:%02d", t / 60, t % 60)
    }

    private fun timeText(at: Long, length: Long) = shortClock(at) + "  /  " + shortClock(length)

    private fun updateQuality() {
        val shown = player.currentTracks.groups.map { it.mediaTrackGroup }
        val pick = player.trackSelectionParameters.overrides.values
            .firstOrNull { it.type == C.TRACK_TYPE_VIDEO && it.mediaTrackGroup in shown }
        val h = pick?.let { it.mediaTrackGroup.getFormat(it.trackIndices[0]).height } ?: 0
        quality.text = if (h > 0) "${h}p" else "Otomatik"
    }

    private fun updateControls() {
        if (controls.visibility != View.VISIBLE) return
        val icon = if (player.playWhenReady && player.playbackState != Player.STATE_ENDED) R.drawable.ic_pause
            else R.drawable.ic_play
        playSmall.setImageResource(icon)
        playBig.setImageResource(icon)
        val length = player.duration          // canlı yayında süre bilinmez
        val known = length > 0 && !player.isCurrentMediaItemLive
        seek.isEnabled = known
        if (!dragging) {
            position.text = if (known) timeText(player.currentPosition, length) else "CANLI"
            seek.progress = if (known) (player.currentPosition * 1000 / length).toInt() else 0
        }
        updateQuality()
        val c = queue.firstOrNull { it.url == player.currentMediaItem?.mediaId } ?: return
        // Dizide "Ad S01E01", film ve kanalda puan yazısı olmadan ad.
        val ep = episodeOf(c.name)
        videoName.text = if (ep != null) "%s S%02dE%02d".format(ep.show, ep.season, ep.number)
            else c.name.replace(scoreText, "").trim() + (epg.now(c.url)?.let { "  •  " + it.text() } ?: "")
        thumb.visibility = if (c.logo.isNullOrEmpty()) View.GONE else View.VISIBLE
        val picture = c.logo?.let { images.get(it) }
        if (picture != null) thumb.setImageBitmap(picture)
        else { thumb.setImageDrawable(null); poster(thumb, c.logo) }
        thumb.setBackgroundColor(0)
    }

    private fun playPause() {
        if (player.playbackState == Player.STATE_ENDED) { player.seekTo(0); player.play() }
        else if (player.playWhenReady) player.pause()
        else { if (player.playbackState == Player.STATE_IDLE) player.prepare(); player.play() }
    }

    private fun tracksOf(type: Int) = player.currentTracks.groups
        .filter { it.type == type }
        .flatMap { g -> (0 until g.length).filter { g.isTrackSupported(it) }.map { g to it } }

    private fun chooseSubtitle() {
        val tracks = tracksOf(C.TRACK_TYPE_TEXT)
        if (tracks.isEmpty()) return toast("Altyazı yok")
        val names = listOf("Kapalı") + tracks.mapIndexed { n, (g, i) ->
            val f = g.getTrackFormat(i)
            f.label ?: f.language?.let { java.util.Locale(it).displayLanguage } ?: "Altyazı ${n + 1}"
        }
        val selected = tracks.indexOfFirst { (g, i) -> g.isTrackSelected(i) } + 1
        AlertDialog.Builder(this).setTitle("Altyazı").setSingleChoiceItems(names.toTypedArray(), selected) { dialog, n ->
            val b = player.trackSelectionParameters.buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, n == 0)
            if (n > 0) { val (g, i) = tracks[n - 1]; b.setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, i)) }
            player.trackSelectionParameters = b.build()
            dialog.dismiss()
        }.show()
    }

    private fun videoMenu() {
        AlertDialog.Builder(this).setTitle("Video").setItems(arrayOf("Görüntü kalitesi", "Oynatma hızı")) { _, i ->
            if (i == 0) chooseQuality() else chooseSpeed()
        }.show()
    }

    private fun chooseQuality() {
        val tracks = tracksOf(C.TRACK_TYPE_VIDEO)
        val names = listOf("Otomatik") + tracks.mapIndexed { n, (g, i) ->
            val h = g.getTrackFormat(i).height
            if (h > 0) "${h}p" else "Video ${n + 1}"
        }
        AlertDialog.Builder(this).setTitle("Görüntü kalitesi").setItems(names.toTypedArray()) { _, n ->
            val b = player.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_VIDEO)
            if (n > 0) { val (g, i) = tracks[n - 1]; b.setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, i)) }
            player.trackSelectionParameters = b.build()
        }.show()
    }

    private fun chooseSpeed() {
        val speeds = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)
        AlertDialog.Builder(this).setTitle("Oynatma hızı")
            .setSingleChoiceItems(speeds.map { "${it}x" }.toTypedArray(), speeds.indexOf(player.playbackParameters.speed)) { d, n ->
                player.setPlaybackSpeed(speeds[n])
                d.dismiss()
            }.show()
    }

    // Listedeki yer: görünen ilk kutu, onun kayması ve seçilen kutunun kimliği / sırası.
    private class Spot(val first: Int, val top: Int, val id: String?, val at: Int)

    private fun idOf(c: Ch?) = c?.let { if (it.url == "") "g:" + it.group else it.url }

    private fun spot(): Spot {
        val id = idOf(tapped)
        return Spot(grid.firstVisiblePosition, (grid.getChildAt(0)?.top ?: 0) - grid.paddingTop, id,
            rows.indexOfFirst { idOf(it) == id })
    }

    // GridView dokunmatik ekranda setSelectionFromTop'u yok sayıp başa döner;
    // bu yüzden önce setSelection ile gidilir, sonra kalan fark kaydırılır.
    private fun restore(s: Spot, playing: String?) {
        var i = rows.indexOfFirst { idOf(it) == playing }
        if (i < 0) i = rows.indexOfFirst { idOf(it) == s.id }
        val same = i < 0 || i == s.at          // seçilen yerinden oynamadıysa ekran aynen geri gelir
        val pos = if (same) s.first else i
        val top = if (same) s.top else 0
        grid.post {
            grid.setSelection(pos)
            grid.post {
                grid.getChildAt(pos - grid.firstVisiblePosition)
                    ?.let { grid.scrollListBy(it.top - grid.paddingTop - top) }
                if (tv && i >= 0) focusGrid(i) else focusGrid()
            }
        }
    }

    // Film / dizi afişi kutuya üstten hizalanır; sığmayan kısım yalnızca alttan kesilir.
    private class TopImage(context: android.content.Context) : ImageView(context) {
        override fun setImageDrawable(drawable: android.graphics.drawable.Drawable?) {
            super.setImageDrawable(drawable)
            align()
        }
        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            align()
        }
        private fun align() {
            val d = drawable ?: return
            if (width == 0 || height == 0 || d.intrinsicWidth <= 0 || d.intrinsicHeight <= 0) return
            val scale = maxOf(width.toFloat() / d.intrinsicWidth, height.toFloat() / d.intrinsicHeight)
            imageMatrix = android.graphics.Matrix().apply {
                setScale(scale, scale)
                postTranslate((width - d.intrinsicWidth * scale) / 2, 0f)
            }
        }
    }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private val light get() = prefs.getBoolean("light", false)
    private val bg get() = (if (light) 0xFFF2F2F5 else 0xFF1E1E26).toInt()
    private val card get() = (if (light) 0xFFFFFFFF else 0xFF33333C).toInt()
    private val fg get() = (if (light) 0xFF17171C else 0xFFFFFFFF).toInt()
    private val dim = 0xFF8E8E96.toInt()
    private val accent get() = (if (light) 0xFFC8102E else 0xFFFF5260).toInt()
    // ---- Android TV / kumanda ----
    private val tv by lazy {
        packageManager.hasSystemFeature("android.software.leanback") ||
            (resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_TELEVISION
    }

    // Kumandayla seçili olan öğe kırmızı çerçeveyle gösterilir.
    private fun ring(radius: Int = 8) = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), android.graphics.drawable.GradientDrawable().apply {
            setColor(0x22FFFFFF)
            cornerRadius = dp(radius).toFloat()
            setStroke(dp(3), 0xFFFF5260.toInt())
        })
        addState(intArrayOf(), ColorDrawable(0))
    }

    private fun <T : View> T.remote(): T {
        isFocusable = true
        foreground = ring()
        if (Build.VERSION.SDK_INT >= 26) defaultFocusHighlightEnabled = false
        return this
    }

    // Detay sayfası açıkken kumanda alttaki ekrana geçmesin.
    private fun showDetail(on: Boolean) {
        detailBox?.visibility = if (on) View.VISIBLE else View.GONE
        (panel.parent as ViewGroup).descendantFocusability =
            if (on) ViewGroup.FOCUS_BLOCK_DESCENDANTS else ViewGroup.FOCUS_AFTER_DESCENDANTS
    }

    // Detay sayfasında yön tuşları: sıradaki düğme / bölüm seçilir, seçilecek yoksa sayfa kayar.
    private fun detailKey(box: FrameLayout, direction: Int) {
        val scroll = box.findViewWithTag<View>("scroll") as? ScrollView ?: return
        val back = box.findViewWithTag<View>("back")
        val main = box.findViewWithTag<View>("main")
        val now = box.findFocus()?.takeIf { it !== box && it !== scroll }
        val forward = direction == View.FOCUS_DOWN || direction == View.FOCUS_RIGHT
        if (now == null) { main?.requestFocus(); return }
        if (now === back) { if (forward) main?.requestFocus(); return }
        val next = android.view.FocusFinder.getInstance().findNextFocus(scroll, now, direction)
        when {
            next != null -> next.requestFocus()
            direction == View.FOCUS_DOWN -> scroll.smoothScrollBy(0, dp(160))
            direction == View.FOCUS_UP -> { scroll.smoothScrollTo(0, 0); back?.requestFocus() }
            direction == View.FOCUS_LEFT -> back?.requestFocus()
        }
    }

    private var starting = false

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        // Logo ekrandayken kumanda tuşları alttaki menüye geçmez.
        if (starting && e.keyCode != KeyEvent.KEYCODE_BACK) return true
        val page = detailBox
        if (page != null && page.visibility == View.VISIBLE && sheet == null) {
            val direction = when (e.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> View.FOCUS_UP
                KeyEvent.KEYCODE_DPAD_DOWN -> View.FOCUS_DOWN
                KeyEvent.KEYCODE_DPAD_LEFT -> View.FOCUS_LEFT
                KeyEvent.KEYCODE_DPAD_RIGHT -> View.FOCUS_RIGHT
                else -> 0
            }
            if (direction != 0) {
                if (e.action == KeyEvent.ACTION_DOWN) detailKey(page, direction)
                return true
            }
        }
        if (view.visibility != View.VISIBLE || sheet != null) {
            if (e.keyCode == KeyEvent.KEYCODE_MENU && dots.visibility == View.VISIBLE &&
                detailBox?.visibility != View.VISIBLE) {
                if (e.action == KeyEvent.ACTION_UP) options(dots)
                return true
            }
            return super.dispatchKeyEvent(e)
        }
        val down = e.action == KeyEvent.ACTION_DOWN
        val media: (() -> Unit)? = when (e.keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> { { playPause(); showControls() } }
            KeyEvent.KEYCODE_MEDIA_PLAY -> { { player.play(); showControls() } }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> { { player.pause(); showControls() } }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { { jump(15) } }
            KeyEvent.KEYCODE_MEDIA_REWIND -> { { jump(-15) } }
            KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_CHANNEL_UP -> { { zap(1) } }
            KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_CHANNEL_DOWN -> { { zap(-1) } }
            else -> null
        }
        if (media != null) { if (down) media(); return true }
        if (!full) return super.dispatchKeyEvent(e)
        val ok = e.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || e.keyCode == KeyEvent.KEYCODE_ENTER
        val side = e.keyCode == KeyEvent.KEYCODE_DPAD_LEFT || e.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
        val upDown = e.keyCode == KeyEvent.KEYCODE_DPAD_UP || e.keyCode == KeyEvent.KEYCODE_DPAD_DOWN
        if (!ok && !side && !upDown) return super.dispatchKeyEvent(e)
        if (controls.visibility == View.VISIBLE) {
            if (down) showControls()                    // gizlenme süresi yeniden başlar
            return super.dispatchKeyEvent(e)
        }
        // Kontroller kapalıyken: sağ/sol sarar, canlıda yukarı/aşağı kanal değiştirir.
        if (down) {
            val live = player.isCurrentMediaItemLive || isLive()
            if (side && !live) jump(if (e.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) -15 else 15)
            else if (upDown && live) zap(if (e.keyCode == KeyEvent.KEYCODE_DPAD_UP) 1 else -1)
            else {
                showControls()
                playSmall.requestFocus()
            }
        }
        return true
    }

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private fun label(s: String, size: Float, color: Int) = TextView(this).apply {
        text = s
        textSize = size
        setTextColor(color)
    }
    private fun icon(s: String, action: () -> Unit) = label(s, 24f, fg).apply {
        gravity = Gravity.CENTER
        layoutParams = LinearLayout.LayoutParams(dp(56), dp(56))
        setOnClickListener { action() }
    }.remote()

    private val turns by lazy { object : OrientationEventListener(this) {
        override fun onOrientationChanged(a: Int) {
            val side = a in 75..105 || a in 255..285
            val up = a in 0..15 || a in 345..359
            if ((requestedOrientation == 6 && side) || (requestedOrientation == 1 && up)) requestedOrientation = -1
        }
    } }

    private fun control(icon: Int) = ImageView(this).apply {
        setImageResource(icon)
        setPadding(dp(12), dp(12), dp(12), dp(12))
    }.remote()

    // Kategori ekranının sıralama ve görünümü, kategori içindekinden ayrı saklanır.
    private val atHome get() = group == null && eps == null && search.text.toString().trim() == ""
    private val viewKey get() = if (atHome) "homeView$tab" else "view$tab"
    private val sortKey get() = if (atHome) "homeSort$tab" else "sort$tab"
    private var covers = mapOf<String, String?>()    // Afiş görünümünde kategori resmi

    private fun mode() = when {
        atHome -> minOf(prefs.getInt(viewKey, 2), 2)
        view.visibility == View.VISIBLE || eps != null -> 0
        else -> prefs.getInt(viewKey, if (tab == 3) 0 else 3)
    }

    private fun options(anchor: View) {
        val p = PopupMenu(this, anchor)
        fun sub(id: Int, name: String, names: List<String>, selected: Int) {
            val m = p.menu.addSubMenu(name)
            names.forEachIndexed { i, n -> m.add(id, id + i, i, n) }
            m.setGroupCheckable(id, true, true)
            m.getItem(selected).isChecked = true
        }
        p.menu.add(0, 1, 0, "Listeyi güncelle")
        if (eps == null) {
            sub(100, "Sıralama", listOf("Sırasız", "Artan", "Azalan", "Tarihe göre", "Derecelendirmeye göre"), prefs.getInt(sortKey, 0))
            sub(200, "Görüntüle", listOfNotNull("Liste", "Izgara", "Döşeme", if (atHome) null else "Afiş"), mode())
        }
        p.setOnMenuItemClickListener {
            if (it.itemId == 1) updateList(true)
            if (it.itemId >= 200) prefs.edit().putInt(viewKey, it.itemId - 200).apply()
            else if (it.itemId >= 100) prefs.edit().putInt(sortKey, it.itemId - 100).apply()
            if (it.itemId >= 100) render()
            true
        }
        p.show()
    }

    private fun sorted(items: List<Ch>) = when (prefs.getInt(sortKey, 0)) {
        1 -> items.sortedBy { it.name.lowercase() }
        2 -> items.sortedByDescending { it.name.lowercase() }
        3 -> items.sortedByDescending { meta[key(it)]?.second ?: 0L }
        4 -> items.sortedByDescending { ratingOf(it) }
        else -> items
    }

    private val movieId = Regex("/movie/.*/(\\d+)\\.")
    private fun key(c: Ch) = if (c.url.startsWith("series:")) "s:" + c.url.substringAfter(':')
        else movieId.find(c.url)?.let { "m:" + it.groupValues[1] }

    private fun ratingOf(c: Ch) = meta[key(c)]?.first?.takeIf { it > 0 } ?: c.rating

    private fun readMeta() {
        meta = File(filesDir, metaFile()).readLines().map { it.split("|") }
            .associate { it[0] to (it[1].toDouble() to it[2].toLong()) }
    }

    // Puan ve eklenme tarihi M3U'da yok; Xtream API'den alınır.
    private val epg by lazy { Epg(filesDir) }

    private fun refreshEpg() {
        val id = active
        epg.select(id)
        val live = all.filter { kind(it) == 3 }.map { it.url }.toHashSet()
        if (live.isEmpty()) return
        val source = File(filesDir, listFile(id))
        val manual = prefs.getString("epg_$id", "")!!
        val fallback = if (prefs.getString("server", "") != "") base("xmltv.php") else null
        thread { runCatching {
            epg.load(id, source, live, manual, fallback) { runOnUiThread { list.notifyDataSetChanged() } }
        } }
    }

    private fun askEpg() = ask("Ek EPG adresi (M3U'daki de okunur)", listOf("http://…/epg.xml.gz"),
        listOf("epg_$active"), "KAYDET") { refreshEpg(); toast("Yayın akışı yükleniyor") }

    private fun showGuide(c: Ch) {
        val shows = epg.schedule(c.url).map { it.text() }.toTypedArray()
        AlertDialog.Builder(this).setTitle(c.name).setItems(shows, null).setPositiveButton("KAPAT", null).show()
    }

    private fun refreshMeta() {
        refreshEpg()
        if (prefs.getString("server", "") == "") return
        val id = active
        thread { runCatching {
            val out = StringBuilder()
            for ((action, kind, id) in listOf(Triple("get_vod_streams", "m", "stream_id"), Triple("get_series", "s", "series_id"))) {
                val a = JSONArray(api(action))
                for (i in 0 until a.length()) {
                    val o = a.getJSONObject(i)
                    val date = o.optString("added").ifBlank { o.optString("last_modified") }
                    out.append("$kind:${o.optString(id)}|${o.optString("rating").toDoubleOrNull() ?: 0.0}|${date.toLongOrNull() ?: 0L}\n")
                }
            }
            if (id != active) return@thread              // bu arada başka listeye geçildi
            File(filesDir, metaFile()).writeText(out.toString())
            readMeta()
            runOnUiThread { render() }
        } }
    }

    private fun favKey(url: String) = series?.url?.takeIf { eps != null } ?: url

    private fun toggleFav() {
        val url = player.currentMediaItem?.mediaId ?: return
        val k = favKey(url)
        val fav = set(favName)
        prefs.edit().putStringSet(favName, if (k in fav) fav - k else fav + k).apply()
        render()
    }

    private var sheet: FrameLayout? = null                      // tam ekran bilgi paneli
    private var sheetBody: ScrollView? = null
    private var shownInfo: Triple<Ch, JSONObject, String>? = null
    private val tmdbCache = java.util.concurrent.ConcurrentHashMap<String, String>()

    private fun loadInfo(c: Ch) {
        infoUrl = c.url
        val target = series?.takeIf { eps != null } ?: c
        fill(target, JSONObject())
        val type = if (kind(c) == 3) null else if (target.url.startsWith("series:") ||
            target.url.startsWith("show:") || kind(c) == 2) "tv" else "movie"
        fetchInfo(target, type) { j, note -> if (infoUrl == c.url) fill(target, j, note) }
    }

    // Xtream girişinde liste M3U olarak gelirse kayıtlarda sunucu numarası yoktur;
    // dizi adından, filmde linkin sonundan bulunur. Ağ iş parçacığında çağrılır.
    @Volatile private var seriesIds: Pair<String, Map<String, String>>? = null

    private fun plain(name: String) = name.replace(scoreText, "").replace(Regex("\\s+"), " ").trim().lowercase()

    private fun serverId(c: Ch): String? {
        key(c)?.let { return it }
        if (prefs.getString("server", "") == "") return null
        if (c.url.startsWith("show:")) {
            val account = "$active|${prefs.getString("server", "")}|${prefs.getString("user", "")}"
            val ids = seriesIds?.takeIf { it.first == account }?.second ?: runCatching {
                val a = JSONArray(api("get_series"))
                val found = HashMap<String, String>()
                for (i in 0 until a.length()) {
                    val o = a.getJSONObject(i)
                    val id = o.optString("series_id")
                    found[plain(o.optString("name"))] = id
                    // "TR: Ad (2020)" gibi süslü adlar yalın adla da bulunsun.
                    searchTitles(o.optString("name")).lastOrNull()?.let { found.getOrPut(plain(it.first)) { id } }
                }
                seriesIds = account to found
                found
            }.getOrNull() ?: return null
            val id = ids[plain(c.name)] ?: searchTitles(c.name).lastOrNull()?.let { ids[plain(it.first)] }
            return id?.let { "s:$it" }
        }
        if (!c.url.contains("/" + prefs.getString("user", "") + "/")) return null
        return Regex("/(\\d+)\\.[A-Za-z0-9]+$").find(c.url)?.let { "m:" + it.groupValues[1] }
    }

    // Önce sunucudan, eksik kalanlar TMDb'den; her aşamada show çağrılır.
    private fun fetchInfo(target: Ch, type: String?, show: (JSONObject, String) -> Unit) {
        val name = if (type == "tv") episodeOf(target.name)?.show ?: target.name else target.name
        val apiKey = prefs.getString("tmdb", "")!!
        thread {
            val id = if (type == null) null else serverId(target)
            val j = id?.let { runCatching {
                val action = if (it.startsWith("m")) "get_vod_info&vod_id=" else "get_series_info&series_id="
                JSONObject(api(action + it.drop(2))).getJSONObject("info")
            }.getOrNull() } ?: JSONObject()
            // Sunucu arka plan resmini liste olarak verir.
            j.optJSONArray("backdrop_path")?.let { j.put("backdrop_path", it.optString(0)) }
            // Sunucunun verdiği TMDb numarası adla aramaktan daha doğrudur.
            val known = value(j, "tmdb_id").ifEmpty { value(j, "tmdb") }.toIntOrNull() ?: 0
            if (known > 0) j.put("tmdb_id", known)
            fun publish(note: String) {
                val copy = JSONObject(j.toString())
                runOnUiThread { show(copy, note) }
            }
            publish("")
            if (apiKey == "" || type == null) return@thread
            val fields = listOf(listOf("genre"), listOf("rating"), listOf("plot", "description"), listOf("director"),
                listOf("cast", "actors"), listOf("releasedate", "releaseDate", "release_date"),
                listOf("backdrop_path"), listOf("country"), listOf("age", "mpaa_rating")) +
                if (type == "tv") listOf(listOf("status")) else listOf()
            val missing = fields.filter { keys -> keys.all { value(j, it) == "" || (it == "rating" && value(j, it).toDoubleOrNull() == 0.0) } }
            if (missing.isEmpty() && target.logo != null) return@thread
            publish("TMDb'den bilgi alınıyor...")
            runCatching {
                val found = tmdb(apiKey, type, name, known, target.imdb)
                if (found == null) publish("TMDb'de bulunamadı")
                else {
                    for (keys in missing) value(found, keys[0]).let { if (it != "") j.put(keys[0], it) }
                    j.put("poster", value(found, "poster"))
                    j.put("tmdb_id", value(found, "tmdb_id"))
                    publish("")
                }
            }.onFailure {
                publish(if (it is SecurityException) "TMDb API anahtarı geçersiz" else "TMDb'ye bağlanılamadı")
            }
        }
    }

    private fun value(j: JSONObject, k: String) = j.optString(k).let { if (it == "null") "" else it }

    private fun tmdbGet(apiKey: String, path: String): JSONObject {
        val token = apiKey.startsWith("eyJ")            // uzun "okuma erişim anahtarı" da kabul edilir
        val auth = if (token) "" else "&api_key=" + URLEncoder.encode(apiKey, "UTF-8")
        val c = URL("https://api.themoviedb.org/3/$path$auth").openConnection() as HttpURLConnection
        if (token) c.setRequestProperty("Authorization", "Bearer $apiKey")
        c.connectTimeout = 15000
        c.readTimeout = 15000
        if (c.responseCode == 401) throw SecurityException()
        return JSONObject(c.inputStream.bufferedReader().use { it.readText() })
    }

    // TMDb kaydını, sunucu bilgisiyle aynı alan adlarına çevirir.
    private fun tmdb(apiKey: String, type: String, name: String, known: Int = 0, imdb: String? = null): JSONObject? {
        val cacheKey = "$type:$name:$known:$imdb"
        tmdbCache[cacheKey]?.let { return JSONObject(it) }
        // Önce listedeki IMDb kodu, sonra sunucudaki TMDb numarası, en son ad.
        var id = 0
        if (imdb != null) {
            val f = tmdbGet(apiKey, "find/$imdb?external_source=imdb_id")
            id = f.optJSONArray("${type}_results")?.optJSONObject(0)?.optInt("id") ?: 0
            // Bölüm satırındaki kod bölüme aitse dizinin numarası alınır.
            if (id == 0 && type == "tv") id = f.optJSONArray("tv_episode_results")?.optJSONObject(0)?.optInt("show_id") ?: 0
        }
        if (id == 0 && known > 0 && runCatching { tmdbGet(apiKey, "$type/$known?language=tr-TR") }.isSuccess) id = known
        for ((title, year) in if (id == 0) searchTitles(name) else listOf()) {
            val filter = year?.let { (if (type == "tv") "&first_air_date_year=" else "&year=") + it } ?: ""
            val results = tmdbGet(apiKey, "search/$type?language=tr-TR&query=${URLEncoder.encode(title, "UTF-8")}$filter")
                .getJSONArray("results")
            if (results.length() > 0) { id = results.getJSONObject(0).getInt("id"); break }
        }
        if (id == 0) return null
        val d = tmdbGet(apiKey, "$type/$id?language=tr-TR&append_to_response=credits," +
            if (type == "tv") "content_ratings" else "release_dates")
        fun names(a: JSONArray?, max: Int, job: String? = null) = (0 until (a?.length() ?: 0))
            .map { a!!.getJSONObject(it) }.filter { job == null || it.optString("job") == job }
            .take(max).joinToString(", ") { it.optString("name") }
        var plot = value(d, "overview")
        if (plot == "") plot = value(tmdbGet(apiKey, "$type/$id?language=en-US"), "overview")
        val credits = d.optJSONObject("credits")
        val score = d.optDouble("vote_average", 0.0)
        // Yaş sınırı: önce Türkiye, yoksa ABD.
        val ratings = d.optJSONObject(if (type == "tv") "content_ratings" else "release_dates")?.optJSONArray("results")
        val countries = (0 until (ratings?.length() ?: 0)).map { ratings!!.getJSONObject(it) }
        val age = listOf("TR", "US").firstNotNullOfOrNull { code ->
            val r = countries.firstOrNull { it.optString("iso_3166_1") == code } ?: return@firstNotNullOfOrNull null
            val dates = r.optJSONArray("release_dates")
            val found = if (type == "tv") listOf(value(r, "rating"))
                else (0 until (dates?.length() ?: 0)).map { value(dates!!.getJSONObject(it), "certification") }
            found.firstOrNull { it != "" }
        } ?: ""
        val out = JSONObject()
            .put("age", age)
            .put("tmdb_id", id)
            .put("status", value(d, "status"))
            .put("country", names(d.optJSONArray("production_countries"), 2))
            .put("backdrop_path", value(d, "backdrop_path").let { if (it == "") "" else "https://image.tmdb.org/t/p/w1280$it" })
            .put("genre", names(d.optJSONArray("genres"), 5))
            .put("rating", if (score > 0) (Math.round(score * 10) / 10.0).toString() else "")
            .put("plot", plot)
            .put("director", if (type == "tv") names(d.optJSONArray("created_by"), 3)
                else names(credits?.optJSONArray("crew"), 3, "Director"))
            .put("cast", names(credits?.optJSONArray("cast"), 8))
            .put("releasedate", value(d, if (type == "tv") "first_air_date" else "release_date"))
            .put("poster", value(d, "poster_path").let { if (it == "") "" else "https://image.tmdb.org/t/p/w342$it" })
        tmdbCache[cacheKey] = out.toString()
        return out
    }

    private fun fill(c: Ch, j: JSONObject, note: String = "") {
        shownInfo = Triple(c, j, note)
        val body = sheetBody
        if (body != null) {                 // tam ekran paneli her zaman koyu
            body.removeAllViews()
            body.addView(infoView(c, j, note, 0xFFFFFFFF.toInt(), true))
        } else {
            details.removeAllViews()
            details.addView(infoView(c, j, note, fg, false))
        }
    }

    private fun infoView(c: Ch, j: JSONObject, note: String, color: Int, inSheet: Boolean): View {
        val row = LinearLayout(this)
        val text = column()
        text.setPadding(dp(20), dp(12), dp(16), dp(20))
        fun add(head: String, vararg keys: String, fallback: String = "") {
            val found = keys.map { value(j, it) }.firstOrNull { it != "" } ?: fallback
            if (found == "") return
            text.addView(label(head, 16f, color).apply { setTypeface(null, 1); setPadding(0, dp(12), 0, dp(4)) })
            text.addView(label(found, 15f, color))
        }
        if (inSheet) text.addView(label(c.name, 20f, color).apply { setTypeface(null, 1) })
        add("Tür", "genre", fallback = c.group)
        val score = j.optString("rating").toDoubleOrNull()?.takeIf { it > 0 } ?: ratingOf(c)
        if (score > 0) {
            val stars = Math.round(score / 2).toInt().coerceIn(0, 5)
            text.addView(label("★".repeat(stars) + "☆".repeat(5 - stars) + "  ($score)", 22f, accent))
        }
        add("Açıklama", "plot", "description")
        add("Yönetmen", "director")
        add("Oyuncular", "cast", "actors")
        add("Yayınlanma tarihi", "releasedate", "releaseDate", "release_date")
        if (note != "") text.addView(label(note, 11f, dim).apply { setPadding(0, dp(16), 0, 0) })
        row.addView(text, LinearLayout.LayoutParams(0, -2, 1f))
        val url = c.logo ?: value(j, "poster").ifEmpty { null }
        if (url != null) {
            val pic = ImageView(this)
            poster(pic, url)
            row.addView(pic, LinearLayout.LayoutParams(dp(110), dp(165)).apply { setMargins(0, dp(16), dp(16), 0) })
        }
        return row
    }

    // Tam ekrandan çıkmadan, video oynarken sağda açılan bilgi paneli.
    private fun openSheet() {
        closeSheet()
        controls.visibility = View.GONE
        val shade = FrameLayout(this)
        shade.setOnClickListener { closeSheet() }
        val box = FrameLayout(this)
        box.setBackgroundColor(0xE61A1A20.toInt())
        box.isClickable = true
        val body = ScrollView(this)
        box.addView(body, FrameLayout.LayoutParams(-1, -1).apply { topMargin = dp(40) })
        val close = label("✕", 22f, 0xFFFFFFFF.toInt())
        close.gravity = Gravity.CENTER
        close.setOnClickListener { closeSheet() }
        close.remote()
        close.post { close.requestFocus() }
        box.addView(close, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.END).apply { rightMargin = dp(20) })
        shade.addView(box, FrameLayout.LayoutParams(view.width * 6 / 10, -1, Gravity.END))
        view.addView(shade, FrameLayout.LayoutParams(-1, -1))
        sheet = shade
        sheetBody = body
        shownInfo?.let { fill(it.first, it.second, it.third) }
    }

    private fun closeSheet() {
        val open = sheet ?: return
        view.removeView(open)
        sheet = null
        sheetBody = null
        shownInfo?.let { fill(it.first, it.second, it.third) }
    }

    // ---- Film / dizi detay sayfası ----
    private var detail: Ch? = null
    private var detailBox: FrameLayout? = null
    private var restoring: Pair<Int, Any?>? = null     // çizimi bekleyen kaydırma konumu ve seçim
    private var detailFrom = listOf<Ch>()
    private var detailInfo = JSONObject()
    private var detailNote = ""

    private fun openDetail(c: Ch) {
        closeDetail()
        restoring = null
        (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
            .hideSoftInputFromWindow(search.windowToken, 0)
        detail = c
        detailFrom = rows.filterNotNull().filter { it.url != "" && !isShow(it) }
        detailInfo = JSONObject()
        detailNote = ""
        showSeasons = sortedMapOf()
        epInfo = mapOf()
        seasonPlots = mapOf()
        seasonData.clear()
        seasonAsked.clear()
        epLimit = 30
        season = 1
        val box = FrameLayout(this)
        box.setBackgroundColor(0xFF1B1E26.toInt())
        box.isClickable = true                 // alttaki listeye dokunulmasın
        box.isFocusable = false                // kumanda seçimi arka katmanda takılmasın
        box.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        addContentView(box, ViewGroup.LayoutParams(-1, -1))
        detailBox = box
        fit()
        showDetail(true)
        drawDetail()
        if (isShow(c)) loadEpisodes(c)
        fetchInfo(c, if (isShow(c)) "tv" else "movie") { j, note ->
            if (detail === c) {
                detailInfo = j
                detailNote = note
                if (detailBox?.visibility == View.VISIBLE) drawDetail()
            }
        }
    }

    private fun closeDetail() {
        showDetail(false)
        detailBox?.let { (it.parent as ViewGroup).removeView(it) }
        detailBox = null
        detail = null
        focusGrid()
    }

    private fun shape(color: Int, radius: Int, line: Int = 0) = android.graphics.drawable.GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        if (line != 0) setStroke(dp(1), line)
    }

    private fun picture(url: String?, width: Int) = ImageView(this).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        poster(this, url, width)
        // Aynı resim o sırada iniyorsa sonra tekrar bakılır.
        if (url != null) wait(this, url, width, 20)
    }

    private fun wait(v: ImageView, url: String, width: Int, left: Int) {
        if (v.drawable != null || left == 0) return
        v.postDelayed({
            if (v.drawable == null) { poster(v, url, width); wait(v, url, width, left - 1) }
        }, 1500)
    }

    private val thumbPool = Executors.newFixedThreadPool(4)
    private val badThumbs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    @Volatile private var thumbRound = 0      // sayfa / sezon değişince eski istekler atlanır

    private fun firstPicture(v: ImageView, urls: List<String>) {
        urls.firstOrNull()?.let { u -> images.get(u)?.let { v.setImageBitmap(it); return } }
        val round = thumbRound
        val width = dp(240)
        thumbPool.execute {
            for (url in urls) {
                if (round != thumbRound) return@execute
                if (System.currentTimeMillis() - (badThumbs[url] ?: 0L) < 60_000) continue
                val found = images.get(url) ?: runCatching { stored(url) ?: download(url, width) }.getOrNull()
                if (found == null) { badThumbs[url] = System.currentTimeMillis(); continue }
                images.put(url, found)
                runOnUiThread { v.setImageBitmap(found) }
                return@execute
            }
        }
    }

    // Sunucular resim adresini farklı biçimlerde verebiliyor.
    private fun imageUrl(raw: String): String {
        val t = raw.trim().replace(" ", "%20")
        return when {
            t == "" || t == "null" -> ""
            t.startsWith("http", true) -> t
            t.startsWith("//") -> "http:$t"
            Regex("^/[A-Za-z0-9]+\\.(jpg|png)$").matches(t) -> "https://image.tmdb.org/t/p/w300$t"
            else -> ""
        }
    }

    private fun rounded(v: View) {
        v.clipToOutline = true
        v.outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(view: View, o: android.graphics.Outline) =
                o.setRoundRect(0, 0, view.width, view.height, dp(8).toFloat())
        }
    }

    private fun fade(direction: android.graphics.drawable.GradientDrawable.Orientation, vararg colors: Long) =
        View(this).apply {
            background = android.graphics.drawable.GradientDrawable(direction, colors.map { it.toInt() }.toIntArray())
        }

    // Sayfa her zaman koyu; yatayda / tablette afiş solda, dikeyde arka plan resmi üstte.
    private fun drawDetail() {
        val c = detail ?: return
        val box = detailBox ?: return
        val j = detailInfo
        val show = isShow(c)
        val wide = resources.configuration.screenWidthDp >= 600
        val white = 0xFFE4E6EF.toInt()
        val soft = 0xFFC9CCD8.toInt()
        val muted = 0xFF8D93A6.toInt()
        // Önceki çizim henüz ekrana gelmediyse onun hatırladığı konum ve seçim kullanılır.
        val (scrolled, focused) = restoring
            ?: (((box.findViewWithTag<View>("scroll") as? ScrollView)?.scrollY ?: 0) to box.findFocus()?.tag)
        restoring = scrolled to focused
        box.removeAllViews()

        fun first(vararg keys: String) = keys.map { value(j, it) }.firstOrNull { it != "" } ?: ""
        val art = c.logo ?: first("poster", "movie_image", "cover").ifEmpty { null }
        val back = first("backdrop_path").ifEmpty { null }

        val page = column()
        val text = column()

        text.addView(label(if (show) "DİZİ" else "FİLM", 12f, muted).apply {
            setTypeface(null, 1); letterSpacing = 0.12f
        })
        text.addView(label(c.name, if (wide) 34f else 24f, white).apply {
            setTypeface(null, 1); setPadding(0, dp(4), 0, dp(10))
        })

        val chips = LinearLayout(this)
        fun chip(s: String, color: Int = white) {
            if (s == "") return
            chips.addView(label(s, 13f, color).apply {
                setTypeface(null, 1)
                background = shape(0xCC2A2E3A.toInt(), 20)
                setPadding(dp(12), dp(5), dp(12), dp(5))
            }, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(8) })
        }
        chip(when (first("status")) {
            "Returning Series" -> "Devam ediyor"
            "Ended" -> "Sona erdi"
            "Canceled" -> "İptal edildi"
            else -> ""
        }, 0xFF7FB0FF.toInt())
        chip(Regex("(19|20)\\d\\d").find(first("releasedate", "releaseDate", "release_date"))?.value
            ?: Regex("\\(((19|20)\\d\\d)\\)").find(c.name)?.groupValues?.get(1) ?: "")
        chip("Yaş: " + first("age", "mpaa_rating").ifEmpty { "veri yok" })
        chip(first("genre").ifEmpty { c.group }.split(",", "/").map { it.trim() }
            .filter { it != "" }.take(if (show) 3 else 1).joinToString(" · "))
        chip(first("country").split(",")[0].trim())
        val score = j.optString("rating").toDoubleOrNull()?.takeIf { it > 0 } ?: ratingOf(c)
        if (score > 0) chip("★ " + (Math.round(score * 10) / 10.0).toString().removeSuffix(".0"), 0xFFF5C542.toInt())
        text.addView(HorizontalScrollView(this).apply {
            isFocusable = false
            isHorizontalScrollBarEnabled = false
            addView(chips)
        })

        val plot = first("plot", "description")
        val story = label(plot, 15f, soft).apply { setLineSpacing(0f, 1.25f); setPadding(0, dp(14), 0, 0) }

        val buttons = LinearLayout(this)
        buttons.gravity = Gravity.CENTER_VERTICAL
        val every = showSeasons.values.flatten()
        val halfway = resume.firstOrNull { w -> every.any { it.url == w.ch.url } }
        val next = halfway?.let { w -> every.first { it.url == w.ch.url } }
            ?: every.firstOrNull { it.url !in set("seen") } ?: every.firstOrNull()
        val main = LinearLayout(this)
        main.gravity = Gravity.CENTER
        main.background = shape(0xFFF2F3F7.toInt(), 10)
        main.setPadding(dp(14), 0, dp(14), 0)
        main.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_play); setColorFilter(0xFF14161C.toInt())
        }, LinearLayout.LayoutParams(dp(24), dp(24)))
        val words = column()
        words.setPadding(dp(8), 0, 0, 0)
        words.addView(label(if (halfway != null) "Devam et" else "Oynat", 16f, 0xFF14161C.toInt()).apply {
            setTypeface(null, 1)
        })
        if (show) words.addView(label(next?.let { code(it) + " · " + it.name }
            ?: if (epFailed) "Bölümler alınamadı" else "Bölümler yükleniyor...", 11f, 0xFF555A68.toInt()).apply {
            setSingleLine(); ellipsize = TextUtils.TruncateAt.END
        })
        main.addView(words, LinearLayout.LayoutParams(-2, -2))
        main.setOnClickListener {
            when {
                show -> next?.let { playEpisode(it) }
                group == RESUME -> openResume(c)
                else -> askResume(c) { play(c, if (c in detailFrom) detailFrom else listOf(c)) }
            }
        }
        main.remote().tag = "main"
        buttons.addView(main, LinearLayout.LayoutParams(if (!wide) 0 else if (show) dp(240) else dp(132),
            dp(56), if (wide) 0f else 1f))
        fun square(icon: Int, about: String, action: (View) -> Unit) = control(icon).apply {
            background = shape(0x22FFFFFF, 10, 0x33FFFFFF)
            setPadding(dp(14), dp(14), dp(14), dp(14))
            contentDescription = about
            tag = about
            setOnClickListener { action(it) }
            buttons.addView(this, LinearLayout.LayoutParams(dp(54), dp(54)).apply { leftMargin = dp(10) })
        }
        val fav = set(favName)
        square(if (c.url in fav) R.drawable.ic_heart_on else R.drawable.ic_heart, "Favori") {
            prefs.edit().putStringSet(favName, if (c.url in fav) fav - c.url else fav + c.url).apply()
            render()
            drawDetail()
        }
        if (!show) {
            val watched = c.url in set("seen")
            square(R.drawable.ic_check, "İzlendi") { seen(c.url, !watched); drawDetail() }
                .apply { if (watched) setColorFilter(0xFF4CD07D.toInt()) }
            square(R.drawable.ic_dots, "Diğer") {
                val p = PopupMenu(this, it)
                p.menu.add(0, 1, 0, "Linki kopyala")
                p.menu.add(0, 2, 0, "Baştan oynat")
                p.setOnMenuItemClickListener { item ->
                    if (item.itemId == 1) (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager)
                        .setPrimaryClip(ClipData.newPlainText("link", c.url))
                    else {
                        prefs.edit().remove("pos:" + c.url).apply()
                        askFor = null
                        play(c, if (c in detailFrom) detailFrom else listOf(c))
                    }
                    true
                }
                p.show()
            }.rotation = 90f
        }

        if (show) square(R.drawable.ic_dots, "Diğer") {
            val list = showSeasons[season].orEmpty()
            val p = PopupMenu(this, it)
            p.menu.add(0, 1, 0, "Sezonu izlendi işaretle")
            p.menu.add(0, 2, 0, "Sezonun izlendi işaretini kaldır")
            p.setOnMenuItemClickListener { item ->
                list.forEach { e -> seen(e.url, item.itemId == 1) }
                drawDetail()
                true
            }
            p.show()
        }.rotation = 90f

        val people = column()
        people.setPadding(0, dp(14), 0, 0)
        fun credit(head: String, names: String) {
            if (names == "") return
            val all = names.split(",").map { it.trim() }.filter { it != "" }
            val line = android.text.SpannableStringBuilder()
            fun put(s: String, color: Int) {
                val from = line.length
                line.append(s)
                line.setSpan(android.text.style.ForegroundColorSpan(color), from, line.length, 0)
            }
            put("$head   ", muted)
            put(all.take(3).joinToString(", "), white)
            if (all.size > 3) put("  ve diğerleri", muted)
            people.addView(label("", 14f, white).apply { this.text = line; setPadding(0, dp(3), 0, dp(3)) })
        }
        credit("Oyuncular", first("cast", "actors"))
        credit("Yönetmen", first("director"))
        if (detailNote != "") people.addView(label(detailNote, 11f, muted).apply { setPadding(0, dp(16), 0, 0) })

        fun below(into: LinearLayout) {
            if (plot != "") into.addView(story)
            into.addView(buttons, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16) })
            into.addView(people)
        }

        val cover = picture(art, 240).apply {
            clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(v: View, o: android.graphics.Outline) =
                    o.setRoundRect(0, 0, v.width, v.height, dp(10).toFloat())
            }
        }

        if (wide) {
            if (back != null) {
                box.addView(picture(back, 800), FrameLayout.LayoutParams(-1, -1))
                box.addView(fade(android.graphics.drawable.GradientDrawable.Orientation.LEFT_RIGHT,
                    0xFF1B1E26, 0xE01B1E26, 0x801B1E26), FrameLayout.LayoutParams(-1, -1))
            }
            below(text)
            val row = LinearLayout(this)
            row.setPadding(dp(24), dp(56), dp(24), dp(24))
            row.addView(cover, LinearLayout.LayoutParams(dp(180), dp(270)))
            row.addView(text, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(32) })
            page.addView(row)
        } else {
            val top = FrameLayout(this)
            val height = resources.displayMetrics.widthPixels * 2 / 3
            if (back != null) top.addView(picture(back, 420), FrameLayout.LayoutParams(-1, -1))
            top.addView(fade(android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                0x661B1E26, 0x001B1E26, 0xFF1B1E26), FrameLayout.LayoutParams(-1, -1))
            page.addView(top, LinearLayout.LayoutParams(-1, height))
            val row = LinearLayout(this)
            row.gravity = Gravity.BOTTOM
            row.addView(cover, LinearLayout.LayoutParams(dp(112), dp(168)))
            row.addView(text, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(16) })
            val content = column()
            content.setPadding(dp(16), 0, dp(16), dp(24))
            content.addView(row)
            below(content)
            page.addView(content, LinearLayout.LayoutParams(-1, -2).apply { topMargin = -dp(84) })
        }

        if (show) page.addView(episodeSection(wide))

        val scroll = ScrollView(this)
        scroll.tag = "scroll"
        scroll.isFocusable = false
        if (tv) page.setPadding(dp(24), dp(12), dp(24), 0)
        scroll.addView(page)
        box.addView(scroll, FrameLayout.LayoutParams(-1, -1))
        // İlk çizimden önce eski konuma getirilir.
        // Dinleyici pencereye eklenir: sayfa yeniden çizilse de her zaman silinebilir. Silinemezse
        // her karede seçimi "Oynat"a geri çeker ve kumanda hareket etmez.
        val watcher = window.decorView.viewTreeObserver
        watcher.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                window.decorView.viewTreeObserver.removeOnPreDrawListener(this)
                if (scroll.parent == null || detailBox !== box) return true     // yerine yenisi çizildi
                restoring = null
                scroll.scrollTo(0, scrolled)
                val again = focused?.let { box.findViewWithTag<View>(it) }
                (again ?: box.findViewWithTag<View>("main"))?.requestFocus()
                return true
            }
        })
        box.addView(label("←", 24f, white).apply {
            tag = "back"
            remote()
            gravity = Gravity.CENTER
            background = shape(0x99000000.toInt(), 24)
            setOnClickListener { leaveDetail() }
        }, FrameLayout.LayoutParams(dp(44), dp(44)).apply {
            setMargins(dp(if (tv) 24 else 8), dp(if (tv) 12 else 8), 0, 0)
        })
    }

    // ---- Dizi sayfasındaki bölümler ----
    private var showSeasons: Map<Int, List<Ch>> = sortedMapOf()
    private var epInfo = mapOf<String, JSONObject>()        // sunucunun bölüm bilgisi
    private var seasonPlots = mapOf<Int, String>()
    private val seasonData = HashMap<Int, JSONObject>()     // TMDb sezon bilgisi
    private val seasonAsked = HashSet<String>()
    private var season = 1
    private var epLimit = 30
    private var epFailed = false

    private fun loadEpisodes(c: Ch) {
        epFailed = false
        val local = showEps[c.url].orEmpty()
        fun publish(found: List<Ch>?, info: Map<String, JSONObject>, about: Map<Int, String>) = runOnUiThread {
            if (detail !== c) return@runOnUiThread
            val first = showSeasons.isEmpty()
            epFailed = found.isNullOrEmpty()
            epInfo = info
            seasonPlots = about
            showSeasons = uniqueEpisodes(found.orEmpty()).groupBy { episodeOf(it.name)?.season ?: 1 }.toSortedMap()
            // Yarım kalan bölümün sezonu açılır.
            if (first || season !in showSeasons.keys) {
                val half = resume.firstOrNull { w -> found.orEmpty().any { it.url == w.ch.url } }
                season = half?.let { episodeOf(it.ch.name)?.season } ?: showSeasons.keys.firstOrNull() ?: 1
            }
            if (detailBox?.visibility == View.VISIBLE) drawDetail()
        }
        thread {
            if (c.url.startsWith("show:") && local.isNotEmpty()) publish(local, mapOf(), mapOf())
            val details = HashMap<String, JSONObject>()
            val plots = HashMap<Int, String>()
            val found = if (c.url.startsWith("series:"))
                runCatching { fetchEpisodes(c, details, plots) }.getOrNull() else local
            if (c.url.startsWith("show:")) serverId(c)?.let { id -> runCatching {
                val extra = HashMap<String, JSONObject>()
                val theirs = fetchEpisodes(Ch(c.name, "series:" + id.drop(2), c.group), extra, plots)
                    .associateBy { e -> episodeOf(e.name)?.let { it.season to it.number } }
                for (e in local) episodeOf(e.name)?.let { n ->
                    theirs[n.season to n.number]?.let { extra[it.url] }?.let { details[e.url] = it }
                }
            } }
            publish(found, details, plots)
        }
    }

    private fun loadSeason(n: Int) {
        val c = detail ?: return
        val id = detailInfo.optString("tmdb_id")
        val apiKey = prefs.getString("tmdb", "")!!
        if (apiKey == "" || !seasonAsked.add("$id:$n")) return
        thread {
            fun ask(show: String) = if (show == "" || show == "0") null
                else runCatching { tmdbGet(apiKey, "tv/$show/season/$n?language=tr-TR") }.getOrNull()
            val found = ask(id)
                ?: ask(runCatching { tmdb(apiKey, "tv", c.name, imdb = c.imdb)?.optString("tmdb_id") }.getOrNull() ?: "")
                ?: return@thread
            runOnUiThread {
                if (detail !== c) return@runOnUiThread
                seasonData[n] = found
                if (detailBox?.visibility == View.VISIBLE && n == season) drawEpisodes()
            }
        }
    }

    private var seasonPopup: PopupWindow? = null

    private fun seasonMenu(anchor: View) {
        val white = 0xFFE4E6EF.toInt()
        val muted = 0xFF8D93A6.toInt()
        val blue = 0xFF7FB0FF.toInt()
        val items = column()
        items.setPadding(dp(8), dp(8), dp(8), dp(8))
        val scroll = ScrollView(this)
        scroll.isFocusable = false
        scroll.addView(items)
        val height = minOf(dp(46 * showSeasons.size + 16), resources.displayMetrics.heightPixels * 6 / 10)
        val popup = PopupWindow(scroll, dp(280), height, true)
        popup.setBackgroundDrawable(shape(0xFF1F2330.toInt(), 10, 0x33FFFFFF))
        popup.elevation = dp(12).toFloat()
        popup.animationStyle = 0
        var chosen: View? = null
        for ((n, list) in showSeasons) {
            val on = n == season
            val row = LinearLayout(this)
            row.gravity = Gravity.CENTER_VERTICAL
            row.setPadding(dp(12), 0, dp(12), 0)
            if (on) row.background = shape(0xFF2C3A57.toInt(), 8)
            row.addView(label(if (on) "✓" else "", 16f, blue), LinearLayout.LayoutParams(dp(30), -2))
            row.addView(label("$n. Sezon", 15f, if (on) blue else white), LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(label("${list.size} bölüm", 13f, if (on) blue else muted))
            row.setOnClickListener {
                popup.dismiss()
                season = n
                epLimit = 30
                drawEpisodes()
            }
            row.remote()
            if (on) chosen = row
            items.addView(row, LinearLayout.LayoutParams(-1, dp(46)))
        }
        seasonPopup = popup
        popup.showAsDropDown(anchor, 0, dp(4))
        // Seçili sezon görünür olsun; kumanda da oradan başlar.
        scroll.post {
            chosen?.let { scroll.scrollTo(0, it.top - height / 3); it.requestFocus() }
        }
    }

    private fun code(c: Ch) = episodeOf(c.name)?.let { "S%02dE%02d".format(it.season, it.number) } ?: ""

    private fun playEpisode(c: Ch) {
        val list = showSeasons.values.firstOrNull { c in it } ?: return
        series = detail
        allEps = showSeasons.values.flatten()
        eps = list
        askResume(c) { play(c, list) }
    }

    private fun drawEpisodes() {
        val box = detailBox ?: return
        val old = box.findViewWithTag<View>("episodes") ?: return drawDetail()
        val parent = old.parent as ViewGroup
        val focused = old.findFocus()?.tag
        val fresh = episodeSection(resources.configuration.screenWidthDp >= 600)
        // Önce yenisi eklenir: seçim başka yere atlayıp sayfayı kaydırmasın.
        parent.addView(fresh, parent.indexOfChild(old), old.layoutParams)
        if (focused != null) (fresh.findViewWithTag<View>(focused)
            ?: fresh.findViewWithTag<View>("season") ?: fresh.findViewWithTag<View>("season$season"))?.requestFocus()
        parent.removeView(old)
    }

    private fun episodeSection(wide: Boolean): View {
        val white = 0xFFE4E6EF.toInt()
        val muted = 0xFF8D93A6.toInt()
        val side = dp(if (wide) 24 else 16)
        val out = column()
        out.setPadding(side, 0, side, dp(32))
        out.tag = "episodes"
        thumbRound++
        val list = showSeasons[season].orEmpty()
        val grid = prefs.getBoolean("epGrid", false)

        val head = LinearLayout(this)
        head.gravity = Gravity.CENTER_VERTICAL
        head.addView(label("Bölümler", 20f, white).apply { setTypeface(null, 1) })
        head.addView(label(if (list.isEmpty()) "" else "${list.size} bölüm", 13f, muted),
            LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(12) })
        fun tool(s: String, on: Boolean, about: String, action: () -> Unit) = head.addView(
            label(s, 20f, if (on) white else muted).apply {
                gravity = Gravity.CENTER
                contentDescription = about
                if (on) background = shape(0xFF2A2E3A.toInt(), 8)
                tag = about
                setOnClickListener { action() }
                remote()
            }, LinearLayout.LayoutParams(dp(44), dp(40)))
        tool("▦", grid, "Izgara") { prefs.edit().putBoolean("epGrid", true).apply(); drawEpisodes() }
        tool("☰", !grid, "Liste") { prefs.edit().putBoolean("epGrid", false).apply(); drawEpisodes() }
        out.addView(head)

        if (list.isEmpty()) {
            val c = detail
            out.addView(label(if (epFailed) "Bölümler alınamadı. Tekrar denemek için dokun." else "Bölümler yükleniyor...",
                14f, muted).apply {
                setPadding(0, dp(16), 0, dp(16))
                if (epFailed && c != null) {
                    setOnClickListener { loadEpisodes(c); drawDetail() }
                    remote()
                }
            })
            return out
        }

        val seasons = LinearLayout(this)
        for (n in showSeasons.keys) {
            val tab = label("$n. Sezon", 14f, if (n == season) white else muted).apply {
                setTypeface(null, if (n == season) 1 else 0)
                setPadding(dp(14), dp(9), dp(14), dp(9))
                if (n == season) background = shape(0xFF2A2E3A.toInt(), 8)
                setOnClickListener { season = n; epLimit = 30; drawEpisodes() }
                remote()
                tag = "season$n"
            }
            seasons.addView(tab)
        }
        // Sezonlar ekrana sığıyorsa yan yana, sığmıyorsa açılır liste.
        seasons.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        val room = resources.displayMetrics.widthPixels - 2 * side - if (tv) dp(96) else 0
        if (seasons.measuredWidth <= room)
            out.addView(seasons, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(8) })
        else {
            val pick = label("$season. Sezon   ▾", 15f, white).apply {
                setTypeface(null, 1)
                background = shape(0xFF2A2E3A.toInt(), 8)
                setPadding(dp(16), dp(10), dp(16), dp(10))
                tag = "season"
                setOnClickListener { seasonMenu(it) }
                remote()
            }
            out.addView(pick, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(8) })
        }

        loadSeason(season)
        val data = seasonData[season]
        val plot = data?.let { value(it, "overview") }.orEmpty().ifEmpty { seasonPlots[season].orEmpty() }
        if (plot != "") out.addView(label(plot, 14f, muted).apply { setPadding(0, dp(12), 0, dp(4)) })

        val extra = data?.optJSONArray("episodes")
        val tmdbEps = (0 until (extra?.length() ?: 0)).map { extra!!.getJSONObject(it) }
            .associateBy { it.optInt("episode_number") }
        // M3U'da her bölümün ayrı resmi varsa o kullanılır (hepsi aynıysa o dizi afişidir).
        val own = list.size < 2 || list.map { it.logo }.distinct().size > 1
        val listed = detail?.url?.startsWith("show:") == true && own
        val watched = set("seen")

        fun card(c: Ch, number: Int): View {
            val server = epInfo[c.url] ?: JSONObject()
            val t = tmdbEps[number] ?: JSONObject()
            val still = value(t, "still_path").let { if (it == "") "" else "https://image.tmdb.org/t/p/w300$it" }
            // Önce TMDb karesi, sonra sunucunun resmi, en son dizi afişi.
            val logo = c.logo ?: ""
            val images = listOf(if (listed) logo else "", still, value(server, "movie_image"),
                value(server, "cover_big"), logo, detailInfo.optString("backdrop_path"))
                .map { imageUrl(it) }.filter { it != "" }.distinct()
            val story = value(t, "overview").ifEmpty { value(server, "plot") }.ifEmpty { value(server, "overview") }
            val minutes = (server.optInt("duration_secs") / 60).takeIf { it > 0 } ?: t.optInt("runtime")
            val date = value(server, "releasedate").ifEmpty { value(server, "air_date") }.ifEmpty { value(t, "air_date") }
            val day = runCatching {
                val tr = java.util.Locale("tr", "TR")
                java.text.SimpleDateFormat("d MMM yyyy", tr)
                    .format(java.text.SimpleDateFormat("yyyy-MM-dd", tr).parse(date)!!)
            }.getOrDefault("")
            val length = if (minutes <= 0) "" else if (minutes < 60) "$minutes dk" else "${minutes / 60} sa ${minutes % 60} dk"

            val box = LinearLayout(this)
            box.orientation = if (grid) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            box.gravity = Gravity.CENTER_VERTICAL
            box.setPadding(0, dp(10), 0, dp(10))
            if (!grid) box.addView(label("$number", 16f, muted).apply { gravity = Gravity.CENTER },
                LinearLayout.LayoutParams(dp(if (wide) 48 else 32), -2))
            val frame = FrameLayout(this)
            rounded(frame)
            frame.addView(ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(0x33888888)
                firstPicture(this, images)
            }, FrameLayout.LayoutParams(-1, -1))
            val w = resume.firstOrNull { it.ch.url == c.url }
            if (w != null && w.dur > 0) frame.addView(
                ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                    max = 100
                    progress = (w.pos * 100 / w.dur).toInt()
                    progressTintList = ColorStateList.valueOf(accent)
                }, FrameLayout.LayoutParams(-1, dp(8), Gravity.BOTTOM))
            val wideThumb = if (wide) 200 else 124
            val cell = (resources.configuration.screenWidthDp - if (wide) 60 else 44) / (if (wide) 4 else 2)
            box.addView(frame, if (grid) LinearLayout.LayoutParams(-1, dp(cell * 9 / 16))
                else LinearLayout.LayoutParams(dp(wideThumb), dp(wideThumb * 9 / 16)))
            val texts = column()
            texts.setPadding(if (grid) 0 else dp(14), if (grid) dp(6) else 0, 0, 0)
            val name = (if (c.url in watched) "✓ " else "") + (if (grid) "$number. " else "") + c.name
            val sub = listOf(length, day).filter { it != "" }.joinToString(" · ")
            val heading = android.text.SpannableStringBuilder(name)
            heading.setSpan(android.text.style.StyleSpan(1), 0, name.length, 0)
            if (sub != "") {
                // Geniş ekranda süre ve tarih adın yanında, dar ekranda altında.
                heading.append(if (wide && !grid) "   " else "\n")
                val from = heading.length
                heading.append(sub)
                heading.setSpan(android.text.style.RelativeSizeSpan(0.8f), from, heading.length, 0)
                heading.setSpan(android.text.style.ForegroundColorSpan(muted), from, heading.length, 0)
            }
            texts.addView(label("", if (grid) 13f else if (wide) 17f else 14f, white).apply { this.text = heading })
            if (story != "") texts.addView(label(story, if (wide && !grid) 14f else 12f, 0xFFB4B8C6.toInt()).apply {
                maxLines = if (wide && !grid) 3 else 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(4), 0, 0)
            })
            box.addView(texts, if (grid) LinearLayout.LayoutParams(-1, -2) else LinearLayout.LayoutParams(0, -2, 1f))
            box.setOnClickListener { playEpisode(c) }
            box.setOnLongClickListener { menu(c); true }
            box.remote().tag = "ep:" + c.url
            return box
        }

        val numbered = list.mapIndexed { i, c -> c to (episodeOf(c.name)?.number ?: i + 1) }.take(epLimit)
        if (grid) {
            val columns = if (wide) 4 else 2
            for (chunk in numbered.chunked(columns)) {
                val row = LinearLayout(this)
                for (i in 0 until columns) {
                    val v = chunk.getOrNull(i)?.let { card(it.first, it.second) } ?: View(this)
                    row.addView(v, LinearLayout.LayoutParams(0, -2, 1f).apply { if (i > 0) leftMargin = dp(12) })
                }
                out.addView(row)
            }
        } else for ((c, number) in numbered) {
            out.addView(card(c, number))
            out.addView(View(this).apply { setBackgroundColor(0x22FFFFFF) },
                LinearLayout.LayoutParams(-1, dp(1)).apply { leftMargin = dp(if (wide) 48 else 32) })
        }
        if (list.size > epLimit) out.addView(label("Daha fazla göster", 15f, white).apply {
            gravity = Gravity.CENTER
            background = shape(0xFF2A2E3A.toInt(), 10)
            setOnClickListener { epLimit += 30; drawEpisodes() }
            remote()
            tag = "next"
        }, LinearLayout.LayoutParams(-1, dp(48)).apply { topMargin = dp(12) })
        return out
    }

    private var redrawing = false

    private fun pressable(color: Int, radius: Int = 0) = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_pressed), shape(0xFF9E1B2B.toInt(), radius))
        addState(intArrayOf(), shape(color, radius))
        setExitFadeDuration(250)
    }

    private fun slide(dir: Int) {
        grid.animate().cancel()
        grid.alpha = 0f
        grid.translationX = dir * dp(60).toFloat()
        grid.animate().alpha(1f).translationX(0f).setDuration(180).start()
    }

    private fun chooseScale() {
        val names = arrayOf("Sığdır", "Doldur", "Zoom", "Orijinal", "4:3", "16:9", "21:9", "Otomatik (siyah bant)")
        AlertDialog.Builder(this).setTitle("Video ölçeklendirme")
            .setSingleChoiceItems(names, prefs.getInt("scale", 0)) { d, i ->
                prefs.edit().putInt("scale", i).apply()
                applyScale()
                d.dismiss()
            }.show()
    }

    private var bars = 0f           // karenin üstündeki (ve altındaki) siyah bant oranı
    private var barGuess = -1
    private var barHits = 0

    private fun resetBars() {
        bars = 0f
        barGuess = -1
        barHits = 0
        applyScale()
    }

    private val barScan = object : Runnable {
        override fun run() {
            view.postDelayed(this, 1000)
            val surface = view.videoSurfaceView as? android.view.SurfaceView ?: return
            if (prefs.getInt("scale", 0) != 7 || view.visibility != View.VISIBLE || !player.isPlaying ||
                !surface.holder.surface.isValid) return
            val shot = Bitmap.createBitmap(160, 270, Bitmap.Config.ARGB_8888)
            val url = player.currentMediaItem?.mediaId
            runCatching {
                android.view.PixelCopy.request(surface, shot, { result ->
                    if (result == android.view.PixelCopy.SUCCESS && url == player.currentMediaItem?.mediaId) measure(shot)
                }, android.os.Handler(android.os.Looper.getMainLooper()))
            }
        }
    }

    private fun measure(shot: Bitmap) {
        val line = IntArray(shot.width)
        fun black(y: Int): Boolean {
            shot.getPixels(line, 0, shot.width, 0, y, shot.width, 1)
            return line.count { maxOf(it shr 16 and 255, it shr 8 and 255, it and 255) > 24 } <= 1
        }
        val limit = shot.height * 3 / 10
        var top = 0
        while (top < limit && black(top)) top++
        var bottom = 0
        while (bottom < limit && black(shot.height - 1 - bottom)) bottom++
        if (top == limit || bottom == limit) return          // karanlık sahne: ölçüm sayılmaz
        val found = minOf(top, bottom)
        if (Math.abs(found - barGuess) <= 1) barHits++ else { barGuess = found; barHits = 1 }
        // Büyütmek için 3, geri küçültmek için 2 aynı ölçüm gerekir.
        val value = if (found < 4) 0f else (found - 1f) / shot.height
        if (value != bars && barHits >= if (value > bars) 3 else 2) {
            if (Math.abs(value - bars) * shot.height > 1.5f) { bars = value; applyScale() }
        }
    }

    private fun applyScale() {
        val frame = view.findViewById<AspectRatioFrameLayout>(androidx.media3.ui.R.id.exo_content_frame)
        val mode = prefs.getInt("scale", 0)
        val v = player.videoSize
        val real = if (v.height > 0) v.width * v.pixelWidthHeightRatio / v.height else 16f / 9
        frame.resizeMode = when (mode) {
            1 -> AspectRatioFrameLayout.RESIZE_MODE_FILL
            2 -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
        frame.setAspectRatio(when (mode) { 4 -> 4f / 3; 5 -> 16f / 9; 6 -> 21f / 9; else -> real })
        val subtitles = view.subtitleView
        // Otomatik: yalnız videoya gömülü üst / alt bant ekran dışına taşar; resim kırpılmaz, oran bozulmaz.
        if (mode == 7 && bars > 0f && view.width > 0 && view.height > 0) {
            val high = minOf(view.height / (1 - 2 * bars), view.width / real)
            frame.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FILL
            frame.layoutParams = FrameLayout.LayoutParams(Math.round(high * real), Math.round(high), Gravity.CENTER)
            // Altyazı alanı görünen resme sınırlanır; taşan siyah bantta kalmaz.
            val area = if (subtitles?.parent === frame) high else view.height.toFloat()
            val edge = maxOf(0, Math.round((area - high * (1 - 2 * bars)) / 2))
            subtitles?.setPadding(0, edge, 0, edge)
            return
        }
        subtitles?.setPadding(0, 0, 0, 0)
        val small = mode == 3 && v.width in 1..view.width && v.height in 1..view.height
        frame.layoutParams = FrameLayout.LayoutParams(if (small) v.width else -1, if (small) v.height else -1, Gravity.CENTER)
    }

    private fun barIcon(res: Int) = control(res).apply {
        layoutParams = LinearLayout.LayoutParams(dp(48), dp(56))
        setPadding(dp(12), dp(16), dp(12), dp(16))
        if (light) setColorFilter(fg)
    }

    private var updating = false

    private fun updateList(manual: Boolean) {
        val m3u = prefs.getString("m3u", "")!!
        val server = prefs.getString("server", "")!!
        val source = prefs.getString("source", if (server != "") "xtream" else "m3u")
        if (!(source == "m3u" && m3u != "" || source == "xtream" && server != "")) {
            if (manual) toast("Güncellenecek bir bağlantı yok")
            return
        }
        if (updating) return
        updating = true
        if (manual) toast("Liste güncelleniyor...")
        thread {
            val error = runCatching { apply(if (source == "m3u") get(m3u) else xtreamText(), manual, true) }.exceptionOrNull()
            runOnUiThread {
                updating = false
                // Xtream adresinde şifre bulunduğu için hata metni yalnız M3U'da gösterilir.
                if (error != null && manual) toast("Güncellenemedi: " +
                    (error.message?.takeIf { source == "m3u" } ?: "bağlantıyı kontrol et"))
            }
        }
    }

    private fun xtreamText(): String {
        val text = runCatching { get(base("get.php") + "&type=m3u_plus") }.getOrDefault("")
        return if (text.contains("#EXTINF")) text else fromApi()
    }

    // ---- Uygulama güncellemesi (GitHub Releases) ----
    private var downloading = false

    private fun checkUpdate(manual: Boolean) {
        val repo = getString(R.string.repo)
        if (repo == "") return
        val current = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
        thread {
            val found = runCatching {
                val j = JSONObject(get("https://api.github.com/repos/$repo/releases/latest", 10000, 15000))
                val number = j.getString("tag_name").removePrefix("v").toInt()
                val assets = j.getJSONArray("assets")
                val url = (0 until assets.length()).map { assets.getJSONObject(it) }
                    .first { it.getString("name") == "beyiptv.apk" }.getString("browser_download_url")
                number to url
            }.getOrNull()
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                val mine = current.substringAfterLast('.').toIntOrNull() ?: 0
                if (found == null) { if (manual) toast("Güncelleme denetlenemedi") }
                else if (found.first <= mine) { if (manual) toast("Uygulama güncel ($current)") }
                else AlertDialog.Builder(this).setMessage("Yeni sürüm 2.9.${found.first} hazır. Güncellensin mi?")
                    .setPositiveButton("Güncelle") { _, _ -> downloadUpdate(found.second) }
                    .setNegativeButton("Sonra", null).show()
            }
        }
    }

    private fun downloadUpdate(url: String) {
        if (downloading) return
        downloading = true
        val progress = AlertDialog.Builder(this).setMessage("İndiriliyor...").setCancelable(false).show()
        thread {
            val ok = runCatching {
                val dir = File(cacheDir, "update").apply { mkdirs() }
                val part = File(dir, "beyiptv.part")
                val c = URL(url).openConnection() as HttpURLConnection
                c.setRequestProperty("User-Agent", UA)
                c.connectTimeout = 15000
                c.readTimeout = 30000
                check(c.responseCode == 200)
                val total = c.contentLength.toLong()
                var done = 0L
                var shown = -1
                c.inputStream.use { input -> part.outputStream().use { out ->
                    val buffer = ByteArray(1 shl 16)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        done += n
                        val percent = if (total > 0) (done * 100 / total).toInt() else 0
                        if (percent != shown) {
                            shown = percent
                            runOnUiThread { progress.setMessage("İndiriliyor... %$percent") }
                        }
                    }
                } }
                check(total <= 0 || done == total)
                val apk = File(dir, "beyiptv.apk")
                apk.delete()
                check(part.renameTo(apk))
            }.isSuccess
            runOnUiThread {
                downloading = false
                if (isDestroyed || isFinishing) return@runOnUiThread
                progress.dismiss()
                if (!ok) toast("İndirilemedi: bağlantıyı kontrol et")
                else runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW)
                        .setDataAndType(Uri.parse("content://$packageName.apk/beyiptv.apk"),
                            "application/vnd.android.package-archive")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                }.onFailure { toast("Kurulum ekranı açılamadı") }
            }
        }
    }

    private fun settings() {
        val names = arrayOf("M3U linki ekle", "Xtream girişi ekle", "M3U dosyası / video aç", "Açık / koyu tema",
            "TMDb API anahtarı", "Listelerim", "Güncellemeyi denetle", "Yayın akışı (EPG) adresi") +
            if (tv) emptyArray() else arrayOf("Arka planda çalma: " + if (backgroundPlay) "AÇIK" else "KAPALI")
        AlertDialog.Builder(this).setTitle("Ayarlar").setItems(names) { _, i ->
            when (i) { 0 -> addProfile(false); 1 -> addProfile(true); 2 -> pickFile(); 3 -> toggleTheme()
                4 -> askTmdb(); 5 -> showProfiles(); 6 -> checkUpdate(true); 7 -> askEpg()
                else -> {
                    prefs.edit().putBoolean("background", !backgroundPlay).apply()
                    toast("Arka planda çalma " + if (backgroundPlay) "açıldı" else "kapatıldı")
                } }
        }.show()
    }

    private val GROUP_RADIUS = 18   // grup kutularının köşe yuvarlaklığı (dp)

    // Kategori kutusu, kanal/bölüm satırı veya afiş.
    private fun cell(c: Ch): View {
        val on = c.url != "" && c.url == player.currentMediaItem?.mediaId
        val box = LinearLayout(this)
        box.background = pressable(if (atHome) card and 0x00FFFFFF or 0xB0000000.toInt() else card, if (c.url == "") GROUP_RADIUS else 0)     // resim kutulardan da seçilsin
        box.gravity = Gravity.CENTER_VERTICAL
        box.setPadding(dp(12), dp(8), dp(12), dp(8))
        var height = 76
        val mark = if (on) "▶ " else if (c.url in set("seen")) "✓ " else ""
        if (c.url == "" && mode() == 3) {
            height = 290
            box.orientation = LinearLayout.VERTICAL
            box.setPadding(dp(6), dp(6), dp(6), dp(6))
            val pic = if (tab == 3) ImageView(this) else TopImage(this)
            pic.scaleType = if (tab == 3) ImageView.ScaleType.FIT_CENTER else ImageView.ScaleType.MATRIX
            poster(pic, covers[c.group])
            box.addView(pic, LinearLayout.LayoutParams(-1, 0, 1f))
            val name = label(c.name, 14f, if (c.group == FAVS) accent else fg)
            name.gravity = Gravity.CENTER
            name.setLines(2)
            box.addView(name, LinearLayout.LayoutParams(-1, -2))
            box.addView(label(c.logo ?: "", 12f, dim))
        } else if (c.url == "" && mode() == 1) {
            height = 100
            box.orientation = LinearLayout.VERTICAL
            box.gravity = Gravity.CENTER
            box.setPadding(dp(6), dp(6), dp(6), dp(6))
            val name = label(c.name, 13f, if (c.group == FAVS) accent else fg)
            name.gravity = Gravity.CENTER
            name.maxLines = 3
            name.ellipsize = TextUtils.TruncateAt.END
            box.addView(name, LinearLayout.LayoutParams(-1, -2))
            box.addView(label(c.logo ?: "", 12f, dim))
        } else if (c.url == "") {
            val name = label(c.name, 16f, if (c.group == FAVS) accent else fg)
            name.maxLines = 2
            box.addView(name, LinearLayout.LayoutParams(0, -2, 1f))
            box.addView(label(c.logo ?: "", 12f, dim))
        } else if (mode() != 0) {
            val m = mode()
            height = listOf(0, 180, 160, 290)[m]
            box.orientation = LinearLayout.VERTICAL
            box.setPadding(dp(6), dp(6), dp(6), dp(6))
            val frame = FrameLayout(this)
            val pic = if (tab == 3) ImageView(this) else TopImage(this)
            pic.scaleType = if (tab != 3) ImageView.ScaleType.MATRIX
                else if (m == 3) ImageView.ScaleType.CENTER_CROP else ImageView.ScaleType.FIT_CENTER
            poster(pic, c.logo)
            frame.addView(pic, FrameLayout.LayoutParams(-1, -1))
            val score = ratingOf(c)
            if (score > 0) {
                val badge = label("★ $score", 13f, 0xFFFFEB3B.toInt())
                badge.setBackgroundColor(0xAA222228.toInt())
                badge.setPadding(dp(8), dp(4), dp(8), dp(4))
                frame.addView(badge, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END))
            }
            box.addView(frame, LinearLayout.LayoutParams(-1, 0, 1f))
            val name = label(mark + c.name, if (m == 1) 12f else 14f, if (on) accent else fg)
            name.gravity = Gravity.CENTER
            name.setLines(2)
            box.addView(name, LinearLayout.LayoutParams(-1, -2))
            epg.now(c.url)?.let { box.addView(label(it.title, 11f, dim).apply {
                gravity = Gravity.CENTER; setSingleLine(); ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(-1, -2)) }
        } else {
            val ep = if (eps != null) episodeOf(c.name) else null
            if (ep == null) {
                val pic = ImageView(this)
                poster(pic, c.logo)
                box.addView(pic, LinearLayout.LayoutParams(dp(60), dp(60)))
            }
            val texts = column()
            texts.setPadding(dp(14), 0, 0, 0)
            texts.addView(label(mark + (ep?.let { "Bölüm ${it.number}" + if (it.title != "") " - ${it.title}" else "" } ?: c.name), 16f, if (on) accent else fg))
            val show = epg.now(c.url)
            val sub = ep?.let { "Sezon ${it.season}" } ?: show?.text() ?: c.group
            texts.addView(label(if (on) "Şimdi oynatılıyor / $sub" else sub, 12f, if (on) accent else dim).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
            if (show != null) {
                val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
                bar.progress = show.percent()
                bar.progressTintList = ColorStateList.valueOf(accent)
                texts.addView(bar, LinearLayout.LayoutParams(dp(160), dp(6)))
            }
            box.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
        }
        val watch = if (c.url == "") null else resume.firstOrNull { it.ch.url == c.url }
        if (watch != null && watch.dur > 0) {
            val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
            progress.max = 100
            progress.progress = (watch.pos * 100 / watch.dur).toInt()
            progress.progressTintList = ColorStateList.valueOf(accent)
            if (box.orientation == LinearLayout.VERTICAL) box.addView(progress, LinearLayout.LayoutParams(-1, dp(8)))
            else box.addView(progress, LinearLayout.LayoutParams(dp(64), dp(8)))
        }
        // Grubun resmi yüklendiyse ad yerine kutuya sığdırılmış resim gösterilir.
        val picture = if (c.url == "") groupLogo(c.group) else null
        if (picture != null) {
            box.removeAllViews()
            box.orientation = LinearLayout.HORIZONTAL
            box.gravity = Gravity.CENTER_VERTICAL
            val pic = ImageView(this)
            pic.scaleType = ImageView.ScaleType.FIT_CENTER
            pic.contentDescription = c.name
            pic.setImageBitmap(picture)
            box.addView(pic, LinearLayout.LayoutParams(0, -1, 1f))
            box.addView(label(c.logo ?: "", 12f, dim))
        }
        box.layoutParams = AbsListView.LayoutParams(-1, dp(height))
        return box
    }

    private var groupLogos = mapOf<String, String>()
    private var groupLogosOf = ""
    private val groupTried = HashSet<String>()

    // M3U içindeki "#EXTGRPLOGO:Grup adı,https://adres/resim.png" satırları.
    private fun groupLogo(group: String): Bitmap? {
        val file = File(filesDir, listFile())
        val stamp = "${file.path}:${file.lastModified()}"
        if (stamp != groupLogosOf) {
            groupLogosOf = stamp
            groupTried.clear()      // liste güncellenince açılmayan resimler yeniden denenir
            // Satır dosyanın neresinde olursa olsun okunur; büyük listede ekran donmasın diye arka planda taranır.
            thumbPool.execute {
                val found = runCatching {
                    file.useLines { lines ->
                        lines.map { it.trim() }.filter { it.startsWith("#EXTGRPLOGO:") && ",http" in it }
                            .associate {
                                val rest = it.substringAfter(':')
                                val cut = rest.indexOf(",http")
                                rest.substring(0, cut).trim().lowercase() to rest.substring(cut + 1).trim()
                            }
                    }
                }.getOrDefault(mapOf())
                runOnUiThread {
                    if (stamp == groupLogosOf) {
                        groupLogos = found
                        list.notifyDataSetChanged()
                    }
                }
            }
        }
        val url = groupLogos[group.trim().lowercase()] ?: return null
        images.get("grp:$url")?.let { return it }
        if (groupTried.add(url)) thumbPool.execute {
            // Saydam PNG'ler siyah görünmesin diye afişlerden ayrı, saydamlık korunarak çözülür.
            val found = runCatching {
                val saved = File(filesDir, "grp_${url.hashCode()}")
                val bytes = if (saved.exists()) saved.readBytes() else {
                    val c = URL(url).openConnection() as HttpURLConnection
                    c.setRequestProperty("User-Agent", UA)
                    c.connectTimeout = 10000
                    c.readTimeout = 10000
                    c.inputStream.use { it.readBytes() }
                }
                val o = BitmapFactory.Options()
                o.inJustDecodeBounds = true
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
                o.inSampleSize = 1
                while (o.outWidth / (o.inSampleSize * 2) >= dp(200)) o.inSampleSize *= 2
                o.inJustDecodeBounds = false
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)?.also { saved.writeBytes(bytes) }
            }.getOrNull()
            runOnUiThread {
                // Bellekten düşen resim sonradan yeniden okunabilsin; açılmayan ise tekrar denenmez.
                if (found != null) {
                    images.put("grp:$url", found)
                    groupTried.remove(url)
                    list.notifyDataSetChanged()
                }
            }
        }
        return null
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
    private fun set(key: String) = prefs.getStringSet(key, emptySet())!!

    private val episodeName = Regex("S\\d+ ?E\\d+", RegexOption.IGNORE_CASE)
    private var cached: List<Ch>? = null
    private var byTab = mapOf<Int, List<Ch>>()
    private fun itemsOf(t: Int): List<Ch> {
        if (cached !== all) { byTab = all.groupBy { kind(it) }; cached = all }
        val items = byTab[t].orEmpty() + locals().filter { kind(it) == t }
        return if (t == 2) grouped(items) else items
    }

    private var groupedFrom: List<Ch>? = null
    private var shows = listOf<Ch>()                  // her dizi için tek logo
    private var showEps = mapOf<String, List<Ch>>()   // dizi -> bölümleri
    private var showOf = mapOf<String, String>()      // bölüm linki -> dizi

    // Aynı dizinin bölümlerini tek kayıtta toplar; liste değişmedikçe yeniden hesaplanmaz.
    private fun grouped(items: List<Ch>): List<Ch> {
        if (items == groupedFrom) return shows
        val out = LinkedHashMap<String, Ch>()
        val found = HashMap<String, MutableList<Pair<Ch, Ep>>>()
        val owner = HashMap<String, String>()
        for (c in items) {
            val ep = if (c.url.startsWith("series:")) null else episodeOf(c.name)
            if (ep == null) { out[c.url] = c; continue }
            val id = "show:" + c.group + "|" + ep.show.lowercase()
            val show = out[id]
            if (show == null) out[id] = Ch(ep.show, id, c.group, logo = c.logo, imdb = c.imdb)
            else if (show.logo == null && c.logo != null) out[id] = show.copy(logo = c.logo)
            found.getOrPut(id) { mutableListOf() }.add(c to ep)
            owner[c.url] = id
        }
        showEps = found.mapValues { (_, list) ->
            list.sortedWith(compareBy({ it.second.season }, { it.second.number })).map { it.first }
        }
        showOf = owner
        shows = out.values.toList()
        groupedFrom = items
        return shows
    }

    private fun isShow(c: Ch) = c.url.startsWith("show:") || c.url.startsWith("series:")

    private fun kind(c: Ch): Int {
        val g = c.group.uppercase()
        return when {
            c.url.contains("/live/") || g.contains("CANLI") -> 3
            c.url.contains("/series/") || c.url.startsWith("series:") || hasSeasonCode(c.name) &&
                episodeName.containsMatchIn(c.name) -> 2
            else -> 1
        }
    }

    private fun locals() = set("local").map {
        val p = it.split("\n")
        Ch(p[0], p[1], LOCAL)
    }

    private var swipeX = 0f
    private var swipeY = 0f
    private var swipeOn = false     // bu dokunuş hâlâ sekme kaydırması olabilir
    private var swiped = false      // sekme değişti; parmak kalkana kadar olaylar yutulur

    // Açılış ekranında sağdan sola kaydırma sonraki, soldan sağa kaydırma önceki sekmeye geçer.
    override fun dispatchTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                swipeX = e.x
                swipeY = e.y
                swiped = false
                swipeOn = atHome && view.visibility != View.VISIBLE && detailBox?.visibility != View.VISIBLE
            }
            MotionEvent.ACTION_POINTER_DOWN -> swipeOn = false
            MotionEvent.ACTION_MOVE -> if (swipeOn && !swiped) {
                val dx = e.x - swipeX
                val dy = e.y - swipeY
                // Önce dikey hareket başladıysa liste kaydırılıyordur.
                if (Math.abs(dy) > dp(24) && Math.abs(dy) > Math.abs(dx)) swipeOn = false
                else if (Math.abs(dx) > dp(70) && Math.abs(dx) > 2 * Math.abs(dy)) {
                    swiped = true
                    // Parmağın altındaki kutu tıklanmış sayılmasın.
                    val cancel = MotionEvent.obtain(e)
                    cancel.action = MotionEvent.ACTION_CANCEL
                    super.dispatchTouchEvent(cancel)
                    cancel.recycle()
                    val order = listOf(3, 1, 2)
                    order.getOrNull(order.indexOf(tab) + if (dx < 0) 1 else -1)?.let { setTab(it) }
                }
            }
        }
        return if (swiped) true else super.dispatchTouchEvent(e)
    }

    private fun setTab(t: Int) { val dir = if (listOf(3, 1, 2).indexOf(t) < listOf(3, 1, 2).indexOf(tab)) -1 else 1; tab = t; group = null; eps = null; render(); toTop(); slide(dir); focusGrid(0) }

    private fun recent() = prefs.getString(recentName, "")!!.split("\n").filter { it != "" }

    private lateinit var backdrop: ImageView

    private fun render() {
        backdrop.visibility = if (atHome) View.VISIBLE else View.GONE
        // Telefon ve tablette kategori kutuları ekran kenarına yapışmaz.
        val side = if (!tv && atHome) dp(12) else 0
        grid.setPadding(side, 0, side, 0)
        val q = search.text.toString().trim().lowercase()
        val items = itemsOf(tab)
        val fav = set(favName)
        val seasons = eps
        val home = group == null && q == ""
        grid.selector = ring(if (home) GROUP_RADIUS else 8)      // kumanda çerçevesi kutuyla aynı ovallikte
        rows = when {
            seasons != null -> seasons.filter { it.name.lowercase().contains(q) }
            q != "" -> items.filter { it.name.lowercase().contains(q) }
            home -> {
                fun tile(name: String, n: Int?) = Ch(name, "", name, logo = n?.toString())
                val groups = items.groupBy { it.group }
                covers = groups.mapValues { (_, l) -> l.firstNotNullOfOrNull { it.logo } } +
                    (ALL to items.firstNotNullOfOrNull { it.logo })
                // Sabit kutular hep başta kalır; yalnızca kategoriler sıralanır.
                val names = groups.keys.toList()
                val ordered = when (prefs.getInt(sortKey, 0)) {
                    1 -> names.sortedBy { it.lowercase() }
                    2 -> names.sortedByDescending { it.lowercase() }
                    3 -> names.sortedByDescending { g -> groups.getValue(g).maxOf { meta[key(it)]?.second ?: 0L } }
                    4 -> {
                        val score = groups.mapValues { (_, l) ->
                            l.mapNotNull { ratingOf(it).takeIf { r -> r > 0 } }.average().takeUnless { it.isNaN() } ?: 0.0
                        }
                        names.sortedByDescending { score.getValue(it) }
                    }
                    else -> names
                }
                listOfNotNull(tile(ALL, items.size),
                    if (tab == 3) null else tile(RESUME, resumeItems().size), tile(RECENT, null), tile(FAVS, items.count { it.url in fav })) +
                    ordered.map { tile(it, groups.getValue(it).size) }
            }
            group == ALL -> items
            group == RESUME -> resumeItems()
            group == RECENT -> {
                val byUrl = items.associateBy { it.url }
                recent().mapNotNull { byUrl[if (tab == 2) showOf[it] ?: it else it] }.distinct()
            }
            group == FAVS -> items.filter { it.url in fav }
            else -> items.filter { it.group == group }
        }
        val page = view.visibility == View.VISIBLE
        if (!home && seasons == null && group != RESUME) rows = sorted(rows.filterNotNull())
        grid.numColumns = maxOf(listOf(1, 3, 2, 2)[mode()],
            resources.configuration.screenWidthDp / listOf(420, 130, 220, 180)[mode()])
        val current = queue.firstOrNull { it.url == player.currentMediaItem?.mediaId }
        title.text = if (page) current?.name else if (home) "bEy IPTV Player" else if (seasons != null) series?.name else group ?: "Arama"
        brand.visibility = if (home && !page) View.VISIBLE else View.GONE
        title.textSize = if (home && !page) 18f else 22f
        back.visibility = if (home && !page) View.GONE else View.VISIBLE
        tabs.visibility = if (home && !page) View.VISIBLE else View.GONE
        selector.visibility = View.GONE        // liste seçimi Ayarlar > Listelerim'de
        if (tabs.visibility != View.VISIBLE) {
            picker.visibility = View.GONE
            (grid.parent as ViewGroup).descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
        find.visibility = if (page) View.GONE else View.VISIBLE
        gear.visibility = if (home && !page) View.VISIBLE else View.GONE
        dots.visibility = if (!page) View.VISIBLE else View.GONE
        if (page) search.visibility = View.GONE
        val wantInfo = page && (showInfo ?: (tab == 1 && seasons == null))
        details.visibility = if (wantInfo) View.VISIBLE else View.GONE
        grid.visibility = if (wantInfo) View.GONE else View.VISIBLE
        if (page && current != null) {
            val faved = favKey(current.url) in set(favName)
            heart.setImageResource(if (faved) R.drawable.ic_heart_on else R.drawable.ic_heart)
            if (infoUrl != current.url) loadInfo(current)
        }
        tabs.removeAllViews()
        val onTabs = tabs.hasFocus()
        for ((name, t) in listOf("CANLI" to 3, "FiLM" to 1, "DiZi" to 2)) {
            val v = label(name, 16f, if (t == tab) accent else dim)
            v.gravity = Gravity.CENTER
            v.background = pressable(if (t == tab) card else bg)
            v.setOnClickListener { setTab(t) }
            v.remote()
            tabs.addView(v, LinearLayout.LayoutParams(0, dp(56), 1f))
        }
        if (onTabs) tabs.getChildAt(listOf(3, 1, 2).indexOf(tab))?.requestFocus()
        if (tv && !page) grid.post {
            if (currentFocus == null && detailBox?.visibility != View.VISIBLE)
                if (rows.isEmpty()) gear.requestFocus() else grid.requestFocus()
        }
        count.text = if (rows.isNotEmpty()) "" else if (loadingList) "Yükleniyor…" else if (all.isEmpty()) "⚙ simgesinden bir liste ekle" else "Burada henüz bir şey yok"
        count.visibility = if (rows.isEmpty() && !page) View.VISIBLE else View.GONE
        list.notifyDataSetChanged()
    }

    private var searched = false      // tıklanan öğe arama sonucundan mı geldi

    private fun keyboard() = getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager

    // Arama simgesine basınca kutuya dokunmadan klavye açılır.
    private fun openSearch() {
        search.visibility = View.VISIBLE
        search.requestFocus()
        search.post { keyboard().showSoftInput(search, 0) }
    }

    private fun closeSearch() {
        searched = false
        keyboard().hideSoftInputFromWindow(search.windowToken, 0)
        search.visibility = View.GONE
        if (search.text.isNotEmpty()) search.setText("")
    }

    // Arama sonucundan açılan sayfadan / oynatıcıdan dönünce arama kendiliğinden kapanır.
    private fun leaveDetail() {
        closeDetail()
        if (searched) {
            closeSearch()
            focusGrid()
        }
    }

    private fun tap(c: Ch?) {
        if (c != null) {
            tapped = c
            searched = search.text.isNotEmpty()
            if (searched) keyboard().hideSoftInputFromWindow(search.windowToken, 0)
        }
        when {
            c == null -> return
            c.url == "" -> { tapped = c; homeSpot = spot(); group = c.group; if (searched) closeSearch(); render(); toTop(); slide(1); focusGrid(0) }
            eps == null && (isShow(c) || kind(c) == 1) -> openDetail(c)
            group == RESUME && eps == null -> openResume(c)
            else -> {
                val from = rows.filterNotNull().filter { it.url != "" && !isShow(it) }
                askResume(c) { play(c, from) }
            }
        }
    }

    // Geri: önce oynatıcı, sonra bölümler, arama ve kategori kapanır.
    private var loadingList = false
    private var lastSide = 0

    // TV: odak arama simgesine kaçmasın, listede kalsın. pos < 0: son seçilen afiş.
    private fun focusGrid(pos: Int = -1) {
        if (!tv) return
        grid.post {
            if (rows.isEmpty() || view.visibility == View.VISIBLE || detailBox?.visibility == View.VISIBLE) return@post
            val at = if (pos >= 0) pos else maxOf(0, rows.indexOfFirst { idOf(it) == idOf(tapped) })
            grid.requestFocus()
            grid.setSelection(at)
        }
    }

    // Dokunmatik GridView setSelection(0)'ı bazen yok sayar; adaptör yeniden bağlanınca konum sıfırlanır.
    private fun toTop() {
        grid.adapter = list
        grid.setSelection(0)
    }

    private fun goBack() {
        var target: Spot? = null
        var playing: String? = null
        if (view.visibility == View.VISIBLE) {
            closeSheet()
            target = playSpot
            playing = player.currentMediaItem?.mediaId
            save(player.currentMediaItem, player.currentPosition)
            player.stop()
            player.clearMediaItems()
            view.visibility = View.GONE
            showInfo = null
            infoUrl = null
            if (detail != null) eps = null      // dizi sayfasına dönülür
            if (full) setFull(false)
            requestedOrientation = -1
        } else if (eps != null) eps = null
        else if (search.visibility == View.VISIBLE || search.text.isNotEmpty()) closeSearch()
        else { group = null; target = homeSpot }
        if (searched && detail == null && view.visibility != View.VISIBLE && eps == null) {
            closeSearch()
            target = null
        }
        render()
        slide(-1)
        target?.let { restore(it, playing) }
        if (target == null) focusGrid()
        if (detail != null && eps == null && view.visibility != View.VISIBLE) {
            showDetail(true)
            drawDetail()
        }
    }

    private fun showPlaying(url: String?) {
        if (url != null && view.visibility == View.VISIBLE) render()
    }

    private fun seen(url: String?, on: Boolean) {
        if (url == null || url.contains("/live/")) return
        val old = set("seen")
        if ((url in old) == on) return
        prefs.edit().putStringSet("seen", if (on) old + url else old - url).apply()
        list.notifyDataSetChanged()
    }

    private fun audioTracks() = player.currentTracks.groups
        .filter { it.type == C.TRACK_TYPE_AUDIO }
        .flatMap { g -> (0 until g.length).filter { g.isTrackSupported(it) }.map { g to it } }

    private fun chooseAudio() {
        val tracks = audioTracks()
        val names = tracks.mapIndexed { n, (g, i) ->
            val f = g.getTrackFormat(i)
            f.label ?: f.language?.let { java.util.Locale(it).displayLanguage } ?: "Ses ${n + 1}"
        }.toTypedArray()
        val selected = tracks.indexOfFirst { (g, i) -> g.isTrackSelected(i) }
        AlertDialog.Builder(this).setTitle("Ses izi").setSingleChoiceItems(names, selected) { dialog, n ->
            val (g, i) = tracks[n]
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, i)).build()
            dialog.dismiss()
        }.show()
    }

    private fun toggleTheme() {
        prefs.edit().putBoolean("light", !prefs.getBoolean("light", false)).apply()
        val id = player.currentMediaItem?.mediaId
        queue.firstOrNull { it.url == id }?.let { pending = queue to it }
        save(player.currentMediaItem, player.currentPosition)
        kept = Kept(all, byTab.takeIf { cached === all }, meta, tab)
        recreate()
    }

    // Afiş: bir kez indirilir, küçültülüp telefona kaydedilir; sonra oradan okunur.
    private fun poster(v: ImageView, url: String?, width: Int = 180) {
        v.setBackgroundColor(0x33888888)
        v.tag = url
        if (url == null || !url.startsWith("http")) return
        images.get(url)?.let { v.setImageBitmap(it); return }
        if (System.currentTimeMillis() - (failed[url] ?: 0L) < 60_000) return
        if (!loading.add(url)) return
        val w = dp(width)
        pool.execute {
            val loaded = runCatching { stored(url) ?: download(url, w) }.getOrNull()
            runOnUiThread {
                loading.remove(url)
                if (loaded == null) failed[url] = System.currentTimeMillis()     // 1 dk sonra tekrar denenir
                else {
                    failed.remove(url)
                    images.put(url, loaded)
                    if (v.tag == url) v.setImageBitmap(loaded)
                    if (!redrawing) {
                        redrawing = true
                        grid.postDelayed({ redrawing = false; list.notifyDataSetChanged() }, 250)
                    }
                }
            }
        }
    }

    private fun posterFile(url: String) = File(posterDir,
        MessageDigest.getInstance("MD5").digest(url.toByteArray()).joinToString("") { "%02x".format(it) })

    private fun stored(url: String): Bitmap? {
        val file = posterFile(url)
        if (!file.exists()) return null
        val picture = BitmapFactory.decodeFile(file.path, BitmapFactory.Options()
            .apply { inPreferredConfig = Bitmap.Config.RGB_565 })
        if (picture == null) file.delete() else file.setLastModified(System.currentTimeMillis())
        return picture
    }

    private fun download(url: String, w: Int): Bitmap? {
        var address = URL(url)
        var c: HttpURLConnection
        var hops = 0
        while (true) {
            c = address.openConnection() as HttpURLConnection
            c.setRequestProperty("User-Agent", UA)
            c.connectTimeout = 10000
            c.readTimeout = 10000
            val next = if (c.responseCode in 300..399) c.getHeaderField("Location") else null
            if (next == null || hops++ >= 5) break
            address = URL(address, next)
            c.disconnect()
        }
        val bytes = c.inputStream.use { it.readBytes() }
        val o = BitmapFactory.Options()
        o.inJustDecodeBounds = true
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
        var sample = 1
        while (o.outWidth / (sample * 2) >= w) sample *= 2
        o.inSampleSize = sample
        o.inJustDecodeBounds = false
        o.inPreferredConfig = Bitmap.Config.RGB_565
        var picture = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o) ?: return null
        if (picture.width > w)
            picture = Bitmap.createScaledBitmap(picture, w, maxOf(1, picture.height * w / picture.width), true)
        runCatching {                     // yarım dosya kalmasın diye önce geçici ada yazılır
            val file = posterFile(url)
            val part = File(file.path + ".part")
            part.outputStream().use {
                picture.compress(if (picture.hasAlpha()) Bitmap.CompressFormat.PNG
                    else Bitmap.CompressFormat.JPEG, 85, it)
            }
            part.renameTo(file)
        }
        return picture
    }

    // Kayıtlı afişler 200 MB'ı geçerse en uzun süredir kullanılmayanlar silinir.
    private fun trimPosters() {
        val files = posterDir.listFiles() ?: return
        var size = files.sumOf { it.length() }
        if (size <= 200L * 1024 * 1024) return
        for (file in files.sortedBy { it.lastModified() }) {
            if (size <= 150L * 1024 * 1024) break
            size -= file.length()
            file.delete()
        }
    }

    // Xtream linki başka bir siteye yönlenirse Referer o sitenin adresi olmalıdır
    // (yoksa sunucu 404 döner). Yönlendirme burada izlenir; ağ iş parçacığında çalışır.
    private val resolved = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Long>>()

    private fun follow(spec: androidx.media3.datasource.DataSpec): androidx.media3.datasource.DataSpec {
        val sent = headers
        val start = spec.uri.toString()
        if (!start.startsWith("http") || !("/series/" in start || "/movie/" in start))
            return spec.withAdditionalHeaders(sent)
        val known = resolved[start]?.takeIf { System.currentTimeMillis() - it.second < 60_000 }?.first
        var url = known ?: start
        if (known == null) runCatching {
            for (hop in 1..5) {
                val c = URL(url).openConnection() as HttpURLConnection
                c.instanceFollowRedirects = false
                c.connectTimeout = 8000
                c.readTimeout = 8000
                sent.forEach { (k, v) -> c.setRequestProperty(k, v) }
                c.setRequestProperty("Range", "bytes=0-0")     // yalnız adres lazım
                val next = if (c.responseCode in 300..399) c.getHeaderField("Location") else null
                c.disconnect()
                url = URL(URL(url), next ?: break).toString()
            }
            resolved[start] = url to System.currentTimeMillis()
        }
        if (url == start) return spec.withAdditionalHeaders(sent)
        val u = Uri.parse(url)
        if (!ownRef) headers = sent + ("Referer" to "${u.scheme}://${u.authority}/")   // alt linkler için de
        return spec.withUri(u).withAdditionalHeaders(headers)
    }

    private fun useHeaders(url: String?) {
        val c = queue.firstOrNull { it.url == url } ?: return
        ownRef = c.ref != null
        val u = Uri.parse(c.url)
        // dosyaload tarayıcı kimliğine bazen 404 veriyor: listede başlık yoksa VLC kimliği, Referer'sız.
        headers = if (u.host in HLS_SITES && u.pathSegments.firstOrNull() != "list" && c.ua == null && c.ref == null)
            mapOf("User-Agent" to "VLC/3.0.20 LibVLC/3.0.20", "Accept" to "*/*")
        else mapOf("User-Agent" to (c.ua ?: UA), "Referer" to (c.ref ?: "${u.scheme}://${u.authority}/")) +
            (if (u.host in HLS_SITES) mapOf("Accept" to "*/*", "Icy-MetaData" to "1") else emptyMap())
    }

    // Uzantısı bilinen dosya olmayan internet linkleri önce HLS olarak açılır.
    private fun typeKey(url: String) = Uri.parse(url).let { "type:${it.host}/${it.pathSegments.firstOrNull()}" }

    private fun media(url: String): MediaItem {
        val b = MediaItem.Builder().setUri(url).setMediaId(url)
        val ext = (Uri.parse(url).lastPathSegment ?: "").substringAfterLast('.', "").lowercase()
        val file = ext in listOf("mp4", "mkv", "avi", "ts", "mov", "webm", "flv", "mpg", "mp3", "m4v")
        if (url.startsWith("http") && !file) b.setMimeType(prefs.getString(typeKey(url), null) ?: MimeTypes.APPLICATION_M3U8)
        // Devam listesi gibi yerlerden açılınca altyazı adresi ana listeden bulunur.
        val subtitle = queue.firstOrNull { it.url == url }?.sub ?: all.firstOrNull { it.url == url && it.sub != null }?.sub
        if (subtitle != null) {
            val links = subtitle.split('\n')
            b.setSubtitleConfigurations(links.mapIndexed { i, link -> subtitleOf(link, i, links.size) })
        }
        return b.build()
    }

    // Dil, dosya adının başından anlaşılır: tur_sub.vtt, eng_sub.vtt ...
    private fun subtitleOf(link: String, index: Int, count: Int): MediaItem.SubtitleConfiguration {
        val file = link.substringBefore('?').substringAfterLast('/').lowercase()
        val language = when (file.split('_', '-', '.').first()) {
            "tr", "tur" -> "tr"
            "en", "eng" -> "en"
            "de", "ger", "deu" -> "de"
            "fr", "fre", "fra" -> "fr"
            "ar", "ara" -> "ar"
            else -> if (count == 1) "tr" else null      // tek altyazı Türkçe sayılır
        }
        val title = language?.let { java.util.Locale(it).getDisplayLanguage(java.util.Locale("tr")) } ?: "Altyazı ${index + 1}"
        return MediaItem.SubtitleConfiguration.Builder(Uri.parse(link))
            .setMimeType(if (file.endsWith(".srt")) MimeTypes.APPLICATION_SUBRIP else MimeTypes.TEXT_VTT)
            .setLanguage(language).setLabel(if ("forced" in file) "$title Forced" else title).build()
    }

    // Açılmazsa diğer türle (HLS / düz akış) kaynağı baştan kurup dener.
    private val again = HashMap<String, Int>()
    private fun isLive() = queue.firstOrNull { it.url == player.currentMediaItem?.mediaId }?.let { kind(it) == 3 } == true

    private fun retry(code: Int) {
        val item = player.currentMediaItem ?: return
        resolved.clear()
        // Ağ / sunucu hatası geçici olabilir: film ve dizide 2, canlıda 1 kez daha denenir.
        val count = again[item.mediaId] ?: 0
        if (item.mediaId.startsWith("http") && (code in 2000..2999 ||
                code == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) && count < (if (Uri.parse(item.mediaId).host in HLS_SITES) 6 else if (isLive()) 1 else 2)) {
            again[item.mediaId] = count + 1
            // dosyaload: her denemede VLC ve tarayıcı kimliği sırayla kullanılır.
            if (Uri.parse(item.mediaId).host in HLS_SITES && !ownRef) headers =
                if (headers["Referer"] == null) mapOf("User-Agent" to UA, "Referer" to "https://${Uri.parse(item.mediaId).host}/", "Accept" to "*/*", "Icy-MetaData" to "1")
                else mapOf("User-Agent" to "VLC/3.0.20 LibVLC/3.0.20", "Accept" to "*/*")
            view.postDelayed({
                if (player.currentMediaItem?.mediaId == item.mediaId && player.playbackState == Player.STATE_IDLE) {
                    if (isLive()) player.seekToDefaultPosition()
                    player.prepare()
                }
            }, 1500)
            return
        }
        val done = tried.getOrPut(item.mediaId) { mutableSetOf() }
        val next = listOf(MimeTypes.APPLICATION_M3U8, MimeTypes.VIDEO_MP2T)
            .firstOrNull { it !in done && it != item.localConfiguration?.mimeType }
        if (next != null && item.mediaId.startsWith("http")) {
            done.add(next)
            val index = player.currentMediaItemIndex
            val pos = player.currentPosition
            val items = (0 until player.mediaItemCount).map { player.getMediaItemAt(it) }.toMutableList()
            items[index] = item.buildUpon().setMimeType(next).build()
            player.setMediaItems(items, index, pos)
            player.prepare()
        } else {
            controls.visibility = View.GONE
            if (isLive() && !failure.text.contains("▲")) failure.append("\n▲▼ veya kaydırarak kanal değiştirin")
            failure.visibility = View.VISIBLE          // pencere açılmaz, yazı video alanında görünür
        }
    }

    private fun play(c: Ch, from: List<Ch>) {
        save(player.currentMediaItem, player.currentPosition)
        if (view.visibility != View.VISIBLE) playSpot = spot()
        lineup = from
        val i = from.indexOf(c)
        queue = from.subList(maxOf(0, i - 100), minOf(from.size, i + 100))
        tried.clear()
        again.clear()
        subtitleFor = null
        badge.visibility = View.GONE
        failure.visibility = View.GONE
        useHeaders(c.url)
        val items = queue.map { media(it.url) }
        player.setMediaItems(items, queue.indexOf(c), prefs.getLong("pos:" + c.url, 0))
        if (askFor == c.url) player.pause() else player.play()     // soru cevaplanana kadar bekler
        player.prepare()
        showDetail(false)
        view.visibility = View.VISIBLE
        showControls()
        if (tv || resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) setFull(true)
        prefs.edit().putString(recentName, (listOf(c.url) + (recent() - c.url)).take(50).joinToString("\n")).apply()
        render()
        if (askFor == c.url) resumeDialog(c)
        askFor = null
    }

    private fun save(item: MediaItem?, pos: Long) {
        val url = item?.mediaId ?: return
        if (item.mediaId == player.currentMediaItem?.mediaId) {
            if (player.playbackState == Player.STATE_ENDED) return
            if (player.duration > 0 && pos > player.duration * 9 / 10 && !player.isCurrentMediaItemLive) seen(url, true)
        }
        if (!url.contains("/live/")) {
            prefs.edit().putLong("pos:$url", pos).apply()
            track(url, pos)
        }
    }

    private fun menu(c: Ch) {
        tapped = c
        val fav = set(favName)
        val watched = c.url in set("seen")
        val names = arrayOf(if (c.url in fav) "Favoriden çıkar" else "Favoriye ekle", "Linki kopyala", "İndir",
            if (watched) "İzlendi işaretini kaldır" else "İzlendi işaretle")
        val shown = if (isShow(c)) arrayOf(names[0])
            else if (resume.any { it.ch.url == c.url }) names + "Devam listesinden kaldır" else names
        val guide = epg.schedule(c.url).isNotEmpty()
        val items = if (guide) arrayOf(*shown, "Yayın akışı") else arrayOf(*shown)
        AlertDialog.Builder(this).setTitle(c.name).setItems(items) { _, i ->
            if (guide && i == shown.size) showGuide(c) else when (i) {
                0 -> { prefs.edit().putStringSet(favName, if (c.url in fav) fav - c.url else fav + c.url).apply(); render() }
                1 -> (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager)
                    .setPrimaryClip(ClipData.newPlainText("link", c.url))
                3 -> seen(c.url, !watched)
                4 -> { unwatch(c.url); prefs.edit().remove("pos:${c.url}").apply(); render() }
                else -> saveFile(c)
            }
        }.show().setOnDismissListener { if (detailBox?.visibility == View.VISIBLE) drawDetail() }
    }

    private fun saveFile(c: Ch) {
        runCatching {
            val ext = c.url.substringAfterLast('.').take(4)
            val name = c.name.replace(Regex("[^\\p{L}\\p{N} ]"), "_") + "." + ext
            require(c.url.startsWith("http") && ext != "m3u8")
            (getSystemService(DOWNLOAD_SERVICE) as DownloadManager).enqueue(
                DownloadManager.Request(Uri.parse(c.url)).addRequestHeader("User-Agent", UA)
                    .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                    .setDestinationInExternalFilesDir(this, Environment.DIRECTORY_MOVIES, name))
            toast("İndirme başladı")
        }.onFailure { toast("Bu yayın indirilemez") }
    }

    private fun askTmdb() = ask("TMDb API anahtarı (boş bırakılırsa kapalı)", listOf("API anahtarı"), listOf("tmdb"), "KAYDET") { v ->
        tmdbCache.clear()
        if (v[0] == "") toast("TMDb kapatıldı")
        else thread {
            val message = runCatching { tmdbGet(v[0], "configuration?language=tr-TR"); "TMDb anahtarı çalışıyor" }
                .getOrElse { if (it is SecurityException) "TMDb API anahtarı geçersiz" else "Kaydedildi, ancak TMDb'ye bağlanılamadı" }
            runOnUiThread { toast(message) }
        }
    }

    private fun ask(title: String, hints: List<String>, keys: List<String>, ok: String = "YÜKLE", done: (List<String>) -> Unit) {
        val box = column()
        val fields = hints.indices.map { i -> EditText(this).apply {
            hint = hints[i]
            setSingleLine()
            setText(prefs.getString(keys[i], ""))
            if (keys[i].endsWith("pass")) inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            box.addView(this)
        } }
        AlertDialog.Builder(this).setTitle(title).setView(box).setPositiveButton(ok) { _, _ ->
            val v = fields.map { it.text.toString().trim() }
            val e = prefs.edit()
            keys.indices.forEach { e.putString(keys[it], v[it]) }
            e.apply()
            done(v)
        }.setNegativeButton("İPTAL", null).show()
    }

    private fun base(page: String): String {
        var s = prefs.getString("server", "")!!.trimEnd('/')
        if (!s.startsWith("http")) s = "http://$s"
        fun enc(k: String) = URLEncoder.encode(prefs.getString(k, ""), "UTF-8")
        return "$s/$page?username=${enc("user")}&password=${enc("pass")}"
    }
    private fun api(action: String) = get(base("player_api.php") + "&action=$action")
    private fun link(type: String, id: String, ext: String) =
        base("x").substringBefore("/x?") + "/$type/${prefs.getString("user", "")}/${prefs.getString("pass", "")}/$id.$ext"

    private fun fromApi(): String {
        val out = StringBuilder("#EXTM3U\n")
        for ((type, cats, streams) in listOf(Triple("live", "get_live_categories", "get_live_streams"),
            Triple("movie", "get_vod_categories", "get_vod_streams"),
            Triple("series", "get_series_categories", "get_series"))) {
            val c = JSONArray(api(cats))
            val names = (0 until c.length()).associate {
                c.getJSONObject(it).optString("category_id") to c.getJSONObject(it).optString("category_name")
            }
            val s = JSONArray(api(streams))
            for (i in 0 until s.length()) {
                val o = s.getJSONObject(i)
                val url = when (type) {
                    "series" -> "series:" + o.optString("series_id")
                    "live" -> link(type, o.optString("stream_id"), "m3u8")
                    else -> link(type, o.optString("stream_id"), o.optString("container_extension", "mp4"))
                }
                val icon = o.optString("stream_icon").ifBlank { o.optString("cover") }.replace("\"", "")
                val tvg = o.optString("epg_channel_id").replace("\"", "").takeIf { it != "null" }.orEmpty()
                out.append("#EXTINF:-1 tvg-id=\"$tvg\" tvg-logo=\"$icon\" group-title=\"${names[o.optString("category_id")] ?: "DİĞER"}\",")
                    .append(o.optString("name")).append('\n').append(url).append('\n')
            }
        }
        return out.toString()
    }

    private fun fetchEpisodes(show: Ch, details: MutableMap<String, JSONObject>? = null,
                              plots: MutableMap<Int, String>? = null): List<Ch> {
        val address = base("player_api.php") + "&action=get_series_info&series_id=" + show.url.substringAfter(':')
        val data = JSONObject(runCatching { get(address, 10000, 20000) }.getOrElse { get(address, 10000, 30000) })
        data.optJSONArray("seasons")?.let { a ->
            for (i in 0 until a.length()) a.optJSONObject(i)?.let {
                plots?.put(it.optInt("season_number"), value(it, "overview"))
            }
        }
        val seasons: List<Pair<String, JSONArray>> = when (val raw = data.opt("episodes")) {
            is JSONObject -> raw.keys().asSequence().sortedBy { it.toIntOrNull() ?: 0 }
                .map { it to raw.getJSONArray(it) }.toList()
            is JSONArray -> (0 until raw.length()).mapNotNull { i -> raw.optJSONArray(i)?.let { list ->
                (list.optJSONObject(0)?.optString("season")?.ifEmpty { null } ?: "${i + 1}") to list } }
            else -> listOf()
        }
        val found = mutableListOf<Ch>()
        for ((season, a) in seasons) {
            for (i in 0 until a.length()) {
                val e = a.getJSONObject(i)
                val n = "${show.name} S${season}E${e.optString("episode_num")}"
                val url = link("series", e.optString("id"), e.optString("container_extension").ifBlank { "mp4" })
                e.optJSONObject("info")?.let { details?.put(url, it) }
                found.add(Ch(n, url, show.group, logo = show.logo, imdb = show.imdb))
            }
        }
        return found
    }

    // ---- İzlemeye devam et ----
    private val resume by lazy { runCatching {
        val a = JSONArray(prefs.getString("resume", "[]"))
        MutableList(a.length()) { i ->
            val o = a.getJSONObject(i)
            fun opt(k: String) = o.optString(k).ifEmpty { null }
            Watch(Ch(o.getString("n"), o.getString("u"), o.getString("g"), opt("a"), opt("r"), opt("l"), opt("i"), o.optDouble("o", 0.0)),
                o.getLong("p"), o.getLong("d"), o.optInt("pl"), o.optString("s"))
        }
    }.getOrElse { mutableListOf() } }

    private fun storeResume() {
        val a = JSONArray()
        for (w in resume) a.put(JSONObject().put("n", w.ch.name).put("u", w.ch.url).put("g", w.ch.group)
            .put("a", w.ch.ua ?: "").put("r", w.ch.ref ?: "").put("l", w.ch.logo ?: "").put("i", w.ch.imdb ?: "").put("o", w.ch.rating)
            .put("p", w.pos).put("d", w.dur).put("pl", w.list).put("s", w.show))
        prefs.edit().putString("resume", a.toString()).apply()
    }

    private fun unwatch(url: String?) {
        if (resume.removeAll { it.ch.url == url }) storeResume()
    }

    private fun track(url: String, pos: Long) {
        val c = queue.firstOrNull { it.url == url } ?: return
        if (kind(c) == 3) return
        val old = resume.firstOrNull { it.ch.url == url }
        val length = if (url == player.currentMediaItem?.mediaId && player.duration > 0) player.duration else old?.dur ?: 0L
        val show = series?.url?.takeIf { eps != null && it.startsWith("series:") } ?: old?.show ?: ""
        resume.removeAll { it.ch.url == url }
        if (pos > 10_000 && (length <= 0 || pos < length * 9 / 10)) resume.add(0, Watch(c, pos, length, active, show))
        while (resume.size > 100) resume.removeAt(resume.size - 1)
        storeResume()
    }

    private fun resumeItems() = resume.filter { it.list == active && kind(it.ch) == tab }.map { it.ch }

    // Bölümse dizinin diğer bölümleri de sıraya alınır; sonraki bölüme geçilebilsin.
    private fun openResume(c: Ch): Unit = askResume(c) { continueWith(c) }

    // Yarım kalmış film / bölüm seçilince oynatıcı açıldıktan sonra sorulur.
    private var askFor: String? = null

    private fun askResume(c: Ch, start: () -> Unit) {
        val half = kind(c) != 3 && prefs.getLong("pos:" + c.url, 0) > 10_000 &&
            c.url != player.currentMediaItem?.mediaId
        askFor = if (half) c.url else null
        start()
    }

    private fun resumeDialog(c: Ch) {
        val dialog = AlertDialog.Builder(this).setTitle(c.name)
            .setItems(arrayOf("Kaldığı Yerden Devam Et", "Baştan Başla")) { _, i ->
                if (i == 1) {
                    prefs.edit().remove("pos:" + c.url).apply()
                    player.seekTo(0)
                }
                player.play()
            }.setOnCancelListener { player.play() }.create()
        dialog.setCanceledOnTouchOutside(false)
        dialog.show()
    }

    private fun continueWith(c: Ch) {
        if (kind(c) != 2) return play(c, resumeItems())
        fun start(found: List<Ch>) {
            // Kayıtlı link elenen bir kopyaysa aynı bölümün yerine o konur.
            val wanted = episodeOf(c.name)
            var all = uniqueEpisodes(found)
            if (all.none { it.url == c.url }) all = all.map {
                val e = episodeOf(it.name)
                if (e?.season == wanted?.season && e?.number == wanted?.number) c else it
            }
            val here = all.firstOrNull { it.url == c.url }
            if (here == null) return play(c, listOf(c))
            allEps = all
            play(here, all)
        }
        val local = showOf[c.url]?.let { showEps[it] }
        val show = resume.firstOrNull { it.ch.url == c.url }?.show ?: ""
        if (local != null) start(local)
        else if (show == "") start(listOf(c))
        else background {
            val name = episodeOf(c.name)?.show ?: c.name
            val found = runCatching { fetchEpisodes(Ch(name, show, c.group, logo = c.logo)) }.getOrDefault(listOf())
            runOnUiThread { start(found) }
        }
    }

    // ---- Birden fazla liste ----
    private val active get() = prefs.getInt("profile", 0)
    private val favName get() = if (active == 0) "fav" else "fav_$active"
    private val recentName get() = if (active == 0) "recent" else "recent_$active"
    private fun listFile(id: Int = active) = if (id == 0) "liste.m3u" else "liste_$id.m3u"
    private fun metaFile(id: Int = active) = if (id == 0) "meta.txt" else "meta_$id.txt"
    private val connection = listOf("source", "m3u", "server", "user", "pass", "file")

    // Kayıtlı listeler; etkin olanın bilgileri her seferinde güncel ayarlardan alınır.
    private fun profiles(): MutableList<JSONObject> {
        val a = runCatching { JSONArray(prefs.getString("profiles", "[]")) }.getOrElse { JSONArray() }
        val out = MutableList(a.length()) { a.getJSONObject(it) }
        val current = out.firstOrNull { it.optInt("id") == active }
            ?: JSONObject().put("id", active).put("name", "Liste 1").also { out.add(it) }
        connection.forEach { current.put(it, prefs.getString(it, "")) }
        return out
    }

    private fun storeProfiles(items: List<JSONObject>) {
        val a = JSONArray()
        items.forEach { a.put(it) }
        prefs.edit().putString("profiles", a.toString()).apply()
    }

    private fun switchTo(id: Int) {
        if (updating || busy > 0) return toast("Önce süren yüklemenin bitmesini bekle")
        val items = profiles()
        storeProfiles(items)
        activate(items.firstOrNull { it.optInt("id") == id } ?: return)
    }

    private fun activate(target: JSONObject) {
        val e = prefs.edit().putInt("profile", target.optInt("id"))
        connection.forEach { val v = target.optString(it); if (v == "") e.remove(it) else e.putString(it, v) }
        e.apply()
        val file = File(filesDir, listFile())
        all = runCatching { load(file) }.getOrDefault(listOf())
        meta = mapOf()
        runCatching { readMeta() }
        group = null
        eps = null
        series = null
        search.setText("")
        render()
        refreshMeta()
        if (target.optString("source") != "file" &&
            (!file.exists() || System.currentTimeMillis() - file.lastModified() > 24 * 60 * 60 * 1000L))
            updateList(!file.exists())
        toast("Etkin liste: ${target.optString("name")}")
    }

    // Henüz bağlantısı ve listesi olmayan ilk kayıt varsa yeni liste onun yerine geçer.
    private fun newId(): Int {
        val current = profiles().first { it.optInt("id") == active }
        if (current.optString("m3u") == "" && current.optString("server") == "" &&
            !File(filesDir, listFile()).exists()) return active
        val id = maxOf(prefs.getInt("lastProfile", 0), profiles().maxOf { it.optInt("id") }) + 1
        prefs.edit().putInt("lastProfile", id).apply()
        return id
    }

    private fun addToList(p: JSONObject) {
        val items = profiles().filter { it.optInt("id") != p.optInt("id") }
        storeProfiles(items + p)
        activate(p)
    }

    private val rowColor get() = (if (light) 0xFFE4E4EA else 0xFF474955).toInt()

    // Aşağı / yukarı ok ve onay işareti: ince çizgi.
    private fun sign(vararg points: Float) = object : View(this) {
        private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = fg
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = dp(2).toFloat()
        }
        override fun onDraw(canvas: android.graphics.Canvas) {
            val path = android.graphics.Path()
            path.moveTo(points[0] * width, points[1] * height)
            for (i in 2 until points.size step 2) path.lineTo(points[i] * width, points[i + 1] * height)
            canvas.drawPath(path, paint)
        }
    }

    // Listenin adresi; adres içindeki kullanıcı adı ve şifre gizlenir.
    private fun address(p: JSONObject): String {
        val text = when (p.optString("source")) {
            "file" -> "Dosya: " + p.optString("file")
            "xtream" -> p.optString("server")
            else -> p.optString("m3u").ifEmpty { p.optString("server") }
        }
        return text.replace(Regex("(username|password|user|pass)=[^&]*"), "$1=***").ifEmpty { "Bağlantı yok" }
    }

    private fun fillRow(row: LinearLayout, p: JSONObject, color: Int, mark: View?) {
        row.removeAllViews()
        row.gravity = Gravity.CENTER_VERTICAL
        row.setPadding(dp(16), dp(10), dp(16), dp(10))
        row.background = pressable(color)
        val texts = column()
        val name = label(p.optString("name"), 16f, fg)
        val url = label(address(p), 12f, fg)
        for (v in listOf(name, url)) {
            v.setSingleLine()
            v.ellipsize = TextUtils.TruncateAt.END
            texts.addView(v)
        }
        url.setPadding(0, dp(4), 0, 0)
        row.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(mark ?: View(this), LinearLayout.LayoutParams(dp(24), dp(24)).apply { leftMargin = dp(12) })
    }

    private fun fillSelector() {
        val current = profiles().first { it.optInt("id") == active }
        val open = picker.visibility == View.VISIBLE
        val arrow = if (open) sign(0f, .65f, .5f, .3f, 1f, .65f) else sign(0f, .35f, .5f, .7f, 1f, .35f)
        fillRow(selector, current, if (open) card else rowColor, arrow)
        selector.remote()
        selector.setOnClickListener { if (picker.visibility == View.VISIBLE) closePicker() else openPicker() }
    }

    private fun openPicker() {
        val box = column()
        box.setOnClickListener { closePicker() }
        for (p in profiles()) {
            val id = p.optInt("id")
            val row = LinearLayout(this)
            fillRow(row, p, rowColor, if (id == active) sign(0f, .55f, .35f, .85f, 1f, .2f) else null)
            val remove = label("✕", 18f, dim)       // listeyi sil
            remove.gravity = Gravity.CENTER
            remove.background = pressable(rowColor)
            remove.setOnClickListener { closePicker(); confirmDelete(id, p.optString("name")) }
            remove.remote()
            row.remote()
            row.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            row.addView(remove, LinearLayout.LayoutParams(dp(44), dp(44)).apply { leftMargin = dp(8) })
            row.setOnClickListener { closePicker(); if (id != active) switchTo(id) }
            row.setOnLongClickListener { closePicker(); editProfile(p); true }
            box.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(1) })
        }
        picker.removeAllViews()
        picker.addView(box)
        picker.visibility = View.VISIBLE
        picker.scrollTo(0, 0)
        // Liste açıkken kumanda arkadaki içeriğe geçmesin.
        (grid.parent as ViewGroup).descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        box.getChildAt(0)?.requestFocus()
        box.translationY = -dp(40).toFloat()
        box.alpha = 0f
        box.animate().translationY(0f).alpha(1f).setDuration(200).start()
        fillSelector()
    }

    private fun closePicker() {
        picker.visibility = View.GONE
        (grid.parent as ViewGroup).descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        fillSelector()
        selector.requestFocus()
    }

    private fun showProfiles() {
        val items = profiles()
        storeProfiles(items)
        val names = items.map { (if (it.optInt("id") == active) "●  " else "○  ") + it.optString("name") } +
            listOf("+ Yeni M3U linki", "+ Yeni Xtream hesabı")
        AlertDialog.Builder(this).setTitle("Listelerim").setItems(names.toTypedArray()) { _, i ->
            when (i) {
                items.size -> addProfile(false)
                items.size + 1 -> addProfile(true)
                else -> editProfile(items[i])
            }
        }.show()
    }

    private fun editProfile(p: JSONObject) {
        val id = p.optInt("id")
        val file = p.optString("source") == "file"
        val choices = if (file) arrayOf("Bu listeye geç", "Adını değiştir", "Sil")
            else arrayOf("Bu listeye geç", "Adını değiştir", "Sil", "Bağlantıyı düzenle")
        AlertDialog.Builder(this).setTitle(p.optString("name"))
            .setItems(choices) { _, i ->
                when (i) {
                    0 -> if (id != active) switchTo(id)
                    1 -> {
                        prefs.edit().putString("new_name", p.optString("name")).apply()
                        ask("Liste adı", listOf("Ad"), listOf("new_name"), "KAYDET") { v ->
                            val items = profiles()
                            if (v[0] != "") items.firstOrNull { it.optInt("id") == id }?.put("name", v[0])
                            storeProfiles(items)
                            render()
                        }
                    }
                    2 -> confirmDelete(id, p.optString("name"))
                    else -> editConnection(p)
                }
            }.show()
    }

    private fun confirmDelete(id: Int, name: String) {
        AlertDialog.Builder(this).setMessage("\"$name\" silinsin mi?").setPositiveButton("SİL") { _, _ ->
            if (profiles().size < 2) return@setPositiveButton clearOnlyList()
            if (id == active) switchTo(profiles().first { it.optInt("id") != id }.optInt("id"))
            if (id != active) {
                storeProfiles(profiles().filter { it.optInt("id") != id })
                File(filesDir, listFile(id)).delete()
                File(filesDir, metaFile(id)).delete()
                if (resume.removeAll { it.list == id }) storeResume()
                prefs.edit().remove(if (id == 0) "fav" else "fav_$id").remove(if (id == 0) "recent" else "recent_$id").apply()
                render()
            }
        }.setNegativeButton("İPTAL", null).show()
    }

    // Tek kalan liste silinince uygulama boş haline döner.
    private fun clearOnlyList() {
        if (updating || busy > 0) return toast("Önce süren yüklemenin bitmesini bekle")
        val id = active
        File(filesDir, listFile(id)).delete()
        File(filesDir, metaFile(id)).delete()
        if (resume.removeAll { it.list == id }) storeResume()
        val e = prefs.edit().remove("profiles").remove(favName).remove(recentName)
        connection.forEach { e.remove(it) }
        e.apply()
        all = listOf()
        meta = mapOf()
        group = null
        eps = null
        series = null
        render()
        toast("Liste silindi")
    }

    private fun addProfile(xtream: Boolean) {
        if (updating || busy > 0) return toast("Önce süren yüklemenin bitmesini bekle")
        askConnection(if (xtream) "Yeni Xtream hesabı" else "Yeni M3U linki", xtream, JSONObject(), "EKLE") { p ->
            val id = newId()
            if (p.optString("name") == "") p.put("name", "Liste ${profiles().size + 1}")
            addToList(p.put("id", id))
        }
    }

    // Ad ve bağlantı bilgileri; düzenlerken eski değerler hazır gelir.
    private fun askConnection(title: String, xtream: Boolean, old: JSONObject, ok: String, done: (JSONObject) -> Unit) {
        val fields = if (xtream) listOf("name", "server", "user", "pass") else listOf("name", "m3u")
        val keys = fields.map { "new_$it" }
        val hints = if (xtream) listOf("Liste adı", "Sunucu (http://adres:port)", "Kullanıcı adı", "Şifre")
            else listOf("Liste adı", "http://...")
        prefs.edit().apply { fields.forEach { putString("new_$it", old.optString(it)) } }.apply()
        ask(title, hints, keys, ok) { v ->
            prefs.edit().apply { keys.forEach { remove(it) } }.apply()
            if (v.drop(1).any { it == "" }) return@ask toast("Boş alan bırakma")
            val p = JSONObject().put("source", if (xtream) "xtream" else "m3u")
            fields.forEachIndexed { i, k -> p.put(k, v[i]) }
            done(p)
        }
    }

    private fun editConnection(old: JSONObject) {
        if (updating || busy > 0) return toast("Önce süren yüklemenin bitmesini bekle")
        val xtream = old.optString("source") == "xtream" ||
            old.optString("m3u") == "" && old.optString("server") != ""
        askConnection("Listeyi düzenle", xtream, old, "KAYDET") { p ->
            val id = old.optInt("id")
            p.put("id", id)
            if (p.optString("name") == "") p.put("name", old.optString("name"))
            val changed = listOf("m3u", "server", "user", "pass").any { p.optString(it) != old.optString(it) }
            if (changed) File(filesDir, listFile(id)).delete()      // yeni adresten tekrar indirilir
            val items = profiles().map { if (it.optInt("id") == id) p else it }
            storeProfiles(items)
            if (id != active) return@askConnection
            if (changed) activate(p) else {
                connection.forEach { prefs.edit().putString(it, p.optString(it)).apply() }
                render()
            }
        }
    }

    // M3U dosyası da adı olan ayrı bir liste olarak eklenir.
    private fun addFile(uri: Uri, fileName: String) {
        prefs.edit().putString("new_name", fileName.substringBeforeLast('.')).apply()
        ask("M3U dosyasına isim ver", listOf("Liste adı"), listOf("new_name"), "EKLE") { v ->
            prefs.edit().remove("new_name").apply()
            if (updating || busy > 0) return@ask toast("Önce süren yüklemenin bitmesini bekle")
            val id = newId()
            busy++
            toast("Yükleniyor...")
            thread {
                val result = runCatching {
                    val text = contentResolver.openInputStream(uri)!!.bufferedReader().use { it.readText() }
                    require(parse(text).isNotEmpty())
                    File(filesDir, listFile(id)).writeText(text)
                }
                runOnUiThread {
                    busy--
                    if (result.isFailure) toast("Dosyada oynatılacak bağlantı bulunamadı")
                    else addToList(JSONObject().put("id", id).put("source", "file").put("file", fileName)
                        .put("name", v[0].ifEmpty { fileName }))
                }
            }
        }
    }

    private var busy = 0

    private fun background(job: () -> Unit) {
        toast("Yükleniyor...")
        busy++
        thread {
            val result = runCatching(job)
            runOnUiThread {
                busy--
                if (result.isFailure) toast("Yüklenemedi: sunucu ve bilgileri kontrol et")
            }
        }
    }

    // Kısaltılmış linkler (tinyurl vb.) için yönlendirmeler elle izlenir:
    // Android http -> https geçişini kendiliğinden izlemez.
    private fun get(url: String, connect: Int = 30000, read: Int = 180000): String {
        var address = url.trim()
        if (!address.contains("://")) address = "http://$address"
        repeat(10) {
            address = driveDirect(address)
            val c = URL(address).openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.setRequestProperty("User-Agent", UA)
            c.connectTimeout = connect
            c.readTimeout = read
            val code = c.responseCode
            if (code !in listOf(301, 302, 303, 307, 308))
                return c.inputStream.bufferedReader().use { it.readText() }
            val next = c.getHeaderField("Location") ?: throw java.io.IOException("Yönlendirme adresi yok")
            c.disconnect()
            address = URL(URL(address), next).toString()
        }
        throw java.io.IOException("Çok fazla yönlendirme")
    }

    // Google Drive paylaşım adresi, uyarı sayfası çıkmadan doğrudan indirme adresine çevrilir.
    private fun driveDirect(url: String): String {
        val u = Uri.parse(url)
        if (u.host != "drive.google.com") return url
        val id = Regex("/file/d/([^/?#]+)").find(url)?.groupValues?.get(1)
            ?: u.getQueryParameter("id") ?: return url
        val key = u.getQueryParameter("resourcekey")?.let { "&resourcekey=" + Uri.encode(it) } ?: ""
        return "https://drive.usercontent.google.com/download?id=${Uri.encode(id)}&export=download&confirm=t$key"
    }

    private fun apply(text: String, notify: Boolean = true, keep: Boolean = false) {
        // Liste yerine web sayfası gelirse (giriş / hata sayfası) kaydedilmez.
        require(!text.trimStart('\uFEFF', ' ', '\r', '\n', '\t').startsWith("<")) { "Liste yerine web sayfası geldi" }
        val found = parse(text)
        require(found.isNotEmpty()) { "Listede kanal yok" }
        val file = File(filesDir, listFile())
        file.writeText(text)
        writeCache(file, found)
        runOnUiThread {
            all = found
            if (!keep) { group = null; eps = null }
            render()
            if (notify) toast("Yüklendi: ${found.size}")
            refreshMeta()
        }
    }

    // Çözümlenmiş liste saklanır; liste veya çözümleme kuralları değişmedikçe açılışta yeniden çözümlenmez.
    // cacheDir değil filesDir: TV'de yer azalınca Android önbelleği kendiliğinden siler.
    private fun cacheOf(file: File) = File(filesDir, file.name + ".bin")

    // Sondaki sayı, kayıt biçimi veya çözümleme kuralları değiştiğinde artırılır.
    private fun stampOf(file: File) = "${file.length()}:${file.lastModified()}:kural-4"

    private fun load(file: File): List<Ch> {
        runCatching { return readList(cacheOf(file), stampOf(file)) }
        val found = parse(file.readText())
        writeCache(file, found)
        return found
    }

    private fun writeCache(file: File, found: List<Ch>) {
        val cache = cacheOf(file)
        runCatching { writeList(cache, stampOf(file), found) }.onFailure { cache.delete() }
    }

    private fun parse(text: String): List<Ch> {
        val out = ArrayList<Ch>()
        var name = ""
        var grp = "GENEL"
        var ua: String? = null
        var ref: String? = null
        var logo: String? = null
        var imdb: String? = null
        var sub: String? = null      // dışarıdan eklenen altyazı adresi
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.startsWith("#EXTINF")) {
                sub = null
                grp = attribute(line, "group-title=\"") ?: "GENEL"
                logo = attribute(line, "tvg-logo=\"")
                imdb = attribute(line, "imdb-id=\"")
                    ?.takeIf { it.length > 2 && it.startsWith("tt") && it.drop(2).all(Char::isDigit) }
                name = line.substring(line.indexOf(',', maxOf(0, line.lastIndexOf('"'))) + 1).trim()
            } else if (line.startsWith("#EXTVLCOPT:sub-file=")) {
                // Her satır bir altyazıdır; adresler alt alta birleştirilerek saklanır.
                val found = line.substringAfter('=').trim()
                if (found.startsWith("http")) sub = listOfNotNull(sub, found).joinToString("\n")
            } else if (line.startsWith("#EXTVLCOPT:http-user-agent=")) {
                ua = line.substringAfter('=')
            } else if (line.startsWith("#EXTVLCOPT:http-referrer=")) {
                ref = line.substringAfter('=')
            } else if (line.isNotEmpty() && !line.startsWith("#")) {
                // Satırda imdb-id yoksa adresin içindeki kod kullanılır.
                if (imdb == null && mayHaveImdb(line)) imdb = imdbInUrl.find(line)?.value
                var entry = Ch(name.ifBlank { "KANAL" }, line, grp, ua, ref, logo, imdb, sub = sub)
                // Yalnız filmlerin adı sadeleştirilir; canlı yayın ve bölümler olduğu gibi kalır.
                if (kind(entry) == 1) {
                    val (clean, rating) = filmName(entry.name)
                    // Bölüm denetimi yavaş olduğu için yalnız ad gerçekten değişecekse yapılır.
                    if ((clean != entry.name || rating > 0) && episodeOf(entry.name) == null)
                        entry = entry.copy(name = clean, rating = rating)
                }
                out.add(entry)
                logo = null
                imdb = null
                ua = null
                ref = null
                sub = null
                name = ""
                grp = "GENEL"
            }
        }
        return out
    }

    private fun pickFile() = runCatching { startActivityForResult(
        Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), 1) }
        .onFailure { toast("Bu cihazda dosya seçici yok") }.let { }

    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        val uri = data?.data ?: return
        var name = "Video"
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) name = it.getString(0) }
        val type = contentResolver.getType(uri) ?: ""
        if (name.lowercase().endsWith(".m3u") || name.lowercase().endsWith(".m3u8") || type.contains("mpegurl")) {
            addFile(uri, name)
            return
        }
        runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        prefs.edit().putStringSet("local", set("local") + "$name\n$uri").apply()
        render()
        play(Ch(name, uri.toString(), LOCAL), locals())
    }

    // Videodan tamamen çıkar; ekran dönüşü kilitli olsa da çalışır.
    private fun closePlayer() {
        if (full) fullscreen(false)
        goBack()
    }

    // Kilitliyken ekran o anki yönünde kalır; telefon çevrilse de dönmez.
    private fun toggleRotationLock() {
        rotationLocked = !rotationLocked
        if (rotationLocked) requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LOCKED else fullscreen(true)
        layoutControls()
        showHint(if (rotationLocked) "Döndürme kilitlendi" else "Döndürme açıldı")
    }

    private fun fullscreen(on: Boolean) {
        // Otomatik döndür kapalıyken ekran sabit kalır, açıkken telefonu izler.
        val auto = Settings.System.getInt(contentResolver, Settings.System.ACCELEROMETER_ROTATION, 0) == 1
        if (tv) return setFull(true)
        requestedOrientation = if (on) { if (auto) 6 else 0 } else { if (auto) 1 else -1 }
        setFull(on)
    }

    @Suppress("DEPRECATION")
    private fun setFull(on: Boolean) {
        full = on
        if (!on) rotationLocked = false
        (view.parent as View).setBackgroundColor(if (on) 0xFF000000.toInt() else 0)
        window.setBackgroundDrawable(ColorDrawable(if (on) 0xFF000000.toInt() else bg))
        view.post { applyScale() }
        overscan(on)
        header.visibility = if (on) View.GONE else View.VISIBLE
        panel.visibility = if (on) View.GONE else View.VISIBLE
        immersive()
        fit()
        view.layoutParams.height = if (on) -1 else
            minOf(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels) * 9 / 16
        view.requestLayout()
        layoutControls()
        if (!on) closeSheet()
        if (!on) setBrightness(-1f)     // telefonun kendi parlaklığı
    }

    // Her ekranda tam ekran: saat çubuğu ve gezinme tuşları gizli, çentik tarafı kullanılır.
    @Suppress("DEPRECATION")
    private fun immersive() {
        if (Build.VERSION.SDK_INT >= 28) window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        // Telefonda (video tam ekran değilken) alt çubuk hep görünür ve saydamdır.
        if (phone && !full) {
            window.navigationBarColor = 0x33000000
            if (Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = false
            window.decorView.systemUiVisibility = 0x1704 or (if (light) 0x10 else 0)
        } else window.decorView.systemUiVisibility = 0x1706
    }

    private val phone get() = !tv && resources.configuration.smallestScreenWidthDp < 600

    // İletişim kutusu veya klavye kapanınca çubuklar yeniden gizlenir.
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) immersive()
    }

    // Yazılar ve düğmeler kameranın altında kalmaz; video tam ekranda boşluk bırakılmaz.
    private fun fit() {
        if (tv) return
        val insets = window.decorView.rootWindowInsets
        val cut = if (Build.VERSION.SDK_INT >= 28) insets?.displayCutout else null
        // Telefonda yazılar ve kutular alt çubuğun altında kalmaz (yatayda çubuk yandadır).
        val nav = if (phone && !full) insets else null
        val l = maxOf(cut?.safeInsetLeft ?: 0, nav?.stableInsetLeft ?: 0)
        val t = cut?.safeInsetTop ?: 0
        val r = maxOf(cut?.safeInsetRight ?: 0, nav?.stableInsetRight ?: 0)
        val b = maxOf(cut?.safeInsetBottom ?: 0, nav?.stableInsetBottom ?: 0)
        val root = panel.parent as View
        if (full) root.setPadding(0, 0, 0, 0) else root.setPadding(l, t, r, b)
        detailBox?.setPadding(l, t, r, b)
    }

    // Bazı televizyonlar kenarları keser.
    private fun overscan(video: Boolean) {
        if (!tv) return
        val x = if (video) 0 else dp(24)
        val y = if (video) 0 else dp(12)
        (panel.parent as View).setPadding(x, y, x, y)
    }

    override fun onConfigurationChanged(c: Configuration) {
        super.onConfigurationChanged(c)
        seasonPopup?.dismiss()
        val turned = c.orientation != lastSide
        lastSide = c.orientation
        if (view.visibility == View.VISIBLE) setFull(if (turned) c.orientation == Configuration.ORIENTATION_LANDSCAPE else full)
        else {
            render()
            if (detailBox?.visibility == View.VISIBLE) drawDetail()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            detailBox?.visibility == View.VISIBLE -> leaveDetail()
            sheet != null -> closeSheet()
            picker.visibility == View.VISIBLE -> closePicker()
            tv && view.visibility == View.VISIBLE && controls.visibility == View.VISIBLE ->
                controls.visibility = View.GONE
            full && !tv -> if (resources.configuration.smallestScreenWidthDp >= 600) closePlayer()
                else fullscreen(false)
            view.visibility == View.VISIBLE || eps != null || group != null || search.visibility == View.VISIBLE || search.text.isNotEmpty() -> goBack()
            else -> AlertDialog.Builder(this).setMessage("Uygulamadan çıkılsın mı?")
                .setPositiveButton("Evet") { _, _ -> finish() }
                .setNegativeButton("Hayır", null)
                .show().let { }
        }
    }

    override fun onStop() {
        super.onStop()
        save(player.currentMediaItem, player.currentPosition)
        val playing = player.playWhenReady && player.currentMediaItem != null &&
            (player.playbackState == Player.STATE_READY || player.playbackState == Player.STATE_BUFFERING)
        if (caster.relaying) startBackground()      // TV'ye aktarım sürsün
        else if (tv || !backgroundPlay || !playing || isFinishing || !startBackground()) player.pause()
    }

    override fun onStart() {
        super.onStart()
        stopService(Intent(this, PlaybackService::class.java))
    }

    private val backgroundPlay get() = prefs.getBoolean("background", true)

    // Bildirim gösteren servis, Android'in uygulamayı arka planda durdurmasını önler.
    private fun startBackground(): Boolean {
        PlaybackService.onStopRequest = {
            if (caster.relaying) caster.end()
            else {
                save(player.currentMediaItem, player.currentPosition)
                player.pause()
            }
        }
        val title = queue.firstOrNull { it.url == player.currentMediaItem?.mediaId }?.name ?: "Oynatılıyor"
        val intent = Intent(this, PlaybackService::class.java).putExtra("title", title)
        return runCatching {
            if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
        }.isSuccess
    }

    override fun onDestroy() {
        stopService(Intent(this, PlaybackService::class.java))
        PlaybackService.onStopRequest = null
        caster.stopRelay()
        controls.removeCallbacks(tick)
        view.removeCallbacks(barScan)
        player.release()
        pool.shutdownNow()
        thumbPool.shutdownNow()
        turns.disable()
        super.onDestroy()
    }
}
