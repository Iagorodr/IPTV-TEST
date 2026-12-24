package app.iptvtest

import android.content.Context
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.UUID

/**
 * Controle básico de quem usa o app (para quem desenvolve): cada instalação tem um código anônimo e avisa que está
 * em uso. O servidor devolve se o acesso está liberado e, se houver, um aviso para mostrar na tela.
 * Não sai daqui o link da lista, usuário, senha nem o que a pessoa assiste. Só: código, versão, modelo e país do aparelho.
 */
object Control {
    private const val BASE = "https://zjbajnhnexsxthigokhg.supabase.co/rest/v1/rpc/"

    // chave pública (publishable) do projeto: só deixa chamar a função "ping", não lê nem altera tabelas
    private const val KEY = "sb_publishable_REBiG8eo1E96bSyY1ih1aQ_QxbXS2Li"

    /** [status]: "active" (liberado), "pending" (esperando liberação) ou "blocked" (suspenso).
     * [noticeKind]: "aviso" (mensagem geral) ou "suporte" (resposta de uma mensagem do Fale com a gente). */
    class Reply(val status: String, val notice: String?, val noticeId: Int, val noticeSecs: Int = 0, val noticeKind: String = "aviso")

    /** Uma mensagem já mandada por este aparelho no Fale com a gente, com a resposta se já tiver. */
    class FeedbackItem(val kind: String, val message: String, val reply: String?, val createdAt: Long, val repliedAt: Long)

