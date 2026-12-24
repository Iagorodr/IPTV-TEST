package app.iptvtest

import java.text.Normalizer
import java.util.Locale

/**
 * Pega o catálogo cru do provedor e organiza:
 *  - um card por título (dublado, legendado, 4K e cópias ficam dentro dele);
 *  - gêneros e plataformas a partir do NOME das categorias do provedor;
 *  - um card por canal (SD/HD/FHD/4K/H265 e servidores viram "fontes");
 *  - conteúdo adulto fora (só pelo nome da categoria, como combinado).
 */
object Organizer {

    private val WS = Regex("\\s+")

    /** Minúsculas, sem acento, só letras e números separados por um espaço. */
    fun fold(s: String): String {
        val d = Normalizer.normalize(s.lowercase(Locale.ROOT), Normalizer.Form.NFD)
        val sb = StringBuilder(d.length)
        var lastSpace = true
        for (ch in d) {
            if (Character.getType(ch) == Character.NON_SPACING_MARK.toInt()) continue
            if (ch.isLetterOrDigit()) {
                sb.append(ch)
                lastSpace = false
            } else if (!lastSpace) {
                sb.append(' ')
                lastSpace = true
            }
        }
        return sb.toString().trim()
    }

    /** Letra/número sobrescrito ou de modificador (ᴬ ᵇ ⁴ ³ ʰ ⱽ ...). */
    fun isSuper(ch: Char): Boolean {
        val c = ch.code
        return (c in 0x1D2C..0x1D6A) || (c in 0x1D9B..0x1DBF) || (c in 0x2070..0x209F) || (c in 0x02B0..0x02FF) ||
            c == 0x2C7D || c == 0x00B2 || c == 0x00B3 || c == 0x00B9 || c == 0x1D43 || c == 0x1D47
    }

    /** Converte letras enfeitadas em normais ("⁴ᴷ ᴴᴰᴿ" → "4K HDR"), para ler qualidade e país. */
    fun plain(s: String): String {
        var fancy = false
        for (ch in s) if (ch.code > 0x2AF) { fancy = true; break }
        return if (fancy) Normalizer.normalize(s, Normalizer.Form.NFKC) else s
    }

