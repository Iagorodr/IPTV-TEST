package app.iptvtest

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/** Uma gravação: um arquivo .ts no próprio aparelho. [state]: "recording", "done" ou "error". */
class Rec(
    val id: String,
    val key: String,
    var title: String,
    val file: String,
    val startedAt: Long,
    var endsAt: Long,
    var state: String,
    var error: String = "",
) {
    val size: Long get() = try { File(file).length() } catch (e: Exception) { 0L }
    val recording: Boolean get() = state == "recording"

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("key", key).put("title", title).put("file", file)
        .put("startedAt", startedAt).put("endsAt", endsAt).put("state", state).put("error", error)

    companion object {
        fun fromJson(o: JSONObject) = Rec(
            o.getString("id"), o.optString("key"), o.optString("title"), o.getString("file"),
            o.optLong("startedAt"), o.optLong("endsAt"), o.optString("state", "done"), o.optString("error"),
        )
    }
}

/** Lista de gravações guardada nas preferências (o arquivo de vídeo fica numa pasta do app). */
object RecStore {
    private fun sp(ctx: Context) = ctx.getSharedPreferences("iptv_rec", Context.MODE_PRIVATE)

    @Synchronized
    fun all(ctx: Context): List<Rec> {
        val txt = sp(ctx).getString("list", "[]") ?: "[]"
        val out = ArrayList<Rec>()
        try {
            val a = JSONArray(txt)
            for (i in 0 until a.length()) out.add(Rec.fromJson(a.getJSONObject(i)))
        } catch (e: Exception) {
            // índice quebrado: começa vazio
        }
        // gravação marcada como "em andamento" mas sem serviço rodando (app fechado à força): vira "feita"
        for (r in out) if (r.recording && !RecordService.running(r.id)) r.state = if (r.size > 0L) "done" else "error"
        return out.sortedByDescending { it.startedAt }
    }

    @Synchronized
    fun save(ctx: Context, list: List<Rec>) {
        val a = JSONArray()
        for (r in list) a.put(r.toJson())
        sp(ctx).edit().putString("list", a.toString()).apply()
    }

    @Synchronized
    fun upsert(ctx: Context, r: Rec) {
        val l = all(ctx).filter { it.id != r.id }.toMutableList()
        l.add(r)
        save(ctx, l)
    }

    @Synchronized
    fun remove(ctx: Context, id: String) {
        val l = all(ctx)
        l.firstOrNull { it.id == id }?.let {
            try { File(it.file).delete() } catch (e: Exception) { /* sem importância */ }
        }
        save(ctx, l.filter { it.id != id })
    }

    fun dir(ctx: Context): File {
        val d = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "recordings")
        d.mkdirs()
        return d
    }
}

object Recorder {
    /** Qualidade preferida: 0 = a do canal, 1 = média, 2 = baixa (só vale para canais que oferecem mais de uma versão). */
    fun quality(ctx: Context): Int = ctx.getSharedPreferences("iptv_rec", Context.MODE_PRIVATE).getInt("quality", 0)

    fun setQuality(ctx: Context, q: Int) {
        ctx.getSharedPreferences("iptv_rec", Context.MODE_PRIVATE).edit().putInt("quality", q.coerceIn(0, 2)).apply()
    }

    fun qualityLabel(q: Int) = when (q) {
        1 -> tr("Média")
        2 -> tr("Baixa")
        else -> tr("Original")
    }

    /** Começa a gravar agora. Devolve null se deu certo, ou o texto do problema. */
    fun start(ctx: Context, key: String, title: String, url: String, minutes: Int): String? {
        val end = System.currentTimeMillis() + minutes.coerceIn(1, 360) * 60_000L
        return launch(ctx, key, title, listOf(url), end, quality(ctx))
    }

    /** Confere espaço e canal livre e cria o registro da gravação. Devolve (gravação, problema). */
    fun prepare(ctx: Context, key: String, title: String, endsAt: Long): Pair<Rec?, String?> {
        val dir = RecStore.dir(ctx)
        val free = try { dir.usableSpace } catch (e: Exception) { Long.MAX_VALUE }
        if (free < 1_000_000_000L) return Pair(null, tr("Pouco espaço no aparelho (menos de 1 GB livre)."))
        if (RecStore.all(ctx).any { it.key == key && it.recording }) return Pair(null, tr("Esse canal já está sendo gravado."))
        val now = System.currentTimeMillis()
        val id = now.toString() + "-" + (Math.random() * 1000).toInt()
        val safe = title.replace(Regex("[^A-Za-z0-9]+"), "_").trim('_').take(40).ifEmpty { "gravacao" }
        val file = File(dir, safe + "_" + id + ".ts")
        val rec = Rec(id, key, title, file.absolutePath, now, endsAt, "recording")
        RecStore.upsert(ctx, rec)
        return Pair(rec, null)
    }

