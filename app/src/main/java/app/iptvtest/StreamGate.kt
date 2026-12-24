@file:OptIn(androidx.media3.common.util.UnstableApi::class)

package app.iptvtest

import android.content.Context
import android.net.Uri
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

/**
 * O jeito certo de pedir vídeo a cada servidor. Alguns provedores recusam (403) ou mandam para um endereço que não existe
 * (".invalid") conforme a identificação do app ou o formato pedido (.m3u8 ou .ts). Quando isso acontece, [probe] testa
 * as combinações uma vez, e a que abrir fica guardada no aparelho para aquele servidor: nas próximas vezes já abre certo.
 */
object StreamGate {
    private const val PREFS = "iptv_stream"
    private val AGENTS = listOf("VLC/3.0.20 LibVLC/3.0.20", "IPTVSmartersPro/3.1.5", "okhttp/4.12.0", "Lavf/60.16.100", DEFAULT_USER_AGENT)

    private class Way(val ua: String?, val ts: Boolean)

    private val ways = java.util.concurrent.ConcurrentHashMap<String, Way>()
    private val probedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    fun load(ctx: Context) {
        for ((k, v) in ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).all) {
            val p = (v as? String)?.split('\n') ?: continue
            if (p.size == 2) ways[k] = Way(p[0].ifEmpty { null }, p[1] == "ts")
        }
    }

    private fun hostOf(u: String): String = u.substringAfter("://").substringBefore('/').substringBefore('?').substringAfterLast('@').lowercase()

    private fun agent(host: String): String? = ways[host]?.ua

    /** Identificação para pedir o vídeo [u] fora dos players (gravação, teste de fonte). */
    fun agentFor(u: String): String = agent(hostOf(u)) ?: USER_AGENT

    /** Endereço de canal já no formato que este servidor aceita. */
    fun url(u: String): String = if (u.endsWith(".m3u8") && ways[hostOf(u)]?.ts == true) u.dropLast(5) + ".ts" else u

    /** Leitor de rede dos players: usa em cada servidor a identificação que funciona nele (e nos servidores para onde ele manda). */
    fun http(connectMs: Int, readMs: Int): DataSource.Factory {
        val base = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(connectMs)
            .setReadTimeoutMs(readMs)
        var last: String? = null
        return ResolvingDataSource.Factory(base) { spec ->
            val known = agent(hostOf(spec.uri.toString()))
            if (known != null) last = known
            val ua = known ?: last ?: USER_AGENT
            spec.withAdditionalHeaders(mapOf("User-Agent" to ua))
        }
    }

    /** Erro com cara de porta fechada pelo servidor (vale testar outro jeito de pedir)? */
    fun refused(code: Int?, e: PlaybackException): Boolean {
        if (code != null) return code in LIMIT_CODES || code == 404 || code == 406
        var c: Throwable? = e.cause
        while (c != null) {
            if (c is java.net.UnknownHostException && (c.message ?: "").contains(".invalid")) return true
            c = c.cause
        }
        return false
    }

    /** No máximo um teste por servidor a cada 10 min: insistir demais faz o provedor bloquear de vez. */
    fun mayProbe(url: String): Boolean {
        val h = hostOf(url)
        val now = android.os.SystemClock.elapsedRealtime()
        val at = probedAt[h]
        if (at != null && now - at < 600_000L) return false
        probedAt[h] = now
        return true
    }

    private class Outcome(val ok: Boolean, val text: String)

    private fun trace(start: String, ua: String): Outcome {
        val sb = StringBuilder()
        var url = start
        for (hop in 0 until 6) {
            val conn = URL(url).openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = 7_000
                conn.readTimeout = 7_000
                conn.instanceFollowRedirects = false
                conn.setRequestProperty("User-Agent", ua)
                conn.setRequestProperty("Accept", "*/*")
                val code = try {
                    conn.responseCode
                } catch (e: Exception) {
                    return Outcome(false, sb.append(hostOf(url)).append(" -> ").append(e.javaClass.simpleName).toString())
                }
                sb.append(hostOf(url)).append(' ').append(code)
                if (code in 300..399) {
                    val loc = conn.getHeaderField("Location") ?: return Outcome(false, sb.append(" sem-destino").toString())
                    url = URL(URL(url), loc).toString()
                    sb.append(" => ")
                    continue
                }
                if (code in 200..299) {
                    val b = ByteArray(7)
                    var n = 0
                    try {
                        while (n < b.size) {
                            val k = conn.inputStream.read(b, n, b.size - n)
                            if (k < 0) break
                            n += k
                        }
                    } catch (e: Exception) {
                        // sem dados: não serve
                    }
                    // só vale se for vídeo mesmo: página de aviso também responde 200
                    val head = String(b, 0, n, Charsets.ISO_8859_1)
                    val video = head.startsWith("#EXTM3U") || (n > 0 && b[0].toInt() == 0x47) || (conn.contentType ?: "").startsWith("video/")
                    return Outcome(video, sb.append(' ').append((conn.contentType ?: "").take(30)).append(if (video) " VIDEO" else " nao-e-video($n)").toString())
                }
                val msg = try { conn.errorStream?.use { String(it.readBytes(), Charsets.UTF_8) }?.replace(Regex("<[^>]*>|\\s+"), " ")?.trim()?.take(80) } catch (e: Exception) { null }
                if (!msg.isNullOrEmpty()) sb.append(" '").append(scrubUrls(msg)).append("'")
                return Outcome(false, sb.toString())
            } finally {
                conn.disconnect()
            }
        }
        return Outcome(false, sb.append(" redirecionamentos-demais").toString())
    }

    /** Testa formato e identificação em ordem e guarda o que abrir. Devolve (abriu?, rota de cada tentativa). */
    suspend fun probe(ctx: Context, url: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val sb = StringBuilder()
        val hls = if (url.endsWith(".ts") && url.contains("/live/")) url.dropLast(3) + ".m3u8" else url
        val tries = ArrayList<Pair<String, String>>()
        val now = agent(hostOf(url)) ?: USER_AGENT
        val others = AGENTS.filter { it != now }
        if (hls.endsWith(".m3u8")) {
            val ts = hls.dropLast(5) + ".ts"
            tries.add(Pair(hls, now))
            tries.add(Pair(ts, now))
            for (a in others) tries.add(Pair(hls, a))
            for (a in others.take(2)) tries.add(Pair(ts, a))
        } else {
            tries.add(Pair(url, now))
            for (a in others) tries.add(Pair(url, a))
        }
        for ((u, ua) in tries) {
            val o = try { trace(u, ua) } catch (e: Exception) { Outcome(false, "erro:" + e.javaClass.simpleName) }
            sb.append(ua.substringBefore('/').take(12)).append(if (u.endsWith(".ts")) " ts: " else ": ").append(o.text).append('\n')
            if (o.ok) {
                val h = hostOf(url)
                val w = Way(ua, u.endsWith(".ts") && hls.endsWith(".m3u8"))
                ways[h] = w
                ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(h, (w.ua ?: "") + "\n" + (if (w.ts) "ts" else "")).apply()
                return@withContext Pair(true, sb.toString())
            }
            delay(350)
        }
        Pair(false, sb.toString())
    }
}
