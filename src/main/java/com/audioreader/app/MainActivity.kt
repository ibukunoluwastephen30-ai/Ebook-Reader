package com.audioreader.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.OpenableColumns
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.text.Html
import android.text.Spannable
import android.text.TextUtils
import android.text.style.BackgroundColorSpan
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.zip.ZipFile
import kotlin.math.roundToInt
import org.json.JSONArray
import org.json.JSONObject

data class Meta(val id: String, val title: String, val file: String, val ext: String)

class Book(
    val id: String,
    val title: String,
    val titles: List<String>,
    private val loader: (Int) -> List<String>,
    private val closer: () -> Unit = {}
) {
    fun load(i: Int): List<String> = loader(i)
    fun close() = closer()
}

data class Chunk(val text: String, val para: Int, var start: Int = 0)

object Chunker {
    private val sentRe = Regex("[^.!?…]+(?:[.!?…]+[\"”’')\\]]*|$)")

    fun chunk(paras: List<String>): List<Chunk> {
        val out = ArrayList<Chunk>()
        paras.forEachIndexed { pi, para ->
            var cur = ""
            fun push() {
                val t = cur.trim()
                if (t.isNotEmpty()) out.add(Chunk(t, pi))
                cur = ""
            }
            var sents = sentRe.findAll(para).map { it.value.trim() }.filter { it.isNotEmpty() }.toList()
            if (sents.isEmpty()) sents = listOf(para)
            for (s in sents) {
                if (cur.isNotEmpty() && cur.length + 1 + s.length > 200) push()
                if (s.length > 240) {
                    push()
                    var b = ""
                    for (w in s.split(" ")) {
                        if (b.length + 1 + w.length > 200) {
                            if (b.isNotEmpty()) {
                                cur = b
                                push()
                            }
                            b = w
                        } else {
                            b = if (b.isEmpty()) w else "$b $w"
                        }
                    }
                    cur = b
                } else {
                    cur = if (cur.isEmpty()) s else "$cur $s"
                }
            }
            push()
        }
        return out
    }
}

object Library {
    private fun prefs(c: Context) = c.getSharedPreferences("reader", Context.MODE_PRIVATE)

    fun booksDir(c: Context): File = File(c.filesDir, "books").apply { mkdirs() }

    fun list(c: Context): MutableList<Meta> {
        val out = ArrayList<Meta>()
        try {
            val a = JSONArray(prefs(c).getString("library", "[]"))
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                out.add(Meta(o.getString("id"), o.getString("title"), o.getString("file"), o.getString("ext")))
            }
        } catch (e: Exception) {
        }
        return out
    }

    private fun save(c: Context, l: List<Meta>) {
        val a = JSONArray()
        for (m in l) {
            a.put(JSONObject().put("id", m.id).put("title", m.title).put("file", m.file).put("ext", m.ext))
        }
        prefs(c).edit().putString("library", a.toString()).apply()
    }

    /** Blocking: copies the picked file into the app's own storage. Call off the main thread. */
    fun add(c: Context, uri: Uri): Meta {
        val cr = c.contentResolver
        var name = "book"
        var size = 0L
        cr.query(uri, null, null, null, null)?.use { cur ->
            if (cur.moveToFirst()) {
                val ni = cur.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (ni >= 0) name = cur.getString(ni) ?: name
                val si = cur.getColumnIndex(OpenableColumns.SIZE)
                if (si >= 0 && !cur.isNull(si)) size = cur.getLong(si)
            }
        }
        val mime = cr.getType(uri) ?: ""
        val lower = name.lowercase()
        val ext = when {
            lower.endsWith(".epub") || mime == "application/epub+zip" -> "epub"
            lower.endsWith(".pdf") || mime == "application/pdf" -> "pdf"
            else -> "txt"
        }
        val id = String.format("%08x", (name + size).hashCode())
        val existing = list(c)
        existing.firstOrNull { it.id == id }?.let { return it }

        val dest = File(booksDir(c), "$id.$ext")
        val input = cr.openInputStream(uri) ?: throw IOException("Could not open that file")
        input.use { i -> FileOutputStream(dest).use { o -> i.copyTo(o) } }

        val title = name.replace(Regex("\\.[A-Za-z0-9]{2,5}$"), "")
        val meta = Meta(id, title, dest.name, ext)
        existing.add(0, meta)
        save(c, existing)
        return meta
    }

    fun remove(c: Context, m: Meta) {
        val l = list(c)
        l.removeAll { it.id == m.id }
        save(c, l)
        File(booksDir(c), m.file).delete()
        prefs(c).edit().remove("pos_${m.id}").apply()
    }
}

object BookLoader {

    fun open(ctx: Context, m: Meta): Book {
        val f = File(Library.booksDir(ctx), m.file)
        if (!f.exists()) throw IOException("The saved file is missing. Remove the book and add it again.")
        return when (m.ext) {
            "epub" -> epub(f, m)
            "pdf" -> pdf(ctx, f, m)
            else -> txt(f, m)
        }
    }

