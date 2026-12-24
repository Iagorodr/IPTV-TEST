package app.iptvtest

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.util.Locale

class MainViewModel(app: Application) : AndroidViewModel(app) {

    private val appCtx = app.applicationContext
    private val store = AccountStore(app)
    val user = UserData(app)

    /**
     * Semente do sorteio das prateleiras: nova a cada vez que o app é aberto, e igual enquanto ele está aberto
     * (para o catálogo atualizado em segundo plano não embaralhar tudo na frente da pessoa).
     */
    private var mixSeed: Long = System.nanoTime()
    private var api: ListApi? = null

    // ---- login pelo celular (QR code); fica no topo porque o init abaixo já usa
    var phoneUrl by mutableStateOf<String?>(null)
        private set
    var phoneMsg by mutableStateOf<String?>(null)
        private set
    private var phoneServer: PhoneLoginServer? = null

    // ---- conta / login
    var account by mutableStateOf<Account?>(null)
        private set
    var accountInfo by mutableStateOf("")
        private set

    /** As listas guardadas, qual está ativa e se estão todas juntas num só conteúdo. */
    var lists by mutableStateOf<List<Account>>(emptyList())
        private set
    var activeList by mutableIntStateOf(0)
        private set
    var mergeLists by mutableStateOf(false)
        private set

    /** Aberta a tela de "adicionar lista" (por cima do app, a partir dos Ajustes). */
    var addingList by mutableStateOf(false)
        private set
    var loginBusy by mutableStateOf(false)
        private set
    var loginError by mutableStateOf<String?>(null)
        private set
    var loginStatus by mutableStateOf<String?>(null)
        private set

    // ---- controle de quem desenvolve: acesso liberado/bloqueado e aviso na tela
    var accessStatus by mutableStateOf("active")
        private set
    val blocked: Boolean get() = accessStatus != "active"
    val pendingApproval: Boolean get() = accessStatus == "pending"
    var notice by mutableStateOf<Pair<Int, String>?>(null)
        private set

    /** 0 = fica na tela até a pessoa fechar; maior que 0 = some sozinho depois desses segundos. */
    var noticeSecs by mutableIntStateOf(0)
        private set

    /** "aviso" (mensagem geral) ou "suporte" (resposta de uma mensagem do Fale com a gente): decide o rótulo na tela. */
    var noticeKind by mutableStateOf("aviso")
        private set
    @Volatile private var foreground = true
    private var controlJob: Job? = null

    fun onForeground(on: Boolean) {
        foreground = on
        if (on) checkControl(false)
    }

    private fun checkControl(newSession: Boolean, force: Boolean = false) {
        viewModelScope.launch {
            val r = Control.ping(
                appCtx,
                newSession,
                name = user.profileName,
                lang = user.profileLang,
                tz = user.tzId.ifEmpty { java.util.TimeZone.getDefault().id },
                kids = user.kidsMode,
                force = force,
            ) ?: return@launch
            applyReply(r)
            Reports.flush(appCtx)
        }
    }

    private fun applyReply(r: Control.Reply) {
        accessStatus = r.status
        if (r.status == "active") Control.clearRequest(appCtx)
        if (r.status != "active") {
            playing = null
        }
        val n = r.notice
        if (n != null && r.noticeId > Control.lastSeenNotice(appCtx)) {
            if (notice?.first != r.noticeId) {
                notice = r.noticeId to n
                noticeSecs = r.noticeSecs
                noticeKind = r.noticeKind
            }
        } else if (notice != null && n == null) {
            notice = null
        }
    }

    // ---- primeira abertura: 1 = perguntas obrigatórias (nome, idioma, fuso), 2 = opcionais (times e gêneros)
    var welcomeStage by mutableIntStateOf(0)
        private set
    val showWelcome: Boolean get() = welcomeStage != 0

    fun deviceLang(): String = java.util.Locale.getDefault().toLanguageTag()

    /** Troca o idioma da interface na hora (a tela se redesenha). */
    fun applyLang(tag: String) = I18n.apply(appCtx, tag)

    /** Guarda nome, idioma e fuso (as respostas obrigatórias) e avisa o servidor. */
    fun saveProfile(name: String, lang: String, tzId: String) {
        user.setProfile(name, lang)
        applyLang(lang)
        val deviceTz = java.util.TimeZone.getDefault().id
        setTimeZone(if (tzId == deviceTz) "" else tzId)
        user.setOnboarded()
        welcomeStage = 2
        checkControl(false)
    }

    /** Troca nome e idioma depois (Ajustes → Perfil). */
    fun updateProfile(name: String, lang: String) {
        user.setProfile(name, lang)
        applyLang(lang)
        checkControl(false)
    }

    fun finishWelcome() {
        welcomeStage = 0
    }

    fun setFavGenres(list: List<String>) {
        user.saveFavGenres(list)
        catalog?.let { c -> viewModelScope.launch { applyCatalog(c) } }
        dataRev++
    }

    // ---- pedido de liberação (quem foi bloqueado): 0 = nada, 1 = enviando, 2 = em análise, 3 = não deu
    var requestState by mutableIntStateOf(if (Control.requestedAt(app) > 0L) 2 else 0)
        private set

    fun sendAccessRequest(name: String, email: String, phone: String) {
        if (name.isBlank() || email.isBlank() || phone.isBlank()) {
            requestState = 3
            return
        }
        requestState = 1
        viewModelScope.launch {
            requestState = if (Control.requestAccess(appCtx, name, email, phone)) 2 else 3
        }
    }

    fun dismissNotice() {
        val n = notice ?: return
        Control.markNoticeSeen(appCtx, n.first)
        notice = null
    }

    fun retryControl() = checkControl(false, force = true)

    fun deviceCode(): String = Control.shortCode(appCtx)

    /** Página "Fale com a gente" deste aparelho (abre no celular pelo QR code; o id do aparelho identifica as mensagens). */
    fun feedbackUrl(): String = "https://iagorodr.github.io/IPTV-TEST/fale/?d=" + Control.installId(appCtx)

    /** Mensagens já mandadas por este aparelho (com a resposta, se já tiver): mantém o contexto na tela de Fale com a gente. */
    var feedbackHistory by mutableStateOf<List<Control.FeedbackItem>>(emptyList())
        private set
    var feedbackHistoryLoading by mutableStateOf(false)
        private set

    fun loadFeedbackHistory() {
        if (feedbackHistoryLoading) return
        feedbackHistoryLoading = true
        viewModelScope.launch {
            feedbackHistory = Control.myFeedback(appCtx)
            feedbackHistoryLoading = false
        }
    }

    // ---- catálogo
    var catalog by mutableStateOf<Catalog?>(null)
        private set
    var loadMsg by mutableStateOf<String?>(null)

    /** Etapa atual (1..LOAD_STEPS) do carregamento do catálogo; 0 = parado. */
    var loadStep by mutableIntStateOf(0)
        private set
    var loadStartMs by mutableLongStateOf(0L)
        private set

    /** Itens já lidos na etapa atual (atualizado pela tela a cada instante). */
    fun loadCount(): Int = LoadCounter.items

    /** Aviso curto quando a lista nova fica pronta em segundo plano. */
    var listNotice by mutableStateOf<String?>(null)
        private set
    var loadError by mutableStateOf<String?>(null)
        private set

    private fun say(text: String) {
        listNotice = text
        viewModelScope.launch {
            delay(9_000L)
            if (listNotice == text) listNotice = null
        }
    }

    /** Falha de lista: vai sozinha para o suporte, com o que o provedor respondeu. */
    private fun reportList(what: String, e: Throwable?) {
        val rt = Runtime.getRuntime()
        val tx = StringBuilder("LISTA COM PROBLEMA: ").append(what).append('\n')
        var c = e
        var depth = 0
        while (c != null && depth < 3) {
            tx.append("  causa: ").append(c.javaClass.simpleName).append(": ").append((c.message ?: "").take(200)).append('\n')
            c = c.cause
            depth++
        }
        val cat = catalog
        tx.append("listas=").append(effectiveLists().size).append(" etapa=").append(loadStep).append(" itens=").append(LoadCounter.items)
        tx.append(" na-tela=").append(if (cat == null) "nada" else "" + cat.movies.size + "/" + cat.series.size + "/" + cat.channels.size)
        tx.append(" memoria=").append((rt.totalMemory() - rt.freeMemory()) / 1048576).append('/').append(rt.maxMemory() / 1048576).append("MB")
        viewModelScope.launch { Reports.add(appCtx, "lista|" + what + "|" + (e?.javaClass?.simpleName ?: ""), tx.toString()) }
    }
    var refreshing by mutableStateOf(false)
        private set
    var homeShelves by mutableStateOf<List<Shelf>>(emptyList())
        private set
    var movieShelves by mutableStateOf<List<Shelf>>(emptyList())
        private set
    var seriesShelves by mutableStateOf<List<Shelf>>(emptyList())
        private set
    var heroAll by mutableStateOf<List<Title>>(emptyList())
        private set
    var heroMovies by mutableStateOf<List<Title>>(emptyList())
        private set
    var heroSeries by mutableStateOf<List<Title>>(emptyList())
        private set

    /** Canais como aparecem na aba Canais: marcas de TV juntas, jogos avulsos limpos, em ~9 pastas. */
    var channelGroups by mutableStateOf<List<Pair<String, List<Channel>>>>(emptyList())
        private set
    private var channelCards: List<Channel> = emptyList()
    private var cleanChannels: List<Channel> = emptyList()
    var allTitles: List<Title> = emptyList()
        private set
    private var titleIndex: HashMap<String, Title> = HashMap()
    private var channelIndex: HashMap<String, Channel> = HashMap()

    // ---- navegação
    var tab by mutableStateOf(Tab.HOME)
        private set
    var openTitle by mutableStateOf<Title?>(null)
        private set
    var grid by mutableStateOf<Shelf?>(null)
        private set
    var playing by mutableStateOf<PlaybackRequest?>(null)
        private set
    private val titleStack = ArrayList<Title>()

