package app.iptvtest

enum class Kind(val label: String) {
    MOVIES("Filmes"),
    SERIES("Séries"),
    LIVE("Canais"),
}

enum class Tab { HOME, GAMES, MOVIES, SERIES, CHANNELS, LIST, REC, SEARCH, SETTINGS }

/**
 * A lista da pessoa. Xtream: [server], [user] e [pass]. Lista M3U (link que não é de servidor Xtream): só [m3u].
 */
data class Account(val server: String, val user: String, val pass: String, val m3u: String = "")

data class Category(val id: String, val name: String)

/** Uma cópia concreta de um título no provedor (um stream_id ou series_id). */
data class Version(
    val id: String,
    val ext: String,
    val leg: Boolean,
    val is4k: Boolean,
    val cam: Boolean,
    /** País/idioma indicado pela categoria do provedor ("" = sem indicação). */
    val cc: String = "",
    /** Nome original no provedor (mostra qualidade/idioma que o provedor escreveu: FHD, 4K, MULTI, VOST...). */
    val src: String = "",
)

/** Um filme ou série já agrupado: dublado, legendado e 4K ficam todos dentro do mesmo card. */
class Title(
    val key: String,
    val series: Boolean,
    val name: String,
    val year: String,
    val image: String?,
    val rating: Float,
    val added: Long,
    val genres: List<String>,
    val platforms: List<String>,
    val plot: String,
    val launch: Boolean,
    val versions: List<Version>,
    /** Lugar na categoria de lançamentos da própria lista (1 = o primeiro, o mais novo). 0 = não se sabe. */
    val launchPos: Int = 0,
) {
    val fold: String by lazy(LazyThreadSafetyMode.NONE) { Organizer.fold(name) }
    val national: Boolean get() = genres.contains("Nacionais")
    val onlyCam: Boolean get() = versions.isNotEmpty() && versions.all { it.cam }
    val has4k: Boolean get() = versions.any { it.is4k }

    fun withVersions(v: List<Version>): Title =
        Title(key, series, name, year, image, rating, added, genres, platforms, plot, launch, v, launchPos)

    /** Pontuação simples para ordenar prateleiras: nota + um bônus para títulos recentes. */
    fun score(): Float {
        val y = year.toIntOrNull() ?: 0
        val recency = if (y > 1980) (minOf(y - 1980, 46) / 46f) * 30f else 0f
        return trustedRating() * 10f + recency - (if (onlyCam) 40f else 0f)
    }

    /** Nota da lista, mas sem acreditar nos "10" que muitos provedores colocam em tudo (viram uma nota neutra). */
    fun trustedRating(): Float = when {
        rating <= 0f -> 0f
        rating >= 9.5f -> 6.5f
        else -> rating
    }
}

/** Uma das várias versões de um canal (SD, HD, FHD, 4K, H265...). */
data class Source(
    val id: String,
    val quality: String,
    val rank: Int,
    val group: String,
    val label: String,
    /** Dias de "voltar no tempo" (catch-up) que o provedor guarda deste canal; 0 = não guarda. */
    val arch: Int = 0,
    /** País/idioma indicado pela categoria do provedor ("" = sem indicação). */
    val cc: String = "",
)

/** Uma "praça" (versão regional) de uma marca de TV, como Globo São Paulo ou SBT Rio. */
class Variant(val label: String, val region: String, val channel: Channel)

class Channel(
    val key: String,
    val name: String,
    val icon: String?,
    val category: String,
    val sources: List<Source>,
    /** Só nos cartões de marca (Globo, Record, SBT, Band, RedeTV): as praças que a pessoa pode escolher. */
    val variants: List<Variant> = emptyList(),
) {
    val fold: String by lazy(LazyThreadSafetyMode.NONE) { Organizer.fold(name) }
    val isBrand: Boolean get() = variants.isNotEmpty()

    fun withSources(s: List<Source>): Channel = Channel(key, name, icon, category, s, variants)

    /** O provedor guarda a programação passada deste canal (ou de alguma praça dele)? */
    val hasArchive: Boolean get() = sources.any { it.arch > 0 } || variants.any { v -> v.channel.sources.any { it.arch > 0 } }

    /** Nome do cartão + nome de cada praça, para a busca achar "Anhanguera" dentro da Globo. */
    val searchFold: String by lazy(LazyThreadSafetyMode.NONE) {
        if (variants.isEmpty()) fold else fold + " " + variants.joinToString(" ") { it.channel.fold }
    }
}