    // ---------- plain text ----------
    private fun txt(f: File, m: Meta): Book {
        val text = f.readText(Charsets.UTF_8).replace("\r", "")
        val paras = text.split(Regex("\\n\\s*\\n"))
            .map { it.replace(Regex("\\s*\\n\\s*"), " ").trim() }
            .filter { it.isNotEmpty() }
        val parts = ArrayList<List<String>>()
        var cur = ArrayList<String>()
        var len = 0
        for (p in paras) {
            cur.add(p)
            len += p.length
            if (len > 15000) {
                parts.add(cur)
                cur = ArrayList()
                len = 0
            }
        }
        if (cur.isNotEmpty()) parts.add(cur)
        if (parts.isEmpty()) throw IOException("This file has no text.")
        return Book(m.id, m.title, parts.indices.map { "Part ${it + 1}" }, { i -> parts[i] })
    }

    // ---------- EPUB ----------
    private fun attr(tag: String, name: String): String? {
        val r = Regex("\\b" + Regex.escape(name) + "\\s*=\\s*[\"']([^\"']*)[\"']", RegexOption.IGNORE_CASE)
        return r.find(tag)?.groupValues?.get(1)
    }

    private fun normalize(p: String): String {
        val out = ArrayList<String>()
        for (s in p.split("/")) {
            when (s) {
                "", "." -> {}
                ".." -> if (out.isNotEmpty()) out.removeAt(out.size - 1)
                else -> out.add(s)
            }
        }
        return out.joinToString("/")
    }

    private fun decode(s: String): String =
        Html.fromHtml(s, Html.FROM_HTML_MODE_LEGACY).toString().replace('\u00a0', ' ')

    private fun htmlToParas(html: String): List<String> {
        val opts = setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        var s = html
        s = Regex("<(script|style|head)[^>]*>.*?</\\1>", opts).replace(s, "")
        s = Regex("<br\\s*/?>", RegexOption.IGNORE_CASE).replace(s, "\n")
        s = Regex("</(p|div|h[1-6]|li|blockquote|tr|section|pre)>", RegexOption.IGNORE_CASE).replace(s, "\n")
        s = Regex("<[^>]+>").replace(s, "")
        return s.split("\n")
            .map { decode(it).replace(Regex("\\s+"), " ").trim() }
            .filter { it.isNotEmpty() }
    }