    // ---- esportes
    var favTeams by mutableStateOf<List<FavTeam>>(emptyList())
        private set
    var games by mutableStateOf<List<Game>>(emptyList())
        private set
    var gamesLoading by mutableStateOf(false)
        private set
    var gamesError by mutableStateOf<String?>(null)
        private set
    var sportEvents by mutableStateOf<Map<SportKind, SportEvent>>(emptyMap())
        private set
    var pickerOpen by mutableStateOf(false)
        private set
    var pickerCountry by mutableStateOf<String?>(null)
        private set
    var channelList by mutableStateOf<ChannelListRequest?>(null)
        private set
    var searchPrefill by mutableStateOf<String?>(null)
        private set
    var favLeagues by mutableStateOf<List<String>>(emptyList())
        private set
    var leagueGames by mutableStateOf<List<Game>>(emptyList())
        private set
    var allGamesOpen by mutableStateOf(false)
        private set
    var allGames by mutableStateOf<List<Game>>(emptyList())
        private set
    var allGamesLoading by mutableStateOf(false)
        private set
    var allGamesError by mutableStateOf<String?>(null)
        private set
    var popGames by mutableStateOf<List<Game>>(emptyList())
        private set
    var popLoading by mutableStateOf(false)
        private set
    var popError by mutableStateOf<String?>(null)
        private set
    var gameDialog by mutableStateOf<Game?>(null)
        private set
    var reminders by mutableStateOf<List<Reminder>>(emptyList())
        private set
    var dueReminder by mutableStateOf<Reminder?>(null)
        private set
    private var popAt = 0L
    private var allGamesAt = 0L
    private var eventIdx: List<EventChan> = emptyList()
    private var gamesJob: Job? = null
    private var eventsJob: Job? = null
    private var gamesAt = 0L
    private var eventsAt = 0L
    private var gamesGen = 0
    private var sportsDirty = false

    /** Sobe quando minha lista, favoritos ou "continuar assistindo" mudam, para a tela se atualizar. */
    var dataRev by mutableIntStateOf(0)
        private set

    val vodInfos = mutableStateMapOf<String, VodInfo>()
    val episodes = mutableStateMapOf<String, EpisodesState>()

    private var loadJob: Job? = null

    init {
        Tmdb.init(app)
        try { Subs.cleanup(app) } catch (e: Exception) { }
        StreamGate.load(app)
        OffAir.load(app)
        // caiu duas vezes seguidas logo ao abrir: o catálogo guardado pode estar estragado; apaga e baixa de novo
        if (CrashLog.looping(app)) CatalogCache.clear(appCtx)
        // o que deu errado da última vez vai sozinho para o suporte (e espera no aparelho se o servidor estiver fora)
        val crash = CrashLog.take(app)
        viewModelScope.launch {
            if (crash != null) {
                Reports.add(app, "crash|" + crash.substringAfter('\n').take(400), "O APP FECHOU SOZINHO\n" + crash)
                delay(5_000L)
                say(tr("O app fechou sozinho da última vez. O motivo já foi guardado para o suporte."))
            }
            Reports.collectExits(app)
            delay(20_000L)
            Reports.flush(app)
        }
        AppTz.apply(user.tzId)
        I18n.apply(app, user.profileLang.ifEmpty { detectLang(deviceLang()) })
        favTeams = user.favTeams.toList()
        favLeagues = user.favLeagues.toList()
        reminders = user.reminders.toList()
        BroadcastStore.load(appCtx, effectiveBcCountries())
        viewModelScope.launch { BroadcastStore.refresh(appCtx) }
        if (store.agent.isNotEmpty()) USER_AGENT = store.agent
        accessStatus = Control.cachedStatus(appCtx)
        welcomeStage = if (user.onboarded) 0 else 1
        checkControl(true)
        controlJob = viewModelScope.launch {
            while (true) {
                delay(10 * 60_000L)
                if (foreground) checkControl(false)
            }
        }
        // a cada 20 s, com o app aberto, vê se chegou aviso (ou bloqueio) novo
        viewModelScope.launch {
            while (true) {
                delay(20_000L)
                if (foreground) Control.poll(appCtx)?.let { applyReply(it) }
            }
        }
        val saved = store.lists()
        if (saved.isNotEmpty()) {
            lists = saved
            activeList = store.active.coerceIn(saved.indices)
            mergeLists = store.merge && saved.size > 1
            startSession()
            refreshAccountInfo()
            refreshSports(force = true)
        }
    }

    // =====================================================================
    // Login
    // =====================================================================

    fun login(serverRaw: String, userRaw: String, passRaw: String) {
        val server = normalizeServer(serverRaw)
        val u = userRaw.trim()
        val p = passRaw.trim()
        if (server.isEmpty() || u.isEmpty() || p.isEmpty()) {
            loginError = tr("Preencha servidor, usuário e senha.")
            return
        }
        if (loginBusy) return
        loginBusy = true
        loginError = null
        viewModelScope.launch {
            try {
                val r = Connector.xtream(appCtx, server, u, p) { loginStatus = it }
                store.agent = if (r.agent == DEFAULT_USER_AGENT) "" else r.agent
                finishLogin(r.acc, r.api, r.info)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                loginError = friendly(e)
            } finally {
                loginBusy = false
                loginStatus = null
            }
        }
    }

    /**
     * Entra com um link de lista. Se o link é do tipo get.php?username=...&password=... entra como Xtream
     * (fica bem mais completo, com sinopse e episódios); senão trata como uma lista M3U comum.
     */
    fun loginM3u(linkRaw: String) {
        val link = linkRaw.trim()
        if (link.isEmpty()) {
            loginError = tr("Cole o link da lista.")
            return
        }
        if (!link.startsWith("http://", ignoreCase = true) && !link.startsWith("https://", ignoreCase = true)) {
            loginError = tr("O link precisa começar com http:// ou https://")
            return
        }
        if (loginBusy) return
        loginBusy = true
        loginError = null
        viewModelScope.launch {
            try {
                val r = Connector.m3u(appCtx, link, status = { loginStatus = it })
                store.agent = if (r.agent == DEFAULT_USER_AGENT) "" else r.agent
                finishLogin(r.acc, r.api, r.info)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                loginError = friendly(e)
            } catch (e: OutOfMemoryError) {
                loginError = friendly(e)
            } finally {
                loginBusy = false
                loginStatus = null
            }
        }
    }

    fun clearLoginError() {
        loginError = null
    }

    // ---- login pelo celular (QR code)

    /** Abre o servidorzinho da rede local e mostra o QR code. Chamado quando a pessoa abre a aba "Pelo celular". */
    fun startPhoneLogin(page: PhoneLoginServer.Page = PhoneLoginServer.Page.LOGIN) {
        if (phoneServer != null) return
        phoneMsg = null
        val ip = PhoneLoginServer.localIp()
        if (ip == null) {
            phoneUrl = null
            phoneMsg = tr("A TV não está numa rede Wi-Fi/cabo. Conecte e abra esta aba de novo.")
            return
        }
        val token = PhoneLoginServer.newToken()
        val srv = PhoneLoginServer(token, getApplication<Application>().getString(R.string.app_name), page) { mode, f ->
            viewModelScope.launch { onPhoneSubmit(mode, f) }
        }
        if (!srv.start()) {
            phoneUrl = null
            phoneMsg = tr("Não consegui abrir a conexão com o celular nesta TV. Use as outras abas.")
            return
        }
        phoneServer = srv
        phoneUrl = "http://$ip:${srv.port}/?k=$token"
    }

    fun stopPhoneLogin() {
        phoneServer?.stop()
        phoneServer = null
        phoneUrl = null
        phoneMsg = null
    }

    private fun onPhoneSubmit(mode: String, f: Map<String, String>) {
        if (mode == "access") {
            sendAccessRequest(f["nome"] ?: "", f["email"] ?: "", f["tel"] ?: "")
            return
        }
        phoneMsg = tr("Recebido do celular. Entrando...")
        if (mode == "m3u") {
            loginM3u(f["link"] ?: "")
        } else {
            login(f["server"] ?: "", f["user"] ?: "", f["pass"] ?: "")
        }
    }

    override fun onCleared() {
        phoneServer?.stop()
        phoneServer = null
        super.onCleared()
    }

    private fun refreshAccountInfo() {
        val a = api ?: return
        viewModelScope.launch {
            try {
                a.prepare()
                accountInfo = a.info()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                accountInfo = tr("Não foi possível verificar a conta: {0}", friendly(e))
            }
        }
    }

    /** As listas que formam o conteúdo de agora: todas (juntas) ou só a ativa. */
    private fun effectiveLists(): List<Account> {
        if (lists.isEmpty()) return emptyList()
        return if (mergeLists && lists.size > 1) lists else listOf(lists[activeList.coerceIn(lists.indices)])
    }

    private fun cacheKey(): String {
        val e = effectiveLists()
        return if (e.size > 1) CatalogCache.mergedKey(e) else CatalogCache.accKey(e[0])
    }

    private fun buildApi(accs: List<Account>): ListApi {
        val apis = accs.map { if (it.m3u.isNotEmpty()) M3uApi(appCtx, it.m3u) else XtreamApi(it) }
        return if (apis.size == 1) apis[0] else MergedApi(apis, accs.map { CatalogCache.accKey(it) }, appCtx.filesDir)
    }

    private fun finishLogin(acc: Account, ready: ListApi, info: String) {
        val idx = store.add(acc)
        lists = store.lists()
        if (!mergeLists) {
            activeList = idx
            store.active = idx
        }
        addingList = false
        accountInfo = info
        startSession(if (effectiveLists().size == 1) ready else null)
    }

    private fun startSession(ready: ListApi? = null) {
        stopPhoneLogin()
        val eff = effectiveLists()
        if (eff.isEmpty()) return
        api = ready ?: buildApi(eff)
        account = eff[0]
        tab = Tab.HOME
        openTitle = null
        grid = null
        playing = null
        channelList = null
        pickerOpen = false
        pickerCountry = null
        allGamesOpen = false
        gameDialog = null
        titleStack.clear()
        val keep = HashSet<String>()
        for (l in lists) keep.add(CatalogCache.accKey(l))
        if (lists.size > 1) keep.add(CatalogCache.mergedKey(lists))
        CatalogCache.deleteOthers(appCtx, keep)
        loadCatalog(force = false)
    }

    // ---- várias listas

    fun startAddList() {
        loginError = null
        addingList = true
    }

    fun cancelAddList() {
        addingList = false
        stopPhoneLogin()
    }

    /** Muda o que está em uso (outra lista ou todas juntas): esvazia a tela e carrega o catálogo certo (do cache, se tiver). */
    private fun restartSession() {
        wipeCatalogState()
        accountInfo = ""
        startSession()
        refreshAccountInfo()
    }

