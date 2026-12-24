package app.iptvtest

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * Relatórios de erro automáticos. Cada falha é escrita primeiro num arquivo do aparelho e só sai dele quando o servidor
 * confirma: se a internet ou o servidor estiverem fora, nada se perde, vai na próxima vez que o app conseguir.
 * Nunca leva usuário, senha nem link de lista ([scrubUrls] limpa os endereços).
 */
object Reports {
    private const val MAX = 40
    private const val SAME_MS = 24L * 3_600_000L
    private val lock = Mutex()

    private fun file(ctx: Context) = File(ctx.filesDir, "reports.json")
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("iptv_reports", Context.MODE_PRIVATE)

    private fun read(ctx: Context): JSONArray = try { JSONArray(file(ctx).readText()) } catch (e: Exception) { JSONArray() }

    private fun write(ctx: Context, a: JSONArray) {
        try {
            val tmp = File(ctx.filesDir, "reports.tmp")
            tmp.writeText(a.toString())
            tmp.renameTo(file(ctx))
        } catch (e: Exception) {
            // sem espaço: perde só o relatório
        }
    }

    /** Quantos relatórios ainda esperam o servidor. */
    fun waiting(ctx: Context): Int = read(ctx).length()

    /**
     * Guarda o relatório e tenta entregar já. O mesmo problema ([key]) conta só uma vez por dia; as repetições viram um
     * número no relatório seguinte. Devolve true se já chegou ao servidor.
     */
    suspend fun add(ctx: Context, key: String, text: String): Boolean = withContext(Dispatchers.IO) {
        val app = ctx.applicationContext
        val id = lock.withLock {
            val p = prefs(app)
            val now = System.currentTimeMillis()
            val k = key.hashCode().toString()
            val last = p.getLong("t$k", 0L)
            if (now - last in 0 until SAME_MS) {
                p.edit().putInt("n$k", p.getInt("n$k", 0) + 1).apply()
                return@withContext false
            }
            val again = p.getInt("n$k", 0)
            val ed = p.edit()
            if (p.all.size > 400) ed.clear()
            ed.putLong("t$k", now).remove("n$k").apply()
            val at = java.text.SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.US).format(java.util.Date(now))
            val msg = Control.reportHead(app) + "\nquando=" + at + (if (again > 0) " repetiu=$again" else "") + "\n" + scrubUrls(text)
            val all = read(app)
            val keep = JSONArray()
            for (i in maxOf(0, all.length() - MAX + 1) until all.length()) keep.put(all.get(i))
            keep.put(JSONObject().put("id", now).put("m", msg.take(1900)))
            write(app, keep)
            now
        }
        flush(app)
        lock.withLock { val a = read(app); (0 until a.length()).none { a.optJSONObject(it)?.optLong("id") == id } }
    }

    /** Entrega o que está guardado, do mais antigo para o mais novo; para na primeira vez que o servidor não responder. */
    suspend fun flush(ctx: Context) = withContext(Dispatchers.IO) {
        val app = ctx.applicationContext
        lock.withLock {
            var all = read(app)
            var sent = 0
            while (all.length() > 0 && sent < 10) {
                val o = all.optJSONObject(0)
                val ok = if (o == null) true else (Control.deliver(app, o.optString("m")) ?: return@withLock)
                // o servidor respondeu "não" (limite de mensagens, por exemplo): tenta em outras aberturas e desiste na quinta
                if (!ok && o != null && o.optInt("no") < 4) {
                    o.put("no", o.optInt("no") + 1)
                    write(app, all)
                    return@withLock
                }
                val rest = JSONArray()
                for (i in 1 until all.length()) rest.put(all.get(i))
                all = rest
                write(app, all)
                sent++
            }
        }
    }

    /**
     * O próprio Android conta por que o app foi encerrado da última vez: travou (ANR), caiu numa biblioteca nativa ou
     * faltou memória. Isso não passa pelo [CrashLog], então sem esta leitura ninguém ficaria sabendo. Android 11+.
     */
    suspend fun collectExits(ctx: Context) = withContext(Dispatchers.IO) {
        if (Build.VERSION.SDK_INT < 30) return@withContext
        try {
            val p = prefs(ctx)
            val seen = p.getLong("exit_seen", System.currentTimeMillis())
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val exits = am.getHistoricalProcessExitReasons(ctx.packageName, 0, 5).filter { it.timestamp > seen }
            p.edit().putLong("exit_seen", exits.maxOfOrNull { it.timestamp } ?: seen).apply()
            for (x in exits) {
                val what = when (x.reason) {
                    ApplicationExitInfo.REASON_ANR -> "TRAVOU (sem responder)"
                    ApplicationExitInfo.REASON_CRASH_NATIVE -> "CAIU EM BIBLIOTECA NATIVA"
                    // em segundo plano o Android fecha apps o tempo todo: só interessa se estava na frente
                    ApplicationExitInfo.REASON_LOW_MEMORY -> if (x.importance <= 125) "FALTOU MEMORIA" else null
                    else -> null
                } ?: continue
                val tx = StringBuilder("APP ENCERRADO: ").append(what).append("\nmemoria: ").append(x.pss / 1024).append(" MB\n").append((x.description ?: "").take(200)).append('\n')
                if (x.reason == ApplicationExitInfo.REASON_ANR) {
                    val trace = try { x.traceInputStream?.bufferedReader()?.use { r -> r.lineSequence().dropWhile { !it.startsWith("\"main\"") }.take(24).joinToString("\n") } } catch (e: Exception) { null }
                    if (trace != null) tx.append(trace.take(1300))
                }
                add(ctx, "exit|" + x.reason + "|" + x.timestamp, tx.toString())
            }
        } catch (e: Exception) {
            // o aparelho não informa
        }
    }
}

/** Tira usuário/senha de qualquer endereço num texto: fica só o servidor e o último pedaço do caminho. */
internal fun scrubUrls(t: String): String = Regex("https?://[^\\s/\"']+(/[^\\s?\"']*)?(\\?[^\\s\"']*)?").replace(t) { m ->
    // usuário:senha@servidor também some
    val host = m.value.substringAfter("://").substringBefore('/').substringBefore('?').substringAfterLast('@')
    val path = m.groupValues[1]
    val last = path.substringAfterLast('/').substringBefore('?')
    val kind = if (path.isEmpty() || path == "/") "" else if (path.startsWith("/…/")) path else "/…/" + last.replace(Regex("^\\d+"), "#")
    m.value.substringBefore("://") + "://" + host + kind
}