    private fun cleanName(raw: String?): String {
        if (raw == null) return ""
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            if (ch == '‎' || ch == '‏' || ch == '​' || ch == '﻿') continue
            // letrinhas sobrescritas que o provedor usa como enfeite ("ᴿᴬᵂ", "⁴ᴷ", "ⱽᴵᴾ"): somem do nome mostrado
            if (isSuper(ch)) {
                sb.append(' ')
                continue
            }
            if (ch.isWhitespace() || ch == ' ') sb.append(' ') else sb.append(ch)
        }
        return WS.replace(sb.toString(), " ").trim()
    }

    // ------------------------------------------------------------------
    // Nome do título: tags (L) legendado, (4K), (CAM)
    // ------------------------------------------------------------------

    private class Parsed(val base: String, val leg: Boolean, val k4: Boolean, val cam: Boolean, val year: String = "", val cc: String = "")

    private val TAG_PRE = Regex("^\\((L|4K|CAM)\\)\\s*", RegexOption.IGNORE_CASE)
    private val TAG_SUF = Regex("\\s*\\((L|4K|CAM)\\)\\s*$", RegexOption.IGNORE_CASE)

    private fun parseName(raw: String?): Parsed {
        var n = cleanName(raw)
        var leg = false
        var k4 = false
        var cam = false
        var changed = true
        while (changed) {
            changed = false
            val m1 = TAG_PRE.find(n)
            if (m1 != null) {
                val tag = m1.groupValues[1].uppercase(Locale.ROOT)
                if (tag == "L") leg = true else if (tag == "4K") k4 = true else cam = true
                n = n.substring(m1.range.last + 1).trim()
                changed = true
                continue
            }
            val m2 = TAG_SUF.find(n)
            if (m2 != null) {
                val tag = m2.groupValues[1].uppercase(Locale.ROOT)
                if (tag == "L") leg = true else if (tag == "4K") k4 = true else cam = true
                n = n.substring(0, m2.range.first).trim()
                changed = true
            }
        }
        // listas de vários países: "FR - Título (2026) (SE)" vira "Título"; a sigla do país já vem da categoria
        var yr = ""
        var ncc = ""
        var nk4 = false
        // prefixo composto: "4K-FR-HDR - Moana", "FR|MULTI: Título"
        val combo = LEAD_COMBO.find(n)
        if (combo != null) {
            val toks = combo.groupValues[1].split('-', '_', ' ', '|').filter { it.isNotEmpty() }
            if (toks.isNotEmpty() && toks.all { t -> val u = t.uppercase(Locale.ROOT); Countries.isCodeToken(u) || PLATFORM_CODES.contains(u) || QUALITY_TOKENS.contains(u) }) {
                val rest = n.substring(combo.range.last + 1).trim()
                if (rest.length >= 2) {
                    n = if (toks.any { it.equals("TOP", true) }) TOP_NUM.replace(rest, "") else rest
                    for (t in toks) {
                        val u = t.uppercase(Locale.ROOT)
                        if (u == "4K" || u == "UHD") nk4 = true
                        if (ncc.isEmpty() && REGION_TOKENS.containsKey(u)) ncc = REGION_TOKENS.getValue(u)
                        if (ncc.isEmpty() && Countries.isCodeToken(u) && !QUALITY_TOKENS.contains(u)) ncc = Countries.canon(u)
                    }
                }
            }
        }
        for (round in 0 until 3) {
            val before = n
            val mp = LEAD_PREFIX.find(n)
            if (mp != null) {
                val tok = mp.groupValues[1]
                if (Countries.isCodeToken(tok) || PLATFORM_CODES.contains(tok.uppercase(Locale.ROOT)) || tok.endsWith("+")) {
                    if (ncc.isEmpty() && Countries.isCodeToken(tok)) ncc = Countries.canon(tok)
                    val rest = n.substring(mp.range.last + 1).trim()
                    if (rest.length >= 2) n = rest
                }
            }
            val my = TRAIL_YEAR.find(n)
            if (my != null) {
                val rest = n.substring(0, my.range.first).trim()
                if (rest.length >= 2) {
                    if (yr.isEmpty()) yr = my.groupValues[1]
                    n = rest
                }
            }
            val mc = TRAIL_CODE.find(n)
            if (mc != null) {
                val rest = n.substring(0, mc.range.first).trim()
                if (rest.length >= 2) n = rest
            }
            if (n == before) break
        }
        return Parsed(n, leg, k4 || nk4, cam, yr, ncc)
    }

    private val DIVIDER = Regex("""^\s*([#=*~•_\-]{3,}|[▬━─═]{2,})|([#=*~_\-]{3,})\s*$""")
    private val LEAD_COMBO = Regex("^([A-Za-z0-9+]{1,6}(?:[-_|][A-Za-z0-9+]{1,6}){0,4})\\s*[-|:]\\s+")
    private val XXX = Regex("^\\s*XXX\\b")
    private val TOP_NUM = Regex("^\\d{1,3}\\.\\s+")
    private val REGION_TOKENS = mapOf("SC" to "NORDIC", "AS" to "ASIA", "QC" to "QC", "LA" to "LAT")
    private val QUALITY_TOKENS = setOf(
        "SC", "SOC", "S0C", "TOP", "AS", "UNV", "MV", "PRMT", "VP", "DO", "JO", "FIFA+", "MRVL", "DWA", "CAM", "DSC", "DSC+",
        "DSC+S", "S", "NICK", "PCOK", "CR", "SHWT", "SUBS", "CD", "SAS", "AC", "EQC", "4M", "K", "QC", "LA", "NORDIC",
        "AMZ", "NF", "D+", "A+", "P+", "MAX", "SKY","4K", "UHD", "HDR", "HDR10", "DV", "FHD", "HD", "SD", "HEVC", "H265", "MULTI", "VOST", "VOSTFR", "VO", "VF", "VFF", "VFQ", "DUAL", "LEG", "DUB", "SUB", "3D", "IMAX")
    private val LEAD_PREFIX = Regex("^([A-Z][A-Z0-9+]{1,3})\\s*[-|:]\\s+")
    private val TRAIL_YEAR = Regex("\\s*[(\\[]((?:19|20)\\d\\d)[)\\]]\\s*$")
    private val TRAIL_CODE = Regex("\\s*[(\\[]([A-Z]{2,3})[)\\]]\\s*$")
    private val PLATFORM_CODES = setOf(
        "NF", "NFX", "AMZ", "APV", "ATV", "ATP", "DSNP", "DNP", "DSN", "HBO", "HMX", "MAX", "PMT", "PRM", "HLU", "HULU",
        "STZ", "SKY", "P+", "D+", "A+", "AP+", "HBO+", "NF+", "PV", "AMZN", "ATVP", "CR", "GP", "GLB", "STAR", "STAR+", "MUBI", "SHOW", "CRU", "GPL", "CNP", "TVP", "PCK", "UNI", "DIS", "YT", "SHO", "ROK", "TUB", "PLT", "CRA",
    )

    // ------------------------------------------------------------------
    // Categorias do provedor -> gênero / plataforma
    // ------------------------------------------------------------------

    private val GENRES: Map<String, String> = mapOf(
        "acao" to "Ação", "action" to "Ação",
        "aventura" to "Aventura", "adventure" to "Aventura",
        "animacao" to "Animação", "animation" to "Animação",
        "anime" to "Anime",
        "biografia" to "Biografia",
        "classicos" to "Clássicos",
        "comedia" to "Comédia", "comedy" to "Comédia",
        "crime" to "Crime",
        "documentarios" to "Documentários", "documentario" to "Documentários", "documentary" to "Documentários",
        "drama" to "Drama",
        "familia" to "Família", "family" to "Família",
        "fantasia" to "Fantasia", "fantasy" to "Fantasia",
        "faroeste" to "Faroeste", "western" to "Faroeste",
        "ficcao cientifica" to "Ficção Científica", "sci fi" to "Ficção Científica", "science fiction" to "Ficção Científica",
        "guerra" to "Guerra", "war" to "Guerra",
        "historia" to "História", "history" to "História",
        "infantil" to "Infantil", "kids" to "Infantil",
        "misterio" to "Mistério", "mystery" to "Mistério",
        "musica" to "Música", "music" to "Música",
        "policial" to "Policial",
        "romance" to "Romance",
        "suspense" to "Suspense", "thriller" to "Suspense",
        "terror" to "Terror", "horror" to "Terror",
        "nacionais" to "Nacionais",
        "religiosos" to "Religiosos",
        "dorama" to "Dorama",
        "reality" to "Reality",
        "shows" to "Shows",
        "tokusatsu" to "Tokusatsu",
        "turcas" to "Turcas",
        // outras línguas (listas de vários países)
        "accion" to "Ação", "aktion" to "Ação", "azione" to "Ação",
        "aventuras" to "Aventura", "abenteuer" to "Aventura", "avventura" to "Aventura",
        "animacion" to "Animação", "animazione" to "Animação", "dessin anime" to "Animação", "dessins animes" to "Animação", "trickfilm" to "Animação",
        "comedie" to "Comédia", "comedias" to "Comédia", "commedia" to "Comédia", "komodie" to "Comédia",
        "documentales" to "Documentários", "documentaires" to "Documentários", "documentaire" to "Documentários", "dokumentation" to "Documentários", "dokumentationen" to "Documentários", "documentari" to "Documentários",
        "drame" to "Drama", "drammatico" to "Drama", "dramma" to "Drama",
        "terreur" to "Terror", "horreur" to "Terror", "epouvante" to "Terror", "miedo" to "Terror", "paura" to "Terror", "grusel" to "Terror",
        "ciencia ficcion" to "Ficção Científica", "fantascienza" to "Ficção Científica", "science fiction" to "Ficção Científica",
        "fantastique" to "Fantasia", "fantastico" to "Fantasia",
        "romantique" to "Romance", "romantico" to "Romance", "romantik" to "Romance", "romantica" to "Romance",
        "krimi" to "Crime", "policier" to "Policial", "policiaco" to "Policial",
        "guerre" to "Guerra", "krieg" to "Guerra", "guerra" to "Guerra",
        "familial" to "Família", "familie" to "Família", "famiglia" to "Família", "familiar" to "Família",
        "enfants" to "Infantil", "ninos" to "Infantil", "kinder" to "Infantil", "bambini" to "Infantil", "jeunesse" to "Infantil",
        "mysterio" to "Mistério", "misterio" to "Mistério", "mystere" to "Mistério",
        "biography" to "Biografia", "biographie" to "Biografia", "biografia" to "Biografia",
        "historique" to "História", "geschichte" to "História", "storia" to "História",
    )

    private val GENERIC_PREFIX = listOf("filmes ", "filme ", "movies ", "movie ", "films ", "film ", "peliculas ", "pelicula ", "series ", "serie ", "serien ", "tv shows ", "shows ", "vod ")

    /** O gênero que o nome de uma categoria indica, mesmo com prefixo de país ("BR | FILMES | AÇÃO") ou palavra genérica. */
    private fun genreOfName(cleaned: String): String? {
        for (seg in cleaned.split('|', '/', '·', ':', '-', '–', '—', '(', ')', '[', ']')) {
            var f = fold(seg)
            if (f.isEmpty()) continue
            for (p in GENERIC_PREFIX) if (f.startsWith(p)) { f = f.removePrefix(p).trim(); break }
            val g = GENRES[f]
            if (g != null) return g
        }
        return null
    }

    private val GENRE_EXTRA: Map<String, List<String>> = mapOf(
        "acao e aventura" to listOf("Ação", "Aventura"),
        "action adventure" to listOf("Ação", "Aventura"),
        "sci fi fantasy" to listOf("Ficção Científica", "Fantasia"),
        "ficcao cientifica e fantasia" to listOf("Ficção Científica", "Fantasia"),
        "guerra e politica" to listOf("Guerra"),
        "war politics" to listOf("Guerra"),
        "soap" to listOf("Novelas"),
        "novela" to listOf("Novelas"),
    )

    private val PLATFORMS: List<Pair<String, String>> = listOf(
        "netflix" to "Netflix",
        "prime" to "Prime Video",
        "amazon" to "Prime Video",
        "disney" to "Disney+",
        "hbo" to "HBO Max",
        "apple" to "Apple TV+",
        "globo play" to "Globoplay",
        "globoplay" to "Globoplay",
        "paramount" to "Paramount+",
        "telecine" to "Telecine",
        "looke" to "Looke",
        "universal" to "Universal+",
        "crunchyroll" to "Crunchyroll",
        "star+" to "Star+",
        "starz" to "Starz",
        "discovery" to "Discovery+",
        "brasil paralelo" to "Brasil Paralelo",
    )

    private fun genreFromText(text: String): List<String> {
        val out = ArrayList<String>()
        for (part in text.split(',', '/', '|')) {
            val f = fold(part)
            if (f.isEmpty()) continue
            val extra = GENRE_EXTRA[f]
            if (extra != null) {
                out.addAll(extra)
                continue
            }
            val g = GENRES[f]
            if (g != null) out.add(g)
        }
        return out
    }

    private class CatInfo(
        val adult: Boolean,
        val genre: String?,
        val platform: String?,
        val leg: Boolean,
        val launch: Boolean,
        val k4: Boolean,
    )

    /** Categoria de lançamentos nos idiomas das listas (texto já sem acento e em minúsculas). */
    private val LAUNCH = Regex(
        "lancamento|\\bnovidades\\b|\\bestreias?\\b|\\bestrenos?\\b|\\bnovedades\\b|\\brecien (llegad|agregad|anadid)|" +
            "\\bnouveautes?\\b|\\bnouveaux (films|ajouts)|\\bnouvelles (series|sorties)|\\bdernieres sorties\\b|" +
            "\\bnew (release|movies|films|series|added|arrival)|\\b(latest|newest) (release|movies|films|series)|\\brecently (added|released)|\\bjust added\\b|" +
            "\\bnovita\\b|\\bnuove uscite\\b|\\bultime uscite\\b|\\bneuheiten\\b|\\bneuerscheinung|\\bneue (filme|serien)\\b|" +
            "\\bnieuwe? (films|series|releases)\\b|\\bnieuwste\\b|\\bnieuw toegevoegd\\b",
    )

    /**
     * Ordem dos lançamentos como a lista manda: o lugar de cada título dentro da categoria. Se a data de inclusão mostra
     * que a lista vem do mais velho para o mais novo, vira ao contrário, para o mais novo abrir a fileira. Com várias
     * categorias (uma por idioma ou por lista), elas se alternam: o 1º de cada, o 2º de cada...
     */
    private fun launchOrder(byCat: Map<String, List<Pair<String, Long>>>): Map<String, Int> {
        val pos = HashMap<String, Int>()
        val n = byCat.size
        for ((ci, l0) in byCat.values.withIndex()) {
            var up = 0
            var down = 0
            for (i in 1 until l0.size) {
                val a = l0[i - 1].second
                val b = l0[i].second
                if (a <= 0L || b <= 0L) continue
                if (b > a) up++ else if (b < a) down++
            }
            val l = if (up > down * 2 && up >= 3) l0.asReversed() else l0
            var rank = 0
            val seen = HashSet<String>()
            for ((key, _) in l) {
                if (!seen.add(key)) continue
                val p = rank * n + ci + 1
                rank++
                val old = pos[key]
                if (old == null || p < old) pos[key] = p
            }
        }
        return pos
    }

    private fun classify(name: String): CatInfo {
        val cleaned = cleanName(name)
        val adult = isAdultCategory(cleaned)
        val low = cleaned.lowercase(Locale.ROOT)
        var f = fold(cleaned)
        val leg = low.startsWith("(l)") || f == "legendados"
        if (leg && f.startsWith("l ")) f = f.substring(2)
        val core = f.removePrefix("series ").removePrefix("serie ").trim()
        var genre: String? = GENRES[core] ?: genreOfName(cleaned)
        if (genre == null && core.startsWith("novelas")) genre = "Novelas"
        var platform: String? = null
        for (p in PLATFORMS) {
            if (low.contains(p.first)) {
                platform = p.second
                break
            }
        }
        return CatInfo(
            adult = adult,
            genre = genre,
            platform = platform,
            leg = leg,
            launch = LAUNCH.containsMatchIn(core),
            k4 = core.contains("4k"),
        )
    }

    // ------------------------------------------------------------------
    // Filmes e séries
    // ------------------------------------------------------------------

    private class Acc(
        val key: String,
        val series: Boolean,
        var name: String,
        var nameFromLeg: Boolean,
        var year: String,
        var image: String?,
        var rating: Float,
        var added: Long,
        val genres: LinkedHashSet<String>,
        val platforms: LinkedHashSet<String>,
        var plot: String,
        var launch: Boolean,
        val versions: ArrayList<Version>,
        var nameCc: String = "",
    )

    private fun buildTitles(cats: List<Category>, items: List<RawItem>, series: Boolean): List<Title> {
        val info = HashMap<String, CatInfo>()
        val ccOf = HashMap<String, String>()
        for (c in cats) {
            info[c.id] = classify(c.name)
            val t = Countries.tagOf(c.name)
            if (t != null) ccOf[c.id] = t
        }
        val map = LinkedHashMap<String, Acc>()
        // mesmo código TMDB = mesmo filme/série, mesmo que o nome venha em outra língua
        val byTmdb = HashMap<String, String>()
        // categoria de lançamentos -> títulos na ordem em que a lista os traz
        val launches = LinkedHashMap<String, ArrayList<Pair<String, Long>>>()
        var nDone = 0
        for (raw in items) {
            if (++nDone % 500 == 0) LoadCounter.items = nDone
            var adult = false
            var cc = ""
            for (cid in raw.cats) {
                val t = ccOf[cid]
                if (t != null) {
                    cc = t
                    break
                }
            }
            var catLeg = false
            var cat4k = false
            var launch = false
            val genres = ArrayList<String>()
            val platforms = ArrayList<String>()
            for (cid in raw.cats) {
                val ci = info[cid] ?: continue
                if (ci.adult) adult = true
                if (ci.leg) catLeg = true
                if (ci.k4) cat4k = true
                if (ci.launch) launch = true
                val g = ci.genre
                if (g != null) genres.add(g)
                val p = ci.platform
                if (p != null) platforms.add(p)
            }
            if (adult) continue
            if (XXX.containsMatchIn(raw.name)) continue
            val parsed = parseName(raw.name)
            val keyText = fold(parsed.base)
            if (keyText.isEmpty()) continue
            val y = raw.year.trim().ifEmpty { parsed.year }
            val year = if (y.length == 4 && y.all { c -> c.isDigit() }) y else ""
            val key = (if (series) "s|" else "m|") + keyText + "|" + year
            if (series && raw.genre.isNotEmpty()) genres.addAll(genreFromText(raw.genre))
            val leg = parsed.leg || catLeg
            val ext = if (raw.ext.isEmpty() && !series) "mp4" else raw.ext
            val ver = Version(raw.id, ext, leg, parsed.k4 || cat4k, parsed.cam, cc.ifEmpty { parsed.cc }, raw.name.trim())

            val tm = raw.tmdb
            var acc = map[key]
            if (acc == null && tm.isNotEmpty()) {
                val k2 = byTmdb[tm]
                if (k2 != null) acc = map[k2]
            }
            if (acc == null) {
                if (tm.isNotEmpty()) byTmdb.putIfAbsent(tm, key)
                map[key] = Acc(
                    key = key,
                    series = series,
                    name = parsed.base,
                    nameFromLeg = leg,
                    year = year,
                    image = raw.image,
                    rating = raw.rating,
                    added = raw.added,
                    genres = LinkedHashSet(genres),
                    platforms = LinkedHashSet(platforms),
                    plot = raw.plot,
                    launch = launch,
                    versions = arrayListOf(ver),
                    nameCc = cc,
                )
            } else {
                if (tm.isNotEmpty()) byTmdb.putIfAbsent(tm, acc.key)
                // o nome mostrado vem, de preferência, de uma versão em português
                if (acc.nameCc != "BR" && acc.nameCc != "PT" && (cc == "BR" || cc == "PT")) {
                    acc.name = parsed.base
                    acc.nameCc = cc
                    if (raw.image != null) acc.image = raw.image
                    acc.nameFromLeg = leg
                }
                if (acc.nameFromLeg && !leg) {
                    acc.name = parsed.base
                    acc.nameFromLeg = false
                    if (raw.image != null) acc.image = raw.image
                }
                if (acc.image == null) acc.image = raw.image
                if (raw.rating > acc.rating) acc.rating = raw.rating
                if (raw.added > acc.added) acc.added = raw.added
                acc.genres.addAll(genres)
                acc.platforms.addAll(platforms)
                if (acc.plot.isEmpty()) acc.plot = raw.plot
                if (launch) acc.launch = true
                acc.versions.add(ver)
            }
            if (launch) for (cid in raw.cats) if (info[cid]?.launch == true) launches.getOrPut(cid) { ArrayList() }.add(Pair(acc?.key ?: key, raw.added))
        }
        val lpos = launchOrder(launches)
        val out = ArrayList<Title>(map.size)
        for (a in map.values) {
            out.add(
                Title(
                    key = a.key,
                    series = a.series,
                    name = a.name,
                    year = a.year,
                    image = a.image,
                    rating = a.rating,
                    added = a.added,
                    genres = a.genres.toList(),
                    platforms = a.platforms.toList(),
                    plot = a.plot,
                    launch = a.launch,
                    versions = a.versions.toList(),
                    launchPos = lpos[a.key] ?: 0,
                ),
            )
        }
        return out
    }

    // ------------------------------------------------------------------
    // Canais
    // ------------------------------------------------------------------

    private val CH_TAG = Regex(
        "\\b(4K|UHD|FHD\\d*|FULL\\s?HD|HD\\d*|SD\\d*|H\\.?265|HEVC|RAW|50FPS|60FPS|BACKUP|ALT\\d*)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val CH_CODE = Regex("\\(([A-Za-z]{2})\\)")
    private val Q_4K = Regex("\\b(4K|UHD)\\b", RegexOption.IGNORE_CASE)
    private val Q_FHD = Regex("\\b(FHD\\d*|FULL\\s?HD)\\b", RegexOption.IGNORE_CASE)
    private val Q_265 = Regex("\\b(H\\.?265|HEVC)\\b", RegexOption.IGNORE_CASE)
    private val Q_HD = Regex("\\bHD\\d*\\b", RegexOption.IGNORE_CASE)
    private val Q_SD = Regex("\\bSD\\d*\\b", RegexOption.IGNORE_CASE)
    private val IDX = Regex("\\b(?:FHD|HD|SD)(\\d+)\\b", RegexOption.IGNORE_CASE)
    private val TRAIL = Regex("[\\s\\-|:]+$")

    private fun stripChannel(raw: String): String {
        var n = cleanName(raw).replace("*", " ")
        n = CH_TAG.replace(n, " ")
        n = CH_CODE.replace(n, " ")
        return n
    }

    private fun channelKey(raw: String): String {
        return fold(stripChannel(raw).replace("+", " plus ").replace("&", " e "))
    }

    private fun displayName(raw: String): String {
        var n = WS.replace(TRAIL.replace(stripChannel(raw), ""), " ").trim()
        // "US: NBC", "VIP: Azteca 7", "RK: Hallmark": a sigla da frente não ajuda na tela (o país já está na fonte)
        val m = NAME_TAG.find(n)
        if (m != null) {
            val t = m.groupValues[1].uppercase(Locale.ROOT)
            val rest = n.substring(m.range.last + 1).trim()
            if (rest.length >= 2 && (Countries.isCodeToken(t) || t in NAME_TAG_WORDS)) n = rest
        }
        return n.trimStart(':', ' ', '-', '|')
    }

    private val NAME_TAG = Regex("^([A-Za-z0-9+/]{1,6})\\s*:\\s*")
    private val NAME_TAG_WORDS = setOf(
        "VIP", "RK", "MEO", "AMP", "JOYN", "PRIME", "GOLD", "PLAY", "PLAY+", "T2", "TUBI", "GO", "MC", "NM", "AV", "RC",
        "M+", "SKY", "TV", "LIVE", "RAW", "HD", "FHD", "UHD", "4K", "8K", "PPV", "IPTV",
    )

    /** Linhas que não são canal: aviso de "sem evento agora" e vagas vazias com data impossível. */
    private val PLACEHOLDER = Regex("no event streaming|\\(209\\d-|\\b2098\\b|^\\s*-+\\s*$", RegexOption.IGNORE_CASE)

    private fun prettyName(cands: List<String>): String {
        val mixed = cands.firstOrNull { c -> c.any { it.isLowerCase() } && c.any { it.isUpperCase() } }
        if (mixed != null) return mixed
        val c = cands.firstOrNull() ?: return ""
        return c.split(' ').joinToString(" ") { w ->
            if (w.length <= 4) w.uppercase(Locale.ROOT) else w.lowercase(Locale.ROOT).replaceFirstChar { ch -> ch.uppercase() }
        }
    }

    private fun qualityOf(name: String): String = when {
        Q_4K.containsMatchIn(name) -> "4K"
        Q_FHD.containsMatchIn(name) -> "FHD"
        Q_265.containsMatchIn(name) -> "H265"
        Q_HD.containsMatchIn(name) -> "HD"
        Q_SD.containsMatchIn(name) -> "SD"
        else -> "HD"
    }

    private fun rankOf(q: String): Int = when (q) {
        "4K" -> 4
        "FHD" -> 3
        "H265" -> 3
        "HD" -> 2
        else -> 1
    }

    private fun buildChannels(cats: List<Category>, items: List<RawItem>): Pair<List<Channel>, List<String>> {
        val catName = HashMap<String, String>()
        for (c in cats) catName[c.id] = c.name.replace("*", "").trim()
        val catCc = HashMap<String, String>()
        for (c in cats) {
            val t = Countries.tagOf(c.name)
            if (t != null) catCc[c.id] = t
        }

        val groups = LinkedHashMap<String, ArrayList<RawItem>>()
        // linhas separadoras do provedor ("##### Africa #####"): não são canais, mas dizem o país dos que vêm depois
        val divCc = HashMap<String, String>()
        val curDiv = HashMap<String, String>()
        var nDone = 0
        for (raw in items) {
            if (++nDone % 500 == 0) LoadCounter.items = nDone
            val cn = raw.cats.firstOrNull()?.let { catName[it] } ?: ""
            if (isAdultCategory(cn)) continue
            if (PLACEHOLDER.containsMatchIn(raw.name)) continue
            if (DIVIDER.containsMatchIn(raw.name)) {
                curDiv[cn] = Countries.fromName(raw.name) ?: ""
                continue
            }
            val dc = curDiv[cn]
            if (!dc.isNullOrEmpty()) divCc[raw.id] = dc
            val key = channelKey(raw.name)
            if (key.isEmpty()) continue
            groups.getOrPut(key) { ArrayList() }.add(raw)
        }

        val channels = ArrayList<Channel>(groups.size)
        for ((key, list) in groups) {
            val counts = LinkedHashMap<String, Int>()
            for (raw in list) {
                val cn = raw.cats.firstOrNull()?.let { catName[it] } ?: "Outros"
                if (cn.lowercase(Locale.ROOT).contains("4k")) continue
                counts[cn] = (counts[cn] ?: 0) + 1
            }
            var best: String? = null
            var bestN = 0
            for ((cn, n) in counts) {
                if (n > bestN) {
                    best = cn
                    bestN = n
                }
            }
            val fallback = list.firstNotNullOfOrNull { r -> r.cats.firstOrNull()?.let { catName[it] } } ?: "Outros"
            val category = best ?: fallback

            val sources = ArrayList<Source>()
            for (raw in list) {
                val q = qualityOf(plain(raw.name))
                val idx = IDX.find(raw.name)?.groupValues?.get(1)?.toIntOrNull() ?: 1
                val grp = if (raw.name.contains("**")) "B" else "A"
                val label = q + (if (idx > 1) " $idx" else "") + " · Fonte " + grp
                sources.add(Source(raw.id, q, rankOf(q), grp, label, raw.arch, raw.cats.firstNotNullOfOrNull { catCc[it] } ?: Countries.prefixTag(plain(raw.name)) ?: divCc[raw.id] ?: ""))
            }
            val seen = HashMap<String, Int>()
            val fixed = ArrayList<Source>()
            val ordered = sources.sortedWith(
                compareByDescending<Source> { it.rank }.thenBy { it.group }.thenBy { it.label },
            )
            for (s in ordered) {
                val n = (seen[s.label] ?: 0) + 1
                seen[s.label] = n
                fixed.add(if (n == 1) s else s.copy(label = s.label + " (" + n + ")"))
            }

            val name = prettyName(list.map { displayName(it.name) }.filter { it.isNotEmpty() })
            if (name.isEmpty()) continue
            val icon = list.firstNotNullOfOrNull { it.image }
            channels.add(Channel("c|$key", name, icon, category, fixed))
        }

        val used = LinkedHashSet<String>()
        for (ch in channels) used.add(ch.category)
        val order = ArrayList<String>()
        for (c in cats) {
            val n = catName[c.id] ?: continue
            if (used.contains(n) && !order.contains(n)) order.add(n)
        }
        for (n in used) if (!order.contains(n)) order.add(n)
        val sortedOrder = order.filterNot { it.lowercase(Locale.ROOT).contains("cliente") } +
            order.filter { it.lowercase(Locale.ROOT).contains("cliente") }
        val rankOfCat = HashMap<String, Int>()
        for ((i, n) in sortedOrder.withIndex()) rankOfCat[n] = i
        val sortedChannels = channels.sortedWith(
            compareBy<Channel>({ rankOfCat[it.category] ?: 9999 }, { it.fold }),
        )
        return Pair(sortedChannels, sortedOrder)
    }

    // ------------------------------------------------------------------

    private fun listPrefix(id: String): String = if (id.startsWith("~")) id.substring(0, id.indexOf('~', 1).coerceAtLeast(1) + 1) else ""

    private val BR_WORDS = listOf("filmes", "series", "canais", "abertos", "esportes", "infantil", "novelas", "globo", "sbt", "record", "lancamentos", "nacionais", "documentarios", "legendado", "dublado", "telecine", "premiere", "sportv", "reality", "variedades")
    private val PT_WORDS = listOf("desporto", "generalistas", "criancas", "sport tv", "rtp", "tvi", "sic ")

    /** Para cada lista (prefixo do id) quase sem país nas categorias: o país provável pelos nomes. */
    private fun listDefaults(cats: List<Category>): Map<String, String> {
        val by = HashMap<String, ArrayList<Category>>()
        for (c in cats) by.getOrPut(listPrefix(c.id)) { ArrayList() }.add(c)
        val out = HashMap<String, String>()
        for ((k, l) in by) {
            val tagged = l.count { Countries.tagOf(it.name) != null }
            if (l.isEmpty() || tagged * 10 >= l.size * 3) continue
            var br = 0
            var pt = 0
            for (c in l) {
                val f = " " + fold(c.name) + " "
                if (BR_WORDS.any { f.contains(it) }) br++
                if (PT_WORDS.any { f.contains(it) }) pt++
            }
            if (br + pt >= 2) out[k] = if (pt > br) "PT" else "BR"
        }
        return out
    }

    /** Avisa a tela de carregamento em que parte está. */
    @Volatile
    var phase: (String) -> Unit = {}

    fun build(
        vodCats: List<Category>,
        serCats: List<Category>,
        liveCats: List<Category>,
        vod: List<RawItem>,
        ser: List<RawItem>,
        live: List<RawItem>,
    ): Catalog {
        fun nk(l: List<Category>): List<Category> = l.map { Category(it.id, plain(it.name)) }
        // listas juntas: uma lista sem país nas categorias (ex.: a brasileira) ganha o país dela,
        // senão o filtro de País a esconderia por inteiro
        val all = nk(vodCats) + nk(serCats) + nk(liveCats)
        val def = listDefaults(all)
        fun tagged(l: List<Category>): List<Category> = nk(l).map { c ->
            val d = def[listPrefix(c.id)]
            if (d != null && Countries.tagOf(c.name) == null) Category(c.id, d + "| " + c.name) else c
        }
        val vodCats = tagged(vodCats)
        val serCats = tagged(serCats)
        val liveCats = tagged(liveCats)
        phase("Organizando filmes")
        val movies = buildTitles(vodCats, vod, series = false)
        phase("Organizando séries")
        val series = buildTitles(serCats, ser, series = true)
        phase("Organizando canais")
        val ch = buildChannels(liveCats, live)
        phase("Salvando na TV")
        return Catalog(movies, series, ch.first, ch.second, System.currentTimeMillis())
    }
}