    /** "2026-11-03T20:49:12.345+00:00" -> milissegundos (ignora frações e fuso: o servidor sempre manda UTC). */
    private fun parseIsoUtc(s: String): Long = try {
        val core = s.substringBefore('.').substringBefore('+')
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.ROOT)
        fmt.timeZone = java.util.TimeZone.getTimeZone("UTC")
        fmt.parse(core)?.time ?: 0L
    } catch (e: Exception) {
        0L
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("iptv_control", Context.MODE_PRIVATE)

    fun installId(ctx: Context): String {
        val p = prefs(ctx)
        var id = p.getString("id", null)
        if (id.isNullOrEmpty()) {
            id = UUID.randomUUID().toString()
            p.edit().putString("id", id).apply()
        }
        return id
    }

    /** Os 6 primeiros caracteres do código: é o que a pessoa lê para o desenvolvedor. */
    fun shortCode(ctx: Context): String = installId(ctx).take(6).uppercase(Locale.ROOT)

    /** Último estado conhecido. Aparelho que nunca falou com o servidor começa como "pending": só vale depois da liberação. */
    fun cachedStatus(ctx: Context): String = prefs(ctx).getString("status", "pending") ?: "pending"

    fun lastSeenNotice(ctx: Context): Int = prefs(ctx).getInt("notice_seen", 0)

    fun markNoticeSeen(ctx: Context, id: Int) {
        prefs(ctx).edit().putInt("notice_seen", id).apply()
    }

    private fun versionText(ctx: Context): String = try {
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        @Suppress("DEPRECATION")
        (pi.versionName ?: "?") + "." + pi.versionCode
    } catch (e: Exception) {
        "?"
    }

    // emulador dos testes automáticos: não fala com o servidor, para não aparecer no painel como se fosse uma pessoa
    private val EMULATOR = Build.MODEL.contains("sdk_gphone") || Build.MODEL.contains("AOSP TV on x86") || Build.HARDWARE == "ranchu"

    // servidor fora do ar (ou em pausa): espera cada vez mais antes de tentar de novo, para não gastar rede à toa
    @Volatile private var downUntil = 0L
    @Volatile private var fails = 0

    /** Chama uma função do servidor. Devolve o JSON da resposta ou null se não deu. [force] ignora a espera. */
    private fun call(fn: String, body: JSONObject, force: Boolean = false): String? {
        if (EMULATOR) return null
        val now = android.os.SystemClock.elapsedRealtime()
        if (!force && now < downUntil) return null
        return try {
            val conn = URL(BASE + fn).openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = 8_000
                conn.readTimeout = 10_000
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setRequestProperty("apikey", KEY)
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                if (code >= 500) throw java.io.IOException("HTTP $code")
                fails = 0
                downUntil = 0L
                if (code !in 200..299) null
                else conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            } finally {
                conn.disconnect()
            }
        } catch (e: Exception) {
            fails++
            downUntil = now + longArrayOf(30_000L, 60_000L, 180_000L, 600_000L)[(fails - 1).coerceIn(0, 3)]
            null
        }
    }

    /** Cabeçalho comum dos relatórios: versão do app, aparelho e Android. */
    fun reportHead(ctx: Context): String = "[RELATÓRIO DE ERRO] v" + versionText(ctx) + " · " +
        (Build.MANUFACTURER + " " + Build.MODEL).trim() + " · Android " + Build.VERSION.RELEASE

    /** Entrega um relatório já pronto. true = recebido, false = o servidor respondeu que não, null = não deu para falar com ele. */
    fun deliver(ctx: Context, msg: String): Boolean? {
        val body = JSONObject()
            .put("p_id", installId(ctx))
            .put("p_kind", "problema")
            .put("p_message", msg.take(1900))
            .put("p_contact", "")
        val txt = call("send_feedback", body) ?: return null
        return try { JSONObject(txt).optBoolean("ok", false) } catch (e: Exception) { false }
    }

    fun clearRequest(ctx: Context) {
        if (requestedAt(ctx) > 0L) prefs(ctx).edit().remove("req_at").apply()
    }

    fun requestedAt(ctx: Context): Long = prefs(ctx).getLong("req_at", 0L)

    /** Pedido de liberação de quem foi bloqueado. Devolve true se o servidor recebeu. */
    suspend fun requestAccess(ctx: Context, name: String, email: String, phone: String): Boolean = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("p_id", installId(ctx))
            .put("p_name", name)
            .put("p_email", email)
            .put("p_phone", phone)
        val txt = call("request_access", body, force = true) ?: return@withContext false
        val ok = try {
            JSONObject(txt).optBoolean("ok", false)
        } catch (e: Exception) {
            false
        }
        if (ok) prefs(ctx).edit().putLong("req_at", System.currentTimeMillis()).apply()
        ok
    }

    /** Avisa que o app está em uso e pega o estado. Devolve null se não deu para falar com o servidor. */
    suspend fun ping(ctx: Context, newSession: Boolean, name: String = "", lang: String = "", tz: String = "", kids: Boolean = false, force: Boolean = false): Reply? = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("p_id", installId(ctx))
            .put("p_version", versionText(ctx))
            .put("p_model", (Build.MANUFACTURER + " " + Build.MODEL).trim())
            .put("p_country", Locale.getDefault().country)
            .put("p_new_session", newSession)
            .put("p_name", name)
            .put("p_lang", lang)
            .put("p_tz", tz)
            .put("p_kids", kids)
        reply(ctx, call("ping_v2", body, force), registered = true)
    }

    private fun reply(ctx: Context, txt: String?, registered: Boolean): Reply? = try {
        val o = JSONObject(txt ?: "")
        if (!registered && o.isNull("status")) {
            null // aparelho ainda não registrado
        } else {
            val status = o.optString("status").ifEmpty { "pending" }
            val notice = if (o.isNull("notice")) null else o.optString("notice").trim().ifEmpty { null }
            prefs(ctx).edit().putString("status", status).apply()
            Reply(status, notice, o.optInt("notice_id", 0), o.optInt("notice_secs", 0), o.optString("notice_kind", "aviso"))
        }
    } catch (e: Exception) {
        null
    }

    /** Até 20 mensagens que este aparelho já mandou no Fale com a gente, mais novas primeiro, com a resposta se já tiver. */
    suspend fun myFeedback(ctx: Context): List<FeedbackItem> = withContext(Dispatchers.IO) {
        val out = ArrayList<FeedbackItem>()
        try {
            val o = JSONObject(call("my_feedback", JSONObject().put("p_id", installId(ctx)), force = true) ?: "")
            val arr = if (o.optBoolean("ok", false)) o.optJSONArray("items") else null
            for (i in 0 until (arr?.length() ?: 0)) {
                val f = arr?.optJSONObject(i) ?: continue
                out.add(
                    FeedbackItem(
                        kind = f.optString("kind"),
                        message = f.optString("message"),
                        reply = if (f.isNull("reply")) null else f.optString("reply").ifEmpty { null },
                        createdAt = parseIsoUtc(f.optString("created_at")),
                        repliedAt = if (f.isNull("replied_at")) 0L else parseIsoUtc(f.optString("replied_at")),
                    ),
                )
            }
        } catch (e: Exception) {
            // sem servidor: a tela mostra a lista vazia
        }
        out
    }

    /** Pergunta só o estado e o aviso (leve, sem contar uso): é o que faz o aviso chegar em segundos. */
    suspend fun poll(ctx: Context): Reply? = withContext(Dispatchers.IO) {
        reply(ctx, call("poll_notice", JSONObject().put("p_id", installId(ctx))), registered = false)
    }
}