    private fun epub(f: File, m: Meta): Book {
        val zip = ZipFile(f)
        try {
            fun read(name: String): String? {
                val e = zip.getEntry(name) ?: zip.getEntry(Uri.decode(name)) ?: return null
                return zip.getInputStream(e).bufferedReader(Charsets.UTF_8).use { it.readText() }
            }

            val container = read("META-INF/container.xml") ?: throw IOException("This is not a valid EPUB.")
            val opfPath = Regex("full-path\\s*=\\s*[\"']([^\"']+)[\"']").find(container)?.groupValues?.get(1)
                ?: throw IOException("This is not a valid EPUB.")
            val opf = read(opfPath) ?: throw IOException("This is not a valid EPUB.")
            val dir = if (opfPath.contains('/')) opfPath.substringBeforeLast('/') + "/" else ""

            val manifest = HashMap<String, Pair<String, String>>()
            Regex("<item\\s[^>]*>", RegexOption.IGNORE_CASE).findAll(opf).forEach {
                val t = it.value
                val id = attr(t, "id")
                val href = attr(t, "href")
                if (id != null && href != null) manifest[id] = Pair(href, attr(t, "media-type") ?: "")
            }
            val spine = Regex("<itemref\\s[^>]*>", RegexOption.IGNORE_CASE).findAll(opf)
                .mapNotNull { attr(it.value, "idref") }
                .mapNotNull { manifest[it] }
                .filter { it.second.contains("html") || it.second.contains("xml") }
                .map { normalize(dir + Uri.decode(it.first).substringBefore('#')) }
                .toList()

            val bookTitle = Regex("<dc:title[^>]*>(.*?)</dc:title>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
                .find(opf)?.groupValues?.get(1)?.let { decode(Regex("<[^>]+>").replace(it, "")).trim() }
                ?.takeIf { it.isNotEmpty() } ?: m.title

            val titles = ArrayList<String>()
            val chapters = ArrayList<List<String>>()
            for (path in spine) {
                val html = try { read(path) } catch (e: Exception) { null } ?: continue
                val paras = htmlToParas(html)
                if (paras.sumOf { it.length } < 30) continue
                val heading = Regex("<h[1-3][^>]*>(.*?)</h[1-3]>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
                    .find(html)?.groupValues?.get(1)
                    ?.let { decode(Regex("<[^>]+>").replace(it, "")).replace(Regex("\\s+"), " ").trim() }
                    ?.takeIf { it.isNotEmpty() }
                titles.add((heading ?: "Section ${chapters.size + 1}").take(80))
                chapters.add(paras)
            }
            if (chapters.isEmpty()) throw IOException("No readable text found. The book may be protected (DRM).")
            return Book(m.id, bookTitle, titles, { i -> chapters[i] })
        } finally {
            try { zip.close() } catch (e: Exception) { }
        }
    }

    // ---------- PDF ----------
    private fun cleanPdf(raw: String): List<String> {
        val t = raw.replace("\r", "").replace(Regex("-\\n(?=[a-z])"), "")
        return t.split(Regex("\\n\\s*\\n"))
            .map { it.replace(Regex("\\s+"), " ").trim() }
            .filter { it.isNotEmpty() }
    }

    private fun pdf(ctx: Context, f: File, m: Meta): Book {
        PDFBoxResourceLoader.init(ctx.applicationContext)
        val doc = PDDocument.load(f)
        try {
            val pages = doc.numberOfPages
            if (pages == 0) throw IOException("This PDF has no pages.")
            val per = 8
            val n = (pages + per - 1) / per
            val titles = (0 until n).map {
                val a = it * per + 1
                val b = minOf(pages, (it + 1) * per)
                if (a == b) "Page $a" else "Pages $a-$b"
            }
            fun extract(first: Int, last: Int): List<String> {
                val st = PDFTextStripper()
                st.setStartPage(first)
                st.setEndPage(last)
                st.setSortByPosition(true)
                return cleanPdf(st.getText(doc))
            }
            // Quick check for scanned (image-only) PDFs
            val sample = extract(1, minOf(pages, 10)).sumOf { it.length }
            if (sample < 20) throw IOException("This PDF has no readable text (it may be a scan of pages).")
            return Book(m.id, m.title, titles, { i -> extract(i * per + 1, minOf(pages, (i + 1) * per)) }, {
                try { doc.close() } catch (e: Exception) { }
            })
        } catch (e: Throwable) {
            try { doc.close() } catch (x: Exception) { }
            if (e is IOException) throw e
            throw IOException("Could not read this PDF (" + (e.message ?: "unknown error") + ")")
        }
    }
}

/** Holds everything about the book being read. All state changes happen on the main thread. */
object Reader {
    interface Speaker {
        fun speak(text: String, id: String)
        fun stop()
    }

    lateinit var app: Context
    val main = Handler(Looper.getMainLooper())
    val io: ExecutorService = Executors.newSingleThreadExecutor()

    var meta: Meta? = null
    var book: Book? = null
    var chapter = 0
    var chunk = 0
    var chunks: List<Chunk> = emptyList()
    var chapterText = ""
    var textVersion = 0
    var playing = false
    var loading = false
    var error: String? = null
    var rate = 1.0f
    var voiceName: String? = null
    var sleepMinutes = 0
    var speaker: Speaker? = null

    private var gen = 0
    private var ticket = 0
    private var errors = 0
    private var sleepRunnable: Runnable? = null
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun setup(c: Context) {
        if (!::app.isInitialized) {
            app = c.applicationContext
            val p = prefs()
            rate = p.getFloat("rate", 1.0f)
            voiceName = p.getString("voice", null)
        }
    }

    private fun prefs() = app.getSharedPreferences("reader", Context.MODE_PRIVATE)

    fun saveSettings() {
        prefs().edit().putFloat("rate", rate).putString("voice", voiceName).apply()
    }

    fun savedPos(id: String): Pair<Int, Int> {
        val s = prefs().getString("pos_$id", null) ?: return Pair(0, 0)
        val p = s.split(":")
        return Pair(p.getOrNull(0)?.toIntOrNull() ?: 0, p.getOrNull(1)?.toIntOrNull() ?: 0)
    }

    private fun savePos() {
        val b = book ?: return
        prefs().edit().putString("pos_${b.id}", "$chapter:$chunk").apply()
    }

    fun addListener(l: () -> Unit) { listeners.add(l) }
    fun removeListener(l: () -> Unit) { listeners.remove(l) }
    fun notifyChange() { for (l in listeners) l() }

    // ---------- opening ----------
    fun open(m: Meta) {
        if (meta?.id == m.id && (book != null || loading)) {
            notifyChange()
            return
        }
        if (playing) pause()
        book?.close()
        book = null
        meta = m
        chunks = emptyList()
        chapterText = ""
        textVersion++
        chapter = 0
        chunk = 0
        error = null
        loading = true
        val my = ++ticket
        notifyChange()
        io.execute {
            var b: Book? = null
            var err: String? = null
            try {
                b = BookLoader.open(app, m)
            } catch (e: Throwable) {
                err = e.message ?: "Could not open this book."
            }
            main.post {
                if (my != ticket) {
                    b?.close()
                    return@post
                }
                if (b == null) {
                    loading = false
                    error = err
                    notifyChange()
                } else {
                    book = b
                    val (c, k) = savedPos(b.id)
                    loadChapter(c.coerceIn(0, b.titles.size - 1), k)
                }
            }
        }
    }

    fun closeBook() {
        if (playing) pause()
        ticket++
        book?.close()
        book = null
        meta = null
        chunks = emptyList()
        chapterText = ""
        textVersion++
        loading = false
        error = null
        notifyChange()
    }

    private fun loadChapter(i: Int, startChunk: Int) {
        val b = book ?: return
        val my = ++ticket
        loading = true
        notifyChange()
        io.execute {
            val paras = try {
                b.load(i)
            } catch (e: Throwable) {
                listOf("This section could not be read.")
            }
            val cs = Chunker.chunk(paras)
            val sb = StringBuilder()
            var last = -1
            for (c in cs) {
                if (last != -1) sb.append(if (c.para != last) "\n\n" else " ")
                c.start = sb.length
                sb.append(c.text)
                last = c.para
            }
            main.post {
                if (my != ticket || book !== b) return@post
                chapter = i
                chunks = cs
                chapterText = sb.toString()
                textVersion++
                chunk = if (cs.isEmpty()) 0 else startChunk.coerceIn(0, cs.size - 1)
                loading = false
                savePos()
                if (cs.isEmpty() && playing) {
                    nextChapter()
                    return@post
                }
                notifyChange()
                if (playing) speakCurrent()
            }
        }
    }

    // ---------- playback ----------
    fun togglePlay(ctx: Context) {
        if (playing) {
            pause()
        } else {
            val i = Intent(ctx, ReaderService::class.java).setAction(ReaderService.ACTION_PLAY)
            ctx.startForegroundService(i)
        }
    }

    fun play() {
        if (book == null) return
        playing = true
        errors = 0
        notifyChange()
        if (loading) return
        if (chunks.isEmpty()) {
            nextChapter()
            return
        }
        speakCurrent()
    }

    fun pause() {
        playing = false
        stopSpeech()
        savePos()
        notifyChange()
    }

    private fun stopSpeech() {
        gen++
        speaker?.stop()
    }

    fun speakCurrent() {
        if (loading) return
        val c = chunks.getOrNull(chunk) ?: return
        gen++
        speaker?.speak(c.text, gen.toString())
    }

    fun speakIfPlaying() {
        if (playing) speakCurrent()
    }

    fun restartSpeech() {
        if (playing) speakCurrent()
    }

    fun onSpoken(id: String, failed: Boolean) {
        if (id != gen.toString() || !playing) return
        if (failed) {
            errors++
            if (errors > 4) {
                pause()
                return
            }
        } else {
            errors = 0
        }
        if (chunk + 1 < chunks.size) {
            chunk++
            savePos()
            notifyChange()
            speakCurrent()
        } else {
            nextChapter()
        }
    }

    // ---------- navigation ----------
    fun nextChapter() {
        val b = book ?: return
        if (chapter + 1 >= b.titles.size) {
            if (playing) pause()
            return
        }
        if (playing) stopSpeech()
        loadChapter(chapter + 1, 0)
    }

    fun prevChapter() {
        if (book == null) return
        if (playing) stopSpeech()
        if (chapter > 0) loadChapter(chapter - 1, 0) else {
            chunk = 0
            savePos()
            notifyChange()
            if (playing) speakCurrent()
        }
    }

    fun gotoChapter(i: Int) {
        val b = book ?: return
        if (i < 0 || i >= b.titles.size) return
        if (playing) stopSpeech()
        loadChapter(i, 0)
    }

    fun step(d: Int) {
        if (book == null || loading) return
        val n = chunk + d
        when {
            n < 0 -> if (chapter > 0) {
                if (playing) stopSpeech()
                loadChapter(chapter - 1, Int.MAX_VALUE)
            }
            n >= chunks.size -> nextChapter()
            else -> {
                chunk = n
                savePos()
                notifyChange()
                if (playing) speakCurrent()
            }
        }
    }

    fun jumpToOffset(off: Int) {
        if (chunks.isEmpty() || loading) return
        var lo = 0
        var hi = chunks.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            if (chunks[mid].start <= off) lo = mid else hi = mid - 1
        }
        chunk = lo
        savePos()
        notifyChange()
        if (playing) speakCurrent()
    }

    // ---------- settings ----------
    fun setVoice(name: String) {
        voiceName = name
        saveSettings()
        restartSpeech()
    }

    fun setSleep(minutes: Int) {
        sleepRunnable?.let { main.removeCallbacks(it) }
        sleepRunnable = null
        sleepMinutes = minutes
        if (minutes > 0) {
            val r = Runnable {
                sleepMinutes = 0
                pause()
            }
            sleepRunnable = r
            main.postDelayed(r, minutes * 60_000L)
        }
        notifyChange()
    }
}

class ReaderService : Service(), TextToSpeech.OnInitListener, Reader.Speaker {