/** Monta as prateleiras (listas horizontais) a partir dos títulos já organizados. */
/** Sorteio das prateleiras: o que aparece na frente muda a cada vez, mas títulos bons continuam com vantagem. */
object Mix {
    /** [spread] < 0: embaralha de verdade; > 0: nota + recência + sorteio de 0 até [spread] pontos. */
    fun arrange(list: List<Title>, rnd: java.util.Random, spread: Float): List<Title> {
        if (list.size < 2) return list
        if (spread < 0f) {
            val l = ArrayList(list)
            java.util.Collections.shuffle(l, rnd)
            return l
        }
        val keyed = ArrayList<Pair<Title, Float>>(list.size)
        for (t in list) keyed.add(Pair(t, t.score() + rnd.nextFloat() * spread))
        keyed.sortByDescending { it.second }
        val out = ArrayList<Title>(list.size)
        for (k in keyed) out.add(k.first)
        return out
    }

    const val GENRE = 90f
    const val SHUFFLE = -1f
}

object Shelves {

    class Built(
        val home: List<Shelf>,
        val movies: List<Shelf>,
        val series: List<Shelf>,
        /** Destaques do Início: filmes e séries misturados. */
        val featured: List<Title>,
        /** Destaques da página Filmes e da página Séries. */
        val featuredMovies: List<Title>,
        val featuredSeries: List<Title>,
        val index: HashMap<String, Title>,
        val all: List<Title>,
    )

