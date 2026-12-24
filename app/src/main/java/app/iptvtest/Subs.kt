package app.iptvtest

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** O que procurar: nome e ano do título; em séries, temporada e episódio. */
class SubQuery(val name: String, val year: String, val season: Int = 0, val episode: Int = 0, val epTitle: String = "")

class SubResult(
    val fileId: Long,
    val lang: String,
    val release: String,
    val downloads: Int,
    val hearing: Boolean,
    /** O que o OpenSubtitles diz que a legenda é (ex.: "Lupin · T3 E1"), para a pessoa conferir. */
    val what: String = "",
    /** O hash do arquivo bate com o da legenda: ela foi feita para exatamente este vídeo (sincronia garantida). */
    val exact: Boolean = false,
    /** Temporada que o OpenSubtitles guarda para esta legenda (0 = filme/desconhecida). */
    val season: Int = 0,
)

/**
 * Legendas baixadas do OpenSubtitles (chave e conta vêm do GitHub na compilação). Cada legenda fica guardada
 * no aparelho por 7 dias e depois é apagada sozinha.
 */
object Subs {
    private const val API = "https://api.opensubtitles.com/api/v1"
    private const val UA = "IPTVROD v1.0"
    private const val WEEK = 7L * 86_400_000L

    val enabled: Boolean get() = BuildConfig.OS_KEY.isNotEmpty()

    /** (código OpenSubtitles, nome na tela). */
    val LANGS = listOf(
        "pt-br" to "Português (Brasil)", "pt-pt" to "Português (Portugal)", "en" to "Inglês", "es" to "Espanhol",
        "fr" to "Francês", "it" to "Italiano", "de" to "Alemão", "nl" to "Holandês",
    )

    fun langName(code: String): String = LANGS.firstOrNull { it.first == code }?.second?.let { tr(it) } ?: code

    private var token: String? = null
    private var tokenAt = 0L

    private fun conn(path: String, method: String, body: String?, auth: Boolean): HttpURLConnection {
        val c = URL(API + path).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = 15_000
        c.readTimeout = 20_000
        c.setRequestProperty("Api-Key", BuildConfig.OS_KEY)
        c.setRequestProperty("User-Agent", UA)
        c.setRequestProperty("Accept", "application/json")
        val t = token
        if (auth && t != null) c.setRequestProperty("Authorization", "Bearer $t")
        if (body != null) {
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        }
        return c
    }

    private fun read(c: HttpURLConnection): JSONObject {
        val code = c.responseCode
        val s = (if (code in 200..299) c.inputStream else (c.errorStream ?: c.inputStream)).bufferedReader().use { it.readText() }
        c.disconnect()
        if (code !in 200..299) {
            val msg = try {
                JSONObject(s).optString("message")
            } catch (e: Exception) {
                ""
            }
            throw RuntimeException(if (code == 406 || code == 429) tr("Limite de legendas do dia atingido. Tente amanhã.") else msg.ifEmpty { tr("Erro {0} no OpenSubtitles.", code) })
        }
        return JSONObject(s)
    }