    companion object {
        const val ACTION_PLAY = "com.audioreader.app.PLAY"
        const val ACTION_PAUSE = "com.audioreader.app.PAUSE"
        const val ACTION_TOGGLE = "com.audioreader.app.TOGGLE"
        const val ACTION_NEXT = "com.audioreader.app.NEXT"
        const val ACTION_PREV = "com.audioreader.app.PREV"
        private const val CHANNEL = "reading"
        private const val NOTIF_ID = 42
    }

    private val main = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var ready = false
    private var appliedVoice: String? = null
    private lateinit var session: MediaSession
    private var wakeLock: PowerManager.WakeLock? = null
    private var focusReq: AudioFocusRequest? = null
    private var lastPlaying = false
    private var lastKey = ""
    private val listener: () -> Unit = { onReaderChanged() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Reader.setup(this)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Reading", NotificationManager.IMPORTANCE_LOW))

        session = MediaSession(this, "AudioReader")
        session.setCallback(object : MediaSession.Callback() {
            override fun onPlay() { Reader.play() }
            override fun onPause() { Reader.pause() }
            override fun onSkipToNext() { Reader.nextChapter() }
            override fun onSkipToPrevious() { Reader.prevChapter() }
        })
        session.isActive = true

        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "audioreader:reading").apply {
            setReferenceCounted(false)
        }

