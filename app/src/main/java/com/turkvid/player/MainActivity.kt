package com.turkvid.player

import android.app.*
import android.content.*
import android.content.ClipboardManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.util.LruCache
import java.util.concurrent.Executors
import android.net.Uri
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
import kotlin.concurrent.thread

data class Ch(val name: String, val url: String, val group: String, val ua: String? = null, val ref: String? = null, val logo: String? = null)

const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"
const val LOCAL = "YEREL DOSYALAR"
const val ALL = "Tümü"
const val RECENT = "Son izlenen"
const val FAVS = "★ FAVORİLER"

class MainActivity : Activity() {
    companion object { private var pending: Pair<List<Ch>, Ch>? = null }   // tema değişince oynatmayı sürdür
    private val images = object : LruCache<String, Bitmap>(32 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val pool = Executors.newFixedThreadPool(4)
    private val loading = HashSet<String>()
    private lateinit var player: ExoPlayer
    private lateinit var view: PlayerView
    private lateinit var panel: LinearLayout
    private lateinit var search: EditText
    private lateinit var count: TextView
    private lateinit var now: TextView
    private lateinit var audioButton: TextView
    private lateinit var list: BaseAdapter
    private lateinit var grid: GridView
    private lateinit var header: LinearLayout
    private lateinit var tabs: LinearLayout
    private lateinit var title: TextView
    private lateinit var back: TextView
    private var eps: List<Ch>? = null
    private val prefs by lazy { getSharedPreferences("turkvid", MODE_PRIVATE) }
    private var all = listOf<Ch>()
    private var rows = listOf<Ch?>()          // null: geri satırı; url boş: kategori
    private var group: String? = null
    private var tab = 3
    private var queue = listOf<Ch>()
    private var full = false
    @Volatile private var headers = mapOf("User-Agent" to UA)
    private val tried = HashMap<String, MutableSet<String>>()

    override fun onCreate(state: Bundle?) {
        setTheme(if (prefs.getBoolean("light", false)) android.R.style.Theme_Material_Light_NoActionBar
            else android.R.style.Theme_Material_NoActionBar)
        super.onCreate(state)
        val web = DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(true)
        val http = ResolvingDataSource.Factory(web) { it.withAdditionalHeaders(headers) }
        player = ExoPlayer.Builder(this)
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
                useHeaders(item?.mediaId)
                showPlaying(item?.mediaId)
                val pos = prefs.getLong("pos:" + item?.mediaId, 0)
                if (pos > 0) player.seekTo(pos)
            }
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_ENDED) {
                    val url = player.currentMediaItem?.mediaId
                    seen(url, true)
                    prefs.edit().remove("pos:$url").apply()
                }
            }
            override fun onTracksChanged(tracks: Tracks) {
                audioButton.alpha = if (audioTracks().size > 1) 1f else 0.4f
            }
            override fun onPlayerError(error: PlaybackException) = retry(error)
        })

        view = PlayerView(this)
        view.player = player
        view.setShowSubtitleButton(true)      // ses izi: oynatıcıdaki dişli menüsü
        view.keepScreenOn = true
        // "SES" düğmesi: oynatıcı çubuğunda altyazı (CC) düğmesinin yanında
        audioButton = TextView(this)
        audioButton.text = "SES"
        audioButton.textSize = 14f
        audioButton.setTypeface(null, 1)
        audioButton.setTextColor(-1)
        audioButton.gravity = Gravity.CENTER
        audioButton.alpha = 0.4f
        audioButton.setOnClickListener { if (audioTracks().isNotEmpty()) chooseAudio() }
        val cc = view.findViewById<View>(androidx.media3.ui.R.id.exo_subtitle)
        val controls = cc.parent as ViewGroup
        val size = (48 * resources.displayMetrics.density).toInt()
        controls.addView(audioButton, controls.indexOfChild(cc), LinearLayout.LayoutParams(size, size))
        view.setFullscreenButtonClickListener { fullscreen(it) }

        val root = column()
        root.setBackgroundColor(bg)
        header = LinearLayout(this)
        header.gravity = Gravity.CENTER_VERTICAL
        back = icon("←") { goBack() }
        title = label("", 22f, fg)
        title.setSingleLine()
        title.setPadding(dp(16), 0, 0, 0)
        header.addView(back)
        header.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(icon("🔍") {
            val open = search.visibility != View.VISIBLE
            search.visibility = if (open) View.VISIBLE else View.GONE
            if (!open) search.setText("") else search.requestFocus()
        })
        header.addView(icon("⚙") { settings() })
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
        tabs = LinearLayout(this)
        panel.addView(tabs)
        count = label("", 14f, dim)
        count.gravity = Gravity.CENTER
        panel.addView(count)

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
        panel.addView(grid, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)

        runCatching { all = parse(File(filesDir, "liste.m3u").readText()) }
        render()
        pending?.let { (q, c) -> pending = null; play(c, q) }
    }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private val light get() = prefs.getBoolean("light", false)
    private val bg get() = (if (light) 0xFFF2F2F5 else 0xFF1E1E26).toInt()
    private val card get() = (if (light) 0xFFFFFFFF else 0xFF33333C).toInt()
    private val fg get() = (if (light) 0xFF17171C else 0xFFFFFFFF).toInt()
    private val dim = 0xFF8E8E96.toInt()
    private val accent get() = (if (light) 0xFF9A7B00 else 0xFFFFEB3B).toInt()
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
    }

    private fun settings() {
        val names = arrayOf("M3U linki", "Xtream girişi", "Dosya aç", "Açık / koyu tema")
        AlertDialog.Builder(this).setTitle("Ayarlar").setItems(names) { _, i ->
            when (i) { 0 -> askM3u(); 1 -> askXtream(); 2 -> pickFile(); else -> toggleTheme() }
        }.show()
    }

    // Kategori kutusu, kanal/bölüm satırı veya afiş.
    private fun cell(c: Ch): View {
        val on = c.url != "" && c.url == player.currentMediaItem?.mediaId
        val box = LinearLayout(this)
        box.setBackgroundColor(card)
        box.gravity = Gravity.CENTER_VERTICAL
        box.setPadding(dp(12), dp(8), dp(12), dp(8))
        var height = 76
        val mark = if (on) "▶ " else if (c.url in set("seen")) "✓ " else ""
        if (c.url == "") {
            val name = label(c.name, 16f, if (c.group == FAVS) accent else fg)
            name.maxLines = 2
            box.addView(name, LinearLayout.LayoutParams(0, -2, 1f))
            box.addView(label(c.logo ?: "", 12f, dim))
        } else if (eps == null && tab != 3) {
            height = 280
            box.orientation = LinearLayout.VERTICAL
            val pic = ImageView(this)
            pic.scaleType = ImageView.ScaleType.CENTER_CROP
            poster(pic, c.logo)
            box.addView(pic, LinearLayout.LayoutParams(-1, 0, 1f))
            val name = label(mark + c.name, 14f, if (on) accent else fg)
            name.gravity = Gravity.CENTER
            name.setLines(2)
            box.addView(name, LinearLayout.LayoutParams(-1, -2))
        } else {
            val ep = if (eps != null) Regex("S(\\d+)E(\\d+)$").find(c.name) else null
            if (ep == null) {
                val pic = ImageView(this)
                poster(pic, c.logo)
                box.addView(pic, LinearLayout.LayoutParams(dp(60), dp(60)))
            }
            val texts = column()
            texts.setPadding(dp(14), 0, 0, 0)
            texts.addView(label(mark + (ep?.let { "Bölüm " + it.groupValues[2] } ?: c.name), 16f, if (on) accent else fg))
            val sub = ep?.let { "Sezon " + it.groupValues[1] } ?: c.group
            texts.addView(label(if (on) "Şimdi oynatılıyor / $sub" else sub, 12f, if (on) accent else dim))
            box.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
        }
        box.layoutParams = AbsListView.LayoutParams(-1, dp(height))
        return box
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
    private fun set(key: String) = prefs.getStringSet(key, emptySet())!!

    private fun kind(c: Ch): Int {
        val g = c.group.uppercase()
        return when {
            c.url.contains("/live/") || g.contains("CANLI") -> 3
            c.url.contains("/series/") || c.url.startsWith("series:") ||
                Regex("S\\d+ ?E\\d+", RegexOption.IGNORE_CASE).containsMatchIn(c.name) -> 2
            else -> 1
        }
    }

    private fun locals() = set("local").map {
        val p = it.split("\n")
        Ch(p[0], p[1], LOCAL)
    }

    private fun setTab(t: Int) { tab = t; group = null; eps = null; render() }

    private fun recent() = prefs.getString("recent", "")!!.split("\n").filter { it != "" }

    private fun render() {
        val q = search.text.toString().trim().lowercase()
        val items = (all + locals()).filter { kind(it) == tab }
        val fav = set("fav")
        val seasons = eps
        val home = group == null && q == ""
        rows = when {
            seasons != null -> seasons.filter { it.name.lowercase().contains(q) }
            q != "" -> items.filter { it.name.lowercase().contains(q) }
            home -> {
                fun tile(name: String, n: Int?) = Ch(name, "", name, logo = n?.toString())
                listOf(tile(ALL, items.size), tile(RECENT, null), tile(FAVS, items.count { it.url in fav })) +
                    items.groupingBy { it.group }.eachCount().map { tile(it.key, it.value) }
            }
            group == ALL -> items
            group == RECENT -> { val byUrl = items.associateBy { it.url }; recent().mapNotNull { byUrl[it] } }
            group == FAVS -> items.filter { it.url in fav }
            else -> items.filter { it.group == group }
        }
        grid.numColumns = if (seasons == null && (home || tab != 3)) 2 else 1
        title.text = if (home) "TURKVID" else if (seasons != null) seasons.firstOrNull()?.name?.substringBeforeLast(" S") else group ?: "Arama"
        back.visibility = if (home && view.visibility != View.VISIBLE) View.GONE else View.VISIBLE
        tabs.visibility = if (home && view.visibility != View.VISIBLE) View.VISIBLE else View.GONE
        tabs.removeAllViews()
        for ((name, t) in listOf("Kanallar" to 3, "Filmler" to 1, "Diziler" to 2)) {
            val v = label(name, 16f, if (t == tab) accent else dim)
            v.gravity = Gravity.CENTER
            if (t == tab) v.setBackgroundColor(card)
            v.setOnClickListener { setTab(t) }
            tabs.addView(v, LinearLayout.LayoutParams(0, dp(56), 1f))
        }
        count.text = if (rows.isNotEmpty()) "" else if (all.isEmpty()) "⚙ simgesinden bir liste ekle" else "Burada henüz bir şey yok"
        count.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
        list.notifyDataSetChanged()
    }

    private fun tap(c: Ch?) {
        when {
            c == null -> return
            c.url == "" -> { group = c.group; render(); grid.setSelection(0) }
            c.url.startsWith("series:") -> episodes(c)
            else -> play(c, rows.filterNotNull().filter { it.url != "" && !it.url.startsWith("series:") })
        }
    }

    // Geri: önce oynatıcı, sonra bölümler, arama ve kategori kapanır.
    private fun goBack() {
        if (view.visibility == View.VISIBLE) {
            save(player.currentMediaItem, player.currentPosition)
            player.stop()
            player.clearMediaItems()
            view.visibility = View.GONE
            now.visibility = View.GONE
        } else if (eps != null) eps = null
        else if (search.text.isNotEmpty()) search.setText("")
        else group = null
        render()
    }

    private fun showPlaying(url: String?) {
        val name = queue.firstOrNull { it.url == url }?.name ?: return
        now.text = "▶  $name"
        now.visibility = View.VISIBLE
        list.notifyDataSetChanged()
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
        recreate()
    }

    // Afiş: arka planda indirilir, küçültülüp bellekte tutulur.
    private fun poster(v: ImageView, url: String?) {
        v.setBackgroundColor(0x33888888)
        if (url == null || !url.startsWith("http")) return
        images.get(url)?.let { v.setImageBitmap(it); return }
        if (!loading.add(url)) return
        val w = dp(180)
        pool.execute {
            val loaded = runCatching {
                val c = URL(url).openConnection() as HttpURLConnection
                c.setRequestProperty("User-Agent", UA)
                c.connectTimeout = 10000
                c.readTimeout = 10000
                val bytes = c.inputStream.use { it.readBytes() }
                val o = BitmapFactory.Options()
                o.inJustDecodeBounds = true
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
                o.inSampleSize = maxOf(1, o.outWidth / w)
                o.inJustDecodeBounds = false
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
            }.getOrNull()
            if (loaded != null) runOnUiThread {
                images.put(url, loaded)
                loading.remove(url)
                list.notifyDataSetChanged()
            }
        }
    }

    private fun useHeaders(url: String?) {
        val c = queue.firstOrNull { it.url == url } ?: return
        val u = Uri.parse(c.url)
        headers = mapOf("User-Agent" to (c.ua ?: UA), "Referer" to (c.ref ?: "${u.scheme}://${u.authority}/"))
    }

    // Uzantısı bilinen dosya olmayan internet linkleri önce HLS olarak açılır.
    private fun media(url: String): MediaItem {
        val b = MediaItem.Builder().setUri(url).setMediaId(url)
        val ext = (Uri.parse(url).lastPathSegment ?: "").substringAfterLast('.', "").lowercase()
        val file = ext in listOf("mp4", "mkv", "avi", "ts", "mov", "webm", "flv", "mpg", "mp3", "m4v")
        if (url.startsWith("http") && !file) b.setMimeType(MimeTypes.APPLICATION_M3U8)
        return b.build()
    }

    // Açılmazsa diğer türle (HLS / düz akış) kaynağı baştan kurup dener.
    private fun retry(error: PlaybackException) {
        val item = player.currentMediaItem ?: return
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
            player.play()
        } else {
            val http = (error.cause as? HttpDataSource.InvalidResponseCodeException)?.responseCode
            diagnose(item.mediaId, if (http != null) "HTTP $http" else error.errorCodeName)
        }
    }

    // Sunucunun gerçekte ne gönderdiğini göster (kullanıcı adı ve şifre gizlenir).
    private fun diagnose(url: String, error: String) {
        val sent = headers
        thread {
            var info = runCatching {
                var next = URL(url)
                var c: HttpURLConnection
                var code: Int
                var hops = 0
                while (true) {
                    c = next.openConnection() as HttpURLConnection
                    sent.forEach { c.setRequestProperty(it.key, it.value) }
                    c.connectTimeout = 15000
                    c.readTimeout = 15000
                    code = c.responseCode
                    val to = c.getHeaderField("Location")
                    if (code !in 300..399 || to == null || hops++ >= 5) break
                    next = URL(next, to)
                }
                val buf = ByteArray(200)
                val stream = if (code < 400) c.inputStream else c.errorStream
                val n = stream?.use { it.read(buf) } ?: 0
                "HTTP $code\nTür: ${c.contentType}\nSon adres: ${c.url}\n\nİlk veri:\n" +
                    String(buf, 0, maxOf(0, n), Charsets.ISO_8859_1)
            }.getOrElse { "Bağlantı kurulamadı: ${it.javaClass.simpleName} ${it.message}" }
            for (key in listOf("user", "pass")) {
                val secret = prefs.getString(key, "")!!
                if (secret != "") info = info.replace("/$secret/", "/***/").replace("=$secret", "=***")
            }
            runOnUiThread {
                if (!isFinishing) AlertDialog.Builder(this).setTitle("Oynatılamadı")
                    .setMessage("$error\n\n$info").setPositiveButton("TAMAM", null).show()
            }
        }
    }

    private fun play(c: Ch, from: List<Ch>) {
        save(player.currentMediaItem, player.currentPosition)
        val i = from.indexOf(c)
        queue = from.subList(maxOf(0, i - 100), minOf(from.size, i + 100))
        tried.clear()
        useHeaders(c.url)
        val items = queue.map { media(it.url) }
        player.setMediaItems(items, queue.indexOf(c), prefs.getLong("pos:" + c.url, 0))
        player.prepare()
        player.play()
        view.visibility = View.VISIBLE
        now.text = "▶  ${c.name}"
        now.visibility = View.VISIBLE
        prefs.edit().putString("recent", (listOf(c.url) + (recent() - c.url)).take(50).joinToString("\n")).apply()
        render()
    }

    private fun save(item: MediaItem?, pos: Long) {
        val url = item?.mediaId ?: return
        if (item.mediaId == player.currentMediaItem?.mediaId) {
            if (player.playbackState == Player.STATE_ENDED) return
            if (player.duration > 0 && pos > player.duration * 9 / 10 && !player.isCurrentMediaItemLive) seen(url, true)
        }
        if (!url.contains("/live/")) prefs.edit().putLong("pos:$url", pos).apply()
    }

    private fun menu(c: Ch) {
        val fav = set("fav")
        val watched = c.url in set("seen")
        val names = arrayOf(if (c.url in fav) "Favoriden çıkar" else "Favoriye ekle", "Linki kopyala", "İndir",
            if (watched) "İzlendi işaretini kaldır" else "İzlendi işaretle")
        AlertDialog.Builder(this).setTitle(c.name).setItems(names) { _, i ->
            when (i) {
                0 -> { prefs.edit().putStringSet("fav", if (c.url in fav) fav - c.url else fav + c.url).apply(); render() }
                1 -> (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager)
                    .setPrimaryClip(ClipData.newPlainText("link", c.url))
                3 -> seen(c.url, !watched)
                else -> runCatching {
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
        }.show()
    }

    private fun ask(title: String, hints: List<String>, keys: List<String>, done: (List<String>) -> Unit) {
        val box = column()
        val fields = hints.indices.map { i -> EditText(this).apply {
            hint = hints[i]
            setSingleLine()
            setText(prefs.getString(keys[i], ""))
            if (keys[i] == "pass") inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            box.addView(this)
        } }
        AlertDialog.Builder(this).setTitle(title).setView(box).setPositiveButton("YÜKLE") { _, _ ->
            val v = fields.map { it.text.toString().trim() }
            val e = prefs.edit()
            keys.indices.forEach { e.putString(keys[it], v[it]) }
            e.apply()
            done(v)
        }.setNegativeButton("İPTAL", null).show()
    }

    private fun askM3u() = ask("M3U linki", listOf("http://..."), listOf("m3u")) { v ->
        background { apply(get(v[0])) }
    }

    private fun askXtream() = ask("Xtream Giriş", listOf("Sunucu (http://adres:port)", "Kullanıcı adı", "Şifre"),
        listOf("server", "user", "pass")) {
        background {
            val text = runCatching { get(base("get.php") + "&type=m3u_plus") }.getOrDefault("")
            apply(if (text.contains("#EXTINF")) text else fromApi())
        }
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
                out.append("#EXTINF:-1 tvg-logo=\"$icon\" group-title=\"${names[o.optString("category_id")] ?: "DİĞER"}\",")
                    .append(o.optString("name")).append('\n').append(url).append('\n')
            }
        }
        return out.toString()
    }

    private fun episodes(show: Ch) = background {
        val eps = JSONObject(api("get_series_info&series_id=" + show.url.substringAfter(':'))).getJSONObject("episodes")
        val found = mutableListOf<Ch>()
        for (season in eps.keys().asSequence().sortedBy { it.toIntOrNull() ?: 0 }) {
            val a = eps.getJSONArray(season)
            for (i in 0 until a.length()) {
                val e = a.getJSONObject(i)
                val n = "${show.name} S${season}E${e.optString("episode_num")}"
                found.add(Ch(n, link("series", e.optString("id"), e.optString("container_extension", "mp4")), show.group, logo = show.logo))
            }
        }
        runOnUiThread {
            val seasons = found.groupBy { it.name.substringAfterLast(" S").substringBefore("E") }
            val names = seasons.map { "Sezon ${it.key}  (${it.value.size})" }.toTypedArray()
            AlertDialog.Builder(this).setTitle(show.name)
                .setItems(names) { _, i -> this@MainActivity.eps = seasons.values.elementAt(i); render(); grid.setSelection(0) }.show()
        }
    }

    private fun background(job: () -> Unit) {
        toast("Yükleniyor...")
        thread { runCatching(job).onFailure { runOnUiThread { toast("Yüklenemedi: sunucu ve bilgileri kontrol et") } } }
    }

    private fun get(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.setRequestProperty("User-Agent", UA)
        c.connectTimeout = 30000
        c.readTimeout = 180000
        return c.inputStream.bufferedReader().use { it.readText() }
    }

    private fun apply(text: String) {
        val found = parse(text)
        require(found.isNotEmpty())
        File(filesDir, "liste.m3u").writeText(text)
        runOnUiThread { all = found; group = null; eps = null; render(); toast("Yüklendi: ${found.size}") }
    }

    private fun parse(text: String): List<Ch> {
        val out = ArrayList<Ch>()
        var name = ""
        var grp = "GENEL"
        var ua: String? = null
        var ref: String? = null
        var logo: String? = null
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.startsWith("#EXTINF")) {
                grp = Regex("group-title=\"([^\"]*)\"").find(line)?.groupValues?.get(1)?.ifBlank { null } ?: "GENEL"
                logo = Regex("tvg-logo=\"([^\"]*)\"").find(line)?.groupValues?.get(1)?.ifBlank { null }
                name = line.substring(line.indexOf(',', maxOf(0, line.lastIndexOf('"'))) + 1).trim()
            } else if (line.startsWith("#EXTVLCOPT:http-user-agent=")) {
                ua = line.substringAfter('=')
            } else if (line.startsWith("#EXTVLCOPT:http-referrer=")) {
                ref = line.substringAfter('=')
            } else if (line.isNotEmpty() && !line.startsWith("#")) {
                out.add(Ch(name.ifBlank { "KANAL" }, line, grp, ua, ref, logo))
                logo = null
                ua = null
                ref = null
                name = ""
                grp = "GENEL"
            }
        }
        return out
    }

    private fun pickFile() = startActivityForResult(
        Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), 1)

    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        val uri = data?.data ?: return
        var name = "Video"
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) name = it.getString(0) }
        val type = contentResolver.getType(uri) ?: ""
        if (name.lowercase().endsWith(".m3u") || name.lowercase().endsWith(".m3u8") || type.contains("mpegurl")) {
            background { apply(contentResolver.openInputStream(uri)!!.bufferedReader().use { it.readText() }) }
            return
        }
        runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        prefs.edit().putStringSet("local", set("local") + "$name\n$uri").apply()
        render()
        play(Ch(name, uri.toString(), LOCAL), locals())
    }

    @Suppress("DEPRECATION")
    private fun fullscreen(on: Boolean) {
        full = on
        requestedOrientation = if (on) 6 else -1     // 6: yatay (sensör)
        header.visibility = if (on) View.GONE else View.VISIBLE
        panel.visibility = if (on) View.GONE else View.VISIBLE
        window.decorView.systemUiVisibility = if (on) 0x1006 else 0
        view.layoutParams.height = if (on) -1 else
            minOf(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels) * 9 / 16
        view.requestLayout()
    }

    override fun onConfigurationChanged(c: Configuration) {
        super.onConfigurationChanged(c)
        if (!full && c.orientation == Configuration.ORIENTATION_LANDSCAPE) view.layoutParams.height =
            resources.displayMetrics.heightPixels / 2
        else if (!full) view.layoutParams.height = resources.displayMetrics.widthPixels * 9 / 16
        view.requestLayout()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            full -> fullscreen(false)
            view.visibility == View.VISIBLE || eps != null || group != null || search.text.isNotEmpty() -> goBack()
            else -> super.onBackPressed()
        }
    }

    override fun onStop() {
        super.onStop()
        save(player.currentMediaItem, player.currentPosition)
        player.pause()
    }

    override fun onDestroy() {
        player.release()
        pool.shutdownNow()
        super.onDestroy()
    }
}