    fun launch(ctx: Context, key: String, title: String, urls: List<String>, endsAt: Long, quality: Int): String? {
        if (urls.isEmpty() || urls.all { it.isBlank() }) return tr("Esse canal não tem endereço para gravar.")
        val (rec, problem) = prepare(ctx, key, title, endsAt)
        if (rec == null) return problem
        val i = Intent(ctx, RecordService::class.java)
            .setAction(RecordService.ACTION_START)
            .putExtra("id", rec.id)
            .putExtra("urls", urls.toTypedArray())
            .putExtra("q", quality)
        try {
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        } catch (e: Exception) {
            RecStore.remove(ctx, rec.id)
            return tr("O Android não deixou iniciar a gravação em segundo plano.")
        }
        return null
    }

    /** Liga o vigia das gravações agendadas (se houver alguma pendente). */
    fun watch(ctx: Context) {
        if (SchedStore.all(ctx).none { it.state == "pending" }) return
        val i = Intent(ctx, RecordService::class.java).setAction(RecordService.ACTION_WATCH)
        try {
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        } catch (e: Exception) {
            // sem permissão para iniciar agora; o app tenta de novo na próxima abertura
        }
    }

    fun stop(ctx: Context, id: String) {
        val i = Intent(ctx, RecordService::class.java).setAction(RecordService.ACTION_STOP).putExtra("id", id)
        try {
            ctx.startService(i)
        } catch (e: Exception) {
            // serviço já parado
        }
    }
}

/**
 * Serviço em primeiro plano (com notificação fixa): baixa o sinal do canal para um arquivo, mesmo com a tela apagada
 * ou o app em segundo plano. Aceita link direto (.ts) e lista HLS (.m3u8).
 */