    fun forTitles(titles: List<Title>, maxGenres: Int, rnd: java.util.Random): List<Shelf> {
        val out = ArrayList<Shelf>()
        val launches = titles.filter { it.launch && !it.onlyCam }
        // Lançamentos nunca é sorteado: fica na ordem da própria lista (o mais novo primeiro), em qualquer idioma
        val newest = launches.sortedWith(compareBy<Title> { if (it.launchPos > 0) it.launchPos else Int.MAX_VALUE }.thenByDescending { it.added })
        if (launches.size >= 6) out.add(Shelf("Lançamentos", newest))
        val recent = titles.filter { !it.onlyCam }.sortedByDescending { it.added }.take(80)
        if (recent.size >= 6) out.add(Shelf("Adicionados recentemente", recent))

        val byGenre = HashMap<String, ArrayList<Title>>()
        val byPlat = HashMap<String, ArrayList<Title>>()
        for (t in titles) {
            for (g in t.genres) byGenre.getOrPut(g) { ArrayList() }.add(t)
            for (p in t.platforms) byPlat.getOrPut(p) { ArrayList() }.add(t)
        }
        val genres = byGenre.entries.filter { it.value.size >= 12 }.sortedByDescending { it.value.size }
        for ((i, e) in genres.withIndex()) {
            if (i >= maxGenres) break
            out.add(Shelf(e.key, Mix.arrange(e.value, rnd, Mix.GENRE), Mix.GENRE))
        }
        val plats = byPlat.entries.filter { it.value.size >= 12 }.sortedByDescending { it.value.size }
        for (e in plats) out.add(Shelf(e.key, Mix.arrange(e.value, rnd, Mix.GENRE), Mix.GENRE))
        return out
    }