    fun selectList(i: Int) {
        if (i !in lists.indices) return
        if (i == activeList && !mergeLists) return
        activeList = i
        store.active = i
        mergeLists = false
        store.merge = false
        restartSession()
    }

    fun setMerge(on: Boolean) {
        if (on == mergeLists) return
        if (on && lists.size < 2) return
        mergeLists = on
        store.merge = on
        restartSession()
    }

    fun removeList(i: Int) {
        if (i !in lists.indices) return
        store.removeAt(i)
        val rest = store.lists()
        if (rest.isEmpty()) {
            logout()
            return
        }
        lists = rest
        activeList = store.active.coerceIn(rest.indices)
        if (rest.size < 2) {
            mergeLists = false
            store.merge = false
        }
        restartSession()
    }

    fun logout() {
        store.clear()
        CatalogCache.clear(appCtx)
        appCtx.filesDir.listFiles()?.forEach { if (it.name.startsWith("rawlist_")) it.delete() }
        lists = emptyList()
        activeList = 0
        mergeLists = false
        addingList = false
        api = null
        account = null
        accountInfo = ""
        wipeCatalogState()
    }

    private fun wipeCatalogState() {
        loadJob?.cancel()
        healJob?.cancel()
        healTries = 0
        catalog = null
        homeShelves = emptyList()
        movieShelves = emptyList()
        seriesShelves = emptyList()
        heroAll = emptyList()
        heroMovies = emptyList()
        heroSeries = emptyList()
        channelGroups = emptyList()
        channelCards = emptyList()
        cleanChannels = emptyList()
        allGamesOpen = false
        gameDialog = null
        allTitles = emptyList()
        titleIndex = HashMap()
        channelIndex = HashMap()
        openTitle = null
        grid = null
        playing = null
        channelList = null
        pickerOpen = false
        pickerCountry = null
        eventIdx = emptyList()
        titleStack.clear()
        loadMsg = null
        loadError = null
        refreshing = false
        vodInfos.clear()
        episodes.clear()
    }

    // =====================================================================
    // Catálogo: baixa uma vez, organiza, guarda no aparelho
    // =====================================================================