class RecordService : Service() {
    companion object {
        const val ACTION_START = "app.iptvtest.REC_START"
        const val ACTION_STOP = "app.iptvtest.REC_STOP"
        const val ACTION_WATCH = "app.iptvtest.REC_WATCH"
        private const val CHANNEL = "rec"
        private const val NOTE_ID = 4711
        private val jobs = ConcurrentHashMap<String, Job>()
        fun running(id: String) = jobs.containsKey(id)
    }

    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTE_ID, note())
        when (intent?.action) {
            ACTION_START -> {
                val id = intent.getStringExtra("id")
                val urls = intent.getStringArrayExtra("urls")?.toList() ?: emptyList()
                val rec = RecStore.all(this).firstOrNull { it.id == id }
                if (id != null && urls.isNotEmpty() && rec != null) startJob(rec, urls, intent.getIntExtra("q", 0))
            }
            ACTION_STOP -> intent.getStringExtra("id")?.let { jobs[it]?.cancel() }
        }
        ensureTicker()
        refreshNote()
        return if (SchedStore.all(this).any { it.state == "pending" }) START_STICKY else START_NOT_STICKY
    }

    private fun startJob(rec: Rec, urls: List<String>, q: Int) {
        if (jobs.containsKey(rec.id)) return
        acquireWake()
        val j = Job(applicationContext, rec, urls, q) { finished(rec.id) }
        jobs[rec.id] = j
        j.start()
    }

    private fun pendingCount() = SchedStore.all(this).count { it.state == "pending" }

    private fun finished(id: String) {
        jobs.remove(id)
        refreshNote()
    }

    private var ticker: Thread? = null

    /** Vigia: a cada 10 s inicia as gravações agendadas que chegaram na hora e encerra o serviço quando não há mais nada. */
    private fun ensureTicker() {
        if (ticker?.isAlive == true) return
        ticker = Thread({
            try {
                while (true) {
                    val all = SchedStore.all(this)
                    val pend = all.filter { it.state == "pending" }
                    if (pend.isEmpty() && jobs.isEmpty()) break
                    acquireWake()
                    val now = System.currentTimeMillis()
                    for (s in pend) {
                        if (now >= s.endMs) {
                            SchedStore.update(this, s.id) { it.state = "missed" }
                        } else if (now >= s.startMs) {
                            val (rec, problem) = Recorder.prepare(this, s.channelKey, s.title, s.endMs)
                            if (rec != null) {
                                startJob(rec, s.urls, s.quality)
                                SchedStore.update(this, s.id) { it.state = "started"; it.recId = rec.id }
                            } else if (problem != null && problem.startsWith("Pouco espaço")) {
                                SchedStore.update(this, s.id) { it.state = "missed"; it.error = problem }
                            } else {
                                SchedStore.update(this, s.id) { it.state = "started" }
                            }
                        }
                    }
                    refreshNote()
                    Thread.sleep(10_000L)
                }
            } catch (e: InterruptedException) {
                return@Thread
            }
            android.os.Handler(android.os.Looper.getMainLooper()).post { if (jobs.isEmpty() && pendingCount() == 0) endService() }
        }, "rec-watch").apply { isDaemon = true; start() }
    }

    private fun endService() {
        releaseWake()
        try {
            stopForeground(true)
        } catch (e: Exception) {
            // sem importância
        }
        stopSelf()
    }

    override fun onDestroy() {
        for (j in jobs.values) j.cancel()
        releaseWake()
        super.onDestroy()
    }

    private fun acquireWake() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val w = wake ?: pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "iptv:rec").also {
                it.setReferenceCounted(false)
                wake = it
            }
            w.acquire(30 * 60_000L) // renovado a cada 10 s pelo vigia
        } catch (e: Exception) {
            // segue sem o bloqueio de energia
        }
    }

    private fun releaseWake() {
        try {
            if (wake?.isHeld == true) wake?.release()
        } catch (e: Exception) {
            // sem importância
        }
    }

    private fun refreshNote() {
        try {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(NOTE_ID, note())
        } catch (e: Exception) {
            // sem importância
        }
    }

    @Suppress("DEPRECATION")
    private fun note(): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Gravações", NotificationManager.IMPORTANCE_LOW))
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = jobs.size
        val pend = SchedStore.all(this).filter { it.state == "pending" }.minByOrNull { it.startMs }
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else Notification.Builder(this)
        return b.setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(if (n == 0) tr("Gravação agendada") else if (n == 1) tr("Gravando") else tr("Gravando {0} canais", n))
            .setContentText(
                if (n == 0 && pend != null) {
                    pend.title + " · " + java.text.SimpleDateFormat("dd/MM HH:mm", java.util.Locale.getDefault()).format(java.util.Date(pend.startMs))
                } else {
                    tr("Toque para abrir o app e ver as gravações")
                },
            )
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    /** Uma gravação: uma linha de execução própria. */
    private class Job(
        val ctx: Context,
        val rec: Rec,
        val urls: List<String>,
        val quality: Int,
        val onEnd: () -> Unit,
    ) {
        private var ui = 0
        private val url: String get() = urls[ui % urls.size]
        @Volatile private var cancelled = false
        private var thread: Thread? = null

        fun start() {
            thread = Thread({ run() }, "rec-" + rec.id).apply { isDaemon = true; start() }
        }

        fun cancel() {
            cancelled = true
            thread?.interrupt()
        }

        private var lastSpaceCheck = 0L
        private var lowSpace = false

        /** Acabou o tempo, foi parada, ou o aparelho está ficando sem espaço (para antes de travar a TV). */
        private fun over(): Boolean {
            val now = System.currentTimeMillis()
            if (now - lastSpaceCheck > 10_000L) {
                lastSpaceCheck = now
                val free = try { File(rec.file).parentFile?.usableSpace ?: Long.MAX_VALUE } catch (e: Exception) { Long.MAX_VALUE }
                if (free < 300_000_000L) lowSpace = true
            }
            return cancelled || lowSpace || now >= rec.endsAt
        }

        private fun run() {
            var failure = ""
            try {
                FileOutputStream(File(rec.file), true).use { out -> failure = record(out) }
            } catch (e: Exception) {
                failure = tr("Erro ao gravar: ") + (e.message ?: "desconhecido")
            }
            rec.state = if (rec.size > 0L) "done" else "error"
            rec.error = if (rec.size > 0L) "" else failure.ifEmpty { tr("Não consegui gravar esse canal.") }
            RecStore.upsert(ctx, rec)
            onEnd()
        }

        private fun open(u: String): Pair<HttpURLConnection, String> {
            var cur = u
            for (hop in 0 until 6) {
                val c = URL(cur).openConnection() as HttpURLConnection
                c.connectTimeout = 10_000
                c.readTimeout = 15_000
                c.instanceFollowRedirects = false
                c.setRequestProperty("User-Agent", StreamGate.agentFor(cur))
                val code = c.responseCode
                if (code in 300..399) {
                    val loc = c.getHeaderField("Location") ?: throw java.io.IOException(tr("redirecionamento sem destino"))
                    c.disconnect()
                    cur = URL(URL(cur), loc).toString()
                    continue
                }
                if (code !in 200..299) {
                    c.disconnect()
                    throw java.io.IOException(tr("o servidor respondeu {0}", code))
                }
                return Pair(c, cur)
            }
            throw java.io.IOException(tr("redirecionamentos demais"))
        }

        /** Grava até o fim do tempo. Devolve o texto do problema se não conseguiu nada. */
        private fun record(out: FileOutputStream): String {
            var lastError = ""
            var fails = 0
            while (!over() && fails < 20) {
                try {
                    val (conn, finalUrl) = open(url)
                    try {
                        val inp = BufferedInputStream(conn.inputStream, 64 * 1024)
                        inp.mark(16)
                        val head = ByteArray(7)
                        val n = inp.read(head)
                        inp.reset()
                        if (n >= 7 && String(head, Charsets.US_ASCII) == "#EXTM3U") {
                            val text = inp.readBytes().toString(Charsets.UTF_8)
                            conn.disconnect()
                            hls(out, finalUrl, text)
                        } else {
                            raw(out, inp)
                        }
                        if (rec.size > 0L) fails = 0
                    } finally {
                        conn.disconnect()
                    }
                    if (over()) break
                    fails++
                    if (fails % 3 == 0) ui++
                } catch (e: InterruptedException) {
                    break
                } catch (e: Exception) {
                    if (cancelled) break
                    lastError = tr("Falha de conexão: ") + (e.message ?: "desconhecida")
                    fails++
                    if (fails % 3 == 0) ui++
                    try {
                        Thread.sleep(2_000L)
                    } catch (x: InterruptedException) {
                        break
                    }
                }
            }
            return lastError
        }

        private fun raw(out: FileOutputStream, inp: InputStream) {
            val buf = ByteArray(64 * 1024)
            while (!over()) {
                val n = inp.read(buf)
                if (n < 0) return
                out.write(buf, 0, n)
            }
        }

        private fun resolve(base: String, ref: String): String = URL(URL(base), ref).toString()

        private fun fetchText(u: String): String {
            val (c, _) = open(u)
            try {
                return c.inputStream.use { it.readBytes() }.toString(Charsets.UTF_8)
            } finally {
                c.disconnect()
            }
        }

        private fun hls(out: FileOutputStream, startUrl: String, firstText: String) {
            var plUrl = startUrl
            var text = firstText
            var lastSeq = Long.MIN_VALUE
            var idle = 0
            while (!over()) {
                val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
                if (lines.any { it.startsWith("#EXT-X-STREAM-INF") }) {
                    // lista mestre: escolhe a versão de maior qualidade
                    val vs = ArrayList<Pair<Long, String>>()
                    for (i in lines.indices) {
                        if (!lines[i].startsWith("#EXT-X-STREAM-INF")) continue
                        val bw = Regex("BANDWIDTH=(\\d+)").find(lines[i])?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                        val next = lines.drop(i + 1).firstOrNull { !it.startsWith("#") } ?: continue
                        vs.add(Pair(bw, resolve(plUrl, next)))
                    }
                    if (vs.isEmpty()) throw java.io.IOException(tr("lista sem versões"))
                    vs.sortBy { it.first }
                    plUrl = when (quality) {
                        2 -> vs.first().second
                        1 -> vs[(vs.size - 1) / 2].second
                        else -> vs.last().second
                    }
                    text = fetchText(plUrl)
                    continue
                }
                if (lines.any { it.startsWith("#EXT-X-KEY") && !it.contains("METHOD=NONE") }) {
                    throw java.io.IOException(tr("Esse canal é protegido e não dá para gravar."))
                }
                var seq = lines.firstOrNull { it.startsWith("#EXT-X-MEDIA-SEQUENCE:") }
                    ?.substringAfter(':')?.toLongOrNull() ?: 0L
                if (lastSeq != Long.MIN_VALUE && seq + 50 < lastSeq) lastSeq = seq - 1 // o servidor recomeçou a contagem
                var target = lines.firstOrNull { it.startsWith("#EXT-X-TARGETDURATION:") }
                    ?.substringAfter(':')?.toLongOrNull() ?: 6L
                var wrote = 0
                for (l in lines) {
                    if (l.startsWith("#")) continue
                    if (over()) break
                    if (seq > lastSeq) {
                        var ok = false
                        for (attempt in 0 until 2) {
                            try {
                                val (c, _) = open(resolve(plUrl, l))
                                try {
                                    c.inputStream.use { inp ->
                                        val buf = ByteArray(64 * 1024)
                                        while (!over()) {
                                            val n = inp.read(buf)
                                            if (n < 0) break
                                            out.write(buf, 0, n)
                                        }
                                    }
                                } finally {
                                    c.disconnect()
                                }
                                ok = true
                                break
                            } catch (e: java.io.IOException) {
                                if (cancelled) return
                            }
                        }
                        if (ok) wrote++
                        lastSeq = seq
                    }
                    seq++
                }
                if (lines.any { it == "#EXT-X-ENDLIST" }) return
                idle = if (wrote == 0) idle + 1 else 0
                if (idle > 60) throw java.io.IOException(tr("o canal parou de enviar"))
                val wait = (target * 500L).coerceIn(800L, 4_000L)
                Thread.sleep(wait)
                text = fetchText(plUrl)
            }
        }
    }
}