    private fun ensureLogin() {
        if (BuildConfig.OS_USER.isEmpty()) return
        if (token != null && System.currentTimeMillis() - tokenAt < 20L * 3_600_000L) return
        val body = JSONObject().put("username", BuildConfig.OS_USER).put("password", BuildConfig.OS_PASS).toString()
        try {
            val r = read(conn("/login", "POST", body, false))
            token = r.optString("token").ifEmpty { null }
            tokenAt = System.currentTimeMillis()
        } catch (e: Exception) {
            token = null // sem login ainda dá para baixar algumas por dia
        }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    /** Nome sem "(2021)", "[4K]" nem ano solto no fim, para comparar com o que o OpenSubtitles guarda. */
    private fun cleanName(n: String): String =
        n.replace(Regex("\\(.*?\\)|\\[.*?]"), " ").replace(Regex("\\s+(19|20)\\d{2}$"), "").trim()

    suspend fun search(q: SubQuery, lang: String, hash: String? = null): List<SubResult> = withContext(Dispatchers.IO) {
        val name = cleanName(q.name).ifEmpty { q.name }
        val series = q.season > 0
        // português do Brasil: junta também as de Portugal (outra versão do mesmo episódio), com as do Brasil primeiro
        val langs = if (lang.equals("pt-br", true)) "pt-br,pt-pt" else lang
        // primeiro descobre qual é o filme/série no TMDB: o nome na lista pode estar em francês, por exemplo, e a busca só pelo
        // nome trazia legenda de outro filme. Com o código, só vem a certa
        val id = Tmdb.identify(name, q.year, series)
        fun tail() = (if (series) "&season_number=" + q.season + "&episode_number=" + q.episode else "") + (if (!hash.isNullOrEmpty()) "&moviehash=$hash" else "")
        if (id != null) {
            val byId = read(conn("/subtitles?languages=" + enc(langs) + (if (series) "&parent_tmdb_id=" else "&tmdb_id=") + id.id + tail(), "GET", null, false))
            val l = pickFrom(byId, q, lang, Organizer.fold(id.original), trusted = true)
            if (l.isNotEmpty()) return@withContext l
        }
        val names = listOfNotNull(name, id?.original?.takeIf { it.isNotEmpty() && Organizer.fold(it) != Organizer.fold(name) })
        for (n in names) {
            var p = "/subtitles?languages=" + enc(langs) + "&query=" + enc(n.lowercase()) + "&type=" + (if (series) "episode" else "movie") + tail()
            if (!series && q.year.length == 4) p += "&year=" + q.year
            val l = pickFrom(read(conn(p, "GET", null, false)), q, lang, Organizer.fold(n), trusted = false)
            if (l.isNotEmpty()) return@withContext l
        }
        emptyList()
    }

    /** Escolhe e ordena as legendas da resposta. [trusted]: a busca foi pelo código do título, então o nome não precisa bater. */
    private fun pickFrom(r: JSONObject, q: SubQuery, lang: String, want: String, trusted: Boolean): List<SubResult> {
        val series = q.season > 0
        val arr = r.optJSONArray("data") ?: return emptyList()
        class Cand(val res: SubResult, val exact: Boolean, val loose: Boolean, val score: Int)
        val cands = ArrayList<Cand>()
        for (i in 0 until arr.length()) {
            val a = arr.optJSONObject(i)?.optJSONObject("attributes") ?: continue
            val files = a.optJSONArray("files") ?: continue
            val f = files.optJSONObject(0) ?: continue
            val hm = a.optBoolean("moviehash_match")
            val fd = a.optJSONObject("feature_details")
            val title = fd?.optString("parent_title")?.ifEmpty { null } ?: fd?.optString("title")?.ifEmpty { null } ?: fd?.optString("movie_name") ?: ""
            val fs = fd?.optInt("season_number") ?: 0
            val fe = fd?.optInt("episode_number") ?: 0
            val fy = fd?.optInt("year") ?: 0
            // episódio errado = legenda de outra cena
            if (!hm && series && ((fs > 0 && fs != q.season) || (fe > 0 && fe != q.episode))) continue
            if (!hm && !series && q.year.length == 4 && fy > 0 && Math.abs(fy - q.year.toInt()) > 1) continue
            val got = Organizer.fold(title)
            val exact = got.isNotEmpty() && got == want
            val loose = got.isNotEmpty() && !exact && (" $got ".contains(" $want ") || " $want ".contains(" $got "))
            var score = a.optInt("download_count")
            if (hm) score += 10_000_000
            if (a.optBoolean("from_trusted")) score += 5_000
            if (a.optBoolean("ai_translated") || a.optBoolean("machine_translated")) score -= 1_000_000
            if (a.optBoolean("hearing_impaired")) score -= 100
            // só as falas em língua estrangeira (poucas linhas): só serve como último recurso
            if (a.optString("release").contains("forced", true)) score -= 2_000_000
            // pedida em outro dialeto (ex.: Portugal quando pediu Brasil): vem depois das do idioma pedido
            val got2 = a.optString("language")
            val other = !got2.equals(lang, true) && !lang.equals(got2.substringBefore('-'), true)
            if (other) score -= 500_000
            val what = (if (other && got2.isNotEmpty()) "[" + got2 + "] " else "") + (if (title.isNotEmpty()) title else "") + (if (series && fs > 0) " · T$fs E$fe" else if (fy > 0) " · $fy" else "")
            cands.add(Cand(SubResult(f.optLong("file_id"), a.optString("language"), a.optString("release"), a.optInt("download_count"), a.optBoolean("hearing_impaired"), what, hm, fs), exact, loose, score))
        }
        // primeiro o título idêntico, depois os parecidos. Nome que não bate é outro filme: melhor nenhuma legenda que a errada
        val byHash = cands.filter { it.res.exact }
        val rest = cands.filter { !it.res.exact }
        val pick = byHash + (if (trusted) rest else rest.filter { it.exact }.ifEmpty { rest.filter { it.loose } })
        return pick.sortedByDescending { it.score }.map { it.res }.take(15)
    }

    private fun dir(ctx: Context): File = File(ctx.cacheDir, "subs").also { it.mkdirs() }

    /** Apaga as legendas guardadas há mais de 7 dias. */
    fun cleanup(ctx: Context) {
        val now = System.currentTimeMillis()
        dir(ctx).listFiles()?.forEach { if (now - it.lastModified() > WEEK) it.delete() }
    }

    /** Baixa (ou reaproveita, se já baixada nesta semana) e devolve o arquivo .srt. */
    suspend fun download(ctx: Context, r: SubResult): File = withContext(Dispatchers.IO) {
        cleanup(ctx)
        val f = File(dir(ctx), r.fileId.toString() + ".srt")
        if (f.exists() && f.length() > 0) return@withContext f
        ensureLogin()
        val link = read(conn("/download", "POST", JSONObject().put("file_id", r.fileId).put("sub_format", "srt").toString(), true)).optString("link")
        if (link.isEmpty()) throw RuntimeException(tr("O OpenSubtitles não mandou o arquivo."))
        val c = URL(link).openConnection() as HttpURLConnection
        c.setRequestProperty("User-Agent", UA)
        c.inputStream.use { inp -> f.outputStream().use { inp.copyTo(it) } }
        c.disconnect()
        f
    }

    // ---- sincronia ----

    /** Hash do OpenSubtitles (tamanho + primeiros e últimos 64 KB): acha legenda feita para exatamente este arquivo. */
    suspend fun movieHash(url: String): String? = withContext(Dispatchers.IO) {
        if (url.contains(".m3u8", ignoreCase = true)) return@withContext null
        try {
            fun open(range: String): HttpURLConnection {
                val c = URL(url).openConnection() as HttpURLConnection
                c.connectTimeout = 10_000
                c.readTimeout = 12_000
                c.setRequestProperty("User-Agent", USER_AGENT)
                c.setRequestProperty("Range", range)
                return c
            }
            val probe = open("bytes=0-0")
            val size = try {
                val cr = probe.getHeaderField("Content-Range")
                if (cr != null && cr.contains("/")) cr.substringAfter("/").trim().toLongOrNull() else null
            } finally {
                probe.disconnect()
            } ?: return@withContext null
            if (size < 131_072L) return@withContext null
            fun chunk(start: Long): ByteArray {
                val c = open("bytes=$start-${start + 65_535}")
                try {
                    if (c.responseCode != 206) throw java.io.IOException("sem Range")
                    val b = ByteArray(65_536)
                    java.io.DataInputStream(c.inputStream).use { it.readFully(b) }
                    return b
                } finally {
                    c.disconnect()
                }
            }
            var h = size
            for (b in listOf(chunk(0), chunk(size - 65_536L))) {
                val bb = java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                repeat(8192) { h += bb.long }
            }
            String.format(java.util.Locale.US, "%016x", h)
        } catch (e: Exception) {
            null
        }
    }

    private val TS = Regex("(\\d+):(\\d+):(\\d+)[,.](\\d+)")

    private fun parseTs(s: String): Long {
        val m = TS.find(s) ?: return -1L
        val (h, mi, se, fr) = m.destructured
        return h.toLong() * 3_600_000L + mi.toLong() * 60_000L + se.toLong() * 1000L + fr.padEnd(3, '0').take(3).toLong()
    }

    private fun fmtTs(ms: Long): String {
        val t = ms.coerceAtLeast(0L)
        return String.format(java.util.Locale.US, "%02d:%02d:%02d,%03d", t / 3_600_000L, t / 60_000L % 60L, t / 1000L % 60L, t % 1000L)
    }

    /** Em que instante termina a última fala da legenda (0 se não der para ler). */
    fun lastCueMs(f: File): Long = try {
        var last = 0L
        f.useLines(Charsets.UTF_8) { lines ->
            for (ln in lines) {
                val i = ln.indexOf("-->")
                if (i > 0) last = maxOf(last, parseTs(ln.substring(i + 3)))
            }
        }
        last
    } catch (e: Exception) {
        0L
    }


    /** Começo de cada fala da legenda, em ms, em ordem. */
    fun cueStarts(f: File): LongArray = try {
        val out = ArrayList<Long>()
        f.useLines(Charsets.UTF_8) { lines ->
            for (ln in lines) {
                val i = ln.indexOf("-->")
                if (i > 0) {
                    val t = parseTs(ln.substring(0, i))
                    if (t >= 0) out.add(t)
                }
            }
        }
        out.sorted().toLongArray()
    } catch (e: Exception) {
        LongArray(0)
    }

    /**
     * Compara duas legendas pelo ritmo das falas (vale entre idiomas diferentes): devolve (nota de 0 a 1, atraso em ms
     * que melhor encaixa [a] em [b]). Legenda do mesmo episódio passa de ~0,5; de outro episódio fica bem abaixo.
     */
    fun rhythmMatch(a: LongArray, b: LongArray): Pair<Double, Long> {
        // legenda só das partes em língua estrangeira ("forced") tem poucas falas: não serve de comparação
        if (a.size < 20 || b.size < 20 || b.size < a.size * 0.4 || a.size < b.size * 0.4) return Pair(-1.0, 0L)
        // atraso mais votado entre pares de falas próximas (até 20 s), em degraus de 250 ms
        val votes = HashMap<Long, Int>()
        var j0 = 0
        for (t in a) {
            while (j0 < b.size && b[j0] < t - 20_000L) j0++
            var j = j0
            while (j < b.size && b[j] <= t + 20_000L) {
                val k = Math.round((b[j] - t) / 250.0)
                votes[k] = (votes[k] ?: 0) + 1
                j++
            }
        }
        var best = 0.0
        var bestOff = 0L
        val tops = votes.entries.sortedByDescending { it.value }.take(6)
        for (e in tops) {
            val off = e.key * 250L
            var hit = 0
            var j = 0
            for (t in a) {
                val x = t + off
                while (j < b.size && b[j] < x - 450L) j++
                if (j < b.size && Math.abs(b[j] - x) <= 450L) hit++
            }
            val sc = hit.toDouble() / a.size
            if (sc > best) {
                best = sc
                bestOff = off
            }
        }
        return Pair(best, bestOff)
    }


    class Cue(val start: Long, val end: Long, val text: String)

    /** Todas as falas (início, fim, texto) em ordem, lidas sempre do arquivo original baixado. */
    fun parse(f: File): List<Cue> {
        val out = ArrayList<Cue>()
        try {
            var st = -1L
            var en = -1L
            val txt = StringBuilder()
            fun flush() {
                if (st >= 0 && en > st && txt.isNotBlank()) out.add(Cue(st, en, stripTags(txt.toString())))
                st = -1L
                txt.setLength(0)
            }
            val lines = String(f.readBytes(), Charsets.UTF_8).removePrefix("\uFEFF").split('\n')
            for (raw in lines) {
                val ln = raw.trimEnd('\r')
                val i = ln.indexOf("-->")
                if (i > 0) {
                    flush()
                    st = parseTs(ln.substring(0, i))
                    en = parseTs(ln.substring(i + 3))
                } else if (ln.isBlank()) {
                    flush()
                } else if (st >= 0) {
                    if (txt.isNotEmpty()) txt.append('\n')
                    txt.append(ln.trim())
                }
            }
            flush()
        } catch (e: Exception) {
        }
        return out.sortedBy { it.start }
    }

    /** Texto da fala no instante [t] (ms), ou null. */
    /** A fala que está na tela em [t] ou, se não há nenhuma, a próxima. */
    fun cueNear(cues: List<Cue>, t: Long): Cue? {
        var lo = 0
        var hi = cues.size - 1
        var hit = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (cues[mid].start <= t) {
                hit = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        if (hit >= 0 && cues[hit].end > t) return cues[hit]
        return cues.getOrNull(hit + 1)
    }

    fun lineAt(cues: List<Cue>, t: Long): String? {
        var lo = 0
        var hi = cues.size - 1
        var hit = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (cues[mid].start <= t) {
                hit = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        // falas podem se sobrepor: olha as anteriores próximas também
        var i = hit
        val parts = ArrayList<String>()
        while (i >= 0 && i > hit - 4) {
            if (cues[i].end > t && cues[i].start <= t) parts.add(0, cues[i].text)
            i--
        }
        return if (parts.isEmpty()) null else parts.joinToString("\n")
    }

    /** (início, fim) de cada fala, em ms. */
    fun cueSpans(f: File): List<Pair<Long, Long>> = try {
        val out = ArrayList<Pair<Long, Long>>()
        for (ln in String(f.readBytes(), Charsets.UTF_8).split('\n')) {
            val i = ln.indexOf("-->")
            if (i > 0) {
                val a = parseTs(ln.substring(0, i))
                val b = parseTs(ln.substring(i + 3))
                if (a >= 0 && b > a) out.add(Pair(a, b))
            }
        }
        out
    } catch (e: Exception) {
        emptyList()
    }

    /** Tira <i>, </font>, {\an8} e afins do texto da fala, sem expressão regular. */
    private fun stripTags(t: String): String {
        val sb = StringBuilder()
        var skip = 0.toChar()
        for (ch in t) {
            if (skip != 0.toChar()) {
                if (ch == skip) skip = 0.toChar()
                continue
            }
            when (ch) {
                '<' -> skip = '>'
                '{' -> skip = '}'
                else -> sb.append(ch)
            }
        }
        return sb.toString().trim()
    }

    /** Falas da legenda: (início em ms, texto numa linha só). Se não der para ler o texto, devolve só os tempos. */
    fun cues(f: File): List<Pair<Long, String>> {
        val out = ArrayList<Pair<Long, String>>()
        try {
            var start = -1L
            val txt = StringBuilder()
            val lines = String(f.readBytes(), Charsets.UTF_8).removePrefix("\uFEFF").split('\n')
            for (raw in lines + listOf("")) {
                val ln = raw.trimEnd('\r')
                val i = ln.indexOf("-->")
                if (i > 0) {
                    if (start >= 0) out.add(Pair(start, stripTags(txt.toString())))
                    start = parseTs(ln.substring(0, i))
                    txt.setLength(0)
                } else if (ln.isBlank()) {
                    if (start >= 0) out.add(Pair(start, stripTags(txt.toString())))
                    start = -1L
                    txt.setLength(0)
                } else if (start >= 0) {
                    if (txt.isNotEmpty()) txt.append(' ')
                    txt.append(ln.trim())
                }
            }
        } catch (e: Exception) {
        }
        if (out.isEmpty()) return cueStarts(f).map { Pair(it, "…") }
        return out.filter { it.first >= 0 }.sortedBy { it.first }.map { if (it.second.isEmpty()) Pair(it.first, "…") else it }
    }

    /** Cópia da legenda com todos os tempos movidos [deltaMs] (positivo = aparece mais tarde). */
    fun shifted(orig: File, deltaMs: Long): File {
        if (deltaMs == 0L) return orig
        val out = File(orig.parentFile, orig.nameWithoutExtension + "_s" + deltaMs + ".srt")
        val sb = StringBuilder()
        orig.forEachLine(Charsets.UTF_8) { ln ->
            val i = ln.indexOf("-->")
            if (i > 0) {
                val a = parseTs(ln.substring(0, i))
                val b = parseTs(ln.substring(i + 3))
                if (a >= 0 && b >= 0) sb.append(fmtTs(a + deltaMs)).append(" --> ").append(fmtTs(b + deltaMs)).append('\n') else sb.append(ln).append('\n')
            } else {
                sb.append(ln).append('\n')
            }
        }
        out.writeText(sb.toString(), Charsets.UTF_8)
        return out
    }
}
