package app.iptvtest

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException

class TeamInfo(val id: String, val name: String, val short: String, val logo: String?)

/** Pedido para abrir a tela "onde assistir": canais achados na lista + atalhos. */
class ChannelListRequest(
    val title: String,
    val subtitle: String,
    val hint: String,
    val highlight: List<Channel>,
    val searchQuery: String,
    /** Canais das emissoras que costumam passar (não é garantia de que o jogo está lá). */
    val extra: List<Channel> = emptyList(),
    val extraTitle: String = "",
)

private fun JSONObject.s(key: String): String = if (isNull(key)) "" else optString(key, "")

/**
 * Jogos e agenda de esportes vindos da API pública (sem chave) do site da ESPN.
 * É uma API não oficial: serve para testar agora; depois trocamos por uma fonte com contrato (e pelo nosso servidor).
 * Ela não informa quem transmite no Brasil/Bélgica, por isso "onde passa" vem da lista do provedor.
 */
object SportsApi {

    private const val BASE = "https://site.api.espn.com/apis/site/v2/sports"

    private val teamCache = HashMap<String, List<TeamInfo>>()

    /** null = ainda não sabemos se a ESPN aceita um mês inteiro numa só chamada. */
    @Volatile
    private var rangeOk: Boolean? = null

    // só o que o app usa: a resposta traz também apostas, estatísticas, notícias... (a do tênis passa de 25 MB e estourava
    // a memória da TV quando era lida inteira)
    private val KEEP = setOf(
        "abbreviation", "competitions", "competitors", "date", "description", "displayClock", "displayName", "endDate", "events",
        "homeAway", "href", "id", "leagues", "location", "logo", "logos", "name", "score", "shortDetail", "shortDisplayName",
        "shortName", "sports", "state", "status", "team", "teams", "type",
    )

    private fun slim(r: android.util.JsonReader): Any = when (r.peek()) {
        android.util.JsonToken.BEGIN_OBJECT -> {
            val o = JSONObject()
            r.beginObject()
            while (r.hasNext()) {
                val k = r.nextName()
                if (k in KEEP) o.put(k, slim(r)) else r.skipValue()
            }
            r.endObject()
            o
        }
        android.util.JsonToken.BEGIN_ARRAY -> {
            val a = org.json.JSONArray()
            r.beginArray()
            while (r.hasNext()) a.put(slim(r))
            r.endArray()
            a
        }
        android.util.JsonToken.BOOLEAN -> r.nextBoolean()
        android.util.JsonToken.NULL -> {
            r.nextNull()
            JSONObject.NULL
        }
        else -> r.nextString()
    }

    private suspend fun getJson(url: String): JSONObject = Net.call(url, 20_000, "application/json") { conn ->
        android.util.JsonReader(conn.inputStream.bufferedReader(Charsets.UTF_8)).use { r -> slim(r) as? JSONObject ?: throw IOException("resposta inesperada") }
    }

    /** Os meses (AAAAMM) que cobrem o período. A ESPN aceita mês inteiro, mas não intervalo de datas. */
    private fun months(fromMs: Long, toMs: Long): List<String> {
        val out = LinkedHashSet<String>()
        var t = fromMs
        while (t < toMs) {
            out.add(SportsTime.espnDay(t).take(6))
            t += 20L * SportsTime.DAY
        }
        out.add(SportsTime.espnDay(toMs).take(6))
        return out.toList()
    }

    // ------------------------------------------------------------------ times (para a pessoa escolher)