        tts = TextToSpeech(applicationContext, this)
        Reader.speaker = this
        Reader.addListener(listener)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        val needsForeground = action == ACTION_PLAY || (action == ACTION_TOGGLE && !Reader.playing) || action == null
        if (needsForeground) startFg()
        when (action) {
            ACTION_PLAY -> Reader.play()
            ACTION_PAUSE -> Reader.pause()
            ACTION_TOGGLE -> if (Reader.playing) Reader.pause() else Reader.play()
            ACTION_NEXT -> Reader.nextChapter()
            ACTION_PREV -> Reader.prevChapter()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        Reader.removeListener(listener)
        if (Reader.speaker === this) Reader.speaker = null
        try { tts?.stop(); tts?.shutdown() } catch (e: Exception) { }
        try { session.release() } catch (e: Exception) { }
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (e: Exception) { }
        abandonFocus()
        super.onDestroy()
    }

    // ---------- text to speech ----------
    override fun onInit(status: Int) {
        val t = tts ?: return
        if (status != TextToSpeech.SUCCESS) return
        t.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) {
                if (utteranceId != null) main.post { Reader.onSpoken(utteranceId, false) }
            }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                if (utteranceId != null) main.post { Reader.onSpoken(utteranceId, true) }
            }
            override fun onError(utteranceId: String?, errorCode: Int) {
                if (utteranceId != null) main.post { Reader.onSpoken(utteranceId, true) }
            }
        })
        ready = true
        main.post { Reader.speakIfPlaying() }
    }

    override fun speak(text: String, id: String) {
        val t = tts ?: return
        if (!ready) return
        t.setSpeechRate(Reader.rate)
        val vn = Reader.voiceName
        if (vn != null && vn != appliedVoice) {
            val v = try { t.voices?.firstOrNull { it.name == vn } } catch (e: Exception) { null }
            if (v != null) {
                t.setVoice(v)
                appliedVoice = vn
            }
        }
        t.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
    }

    override fun stop() {
        try { tts?.stop() } catch (e: Exception) { }
    }

    // ---------- state -> notification / session ----------
    private fun onReaderChanged() {
        val p = Reader.playing
        val key = "${Reader.book?.id}:${Reader.chapter}:$p"
        val nm = getSystemService(NotificationManager::class.java)
        if (p != lastPlaying) {
            lastPlaying = p
            lastKey = key
            if (p) {
                requestFocus()
                try { wakeLock?.acquire() } catch (e: Exception) { }
                startFg()
            } else {
                abandonFocus()
                try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (e: Exception) { }
                stopForeground(STOP_FOREGROUND_DETACH)
                nm.notify(NOTIF_ID, buildNotification())
            }
            updateSession()
        } else if (key != lastKey) {
            lastKey = key
            updateSession()
            nm.notify(NOTIF_ID, buildNotification())
        }
    }

    private fun startFg() {
        try {
            val n = buildNotification()
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(NOTIF_ID, n)
            }
        } catch (e: Exception) {
        }
    }

    private fun updateSession() {
        val p = Reader.playing
        val b = Reader.book
        session.setPlaybackState(
            PlaybackState.Builder()
                .setActions(
                    PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
                        PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS
                )
                .setState(
                    if (p) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                    PlaybackState.PLAYBACK_POSITION_UNKNOWN,
                    if (p) 1f else 0f
                )
                .build()
        )
        session.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, b?.titles?.getOrNull(Reader.chapter) ?: "Audio Reader")
                .putString(MediaMetadata.METADATA_KEY_ARTIST, b?.title ?: "")
                .build()
        )
    }

    private fun action(icon: Int, label: String, action: String): Notification.Action {
        val pi = PendingIntent.getService(
            this, action.hashCode(),
            Intent(this, ReaderService::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Action.Builder(Icon.createWithResource(this, icon), label, pi).build()
    }

    private fun buildNotification(): Notification {
        val b = Reader.book
        val title = b?.titles?.getOrNull(Reader.chapter) ?: "Audio Reader"
        val text = b?.title ?: ""
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val playing = Reader.playing
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(playing)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(action(android.R.drawable.ic_media_previous, "Previous", ACTION_PREV))
            .addAction(
                if (playing) action(android.R.drawable.ic_media_pause, "Pause", ACTION_PAUSE)
                else action(android.R.drawable.ic_media_play, "Play", ACTION_PLAY)
            )
            .addAction(action(android.R.drawable.ic_media_next, "Next", ACTION_NEXT))
            .setStyle(
                Notification.MediaStyle()
                    .setMediaSession(session.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )
            .build()
    }

    // ---------- audio focus ----------
    private fun requestFocus() {
        val am = getSystemService(AudioManager::class.java)
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val r = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attrs)
            .setOnAudioFocusChangeListener { change ->
                if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                    main.post { Reader.pause() }
                }
            }
            .build()
        focusReq = r
        am.requestAudioFocus(r)
    }

    private fun abandonFocus() {
        val r = focusReq ?: return
        try { getSystemService(AudioManager::class.java).abandonAudioFocusRequest(r) } catch (e: Exception) { }
        focusReq = null
    }
}