    fun buildAll(c: Catalog, seed: Long): Built {
        val rnd = java.util.Random(seed)
        val all = ArrayList<Title>(c.movies.size + c.series.size)
        all.addAll(c.movies)
        all.addAll(c.series)
        val index = HashMap<String, Title>(all.size * 2)
        for (t in all) index[t.key] = t
        // destaque: lançamentos de plataformas conhecidas, com capa e nota decente (evita títulos obscuros)
        // filmes e séries se alternam, para o início não parecer "só filmes"
        fun best(list: List<Title>): List<Title> =
            list.filter { it.launch && !it.onlyCam && it.image != null && it.platforms.isNotEmpty() && it.trustedRating() >= 6f }
                .sortedByDescending { it.score() }
                .take(30)
        var pm = best(c.movies)
        // série quase nunca vem marcada como lançamento: usa as adicionadas há pouco, de plataforma conhecida e bem avaliadas
        val year = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)
        var ps = c.series
            .filter { it.image != null && !it.onlyCam && it.platforms.isNotEmpty() && it.trustedRating() >= 7f && (it.year.toIntOrNull() ?: 0) >= year - 2 }
            .sortedByDescending { it.added }
            .take(30)
        // se faltar gente para girar, completa com os mais bem avaliados (com capa) de cada tipo
        if (pm.size < 4) pm = c.movies.filter { it.image != null && !it.onlyCam && it.trustedRating() >= 6f }.sortedByDescending { it.score() }.take(12)
        if (ps.size < 4) ps = c.series.filter { it.image != null && !it.onlyCam && it.trustedRating() >= 6f }.sortedByDescending { it.score() }.take(12)
        val picks = ArrayList<Title>()
        for (i in 0 until maxOf(pm.size, ps.size)) {
            if (i < pm.size) picks.add(pm[i])
            if (i < ps.size) picks.add(ps[i])
        }
        val featured = if (picks.size >= 4) {
            picks
        } else {
            all.filter { it.launch && !it.onlyCam && it.image != null }.sortedByDescending { it.score() }.take(10)
        }
        return Built(
            home = forTitles(all, 8, rnd),
            movies = forTitles(c.movies, 40, rnd),
            series = forTitles(c.series, 40, rnd),
            featured = featured,
            featuredMovies = pm,
            featuredSeries = ps,
            index = index,
            all = all,
        )
    }
}
