package app.iptvtest

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

/** Identificação usada só pelos players de vídeo (null = a mesma da API). */
@Volatile var STREAM_UA: String? = null

/**
 * Quando o servidor recusa um canal (403) ou manda para um endereço que não existe (".invalid"), refaz o pedido sem
 * seguir os redirecionamentos, com cada identificação conhecida, e anota a rota (só servidores, nunca usuário/senha).
 * Se alguma identificação abre o canal, é ela que o player passa a usar.
 */
object StreamGate {

    class Outcome(val ok: Boolean, val text: String)

    private val AGENTS = listOf(
        STREAM_DEFAULT,
        "VLC/3.0.20 LibVLC/3.0.20",
        "IPTVSmartersPro/3.1.5",
        "okhttp/4.12.0",
        "Lavf/60.16.100",
    )

    private const val STREAM_DEFAULT = "Mozilla/5.0 (Linux; Android 12; Android TV) IPTV-TEST/0.7.0"

    private fun hostOf(u: String): String = u.substringAfter("://").substringBefore('/').substringBefore('?')

    private fun trace(start: String, ua: String): Outcome {
        val sb = StringBuilder()
        var url = start
        for (hop in 0 until 6) {
            val conn = URL(url).openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = 8_000
                conn.readTimeout = 8_000
                conn.instanceFollowRedirects = false
                conn.setRequestProperty("User-Agent", ua)
                conn.setRequestProperty("Accept", "*/*")
                val code = try {
                    conn.responseCode
                } catch (e: Exception) {
                    sb.append(hostOf(url)).append(" -> ").append(e.javaClass.simpleName)
                    return Outcome(false, sb.toString())
                }
                sb.append(hostOf(url)).append(" ").append(code)
                if (code in 300..399) {
                    val loc = conn.getHeaderField("Location")
                    if (loc == null) return Outcome(false, sb.append(" sem-destino").toString())
                    url = URL(URL(url), loc).toString()
                    sb.append(" => ")
                    continue
                }
                if (code in 200..299) {
                    val ct = conn.contentType ?: ""
                    val head = try {
                        val b = ByteArray(7)
                        val n = conn.inputStream.read(b)
                        if (n > 0) String(b, 0, n, Charsets.ISO_8859_1) else ""
                    } catch (e: Exception) {
                        ""
                    }
                    sb.append(" ").append(ct.take(40)).append(if (head.startsWith("#EXTM3U")) " m3u8" else "")
                    return Outcome(true, sb.toString())
                }
                // recusa: guarda um pedaço do que o servidor disse (sem endereços com senha)
                val msg = try { conn.errorStream?.readBytes()?.let { String(it, Charsets.UTF_8) }?.replace(Regex("\\s+"), " ")?.take(120) } catch (e: Exception) { null }
                if (!msg.isNullOrEmpty()) sb.append(" '").append(msg.replace(Regex("https?://\\S+"), "<url>")).append("'")
                return Outcome(false, sb.toString())
            } finally {
                conn.disconnect()
            }
        }
        return Outcome(false, sb.append(" redirecionamentos-demais").toString())
    }

    /** Testa as identificações em ordem. Devolve (identificação que abriu ou null, relatório da rota de cada uma). */
    suspend fun probe(url: String): Pair<String?, String> = withContext(Dispatchers.IO) {
        val sb = StringBuilder()
        var winner: String? = null
        for (ua in AGENTS) {
            val o = try { trace(url, ua) } catch (e: Exception) { Outcome(false, "erro:" + e.javaClass.simpleName) }
            sb.append("ua=").append(ua.substringBefore('/').take(14)).append(": ").append(o.text).append('\n')
            if (o.ok) {
                winner = ua
                break
            }
        }
        Pair(winner, sb.toString())
    }
}