    fun loadCatalog(force: Boolean) {
        val a = api ?: return
        if (account == null) return
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            loadError = null
            val key = cacheKey()
            if (!force && catalog == null) {
                val cached = withContext(Dispatchers.IO) { CatalogCache.load(appCtx, key) }
                if (cached != null) {
                    applyCatalog(cached)
                    val ageHours = (System.currentTimeMillis() - cached.builtAt) / 3_600_000L
                    val n = effectiveLists().size
                    // cópia guardada em que alguma lista juntada não tem canal nenhum: não confia, baixa de novo
                    val missing = n > 1 && perListChannels(cached, n).any { it == 0 }
                    if (ageHours < 12L && !missing) return@launch
                }
            }
            if (catalog == null) {
                loadMsg = tr("Preparando...")
            } else {
                refreshing = true
            }
            try {
                a.prepare()
                var fresh = downloadAndBuild(a)
                val merged = a as? MergedApi
                var incomplete = merged?.partial == true
                // resposta vazia ou muito menor que a anterior = provedor sobrecarregado: não baixa tudo de novo agora
                // (dois catálogos grandes ao mesmo tempo estouram a memória da TV); a nova tentativa vem sozinha, mais tarde
                if (!incomplete && looksBroken(fresh, catalog)) incomplete = true
                val prev = catalog
                val usedCopy = merged?.stale?.entries?.minByOrNull { it.key }
                merged?.failures?.entries?.forEach { reportList("lista " + (it.key + 1) + " nao respondeu", it.value) }
                if (incomplete || looksBroken(fresh, prev)) {
                    if (prev != null) {
                        // não troca uma lista boa por uma incompleta (e não grava no cache)
                        val bad = merged?.failures?.entries?.minByOrNull { it.key }
                        listNotice = if (bad != null) {
                            tr("A lista {0} não respondeu ({1}); mantive a versão anterior.", bad.key + 1, friendly(bad.value))
                        } else {
                            tr("A lista veio incompleta agora; mantive a versão anterior.")
                        }
                        launch {
                            delay(12_000L)
                            listNotice = null
                        }
                        scheduleHeal()
                        return@launch
                    }
                    if (catalogSize(fresh) == 0) throw java.io.IOException(tr("A lista veio vazia. Tente de novo em instantes."))
                    incomplete = true
                    val bad = merged?.failures?.entries?.minByOrNull { it.key }
                    if (bad != null) {
                        listNotice = tr("A lista {0} não respondeu ({1}); mostrando só as outras.", bad.key + 1, friendly(bad.value))
                        launch {
                            delay(12_000L)
                            listNotice = null
                        }
                    }
                }
                // incompleta e sem versão anterior: mostra, mas não guarda, para a próxima abertura tentar de novo
                // lista completada com a cópia antiga: mostra tudo, avisa e não guarda (a próxima abertura tenta de novo)
                if (usedCopy != null) {
                    listNotice = tr("A lista {0} não respondeu ({1}); usei a última cópia dela.", usedCopy.key + 1, usedCopy.value)
                    launch {
                        delay(12_000L)
                        listNotice = null
                    }
                }
                if (!incomplete && usedCopy == null) {
                    withContext(Dispatchers.IO) { CatalogCache.save(appCtx, key, fresh) }
                    healTries = 0
                    healJob?.cancel()
                } else {
                    scheduleHeal()
                }
                if (catalog == null) loadMsg = tr("Montando as telas")
                val wasShowing = catalog != null
                applyCatalog(fresh)
                if (wasShowing && usedCopy == null) {
                    listNotice = tr("Lista atualizada: ") + fresh.movies.size + tr(" filmes · ") + fresh.series.size + tr(" séries · ") + fresh.channels.size + tr(" canais")
                    launch {
                        delay(9_000L)
                        listNotice = null
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportList("nao carregou", e)
                if (catalog == null) {
                    loadError = friendly(e)
                    scheduleHeal()
                }
            } catch (e: OutOfMemoryError) {
                if (catalog == null) loadError = friendly(e)
                reportList("faltou memoria", e)
            } finally {
                loadMsg = null
                refreshing = false
            }
        }
    }

    // ---- cura sozinha: lista que falhou é tentada de novo, com pausas crescentes ----

    private var healJob: Job? = null
    private var healTries = 0

    private fun scheduleHeal() {
        if (healTries >= 4) return
        val wait = longArrayOf(45_000L, 180_000L, 600_000L, 1_800_000L)[healTries]
        healTries++
        healJob?.cancel()
        healJob = viewModelScope.launch {
            delay(wait)
            if (healTries >= 4) (api as? MergedApi)?.allowEmpty = true
            loadCatalog(force = true)
        }
    }

    /** Em quantos canais (cartões) cada lista aparece neste catálogo. */
    private fun perListChannels(c: Catalog, n: Int): IntArray {
        val out = IntArray(n)
        fun idx(id: String): Int {
            if (id.startsWith("~")) {
                val e = id.indexOf('~', 1)
                val k = if (e > 1) id.substring(1, e).toIntOrNull() else null
                if (k != null && k in 0 until n) return k
            }
            return 0
        }
        for (ch in c.channels) {
            val seen = HashSet<Int>()
            for (s in ch.sources) seen.add(idx(s.id))
            for (v in ch.variants) for (s in v.channel.sources) seen.add(idx(s.id))
            for (k in seen) out[k]++
        }
        return out
    }

    private var lcFor: Catalog? = null
    private var lcCache: List<Int>? = null

    /** Canais de cada lista (só com as listas juntas); serve para ver na hora se alguma lista não entrou. */
    fun listChannelCounts(): List<Int>? {
        if (!mergeLists) return null
        val c = catalog ?: return null
        if (lcFor !== c) {
            lcCache = perListChannels(c, effectiveLists().size).toList()
            lcFor = c
        }
        return lcCache
    }

    private fun catalogSize(c: Catalog): Int = c.movies.size + c.series.size + c.channels.size

    /** Catálogo vazio, sem canais, ou muito menor que o que já tínhamos: sinal de download falho, não de lista nova. */
    private fun looksBroken(f: Catalog, prev: Catalog?): Boolean {
        if (catalogSize(f) == 0 || f.channels.isEmpty() && prev != null && prev.channels.isNotEmpty()) return true
        if (prev == null) return false
        fun low(n: Int, p: Int) = p >= 50 && n * 2 < p
        return low(f.channels.size, prev.channels.size) || low(f.movies.size, prev.movies.size) || low(f.series.size, prev.series.size)
    }

    private suspend fun downloadAndBuild(a: ListApi): Catalog {
        val show = catalog == null
        loadStartMs = System.currentTimeMillis()
        suspend fun step(n: Int, msg: String) {
            loadStep = n
            LoadCounter.items = 0
            if (show) loadMsg = msg
        }
        try {
            step(1, tr("Baixando a lista..."))
            a.refresh()
            step(2, tr("Baixando categorias..."))
            val vc = a.categories(Kind.MOVIES)
            val sc = a.categories(Kind.SERIES)
            val lc = a.categories(Kind.LIVE)
            step(3, tr("Baixando filmes"))
            val vod = a.fetchItems(Kind.MOVIES)
            step(4, tr("Baixando séries"))
            val ser = a.fetchItems(Kind.SERIES)
            step(5, tr("Baixando canais"))
            val live = a.fetchItems(Kind.LIVE)
            step(6, tr("Organizando por gênero e país"))
            Organizer.phase = { m ->
                LoadCounter.items = 0
                if (show) viewModelScope.launch { loadMsg = m }
            }
            return withContext(Dispatchers.Default) { Organizer.build(vc, sc, lc, vod, ser, live) }
        } finally {
            loadStep = 0
        }
    }

    /** Chamado quando a pessoa volta ao app depois de um tempo fora: sorteia as prateleiras de novo. */
    fun reshuffle() {
        mixSeed = System.nanoTime()
        catalog?.let { c -> viewModelScope.launch { applyCatalog(c) } }
    }

    /** Liga ou desliga o modo infantil (troca rápida no menu do topo; sem PIN). */
    fun setKids(on: Boolean) {
        if (user.kidsMode == on) return
        user.setKids(on)
        if (on && (tab == Tab.GAMES || tab == Tab.REC)) tab = Tab.HOME
        catalog?.let { c -> viewModelScope.launch { applyCatalog(c) } }
        dataRev++
        checkControl(false)
    }

    // ---- filtro rápido de país por tela (Canais, Filmes, Séries); "" = todos os países escolhidos nos Ajustes
    val localCc = androidx.compose.runtime.mutableStateMapOf<Tab, String>()
    var localPickFor by mutableStateOf<Tab?>(null)

    /** Países que dá para escolher dentro das telas: os dos Ajustes, ou todos os da lista se nada foi escolhido. */
    fun localChoices(): List<String> {
        val st = countryStats()
        val base = if (user.countryFilter.isNotEmpty()) user.countryFilter.toList() else st.keys.toList()
        return base.sortedByDescending { (st[it]?.first ?: 0) + (st[it]?.second ?: 0) }
    }

    fun localLabel(tab: Tab): String {
        val cc = localCc[tab] ?: ""
        return if (cc.isEmpty()) tr("País: todos") else tr("País: ") + Countries.label(cc)
    }

    private val localCache = HashMap<String, Pair<List<Shelf>, List<Title>>>()
    private var localCacheFor: Catalog? = null

    /** Prateleiras de Filmes/Séries só com o país [cc] (montadas fora da tela e guardadas). */
    suspend fun localShelves(series: Boolean, cc: String): Pair<List<Shelf>, List<Title>> {
        val c = catalog ?: return Pair(emptyList(), emptyList())
        if (localCacheFor !== c) {
            localCache.clear()
            localCacheFor = c
        }
        val k = (if (series) "s|" else "m|") + cc
        localCache[k]?.let { return it }
        val r = withContext(Dispatchers.Default) {
            val f = Countries.filter(c, setOf(cc))
            val src = if (user.kidsMode) Kids.filter(f) else f
            val only = if (series) Catalog(emptyList(), src.series, emptyList(), src.channelCategories, src.builtAt)
            else Catalog(src.movies, emptyList(), emptyList(), src.channelCategories, src.builtAt)
            val b = Shelves.buildAll(only, mixSeed)
            if (series) Pair(b.series, b.featuredSeries) else Pair(b.movies, b.featuredMovies)
        }
        localCache[k] = r
        return r
    }

    /** Escolhe os países/idiomas que aparecem (vazio = todos) e refaz as telas. */
    /** Janela rápida de países (botão no topo). */
    var countryDialog by mutableStateOf(false)

    fun setCountryFilter(sel: Set<String>) {
        user.setCountryFilter(sel)
        catalog?.let { c -> viewModelScope.launch { applyCatalog(c) } }
    }

    private var statsFor: Catalog? = null
    private var statsCache: LinkedHashMap<String, Pair<Int, Int>> = LinkedHashMap()

    /** Países/idiomas achados na lista em uso, com quantos títulos e canais cada um tem. */
    fun countryStats(): LinkedHashMap<String, Pair<Int, Int>> {
        val c = catalog ?: return LinkedHashMap()
        if (statsFor !== c) {
            statsCache = Countries.stats(c)
            statsFor = c
        }
        return statsCache
    }

    private suspend fun applyCatalog(full: Catalog) {
        val c = withContext(Dispatchers.Default) {
            val f = Countries.filter(full, user.countryFilter)
            if (user.kidsMode) Kids.filter(f) else f
        }
        val seed = mixSeed
        val built = withContext(Dispatchers.Default) { Shelves.buildAll(c, seed) }
        val chIdx = HashMap<String, Channel>(c.channels.size * 2)
        for (ch in c.channels) chIdx[ch.key] = ch
        eventIdx = withContext(Dispatchers.Default) { SportsChannels.indexEvents(c.channels) }
        // canais: jogos avulsos limpos (hora local), marcas de TV num cartão só e as pastas reduzidas
        val shaped = withContext(Dispatchers.Default) {
            val clean = SportsChannels.cleanList(c.channels, System.currentTimeMillis(), java.util.TimeZone.getDefault())
            val cards = Brands.group(clean)
            val groups = ArrayList<Pair<String, List<Channel>>>()
            val byGroup = HashMap<String, ArrayList<Channel>>()
            for (ch in cards) {
                val g = ChannelGroups.groupOf(ch) ?: continue
                byGroup.getOrPut(g) { ArrayList() }.add(ch)
            }
            for (g in ChannelGroups.ORDER) {
                val l = byGroup[g] ?: continue
                groups.add(Pair(g, l.sortedBy { ChannelGroups.order(it, g) }))
            }
            Triple(clean, cards, groups)
        }
        cleanChannels = shaped.first
        channelCards = shaped.second
        syncBroadcasts()
        channelGroups = shaped.third
        for (ch in shaped.first) chIdx[ch.key] = ch
        for (ch in shaped.second) chIdx[ch.key] = ch
        titleIndex = built.index
        channelIndex = chIdx
        allTitles = built.all
        val fg = user.favGenres.toList()
        // gêneros preferidos pesam, mas sem tirar o sorteio: cada abertura mostra destaques diferentes
        val favRnd = java.util.Random(seed + 7)
        fun favFirst(l: List<Title>): List<Title> =
            if (fg.isEmpty()) l else l.map { t -> Pair(t, t.genres.count { it in fg } + favRnd.nextFloat() * 1.5f) }.sortedByDescending { it.second }.map { it.first }
        fun favShelves(l: List<Shelf>): List<Shelf> {
            if (fg.isEmpty()) return l
            val head = l.filter { it.name == "Lançamentos" || it.name == "Adicionados recentemente" }
            val fav = l.filter { it.name in fg }
            return head + fav + l.filter { it !in head && it !in fav }
        }
        heroAll = favFirst(built.featured.shuffled(java.util.Random(seed)))
        heroMovies = favFirst(built.featuredMovies.shuffled(java.util.Random(seed + 1)))
        heroSeries = favFirst(built.featuredSeries.shuffled(java.util.Random(seed + 2)))
        homeShelves = favShelves(built.home)
        movieShelves = favShelves(built.movies)
        seriesShelves = favShelves(built.series)
        catalog = full
        dataRev++
    }

    fun catalogAgeText(): String {
        val c = catalog ?: return ""
        val mins = (System.currentTimeMillis() - c.builtAt) / 60_000L
        return when {
            mins < 2L -> tr("agora há pouco")
            mins < 90L -> tr("há {0} min", mins)
            mins < 48L * 60L -> tr("há {0} h", mins / 60L)
            else -> tr("há {0} dias", mins / 1440L)
        }
    }

    // =====================================================================
    // Navegação
    // =====================================================================

    val canGoBack: Boolean
        get() = pickCb != null || addingList || gameDialog != null || allGamesOpen || channelList != null || pickerOpen || openTitle != null || grid != null || tab != Tab.HOME

    fun back(): Boolean {
        if (pickCb != null) {
            cancelPick()
            if (tab != Tab.REC) tab = Tab.REC
            FocusMemory.arm()
            return true
        }
        if (schedInit != null) {
            schedInit = null
            return true
        }
        if (addingList) {
            cancelAddList()
            return true
        }
        if (gameDialog != null) {
            gameDialog = null
            return true
        }
        if (allGamesOpen) {
            allGamesOpen = false
            FocusMemory.arm()
            return true
        }
        if (channelList != null) {
            channelList = null
            FocusMemory.arm()
            return true
        }
        if (pickerOpen) {
            if (pickerCountry != null) {
                pickerCountry = null
                FocusMemory.arm()
            } else {
                closePicker()
            }
            return true
        }
        if (openTitle != null) {
            openTitle = if (titleStack.isNotEmpty()) titleStack.removeAt(titleStack.size - 1) else null
            FocusMemory.arm()
            return true
        }
        if (grid != null) {
            grid = null
            FocusMemory.arm()
            return true
        }
        if (tab != Tab.HOME) {
            tab = Tab.HOME
            return true
        }
        return false
    }

    /** Sobe a cada toque no menu: a aba abre de novo no topo (e tocar na aba atual volta ao topo dela). */
    var tabEpoch by mutableIntStateOf(0)
        private set

    /** A troca de aba veio do menu do topo: a tela nova devolve o foco para o item escolhido (não volta ao início). */
    var navRefocus by mutableStateOf(false)

    fun selectTab(t: Tab, fromNav: Boolean = false) {
        navRefocus = fromNav
        tabEpoch++
        tab = t
        grid = null
        openTitle = null
        titleStack.clear()
    }

    fun open(t: Title) {
        val cur = openTitle
        if (cur != null && cur.key != t.key) titleStack.add(cur)
        openTitle = t
    }

    /** Abre "Ver todos". Gêneros e plataformas vêm sorteados de novo a cada abertura; Favoritos mantém a ordem. */
    fun openGrid(s: Shelf) {
        grid = s.reshuffled()
    }

    // =====================================================================
    // Cartão do título: sinopse (filmes) e episódios (séries)
    // =====================================================================

    fun ensureInfo(title: Title, v: Version) {
        val a = api ?: return
        if (title.series) {
            val cur = episodes[v.id]
            if (cur != null && cur.error == null) return
            episodes[v.id] = EpisodesState(true, null, emptyList())
            viewModelScope.launch {
                try {
                    val eps = a.seriesEpisodes(v.id)
                    episodes[v.id] = EpisodesState(false, if (eps.isEmpty()) tr("Nenhum episódio encontrado.") else null, eps)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    episodes[v.id] = EpisodesState(false, friendly(e), emptyList())
                }
            }
        } else {
            if (vodInfos.containsKey(v.id)) return
            viewModelScope.launch {
                try {
                    vodInfos[v.id] = a.vodInfo(v.id)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // a sinopse é opcional; se falhar, o card segue sem ela
                }
            }
        }
    }

    // =====================================================================
    // Reprodução
    // =====================================================================

    /** Última posição conhecida do que está tocando (usada ao trocar de idioma/versão). */
    private var lastPosMs = 0L

    private val Q_TAGS = listOf(
        "4K" to Regex("\\b(4K|UHD|2160P?)\\b", RegexOption.IGNORE_CASE),
        "FHD" to Regex("\\b(FHD|FULL ?HD|1080P?)\\b", RegexOption.IGNORE_CASE),
        "HD" to Regex("\\b(HD|720P?)\\b", RegexOption.IGNORE_CASE),
        "SD" to Regex("\\b(SD|480P?)\\b", RegexOption.IGNORE_CASE),
        "H265" to Regex("\\b(H\\.?265|HEVC|X265)\\b", RegexOption.IGNORE_CASE),
        "HDR" to Regex("\\b(HDR|DV|DOLBY VISION)\\b", RegexOption.IGNORE_CASE),
        "Multi-áudio" to Regex("\\b(MULTI|DUAL|DUBLADO E LEGENDADO)\\b", RegexOption.IGNORE_CASE),
        "VOST" to Regex("\\b(VOSTFR|VOST|VOSE)\\b", RegexOption.IGNORE_CASE),
    )

    private fun versionLabel(title: Title, v: Version, idx: Int): String {
        val parts = ArrayList<String>()
        if (v.cc.isNotEmpty()) parts.add(Countries.label(v.cc))
        parts.add(if (v.leg) tr("Legendado") else if (title.national) tr("Original") else tr("Dublado"))
        val tags = LinkedHashSet<String>()
        if (v.is4k) tags.add("4K")
        for ((t, re) in Q_TAGS) if (re.containsMatchIn(v.src)) tags.add(t)
        if (tags.contains("4K")) tags.remove("FHD")
        if (tags.contains("FHD") || tags.contains("4K")) tags.remove("HD")
        parts.addAll(tags)
        if (v.cam) parts.add("cinema")
        parts.add(tr("cópia ") + (idx + 1))
        val base = parts.joinToString(" · ")
        val src = v.src.take(60)
        return if (src.isEmpty()) base else base + "\n" + src
    }

    /** Troca para outra versão do mesmo título mantendo o ponto onde a pessoa está. */
    private fun switchVersion(title: Title, nv: Version, epSeason: Int, epNumber: Int, zoom: Boolean) {
        val pos = lastPosMs
        if (!title.series) {
            startPlayback(title, nv, "", nv.ext, "", zoom, pos)
            return
        }
        ensureInfo(title, nv)
        viewModelScope.launch {
            // espera a lista de episódios dessa versão chegar
            var tries = 0
            while (tries < 60) {
                val st = episodes[nv.id]
                if (st != null && !st.loading) break
                delay(250)
                tries++
            }
            val ep = episodes[nv.id]?.episodes?.firstOrNull { it.season == epSeason && it.number == epNumber }
            if (ep != null) {
                val label = String.format(Locale.US, "T%d E%d", ep.season, ep.number)
                startPlayback(title, nv, ep.id, ep.ext, label, zoom, pos)
            }
        }
    }

    private fun startPlayback(title: Title, v: Version, epId: String, ext: String, label: String, zoom: Boolean, forceStartMs: Long = -1L) {
        val a = api ?: return
        val res = user.resume[title.key]
        val same = res != null && res.versionId == v.id && res.epId == epId &&
            res.durMs > 0L && res.posMs < res.durMs * 95L / 100L
        val start = if (forceStartMs >= 0L) forceStartMs else if (same && res != null) res.posMs else 0L
        lastPosMs = start
        val url = if (title.series) {
            a.streamUrl(Kind.SERIES, epId, ext)
        } else {
            a.streamUrl(Kind.MOVIES, v.id, ext)
        }
        val shown = if (label.isEmpty()) title.name else title.name + "  " + label
        // série: garante que a lista de episódios está carregada (é ela que diz qual é o próximo)
        if (title.series) ensureInfo(title, v)
        playing = PlaybackRequest(
            title = shown,
            url = url,
            isLive = false,
            startMs = start,
            zoom = zoom,
            onProgress = { pos, dur ->
                lastPosMs = pos
                saveProgress(title, v, epId, ext, label, pos, dur, zoom)
            },
            next = if (title.series) ({ nextEpisodeOf(title, v, epId, zoom) }) else null,
            subQuery = run {
                val m = Regex("T(\\d+) E(\\d+)").find(label)
                SubQuery(title.name, title.year, m?.groupValues?.get(1)?.toIntOrNull() ?: 0, m?.groupValues?.get(2)?.toIntOrNull() ?: 0, episodes[v.id]?.episodes?.firstOrNull { it.id == epId }?.title ?: "")
            },
            versions = if (title.versions.size > 1) {
                {
                    val cur = episodes[v.id]?.episodes?.firstOrNull { it.id == epId }
                    title.versions.filter { !it.cam || it.id == v.id }.mapIndexed { i, nv ->
                        PlayVersion(versionLabel(title, nv, i), nv.id == v.id) {
                            if (nv.id != v.id) switchVersion(title, nv, cur?.season ?: 0, cur?.number ?: 0, zoom)
                        }
                    }
                }
            } else {
                null
            },
        )
    }

    fun playMovie(title: Title, v: Version, zoom: Boolean) {
        ignoreResumeEp = null
        startPlayback(title, v, "", v.ext, "", zoom)
    }

    fun playEpisode(title: Title, v: Version, ep: Episode, zoom: Boolean) {
        ignoreResumeEp = null
        val label = String.format(Locale.US, "T%d E%d", ep.season, ep.number)
        startPlayback(title, v, ep.id, ep.ext, label, zoom)
    }

    fun resumeEntry(e: ResumeEntry) {
        ignoreResumeEp = null
        val t = titleIndex[e.titleKey] ?: return
        val v = t.versions.firstOrNull { it.id == e.versionId } ?: t.versions.firstOrNull() ?: return
        startPlayback(t, v, e.epId, e.ext, e.label, e.zoom)
    }

    /** O episódio que vem depois de [epId] (a lista é ordenada por temporada e número; passa de uma temporada para a outra). */
    private fun nextEpisodeOf(title: Title, v: Version, epId: String, zoom: Boolean): NextEp? {
        val st = episodes[v.id] ?: return null
        val list = st.episodes.sortedWith(compareBy<Episode>({ it.season }, { it.number }))
        val i = list.indexOfFirst { it.id == epId }
        if (i < 0 || i + 1 >= list.size) return null
        val n = list[i + 1]
        val label = String.format(Locale.US, "T%d E%d", n.season, n.number)
        return NextEp(label) { playNext(title, v, epId, n, zoom) }
    }

    /**
     * Troca para o próximo episódio. O episódio que acabou de ser deixado não deve virar "continuar assistindo"
     * (o player antigo ainda guarda a posição ao fechar), então ele é ignorado daqui em diante.
     */
    private fun playNext(title: Title, v: Version, oldEpId: String, n: Episode, zoom: Boolean) {
        ignoreResumeEp = oldEpId
        user.clearResume(title.key)
        val label = String.format(Locale.US, "T%d E%d", n.season, n.number)
        startPlayback(title, v, n.id, n.ext, label, zoom)
        dataRev++
    }

    private var ignoreResumeEp: String? = null

    private fun saveProgress(title: Title, v: Version, epId: String, ext: String, label: String, pos: Long, dur: Long, zoom: Boolean) {
        if (epId.isNotEmpty() && epId == ignoreResumeEp) return
        if (dur <= 0L || pos < 30_000L) return
        if (pos > dur * 95L / 100L) {
            user.clearResume(title.key)
        } else {
            user.saveResume(
                ResumeEntry(title.key, title.series, v.id, epId, ext, label, pos, dur, System.currentTimeMillis(), zoom),
            )
        }
        dataRev++
    }

    fun playChannel(ch: Channel) {
        val pick = pickCb
        if (pick != null) {
            pick(ch)
            return
        }
        if (ch.isBrand) {
            val v = Brands.variantFor(ch, user.lastVariantOf(ch.key))
            playVariant(ch, v)
            return
        }
        val a = api ?: return
        playing = PlaybackRequest(
            title = ch.name,
            url = "",
            isLive = true,
            live = LiveInfo(ch, { s -> StreamGate.url(a.streamUrl(Kind.LIVE, s.id, "m3u8")) }, { s, st, m -> a.timeshiftUrls(s.id, st, m) }, null, { a.liveStatus() }),
        )
    }

    // ---- rever jogos que já acabaram (catch-up do provedor)

    /** Até quanto tempo depois do jogo dá para rever (o catch-up de muitos provedores guarda 1 dia). */
    private val replayWindowMs = 24L * 3_600_000L

    /** O jogo acabou há menos de 24 h? Então dá para tentar rever. */
    fun canReplay(g: Game): Boolean {
        val now = System.currentTimeMillis()
        return g.state == 2 && g.startMs <= now && now - g.startMs <= replayWindowMs
    }

    /** Canais que passam esse jogo (ou costumam passar) e que guardam a programação passada no provedor. */
    fun replayChannels(g: Game): List<Channel> {
        val info = gameInfo(g)
        val out = LinkedHashMap<String, Channel>()
        for (c in info.matched) out[c.key] = c
        if (info.options.isNotEmpty()) for (c in Broadcasts.channelsFor(info.options, channelCards)) out[c.key] = c
        val sports = channelGroups.firstOrNull { it.first == "Esportes" }?.second ?: emptyList()
        for (c in sports) if (out.size < 14) out.putIfAbsent(c.key, c)
        return out.values.filter { it.hasArchive }
    }

    /** Abre o canal já no começo do jogo (5 min antes). */
    fun replayGame(g: Game, ch: Channel) {
        val a = api ?: return
        val real = if (ch.isBrand) Brands.variantFor(ch, user.lastVariantOf(ch.key)).channel else ch
        val brand = if (ch.isBrand) ch else null
        gameDialog = null
        playing = PlaybackRequest(
            title = g.home.short + " x " + g.away.short + " · " + real.name,
            url = "",
            isLive = true,
            live = LiveInfo(real, { s -> StreamGate.url(a.streamUrl(Kind.LIVE, s.id, "m3u8")) }, { s, st, m -> a.timeshiftUrls(s.id, st, m) }, brand, { a.liveStatus() }),
            catchupStartMs = g.startMs - 5L * 60_000L,
        )
    }

    /** Resumo do "voltar no tempo" da lista em uso (para os Ajustes). */
    fun catchupSummary(): String {
        val c = catalog ?: return tr("Catálogo ainda não carregado.")
        var n = 0
        var days = 0
        for (ch in c.channels) {
            val d = ch.sources.maxOfOrNull { it.arch } ?: 0
            if (d > 0) {
                n++
                if (d > days) days = d
            }
        }
        return if (n == 0) {
            tr("Esta lista não oferece catch-up (voltar no tempo).")
        } else {
            tr("{0} canais guardam a programação passada (até {1} dia(s)).", n, days)
        }
    }

    /** Toca uma praça de uma marca (Globo São Paulo...) e guarda a escolha para a próxima vez. */
    fun playVariant(brand: Channel, v: Variant) {
        val a = api ?: return
        user.setLastVariant(brand.key, v.channel.key)
        playing = PlaybackRequest(
            title = brand.name + " · " + v.label,
            url = "",
            isLive = true,
            live = LiveInfo(v.channel, { s -> StreamGate.url(a.streamUrl(Kind.LIVE, s.id, "m3u8")) }, { s, st, m -> a.timeshiftUrls(s.id, st, m) }, brand, { a.liveStatus() }),
        )
    }

    /**
     * O que a mini tela da aba Canais toca: o próprio canal ou, numa marca (Globo...), a praça atual dela.
     * Lê [dataRev] para se atualizar quando a praça muda.
     */
    fun previewLive(ch: Channel): LiveInfo? {
        if (dataRev < 0) return null
        val a = api ?: return null
        val urlOf: (Source) -> String = { s -> StreamGate.url(a.streamUrl(Kind.LIVE, s.id, "m3u8")) }
        if (ch.isBrand) {
            val v = Brands.variantFor(ch, user.lastVariantOf(ch.key))
            return LiveInfo(v.channel, urlOf, null, ch)
        }
        return LiveInfo(ch, urlOf)
    }

    /** Escolhe a praça de uma marca na aba Canais (vale também quando abrir em tela cheia). */
    fun chooseVariant(brand: Channel, v: Variant) {
        user.setLastVariant(brand.key, v.channel.key)
        dataRev++
    }

    /** Fixa uma fonte do canal (ou volta ao automático com null). */
    fun pinSource(channelKey: String, sourceId: String?) {
        user.setPinned(channelKey, sourceId)
        dataRev++
    }

    fun isFavChannel(key: String): Boolean {
        if (dataRev < 0) return false
        return user.favChannels.contains(key)
    }

    fun toggleFavChannel(key: String) {
        user.toggleFavChannel(key)
        dataRev++
    }

    /** A praça que está tocando agora numa marca (para marcar na lista). */
    fun currentVariantKey(brand: Channel): String = Brands.variantFor(brand, user.lastVariantOf(brand.key)).channel.key

    /** Busca na lista de canais; marcas também casam pelo nome de qualquer praça (ex.: "Anhanguera" acha a Globo). */
    fun searchChannels(q: String): List<Channel> {
        val f = Organizer.fold(q)
        if (f.length < 2) return emptyList()
        val out = ArrayList<Channel>()
        for (ch in channelCards) {
            if (ch.searchFold.contains(f)) {
                out.add(ch)
                if (out.size >= 30) break
            }
        }
        return out
    }

    /** Canais de uma pasta do provedor (já com os jogos avulsos limpos). */
    fun channelsInCategory(cat: String): List<Channel> = cleanChannels.filter { it.category == cat }.distinctBy { it.key }

    // =====================================================================
    // Gravações
    // =====================================================================

    var recs by mutableStateOf<List<Rec>>(emptyList())
        private set

    fun refreshRecs() {
        recs = RecStore.all(appCtx)
    }

    /** Devolve null se começou, ou o texto do problema. */
    fun startRecording(key: String, title: String, url: String, minutes: Int): String? {
        val r = Recorder.start(appCtx, key, title, url, minutes)
        refreshRecs()
        return r
    }

    fun stopRecording(id: String) {
        Recorder.stop(appCtx, id)
        viewModelScope.launch {
            delay(1_200L)
            refreshRecs()
        }
    }

    fun deleteRecording(id: String) {
        RecStore.remove(appCtx, id)
        refreshRecs()
    }

    /** Modo gravação (tela preta): guarda qual gravação está sendo mostrada. */
    var recMode by mutableStateOf<String?>(null)
        private set
    /** Gravação onde o foco estava na lista; ao voltar para a aba o foco retorna para ela. */
    var recFocusId by mutableStateOf<String?>(null)

    // ---- relógio errado
    /** Hora certa (ms) quando o relógio do aparelho está errado por mais de 10 min; 0 = tudo certo ou não deu para conferir. */
    var clockReal by mutableLongStateOf(0L)
        private set
    var clockDismissed by mutableStateOf(false)

    fun checkClock() {
        viewModelScope.launch {
            val real = ClockCheck.realTime() ?: return@launch
            val off = Math.abs(real - System.currentTimeMillis())
            clockReal = if (off > 10 * 60_000L) real else 0L
            if (clockReal == 0L) clockDismissed = false
        }
    }

    // ---- atualização dentro do app
    var update by mutableStateOf<UpdateInfo?>(null)
        private set
    var updateDismissed by mutableStateOf(false)
    /** "" parado, "baixando", "erro" */
    var updateState by mutableStateOf("")
        private set
    var updateProgress by mutableIntStateOf(0)
        private set
    var updateMsg by mutableStateOf<String?>(null)
        private set
    private var updateJob: kotlinx.coroutines.Job? = null

    fun installedBuild(): Int = Updater.installedCode(appCtx)

    /** Confere se há versão nova. [manual]: a pessoa pediu nos Ajustes, então responde sempre e reabre o aviso. */
    fun checkUpdate(manual: Boolean = false) {
        if (updateState == "baixando") return
        viewModelScope.launch {
            val u = Updater.check(appCtx)
            update = u
            if (u != null) {
                if (manual) updateDismissed = false
                updateMsg = null
            } else if (manual) {
                updateMsg = tr("Você já está na versão mais recente (build ") + installedBuild() + ")."
            }
        }
    }

    fun startUpdate() {
        if (updateState == "baixando") return
        updateState = "baixando"
        updateProgress = 0
        updateMsg = null
        updateJob = viewModelScope.launch {
            val f = Updater.download(appCtx) { p -> updateProgress = p }
            if (f == null) {
                updateState = "erro"
                updateMsg = tr("Não consegui baixar. Confira a internet e tente de novo.")
            } else {
                updateState = ""
                val problem = Updater.install(appCtx, f)
                if (problem != null) {
                    updateState = "erro"
                    updateMsg = problem
                } else {
                    updateDismissed = true
                }
            }
        }
    }

    fun cancelUpdate() {
        updateJob?.cancel()
        updateState = ""
    }

    // ---- gravações agendadas
    var scheds by mutableStateOf<List<Sched>>(emptyList())
        private set
    var schedInit by mutableStateOf<SchedInit?>(null)
    /** Enquanto não for nulo, o próximo canal tocado/escolhido em qualquer tela vai para o agendamento (em vez de abrir o player). */
    var pickCb by mutableStateOf<((Channel) -> Unit)?>(null)
        private set
    var pickLabel by mutableStateOf("")
        private set

    fun refreshScheds() {
        scheds = SchedStore.all(appCtx)
    }

    fun cancelSched(id: String) {
        SchedStore.remove(appCtx, id)
        refreshScheds()
    }

    /** Endereços das melhores fontes do canal, prontos para o serviço gravar. */
    private fun urlsFor(ch: Channel): List<String> {
        val a = api ?: return emptyList()
        return user.rank(ch).take(3).map { StreamGate.url(a.streamUrl(Kind.LIVE, it.id, "m3u8")) }
    }

    private fun beginPick(label: String, make: (Channel, Channel) -> SchedInit) {
        pickLabel = label
        pickCb = { chosen ->
            val real = if (chosen.isBrand) Brands.variantFor(chosen, user.lastVariantOf(chosen.key)).channel else chosen
            pickCb = null
            channelList = null
            tab = Tab.REC
            schedInit = make(chosen, real)
        }
    }

    /** "Gravar este jogo": escolher o canal e depois confirmar o horário. */
    fun recordGame(g: Game) {
        gameDialog = null
        val title = g.home.short + " x " + g.away.short
        beginPick(tr("Escolha o canal que vai gravar ") + title) { _, real ->
            SchedInit(
                title = title + " · " + real.name,
                channelKey = real.key,
                channelName = real.name,
                urls = urlsFor(real),
                startMs = maxOf(g.startMs - 5L * 60_000L, System.currentTimeMillis() + 60_000L),
                endMs = g.startMs + 135L * 60_000L,
                fromGame = true,
            )
        }
        openGameChannels(g, pick = true)
    }

    /** Agendamento manual: a pessoa abre qualquer canal e depois escolhe o horário. */
    fun recordManual() {
        beginPick(tr("Escolha o canal que quer gravar")) { _, real ->
            val q = 15L * 60_000L
            val t = ((System.currentTimeMillis() + 3L * 60_000L) / q + 1) * q
            SchedInit(
                title = real.name,
                channelKey = real.key,
                channelName = real.name,
                urls = urlsFor(real),
                startMs = t,
                endMs = t + 2L * 3_600_000L,
                fromGame = false,
            )
        }
        selectTab(Tab.CHANNELS)
    }

    fun cancelPick() {
        pickCb = null
        channelList = null
    }

    fun addSchedule(init: SchedInit, startMs: Long, endMs: Long, quality: Int): String? {
        if (init.urls.isEmpty() || init.urls.all { it.isBlank() }) return tr("Esse canal não tem endereço para gravar.")
        if (SchedStore.all(appCtx).any { it.state == "pending" && it.channelKey == init.channelKey && it.startMs < endMs && startMs < it.endMs }) {
            return tr("Você já tem uma gravação agendada nesse canal nesse horário.")
        }
        val id = System.currentTimeMillis().toString() + "-" + (Math.random() * 1000).toInt()
        SchedStore.add(appCtx, Sched(id, init.channelKey, init.channelName, init.title, init.urls, startMs, endMs, quality))
        Recorder.watch(appCtx)
        refreshScheds()
        return null
    }

    fun enterRecMode(id: String) {
        // fecha o player para liberar a conexão do provedor; a gravação segue no serviço
        playing = null
        recMode = id
        refreshRecs()
    }

    fun exitRecMode() {
        recMode = null
        FocusMemory.arm()
        dataRev++
    }

    fun anyRecording(): Boolean = RecStore.all(appCtx).any { it.recording }

    fun isRecording(key: String): Boolean = RecStore.all(appCtx).any { it.key == key && it.recording }

    fun recordingIdOf(key: String): String? = RecStore.all(appCtx).firstOrNull { it.key == key && it.recording }?.id

    fun playRecording(r: Rec) {
        playing = PlaybackRequest(
            title = r.title,
            url = android.net.Uri.fromFile(java.io.File(r.file)).toString(),
            isLive = false,
        )
    }

    fun stopPlaying() {
        playing = null
        FocusMemory.arm()
        dataRev++
    }

    // =====================================================================
    // Listas da pessoa
    // =====================================================================

    fun continueEntries(): List<Pair<Title, ResumeEntry>> {
        if (dataRev < 0) return emptyList()
        val out = ArrayList<Pair<Title, ResumeEntry>>()
        for (e in user.resume.values.sortedByDescending { it.updated }) {
            val t = titleIndex[e.titleKey] ?: continue
            out.add(Pair(t, e))
        }
        return out
    }

    fun myListTitles(): List<Title> {
        if (dataRev < 0) return emptyList()
        val out = ArrayList<Title>()
        for (k in user.myList) {
            val t = titleIndex[k] ?: continue
            out.add(t)
        }
        out.reverse()
        return out
    }

    fun inMyList(key: String): Boolean {
        if (dataRev < 0) return false
        return user.myList.contains(key)
    }

    fun toggleMyList(key: String) {
        user.toggleMyList(key)
        dataRev++
    }

    fun favoriteChannels(): List<Channel> {
        if (dataRev < 0) return emptyList()
        val out = ArrayList<Channel>()
        for (k in user.favChannels) {
            val c = channelIndex[k] ?: continue
            out.add(c)
        }
        return out
    }

    fun channelStability(ch: Channel): Float? {
        if (dataRev < 0) return null
        return user.bestReliability(ch)
    }

    // =====================================================================
    // Esportes: times e ligas favoritas, jogos do dia, lembretes, F1/UFC/tênis
    // =====================================================================

    private val tz: java.util.TimeZone get() = java.util.TimeZone.getDefault()

    /** Busca jogos e agenda na internet. Sem [force], só busca se os dados já estão velhos (1 min com jogo ao vivo, 10 min sem). */
    fun refreshSports(force: Boolean = false) {
        val now = System.currentTimeMillis()
        val live = games.any { it.state == 1 } || leagueGames.any { it.state == 1 }
        val maxAge = if (live) 60_000L else 600_000L
        val mustGames = force || sportsDirty || now - gamesAt >= maxAge
        if (mustGames && !(gamesJob?.isActive == true && !force && !sportsDirty)) {
            sportsDirty = false
            gamesAt = now
            val teams = favTeams
            val leagues = favLeagues
            val my = ++gamesGen
            gamesJob?.cancel()
            gamesJob = viewModelScope.launch {
                gamesLoading = true
                var err: String? = null
                try {
                    games = if (teams.isEmpty()) emptyList() else SportsApi.gamesFor(teams)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    err = tr("Não consegui buscar os jogos agora.")
                }
                try {
                    leagueGames = if (leagues.isEmpty()) emptyList() else SportsApi.leagueGames(leagues, now - SportsTime.DAY, now + 2L * SportsTime.DAY)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    err = tr("Não consegui buscar os jogos agora.")
                }
                gamesError = err
                if (my == gamesGen) gamesLoading = false
            }
        }
        if (force || now - eventsAt >= 1_800_000L) {
            eventsAt = now
            eventsJob?.cancel()
            eventsJob = viewModelScope.launch {
                try {
                    sportEvents = SportsApi.sportEvents()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // sem internet ou serviço fora do ar: os cartões seguem sem data
                }
            }
        }
        checkReminders(now)
    }

    /** Faixa do Início: jogos dos meus times (★) primeiro, depois os de hoje/amanhã das ligas escolhidas. */
    fun stripGames(now: Long): List<StripGame> = LeaguePick.strip(games, leagueGames, favTeams, favLeagues, now, tz)

    fun gameChannelCount(g: Game): Int = SportsChannels.matchGame(g, eventIdx).size

    /** Devolve um aviso se não deu para escolher (máximo de 5 times). */
    fun toggleFavTeam(t: FavTeam): String? {
        val cur = favTeams
        if (cur.any { it.id == t.id }) {
            favTeams = cur.filter { it.id != t.id }
        } else {
            if (cur.size >= 5) return tr("Você já escolheu 5 times. Tire um para escolher outro.")
            favTeams = cur + t
        }
        user.saveFavTeams(favTeams)
        sportsDirty = true
        allGamesAt = 0L
        dataRev++
        return null
    }

    fun isFavTeam(id: String): Boolean = favTeams.any { it.id == id }

    /** Devolve um aviso se não deu para escolher (máximo de 5 ligas). */
    fun toggleFavLeague(slug: String): String? {
        val cur = favLeagues
        if (cur.contains(slug)) {
            favLeagues = cur.filter { it != slug }
        } else {
            if (cur.size >= SportsData.MAX_LEAGUES) return tr("Você já escolheu {0} ligas. Tire uma para escolher outra.", SportsData.MAX_LEAGUES)
            favLeagues = cur + slug
        }
        user.saveFavLeagues(favLeagues)
        sportsDirty = true
        allGamesAt = 0L
        dataRev++
        return null
    }

    fun isFavLeague(slug: String): Boolean = favLeagues.contains(slug)

    fun openPicker() {
        pickerCountry = null
        pickerOpen = true
    }

    fun closePicker() {
        pickerOpen = false
        pickerCountry = null
        FocusMemory.arm()
        refreshSports(force = false)
    }

    fun pickCountry(code: String?) {
        pickerCountry = code
    }

    // ---- "Ver todos": jogos dos próximos dias, agrupados por dia

    fun openAllGames() {
        allGamesOpen = true
        loadAllGames(false)
    }

    fun loadAllGames(force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && allGames.isNotEmpty() && now - allGamesAt < 600_000L) return
        if (allGamesLoading) return
        val slugs = (favLeagues + favTeams.flatMap { it.leagues }).distinct()
        if (slugs.isEmpty()) {
            allGames = emptyList()
            return
        }
        allGamesLoading = true
        allGamesError = null
        allGamesAt = now
        viewModelScope.launch {
            try {
                allGames = SportsApi.leagueGames(slugs, now - SportsTime.DAY, now + 7L * SportsTime.DAY)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                allGamesError = tr("Não consegui buscar os jogos agora.")
                allGamesAt = 0L
            } finally {
                allGamesLoading = false
            }
        }
    }