class MainActivity : Activity() {

    private val bg = Color.parseColor("#FAF8F4")
    private val fg = Color.parseColor("#1D1B18")
    private val mute = Color.parseColor("#7A746B")
    private val hlColor = Color.parseColor("#FDE9C8")

    private lateinit var root: FrameLayout
    private lateinit var libraryView: LinearLayout
    private lateinit var libraryList: LinearLayout
    private lateinit var playerView: LinearLayout
    private lateinit var tvBook: TextView
    private lateinit var tvChapter: TextView
    private lateinit var tvBody: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvSpeed: TextView
    private lateinit var scroll: ScrollView
    private lateinit var btnPlay: Button
    private lateinit var seek: SeekBar

    private var probe: TextToSpeech? = null
    private var shownVersion = -1
    private var hl: BackgroundColorSpan? = null
    private val listener: () -> Unit = { refreshPlayer() }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Reader.setup(this)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        probe = TextToSpeech(applicationContext) { }
        buildUi()
        setContentView(root)
        refreshLibrary()
        if (Reader.meta != null) showPlayer()
    }

    override fun onStart() {
        super.onStart()
        Reader.addListener(listener)
        if (playerView.visibility == View.VISIBLE) refreshPlayer()
    }

    override fun onStop() {
        Reader.removeListener(listener)
        super.onStop()
    }

    override fun onDestroy() {
        try { probe?.shutdown() } catch (e: Exception) { }
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (playerView.visibility == View.VISIBLE) showLibrary() else super.onBackPressed()
    }

    // ---------- UI building ----------
    private fun btn(label: String, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        isAllCaps = false
        setOnClickListener { onClick() }
    }

    private fun lp(w: Int, h: Int, weight: Float = 0f) = LinearLayout.LayoutParams(w, h, weight)

    private fun buildUi() {
        val match = ViewGroup.LayoutParams.MATCH_PARENT
        val wrap = ViewGroup.LayoutParams.WRAP_CONTENT

        root = FrameLayout(this)
        root.setBackgroundColor(bg)

        // ----- library screen -----
        libraryView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(40), dp(16), dp(16))
        }
        libraryView.addView(TextView(this).apply {
            text = "Audio Reader"
            textSize = 26f
            setTextColor(fg)
            typeface = Typeface.DEFAULT_BOLD
        })
        libraryView.addView(TextView(this).apply {
            text = "Add an EPUB, PDF or text file, then listen to it."
            setTextColor(mute)
            setPadding(0, dp(4), 0, dp(12))
        })
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        bar.addView(btn("Add book") { pickFile() }, lp(0, wrap, 1f))
        bar.addView(btn("Background help") { batteryHelp() }, lp(0, wrap, 1f))
        libraryView.addView(bar)
        val sv = ScrollView(this)
        libraryList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        sv.addView(libraryList)
        libraryView.addView(sv, lp(match, 0, 1f))

        // ----- player screen -----
        playerView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(36), dp(8), dp(8))
            visibility = View.GONE
        }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        top.addView(btn("‹ Library") { showLibrary() })
        val titles = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), 0, dp(8), 0)
        }
        tvBook = TextView(this).apply {
            setTextColor(fg)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        tvChapter = TextView(this).apply {
            setTextColor(mute)
            textSize = 13f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        titles.addView(tvBook)
        titles.addView(tvChapter)
        top.addView(titles, lp(0, wrap, 1f))
        top.addView(btn("Chapters") { chaptersDialog() })
        playerView.addView(top)

        scroll = ScrollView(this)
        tvBody = TextView(this).apply {
            textSize = 19f
            typeface = Typeface.SERIF
            setLineSpacing(0f, 1.35f)
            setTextColor(fg)
            setPadding(dp(14), dp(12), dp(14), dp(24))
        }
        val gd = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                Reader.jumpToOffset(tvBody.getOffsetForPosition(e.x, e.y))
                return false
            }
        })
        tvBody.setOnTouchListener { _, ev ->
            gd.onTouchEvent(ev)
            false
        }
        scroll.addView(tvBody)
        playerView.addView(scroll, lp(match, 0, 1f))

        tvStatus = TextView(this).apply {
            setTextColor(mute)
            textSize = 12f
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, dp(4))
        }
        playerView.addView(tvStatus)

        val controls = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnPlay = btn("Play") { Reader.togglePlay(this@MainActivity) }
        controls.addView(btn("⏮") { Reader.prevChapter() }, lp(0, wrap, 1f))
        controls.addView(btn("◀") { Reader.step(-1) }, lp(0, wrap, 1f))
        controls.addView(btnPlay, lp(0, wrap, 1.6f))
        controls.addView(btn("▶") { Reader.step(1) }, lp(0, wrap, 1f))
        controls.addView(btn("⏭") { Reader.nextChapter() }, lp(0, wrap, 1f))
        playerView.addView(controls)

        val speedRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(4), dp(8), 0)
        }
        tvSpeed = TextView(this).apply { setTextColor(fg); minWidth = dp(70) }
        seek = SeekBar(this).apply {
            max = 16
            progress = ((Reader.rate - 0.6f) * 10f).roundToInt().coerceIn(0, 16)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                    if (fromUser) {
                        Reader.rate = 0.6f + p / 10f
                        updateSpeedLabel()
                    }
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {
                    Reader.saveSettings()
                    Reader.restartSpeech()
                }
            })
        }
        speedRow.addView(tvSpeed)
        speedRow.addView(seek, lp(0, wrap, 1f))
        playerView.addView(speedRow)

        val extras = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        extras.addView(btn("Voice") { voiceDialog() }, lp(0, wrap, 1f))
        extras.addView(btn("Sleep timer") { sleepDialog() }, lp(0, wrap, 1f))
        playerView.addView(extras)

        root.addView(libraryView, FrameLayout.LayoutParams(match, match))
        root.addView(playerView, FrameLayout.LayoutParams(match, match))
        updateSpeedLabel()
    }

    private fun updateSpeedLabel() {
        tvSpeed.text = "Speed " + String.format("%.1f", Reader.rate) + "x"
    }

    // ---------- library ----------
    private fun showLibrary() {
        playerView.visibility = View.GONE
        libraryView.visibility = View.VISIBLE
        refreshLibrary()
    }

    private fun showPlayer() {
        libraryView.visibility = View.GONE
        playerView.visibility = View.VISIBLE
        seek.progress = ((Reader.rate - 0.6f) * 10f).roundToInt().coerceIn(0, 16)
        updateSpeedLabel()
        shownVersion = -1
        refreshPlayer()
    }

    private fun refreshLibrary() {
        libraryList.removeAllViews()
        val books = Library.list(this)
        if (books.isEmpty()) {
            libraryList.addView(TextView(this).apply {
                text = "No books yet. Tap \"Add book\" and pick an EPUB, PDF or text file from your phone."
                setTextColor(mute)
                setPadding(0, dp(24), 0, 0)
            })
            return
        }
        for (m in books) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(4), dp(14), dp(4), dp(14))
                isClickable = true
            }
            val pos = Reader.savedPos(m.id)
            row.addView(TextView(this).apply {
                text = m.title
                textSize = 17f
                setTextColor(fg)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            })
            row.addView(TextView(this).apply {
                text = m.ext.uppercase() + (if (pos.first > 0 || pos.second > 0) "  ·  continue from section ${pos.first + 1}" else "")
                textSize = 12f
                setTextColor(mute)
            })
            row.setOnClickListener { openBook(m) }
            row.setOnLongClickListener {
                AlertDialog.Builder(this)
                    .setTitle("Remove book?")
                    .setMessage(m.title)
                    .setPositiveButton("Remove") { _, _ ->
                        if (Reader.meta?.id == m.id) Reader.closeBook()
                        Library.remove(this, m)
                        refreshLibrary()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
                true
            }
            libraryList.addView(row)
            libraryList.addView(View(this).apply { setBackgroundColor(Color.parseColor("#E4DFD6")) }, lp(ViewGroup.LayoutParams.MATCH_PARENT, 1))
        }
    }

    private fun openBook(m: Meta) {
        Reader.open(m)
        showPlayer()
    }

    private fun pickFile() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("*/*")
        startActivityForResult(i, 10)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 10 && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            Toast.makeText(this, "Adding book…", Toast.LENGTH_SHORT).show()
            Reader.io.execute {
                try {
                    val m = Library.add(applicationContext, uri)
                    runOnUiThread {
                        refreshLibrary()
                        openBook(m)
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        Toast.makeText(this, "Could not add that file: " + (e.message ?: "unknown error"), Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun batteryHelp() {
        AlertDialog.Builder(this)
            .setTitle("Keep reading with the screen off")
            .setMessage(
                "Some phones stop background apps to save battery. To keep this app reading:\n\n" +
                    "1. Tap \"Open battery settings\".\n" +
                    "2. Find Audio Reader and set it to \"Unrestricted\" or \"Don't optimize\".\n" +
                    "3. If your phone has an app-lock or auto-start list (Tecno, Infinix, Xiaomi and others), allow Audio Reader there too."
            )
            .setPositiveButton("Open battery settings") { _, _ ->
                try {
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                } catch (e: Exception) {
                    startActivity(Intent(Settings.ACTION_SETTINGS))
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    // ---------- player ----------
    private fun refreshPlayer() {
        val b = Reader.book
        tvBook.text = b?.title ?: Reader.meta?.title ?: ""
        tvChapter.text = when {
            Reader.loading -> "Loading…"
            Reader.error != null -> Reader.error
            else -> b?.titles?.getOrNull(Reader.chapter) ?: ""
        }
        btnPlay.text = if (Reader.playing) "Pause" else "Play"
        if (shownVersion != Reader.textVersion) {
            shownVersion = Reader.textVersion
            tvBody.setText(Reader.chapterText, TextView.BufferType.SPANNABLE)
            hl = null
            scroll.scrollTo(0, 0)
        }
        highlight()
        if (b != null && Reader.chunks.isNotEmpty()) {
            val pct = ((Reader.chunk + 1) * 100f / Reader.chunks.size).roundToInt()
            val sleep = if (Reader.sleepMinutes > 0) "  ·  sleep in ${Reader.sleepMinutes} min" else ""
            tvStatus.text = "Section ${Reader.chapter + 1} of ${b.titles.size}  ·  $pct%$sleep"
        } else {
            tvStatus.text = ""
        }
    }

    private fun highlight() {
        val sp = tvBody.text as? Spannable ?: return
        hl?.let { sp.removeSpan(it) }
        hl = null
        val c = Reader.chunks.getOrNull(Reader.chunk) ?: return
        if (c.start + c.text.length > sp.length) return
        val span = BackgroundColorSpan(hlColor)
        hl = span
        sp.setSpan(span, c.start, c.start + c.text.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        tvBody.post {
            val l = tvBody.layout ?: return@post
            val y = l.getLineTop(l.getLineForOffset(c.start))
            scroll.smoothScrollTo(0, maxOf(0, y - scroll.height / 3))
        }
    }

    private fun chaptersDialog() {
        val b = Reader.book ?: return
        val items = b.titles.mapIndexed { i, t -> "${i + 1}. $t" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Sections")
            .setItems(items) { _, which -> Reader.gotoChapter(which) }
            .show()
    }

    private fun voiceDialog() {
        val voices: List<Voice> = try { probe?.voices?.toList() ?: emptyList() } catch (e: Exception) { emptyList() }
        if (voices.isEmpty()) {
            Toast.makeText(this, "No voices found yet. Wait a moment and try again, or install a voice in Android settings (Text-to-speech output).", Toast.LENGTH_LONG).show()
            return
        }
        val sorted = voices.sortedWith(
            compareBy<Voice>({ it.locale.language != "en" }, { it.locale.toString() }, { it.name })
        )
        val labels = sorted.map {
            it.locale.displayName + " · " + it.name + (if (it.isNetworkConnectionRequired) " (online)" else "")
        }.toTypedArray()
        val cur = sorted.indexOfFirst { it.name == Reader.voiceName }
        AlertDialog.Builder(this)
            .setTitle("Choose a voice")
            .setSingleChoiceItems(labels, cur) { d, which ->
                Reader.setVoice(sorted[which].name)
                d.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun sleepDialog() {
        val options = arrayOf("Off", "15 minutes", "30 minutes", "60 minutes")
        val mins = intArrayOf(0, 15, 30, 60)
        AlertDialog.Builder(this)
            .setTitle("Sleep timer")
            .setItems(options) { _, which -> Reader.setSleep(mins[which]) }
            .show()
    }
}