class Catalog(
    val movies: List<Title>,
    val series: List<Title>,
    val channels: List<Channel>,
    val channelCategories: List<String>,
    val builtAt: Long,
)

/**
 * Prateleira. [mix] diz como ela se reorganiza: 0 = nunca (ex.: Favoritos), negativo = embaralha de verdade,
 * positivo = ordena por nota/recência com um sorteio por cima (a "força" do sorteio é o número).
 */
class Shelf(val name: String, val all: List<Title>, val mix: Float = 0f) {
    val row: List<Title> = if (all.size > 40) all.subList(0, 40) else all

    /** Uma cópia com a ordem sorteada de novo (é o que o "Ver todos" abre, para o gênero sempre vir diferente). */
    fun reshuffled(rnd: java.util.Random = java.util.Random()): Shelf =
        if (mix == 0f) this else Shelf(name, Mix.arrange(all, rnd, mix), mix)
}

data class Episode(
    val id: String,
    val season: Int,
    val number: Int,
    val title: String,
    val ext: String,
)

class EpisodesState(val loading: Boolean, val error: String?, val episodes: List<Episode>)

data class VodInfo(
    val plot: String,
    val genre: String,
    val durationSecs: Int,
    val cast: String,
    val director: String,
    val rating: Float,
)

/** Ponto onde a pessoa parou de assistir. Uma entrada por título. */
data class ResumeEntry(
    val titleKey: String,
    val series: Boolean,
    val versionId: String,
    val epId: String,
    val ext: String,
    val label: String,
    val posMs: Long,
    val durMs: Long,
    val updated: Long,
    val zoom: Boolean,
)

class LiveInfo(
    val channel: Channel,
    val urlOf: (Source) -> String,
    /** Links para tocar o canal num horário do passado: (fonte, início, minutos). Vazio se o provedor não tem. */
    val timeshift: ((Source, Long, Int) -> List<String>)? = null,
    /** Se for uma praça de uma marca (Globo São Paulo...), o cartão da marca, para trocar de praça dentro do player. */
    val brand: Channel? = null,
    /** Situação da conta no provedor (para explicar um erro 403). */
    val account: (suspend () -> String?)? = null,
)

/** O episódio seguinte de uma série: o rótulo (ex.: "T1 E4") e o que fazer para tocá-lo. */
class NextEp(val label: String, val go: () -> Unit)

/** Uma versão do mesmo filme/série (idioma, dublado/legendado, 4K) para trocar durante a reprodução. */
class PlayVersion(val label: String, val selected: Boolean, val onSelect: () -> Unit)

class PlaybackRequest(
    val title: String,
    val url: String,
    val isLive: Boolean,
    val startMs: Long = 0L,
    val zoom: Boolean = false,
    val live: LiveInfo? = null,
    val onProgress: ((Long, Long) -> Unit)? = null,
    /** Só em séries. Devolve null enquanto a lista de episódios carrega ou quando este é o último. */
    val next: (() -> NextEp?)? = null,
    /** Se for maior que zero, abre o canal ao vivo já voltando para este horário (rever um jogo). */
    val catchupStartMs: Long = 0L,
    /** Outras versões do mesmo título (idioma/qualidade). Null ou só uma = sem botão no player. */
    val versions: (() -> List<PlayVersion>)? = null,
    /** Para buscar legendas na internet (filmes e séries). */
    val subQuery: SubQuery? = null,
)