    fun gamesByDay(now: Long): List<Pair<Long, List<StripGame>>> =
        LeaguePick.byDay(allGames, allGames, favTeams, favLeagues, now, tz)

    // ---- aba "Jogos": ontem, hoje, amanhã e os próximos dias, dos mais populares para os menos

    /** Busca ontem até daqui a 5 dias nas ligas mais populares + as dos meus times e ligas. A ESPN agrupa pelo dia dos EUA, por isso 2 dias para trás. */
    fun loadDayGames(force: Boolean = false) {
        val now = System.currentTimeMillis()
        val live = popGames.any { it.state == 1 }
        val maxAge = if (live) 60_000L else 600_000L
        if (!force && popGames.isNotEmpty() && now - popAt < maxAge) return
        if (popLoading) return
        popLoading = true
        popError = null
        popAt = now
        val slugs = (SportsData.popularLeagues + favLeagues + favTeams.flatMap { it.leagues }).distinct()
        viewModelScope.launch {
            try {
                val favIds = favTeams.map { it.id }.toSet()
                val picked = favLeagues.toSet()
                popGames = SportsApi.leagueGames(slugs, now - 2L * SportsTime.DAY, now + 6L * SportsTime.DAY).filter { g ->
                    // amistosos: só os de seleções grandes (ou os que a pessoa escolheu seguir)
                    g.leagueSlug != "fifa.friendly" || "fifa.friendly" in picked || Popularity.mainNational(g) ||
                        g.home.id in favIds || g.away.id in favIds
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                popAt = 0L
                popError = tr("Não consegui buscar os jogos agora.")
            } finally {
                popLoading = false
            }
        }
    }

    /** Jogos do dia [offset] (-1 ontem, 0 hoje, 1 amanhã...) já com os dados mais novos de cada fonte. */
    fun dayGames(offset: Int, now: Long): List<StripGame> =
        LeaguePick.forDay(LeaguePick.mergeAll(LeaguePick.mergeAll(popGames, games), leagueGames), favTeams, offset, now, tz)

    // ---- pop-up do jogo

    class GameInfo(
        val matched: List<Channel>,
        val comp: BroadcastComp?,
        /** O registro deste jogo na tabela (onde passa, confirmado ou provável), se houver. */
        val bgame: BroadcastGame?,
        val inList: Set<String>,
        val tableDate: String,
        val country: String,
    ) {
        /** Emissoras para mostrar/procurar: as do jogo, se a tabela tem o jogo; senão as da competição. */
        val options: List<String> get() = bgame?.tv ?: comp?.options ?: emptyList()
    }

    fun showGame(g: Game) {
        gameDialog = g
    }

    fun closeGame() {
        gameDialog = null
        FocusMemory.arm()
    }

    /** Emissoras do "onde passa" para mostrar no cartão do jogo (as do jogo, ou as da competição); vazio se não souber ou já acabou. */
    fun gameWhere(g: Game): String {
        if (g.state == 2) return ""
        val table = BroadcastStore.table
        val opts = Broadcasts.gameFor(table, g)?.tv ?: table.forKey(g.leagueSlug)?.options ?: return ""
        return opts.take(3).joinToString(" · ")
    }

    fun gameInfo(g: Game): GameInfo {
        val now = System.currentTimeMillis()
        val matched = SportsChannels.displayMerged(SportsChannels.matchGame(g, eventIdx), now, tz)
        val table = BroadcastStore.table
        val comp = table.forKey(g.leagueSlug)
        val bg = Broadcasts.gameFor(table, g)
        val options = bg?.tv ?: comp?.options ?: emptyList()
        val inList = if (options.isEmpty()) emptySet() else Broadcasts.inList(options, channelCards)
        return GameInfo(matched, comp, bg, inList, table.updatedPretty(), BroadcastStore.countriesLine())
    }

    /**
     * Países da tabela "onde passa": os escolhidos à mão; senão os países em uso (filtro "País"); senão os países que
     * mais têm canais na lista. Assim "onde passa" só fala de emissoras que a pessoa realmente tem.
     */
    fun effectiveBcCountries(): List<String> {
        val ok = BroadcastStore.COUNTRIES.map { it.first }
        val manual = user.bcCountries.filter { it in ok }
        if (manual.isNotEmpty()) return manual.take(3)
        val picked = user.countryFilter.filter { it in ok }
        if (picked.isNotEmpty()) return picked.take(3)
        val stats = countryStats()
        val byChannels = stats.entries.filter { it.key in ok && it.value.second > 0 }.sortedByDescending { it.value.second }.map { it.key }
        if (byChannels.isNotEmpty()) return byChannels.take(3)
        return listOf(user.bcCountry.takeIf { it in ok } ?: "BR")
    }

    /** Recarrega as tabelas se os países em uso mudaram (chamar depois de mudar filtro, lista ou escolha). */
    fun syncBroadcasts() {
        val want = effectiveBcCountries()
        if (want == BroadcastStore.countries) return
        BroadcastStore.load(appCtx, want)
        dataRev++
        viewModelScope.launch {
            BroadcastStore.refresh(appCtx)
            dataRev++
        }
    }

    /** Escolha manual dos países da tabela "onde passa" (vazio = automático). */
    fun setBroadcastCountries(list: List<String>) {
        user.setBcCountries(list)
        syncBroadcasts()
    }

    /** Botão "Conferir de novo": baixa a tabela agora (sem esperar o dia seguinte) e diz o resultado. */
    fun recheckBroadcasts(onDone: (String) -> Unit) {
        viewModelScope.launch {
            val before = BroadcastStore.table.updated
            val ok = BroadcastStore.refresh(appCtx, force = true)
            dataRev++
            val t = BroadcastStore.table
            onDone(
                when {
                    !ok -> tr("Não consegui baixar agora (sem internet?). Segue a tabela de ") + t.updatedPretty() + "."
                    t.updated != before -> tr("Tabela nova carregada: ") + t.updatedPretty() + "."
                    else -> tr("Já é a tabela mais nova: ") + t.updatedPretty() + "."
                },
            )
        }
    }

    /** "Assistir agora": um canal só na lista → toca; vários → abre a lista deles. */
    fun watchNow(g: Game) {
        val m = gameInfo(g).matched
        gameDialog = null
        if (m.size == 1) playChannel(m[0]) else openGameChannels(g)
    }

    /** Mostra os canais da lista para o jogo (os achados, os das emissoras que costumam passar e os de esporte). */
    fun openGameChannels(g: Game, pick: Boolean = false) {
        gameDialog = null
        val info = gameInfo(g)
        val now = System.currentTimeMillis()
        val opts = info.options
        val cards = channelCards
        val when0 = SportsTime.dayLabel(g.startMs, now, tz) + " " + SportsTime.clock(g.startMs, tz)
        val hint = if (pick) {
            tr("Escolha o canal para gravar. Confira se o jogo realmente passa nele: o app pode errar.")
        } else if (info.matched.isNotEmpty()) {
            tr("Achei na sua lista. Se travar, volte e escolha outra fonte.")
        } else {
            tr("Este jogo ainda não está em \"Jogos em Destaque\" da sua lista. Veja abaixo os canais de quem costuma passar, ") +
                tr("os canais de esporte ou use a busca.")
        }
        viewModelScope.launch {
            // a procura em listas enormes (dezenas de milhares de canais) não pode travar a tela
            val extra = if (opts.isNotEmpty()) {
                withContext(Dispatchers.Default) {
                    try {
                        Broadcasts.channelsFor(opts, cards)
                    } catch (e: Exception) {
                        emptyList()
                    }
                }
            } else {
                emptyList()
            }
            channelList = ChannelListRequest(
                title = g.home.short + " x " + g.away.short,
                subtitle = when0 + " · " + g.leagueName,
                hint = hint,
                highlight = info.matched.distinctBy { it.key },
                searchQuery = g.home.short,
                extra = extra.distinctBy { it.key },
                extraTitle = if (opts.isEmpty()) "" else (if (info.bgame != null) tr("Passa em: ") else tr("Costuma passar em: ")) + opts.take(4).joinToString(" · "),
            )
        }
    }

    // ---- lembretes

    fun isReminded(g: Game): Boolean = reminders.any { it.gameKey == g.key }

    /** Liga/desliga o lembrete do jogo. Devolve a frase para mostrar na tela. */
    fun toggleReminder(g: Game): String {
        val cur = reminders
        val ex = cur.firstOrNull { it.gameKey == g.key }
        if (ex != null) {
            ReminderAlarms.cancel(appCtx, ex)
            reminders = cur.filter { it.gameKey != g.key }
            user.saveReminders(reminders)
            return tr("Lembrete removido.")
        }
        if (g.state != 0) return tr("Esse jogo já começou.")
        val r = Reminder(
            gameKey = g.key,
            title = g.home.short + " x " + g.away.short,
            league = g.leagueName,
            startMs = g.startMs,
            homeId = g.home.id,
            awayId = g.away.id,
            homeName = g.home.name,
            awayName = g.away.name,
        )
        reminders = (cur + r).sortedBy { it.startMs }
        user.saveReminders(reminders)
        ReminderAlarms.schedule(appCtx, r)
        return tr("Pronto! Vou avisar 10 minutos antes do jogo.")
    }

    private fun gameOf(r: Reminder): Game {
        fun side(id: String, name: String, short: String) =
            Side(id, name, short, null, null, listOf(Organizer.fold(name), Organizer.fold(short)).filter { it.isNotEmpty() })
        val parts = r.title.split(" x ")
        return Game(
            id = r.gameKey.substringAfter('|'),
            leagueSlug = r.gameKey.substringBefore('|'),
            leagueName = r.league,
            startMs = r.startMs,
            state = 0,
            detail = "",
            home = side(r.homeId, r.homeName, parts.getOrElse(0) { r.homeName }),
            away = side(r.awayId, r.awayName, parts.getOrElse(1) { r.awayName }),
        )
    }

    /** Vê se algum lembrete chegou na hora (10 min antes do jogo). Chamado ao abrir o app e a cada meio minuto. */
    fun checkReminders(now: Long) {
        if (reminders.isEmpty()) return
        val old = reminders.filter { it.startMs < now - 6L * 3_600_000L }
        if (old.isNotEmpty()) {
            reminders = reminders.filter { it.startMs >= now - 6L * 3_600_000L }
            user.saveReminders(reminders)
        }
        if (dueReminder != null) return
        dueReminder = reminders.firstOrNull { !it.seen && it.startMs - now <= ReminderAlarms.LEAD_MS && it.startMs > now - 3L * 3_600_000L }
    }

    fun dismissDue(openChannels: Boolean) {
        val r = dueReminder ?: return
        dueReminder = null
        reminders = reminders.map { if (it.gameKey == r.gameKey) it.withSeen(true) else it }
        user.saveReminders(reminders)
        if (openChannels) openGameChannels(gameOf(r))
    }

    // ---- outros esportes

    private fun sportCategoryNames(): List<String> {
        val c = catalog ?: return emptyList()
        return SportsChannels.sportCategories(c.channelCategories)
    }

    /** Toque em Fórmula 1 / UFC / Tênis: mostra os canais da lista para aquele esporte. */
    fun openSport(kind: SportKind) {
        val c = catalog ?: return
        val ev = sportEvents[kind]
        val now = System.currentTimeMillis()
        val sub = if (ev == null) {
            tr("Sem data confirmada agora")
        } else {
            ev.name + " · " + SportsTime.dayLabel(ev.startMs, now, tz) + " " + SportsTime.clock(ev.startMs, tz)
        }
        val list = SportsChannels.forKind(kind, channelCards)
        val key = when (kind) {
            SportKind.F1 -> "f1"
            SportKind.UFC -> "ufc"
            SportKind.TENNIS -> "tennis"
        }
        val comp = BroadcastStore.table.forKey(key)
        val extra = if (comp != null) Broadcasts.channelsFor(comp.options, channelCards).filter { e -> list.none { it.key == e.key } } else emptyList()
        val hint = if (list.isNotEmpty()) {
            tr("Canais da sua lista para {0}.", tr(kind.label))
        } else {
            tr("Não achei canais de {0} pelo nome. Veja os canais de esporte abaixo ou use a busca.", tr(kind.label))
        }
        val q = when (kind) {
            SportKind.F1 -> "F1"
            SportKind.UFC -> "UFC"
            SportKind.TENNIS -> "tenis"
        }
        channelList = ChannelListRequest(
            tr(kind.label), sub, hint, list, q,
            extra = extra,
            extraTitle = if (comp != null) tr("Costuma passar em: ") + comp.options.joinToString(" · ") else "",
        )
    }

    fun sportCategoriesForList(): List<String> = sportCategoryNames()

    fun searchFor(q: String) {
        channelList = null
        pickerOpen = false
        searchPrefill = q
        selectTab(Tab.SEARCH)
    }

    fun clearSearchPrefill() {
        searchPrefill = null
    }

    // =====================================================================
    // Ajustes
    // =====================================================================

    fun setStabilityFirst(v: Boolean) {
        user.setStabilityFirst(v)
        dataRev++
    }

    fun setAutoSwitch(v: Boolean) {
        user.setAutoSwitch(v)
        dataRev++
    }

    fun clearStats() {
        user.clearStats()
        dataRev++
    }

    /** Troca o fuso dos horários (vazio = o do aparelho) e refaz os nomes dos jogos avulsos dos canais. */
    fun setTimeZone(id: String) {
        user.setTzId(id)
        AppTz.apply(id)
        catalog?.let { c -> viewModelScope.launch { applyCatalog(c) } }
        dataRev++
    }

    // =====================================================================
    // Utilidades
    // =====================================================================

    private fun normalizeServer(raw: String): String {
        var t = raw.trim()
        if (t.isEmpty()) return ""
        if (!t.contains("://")) t = "http://$t"
        return try {
            val u = URL(t)
            val port = if (u.port != -1) ":${u.port}" else ""
            "${u.protocol}://${u.host}$port"
        } catch (e: Exception) {
            t.trimEnd('/')
        }
    }

    private fun friendly(e: Throwable): String = when (e) {
        is UnknownHostException -> tr("Servidor não encontrado. Confira o endereço e a internet.")
        is SocketTimeoutException -> tr("O servidor demorou demais para responder.")
        is ConnectException -> tr("Não foi possível conectar ao servidor.")
        is JSONException -> tr("O servidor devolveu uma resposta inválida.")
        is OutOfMemoryError -> tr("A TV ficou sem memória ao organizar o catálogo.")
        else -> e.message ?: tr("Erro desconhecido.")
    }
}