    suspend fun teams(slug: String): List<TeamInfo> {
        synchronized(teamCache) { teamCache[slug] }?.let { return it }
        val root = getJson("$BASE/soccer/$slug/teams?limit=200")
        val arr = root.optJSONArray("sports")?.optJSONObject(0)
            ?.optJSONArray("leagues")?.optJSONObject(0)
            ?.optJSONArray("teams")
        val out = ArrayList<TeamInfo>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val t = arr.optJSONObject(i)?.optJSONObject("team") ?: continue
                val id = t.s("id")
                val name = t.s("displayName").ifEmpty { t.s("name") }
                if (id.isEmpty() || name.isEmpty() || name.startsWith("TBD")) continue
                val logo = t.optJSONArray("logos")?.optJSONObject(0)?.s("href")?.ifEmpty { null }
                out.add(TeamInfo(id, name, t.s("shortDisplayName").ifEmpty { name }, logo ?: t.s("logo").ifEmpty { null }))
            }
        }
        out.sortBy { Organizer.fold(it.name) }
        if (out.isNotEmpty()) synchronized(teamCache) { teamCache[slug] = out }
        return out
    }

    /** A seleção do país: procura nas listas da Copa do Mundo e da Liga das Nações. */
    suspend fun nationalTeam(c: Country): TeamInfo? {
        val want = Organizer.fold(c.national)
        for (slug in listOf("fifa.world", "uefa.nations")) {
            try {
                val hit = teams(slug).firstOrNull { Organizer.fold(it.name) == want }
                if (hit != null) return hit
            } catch (e: IOException) {
                // tenta a próxima lista
            }
        }
        return null
    }

    // ------------------------------------------------------------------ jogos

    private fun side(c: JSONObject): Side? {
        val t = c.optJSONObject("team") ?: return null
        val id = t.s("id")
        if (id.isEmpty()) return null
        val name = t.s("displayName").ifEmpty { t.s("name") }
        val short = t.s("shortDisplayName").ifEmpty { name }
        val logo = t.s("logo").ifEmpty { t.optJSONArray("logos")?.optJSONObject(0)?.s("href") ?: "" }.ifEmpty { null }
        val names = LinkedHashSet<String>()
        for (k in listOf("displayName", "shortDisplayName", "name", "location")) {
            val f = Organizer.fold(t.s(k))
            if (f.isNotEmpty()) names.add(f)
        }
        return Side(id, name, short, logo, c.s("score").ifEmpty { null }, names.toList())
    }

    private fun parseGames(root: JSONObject, slug: String): List<Game> {
        val lgRaw = root.optJSONArray("leagues")?.optJSONObject(0)?.s("name") ?: ""
        val lgName = SportsData.leagueLabel(slug, lgRaw)
        val events = root.optJSONArray("events") ?: return emptyList()
        val out = ArrayList<Game>()
        for (i in 0 until events.length()) {
            val ev = events.optJSONObject(i) ?: continue
            val comp = ev.optJSONArray("competitions")?.optJSONObject(0) ?: continue
            val cs = comp.optJSONArray("competitors") ?: continue
            val sides = ArrayList<Pair<String, Side>>()
            for (j in 0 until cs.length()) {
                val c = cs.optJSONObject(j) ?: continue
                val sd = side(c) ?: continue
                sides.add(Pair(c.s("homeAway"), sd))
            }
            if (sides.size < 2) continue
            val home = sides.firstOrNull { it.first == "home" }?.second ?: sides[0].second
            val away = sides.firstOrNull { it.first == "away" }?.second ?: sides[1].second

            val st = ev.optJSONObject("status") ?: comp.optJSONObject("status")
            val type = st?.optJSONObject("type")
            val what = (type?.s("name") ?: "") + " " + (type?.s("description") ?: "")
            if (what.contains("postpone", true) || what.contains("cancel", true)) continue
            val state = when (type?.s("state")) {
                "in" -> 1
                "post" -> 2
                else -> 0
            }
            val shortD = type?.s("shortDetail") ?: ""
            val clock = st?.s("displayClock") ?: ""
            val detail = when {
                state != 1 -> ""
                shortD.equals("HT", true) || what.contains("half", true) -> tr("Intervalo")
                clock.isNotEmpty() && clock != "0'" -> clock
                else -> shortD
            }
            val start = SportsTime.parseIso(ev.s("date").ifEmpty { comp.s("date") })
            if (start == 0L) continue
            out.add(Game(ev.s("id"), slug, lgName, start, state, detail, home, away))
        }
        return out
    }

    private suspend fun scoreboard(slug: String, dates: String): List<Game> =
        parseGames(getJson("$BASE/soccer/$slug/scoreboard?dates=$dates&limit=300"), slug)

    /** Jogos da competição num período, com um pedido por mês (antes era um por dia: até 10 vezes mais pedidos). */
    private suspend fun period(slug: String, fromMs: Long, toMs: Long): List<Game> =
        months(fromMs, toMs).flatMap { scoreboard(slug, it) }.filter { it.startMs in (fromMs - SportsTime.DAY)..(toMs + SportsTime.DAY) }

    /**
     * Jogos dos times escolhidos (de ontem até duas semanas à frente, quando a ESPN aceita intervalo;
     * senão procura dia a dia: hoje, amanhã e, para quem estiver sem jogo, os próximos dias).
     */
    suspend fun gamesFor(teams: List<FavTeam>): List<Game> = coroutineScope {
        val ids = HashSet<String>()
        for (t in teams) ids.add(t.id)
        val leagues = teams.flatMap { it.leagues }.distinct()
        val now = System.currentTimeMillis()
        val found = LinkedHashMap<String, Game>()
        var ok = 0
        val sem = Semaphore(5)

        suspend fun load(slugs: List<String>, get: suspend (String) -> List<Game>) {
            val res = slugs.map { slug ->
                async(Dispatchers.IO) {
                    sem.withPermit {
                        try {
                            get(slug)
                        } catch (e: Exception) {
                            null
                        }
                    }
                }
            }.awaitAll()
            for (r in res) {
                if (r == null) continue
                ok++
                for (g in r) if (ids.contains(g.home.id) || ids.contains(g.away.id)) found[g.key] = g
            }
        }

        if (rangeOk != false) {
            load(leagues) { period(it, now - SportsTime.DAY, now + 14L * SportsTime.DAY) }
            if (ok > 0) {
                rangeOk = true
                return@coroutineScope found.values.toList()
            }
        }

        // plano B: dia a dia
        load(leagues) { scoreboard(it, SportsTime.espnDay(now)) }
        load(leagues) { scoreboard(it, SportsTime.espnDay(now + SportsTime.DAY)) }
        var d = 2L
        while (d <= 10L) {
            val lacking = teams.filter { t ->
                found.values.none { (it.home.id == t.id || it.away.id == t.id) && it.state != 2 && it.startMs >= now - 3L * 3_600_000L }
            }
            if (lacking.isEmpty()) break
            val day = SportsTime.espnDay(now + d * SportsTime.DAY)
            load(lacking.flatMap { it.leagues }.distinct()) { scoreboard(it, day) }
            d++
        }
        if (ok == 0) throw IOException(tr("Sem resposta do serviço de jogos."))
        if (rangeOk == null) rangeOk = false
        found.values.toList()
    }

    /**
     * Todos os jogos das competições [slugs] entre [fromMs] e [toMs]. Tenta o intervalo de datas numa chamada só
     * por competição; se a ESPN não aceitar, procura dia a dia (no máximo 10 dias). Competição que der erro é ignorada;
     * só falha se nenhuma responder.
     */
    suspend fun leagueGames(slugs: List<String>, fromMs: Long, toMs: Long): List<Game> = coroutineScope {
        val list = slugs.distinct()
        if (list.isEmpty()) return@coroutineScope emptyList()
        val found = LinkedHashMap<String, Game>()
        var ok = 0
        val sem = Semaphore(5)

        suspend fun load(get: suspend (String) -> List<Game>) {
            val res = list.map { slug ->
                async(Dispatchers.IO) {
                    sem.withPermit {
                        try {
                            get(slug)
                        } catch (e: Exception) {
                            null
                        }
                    }
                }
            }.awaitAll()
            for (r in res) {
                if (r == null) continue
                ok++
                for (g in r) found[g.key] = g
            }
        }

        val first = SportsTime.espnDay(fromMs)
        val last = SportsTime.espnDay(toMs)
        if (first == last) {
            load { scoreboard(it, first) }
        } else {
            if (rangeOk != false) {
                load { period(it, fromMs, toMs) }
                if (ok > 0) rangeOk = true
            }
            if (ok == 0) {
                var t = fromMs
                var n = 0
                while (SportsTime.espnDay(t) <= last && n < 10) {
                    val day = SportsTime.espnDay(t)
                    load { scoreboard(it, day) }
                    t += SportsTime.DAY
                    n++
                }
                if (rangeOk == null) rangeOk = false
            }
        }
        if (ok == 0) throw IOException(tr("Sem resposta do serviço de jogos."))
        found.values.toList()
    }

    // ------------------------------------------------------------------ outros esportes (só eventos)

    private fun parseEvents(root: JSONObject, kind: SportKind, tag: String, now: Long): List<SportEvent> {
        val events = root.optJSONArray("events") ?: return emptyList()
        val out = ArrayList<SportEvent>()
        for (i in 0 until events.length()) {
            val ev = events.optJSONObject(i) ?: continue
            var name = ev.s("name").ifEmpty { ev.s("shortName") }
            if (name.isEmpty()) continue
            if (tag.isNotEmpty()) name = "$tag · $name"
            var start = SportsTime.parseIso(ev.s("date"))
            var end = SportsTime.parseIso(ev.s("endDate"))
            if (kind == SportKind.F1) {
                // a data que interessa é a da corrida, não a do primeiro treino
                val comps = ev.optJSONArray("competitions")
                if (comps != null) {
                    for (j in 0 until comps.length()) {
                        val c = comps.optJSONObject(j) ?: continue
                        val ab = c.optJSONObject("type")?.s("abbreviation") ?: ""
                        if (ab.equals("Race", true)) {
                            val d = SportsTime.parseIso(c.s("date"))
                            if (d > 0L) {
                                start = d
                                end = d + 2L * 3_600_000L
                            }
                        }
                    }
                }
            }
            if (start == 0L) continue
            if (end == 0L) end = start + 4L * 3_600_000L
            val esp = ev.optJSONObject("status")?.optJSONObject("type")?.s("state") ?: ""
            val state = when {
                esp == "in" -> 1
                esp == "post" -> 2
                esp == "pre" -> 0
                now in start..end -> 1
                now < start -> 0
                else -> 2
            }
            out.add(SportEvent(kind, ev.s("id"), name, start, end, state))
        }
        return out
    }

    private fun best(list: List<SportEvent>, now: Long): SportEvent? {
        val open = list.filter { it.state != 2 && it.endMs >= now - 3_600_000L }
        return open.firstOrNull { it.state == 1 } ?: open.minByOrNull { it.startMs }
    }

    private suspend fun nextEvent(kind: SportKind, path: String, tag: String): SportEvent? {
        val now = System.currentTimeMillis()
        try {
            val pick = best(parseEvents(getJson("$BASE/$path/scoreboard"), kind, tag, now), now)
            if (pick != null) return pick
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // cai para o calendário dos próximos meses
        }
        // mês a mês, até achar (vira o ano sem problema)
        for (m in months(now, now + 100L * SportsTime.DAY)) {
            try {
                val pick = best(parseEvents(getJson("$BASE/$path/scoreboard?dates=$m"), kind, tag, now), now)
                if (pick != null) return pick
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // tenta o mês seguinte
            }
        }
        return null
    }

    /** O próximo (ou o que está rolando) de cada esporte: Fórmula 1, UFC e tênis. */
    suspend fun sportEvents(): Map<SportKind, SportEvent> = coroutineScope {
        val f1 = async { nextEvent(SportKind.F1, "racing/f1", "") }
        val ufc = async { nextEvent(SportKind.UFC, "mma/ufc", "") }
        val atp = async { nextEvent(SportKind.TENNIS, "tennis/atp", "ATP") }
        val wta = async { nextEvent(SportKind.TENNIS, "tennis/wta", "WTA") }
        val out = LinkedHashMap<SportKind, SportEvent>()
        f1.await()?.let { out[SportKind.F1] = it }
        ufc.await()?.let { out[SportKind.UFC] = it }
        val tennis = listOfNotNull(atp.await(), wta.await())
        val t = tennis.firstOrNull { it.state == 1 } ?: tennis.minByOrNull { it.startMs }
        if (t != null) out[SportKind.TENNIS] = t
        out
    }
}
