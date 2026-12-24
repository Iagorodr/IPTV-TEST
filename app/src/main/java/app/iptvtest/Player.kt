@file:OptIn(androidx.media3.common.util.UnstableApi::class)

package app.iptvtest

import android.os.SystemClock
import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.foundation.border
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

private class TrackOption(
    val label: String,
    val selected: Boolean,
    val supported: Boolean,
    val onSelect: () -> Unit,
)

/** Medições da fonte que está tocando agora (viram uma nota de estabilidade ao trocar/sair). */
private class LiveSession {
    var sourceId: String? = null
    var startedAt: Long = 0L
    var ready: Boolean = false
    var startupMs: Long = 0L
    var watchedMs: Long = 0L
    var stalledMs: Long = 0L
    var stalls: Int = 0
    var inStall: Boolean = false
    var curStallMs: Long = 0L
    var retries: Int = 0
    var limitTries: Int = 0
    var vodTries: Int = 0
    var vodErrPos: Long = 0L
    var lastSwitchAt: Long = 0L
    val stallTimes = ArrayList<Long>()
    val tried = HashSet<String>()

    fun reset(id: String) {
        sourceId = id
        startedAt = SystemClock.elapsedRealtime()
        ready = false
        startupMs = 0L
        watchedMs = 0L
        stalledMs = 0L
        stalls = 0
        inStall = false
        curStallMs = 0L
        retries = 0
        limitTries = 0
        stallTimes.clear()
    }
}

private fun liveItem(url: String): MediaItem =
    MediaItem.Builder()
        .setUri(url)
        .setLiveConfiguration(
            MediaItem.LiveConfiguration.Builder()
                // pode desacelerar um pouquinho para encher a reserva, nunca acelera (acelerar esvazia a reserva)
                .setMinPlaybackSpeed(0.97f)
                .setMaxPlaybackSpeed(1.0f)
                .build(),
        )
        .build()

@Composable
fun PlayerScreen(
    req: PlaybackRequest,
    user: UserData,
    onExit: () -> Unit,
    onVariant: (Channel, Variant) -> Unit = { _, _ -> },
    currentVariantKey: (Channel) -> String = { "" },
    onRecord: (String, String, String, Int) -> String? = { _, _, _, _ -> null },
    recordingId: (String) -> String? = { null },
    onStopRecord: (String) -> Unit = {},
    onRecMode: (String) -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val liveInfo = req.live
    val channel = liveInfo?.channel
    val isLive = req.isLive && liveInfo != null && channel != null
    // lê estado da ViewModel: o botão "Próximo episódio" aparece sozinho quando a lista de episódios termina de carregar
    val nextEp = if (isLive) null else req.next?.invoke()
    // marca (Globo...) tocando uma praça: favoritar vale para a marca toda
    val brand = liveInfo?.brand
    val favKey = brand?.key ?: channel?.key

    // Modo jogo: os efeitos de vídeo só entram/saem de forma confiável num player NOVO (e numa tela de vídeo nova):
    // trocar com o player vivo deixava a saída de vídeo presa ao efeito e o decodificador parado em "carregando".
    var exoGen by remember { mutableIntStateOf(0) }
    // som decodificado pelo aparelho (só enquanto sincroniza legenda e o som normal não passa pelo app)
    var forcePcm by remember(req) { mutableStateOf(false) }
    var resume by remember { mutableStateOf<ResumePoint?>(null) }

    val exo = remember(exoGen) {
        val http = StreamGate.http(if (isLive) 10_000 else 15_000, if (isLive) 12_000 else 30_000)
        val load = if (isLive) {
            // canal ao vivo: reserva grande (até 50 s) para aguentar oscilação da internet sem travar
            DefaultLoadControl.Builder()
                .setBufferDurationsMs(15_000, 50_000, 3_000, 6_000)
                .setPrioritizeTimeOverSizeThresholds(true)
                .build()
        } else {
            DefaultLoadControl.Builder()
                .setBufferDurationsMs(30_000, 60_000, 2_500, 5_000)
                .build()
        }
        val player = ExoPlayer.Builder(context, AudioListen.factory(context, forcePcm).setEnableDecoderFallback(true))
            .setMediaSourceFactory(DefaultMediaSourceFactory(context).setDataSourceFactory(androidx.media3.datasource.DefaultDataSource.Factory(context, http)))
            .setLoadControl(load)
            .build()
        player.trackSelectionParameters = player.trackSelectionParameters
            .buildUpon()
            .setPreferredAudioLanguages("pt", "por")
            .build()
        // modo jogo já ligado: o efeito precisa entrar antes de o vídeo começar
        if (user.vivid) {
            try {
                player.setVideoEffects(vividEffects())
            } catch (e: Throwable) {
                user.setVivid(false)
            }
        }
        player
    }
    // o player atual (troca quando o vídeo é reaberto; quem roda em segundo plano lê sempre este)
    val exoNow by androidx.compose.runtime.rememberUpdatedState(exo)

    val session = remember { LiveSession() }

    var tracks by remember { mutableStateOf(Tracks.EMPTY) }
    var error by remember { mutableStateOf<String?>(null) }
    var buffering by remember { mutableStateOf(true) }
    var isPlaying by remember { mutableStateOf(false) }
    var position by remember { mutableLongStateOf(0L) }
    var duration by remember { mutableLongStateOf(0L) }
    var controls by remember { mutableStateOf(true) }
    var touch by remember { mutableIntStateOf(0) }
    var zoom by remember { mutableStateOf(req.zoom) }
    var vivid by remember { mutableStateOf(user.vivid) }
    // quando o modo jogo foi ligado/desligado pela última vez, e um contador que arma o vigia ("travou depois de trocar?")
    var vividAt by remember { mutableLongStateOf(0L) }
    var vividWatch by remember { mutableIntStateOf(0) }
    var panel by remember { mutableStateOf<String?>(null) }
    // ajuste à mão do tempo da legenda: barra no topo, a parte de baixo da tela fica livre para ler a legenda
    var adjust by remember { mutableStateOf(false) }
    var adjStep by remember { mutableStateOf(500L) }
    var adjPin by remember { mutableStateOf<Subs.Cue?>(null) }

    // ---- canal ao vivo
    var ranked by remember { mutableStateOf<List<Source>>(if (channel != null) user.rank(channel) else emptyList()) }
    var current by remember { mutableStateOf<Source?>(null) }
    var pinnedId by remember { mutableStateOf<String?>(if (channel != null) user.pinnedSource(channel.key) else null) }
    var note by remember { mutableStateOf<String?>(null) }
    var recQ by remember { mutableIntStateOf(Recorder.quality(context)) }
    var recAskStop by remember { mutableStateOf(false) }
    var recActive by remember { mutableStateOf(channel != null && recordingId(channel.key) != null) }
    var testing by remember { mutableStateOf(false) }
    var testingId by remember { mutableStateOf<String?>(null) }
    var autoSwitch by remember { mutableStateOf(user.autoSwitch) }
    var stabilityFirst by remember { mutableStateOf(user.stabilityFirst) }
    var favorite by remember { mutableStateOf(favKey != null && user.favChannels.contains(favKey)) }
    var bestAfterTest by remember { mutableStateOf(false) }
    val testResults = remember { mutableStateMapOf<String, ProbeResult>() }
    var testJob by remember { mutableStateOf<Job?>(null) }
    var testPrev by remember { mutableStateOf<Source?>(null) }

    // ---- voltar no tempo (catch-up). tsStart = horário (relógio real) do ponto em que o vídeo começou; 0 = ao vivo
    var tsStart by remember { mutableLongStateOf(0L) }
    var tsVariant by remember { mutableIntStateOf(0) }
    var tsSrc by remember { mutableStateOf<Source?>(null) }
    val tsTried = remember { mutableStateListOf<String>() }

    val rootFocus = remember { FocusRequester() }
    val playFocus = remember { FocusRequester() }
    val barFocus = remember { FocusRequester() }
    val panelFocus = remember { FocusRequester() }

    // ------------------------------------------------------------------ fontes de canal

    /** Guarda a nota desta sessão (kind 0 = normal, 1 = erro, 2 = travou) na memória de estabilidade. */
    fun recordSession(kind: Int) {
        val id = session.sourceId ?: return
        val watched = session.watchedMs
        val minutes = watched / 60000f
        when (kind) {
            1 -> user.record(id, 0.1f, session.startupMs, 0f, session.stalls, minutes)
            2 -> user.record(id, 0.25f, session.startupMs, 0f, session.stalls, minutes)
            else -> if (watched >= 90_000L) {
                val perMin = session.stalls / maxOf(minutes, 0.5f)
                val ratio = session.stalledMs.toFloat() / (watched + session.stalledMs).toFloat()
                val r = (1f - perMin * 0.35f - ratio * 3f).coerceIn(0.05f, 1f)
                user.record(id, r, session.startupMs, 0f, session.stalls, minutes)
            }
        }
    }

    fun playSource(s: Source, why: String?) {
        val info = liveInfo ?: return
        session.reset(s.id)
        current = s
        tsStart = 0L
        note = why
        error = null
        buffering = true
        exo.setMediaItem(liveItem(info.urlOf(s)))
        exo.prepare()
        exo.playWhenReady = true
    }

    /**
     * Troca o player por um novo (o modo jogo já vem decidido em user.vivid) e reabre o que estava passando:
     * mesma fonte e mesmo ponto (no ao vivo, volta ao ao vivo), com as faixas de áudio/legenda escolhidas.
     */
    fun swapPlayer() {
        val item = exo.currentMediaItem
        resume = if (item != null) ResumePoint(item, exo.currentPosition, isLive && tsStart == 0L, exo.trackSelectionParameters) else null
        exoGen++
    }

    /** Desliga o modo jogo à força (aparelho não aguenta/deu erro) e volta a tocar normalmente o que estava passando. */
    fun vividFallback() {
        vivid = false
        user.setVivid(false)
        note = tr("Este aparelho não aceita o modo jogo.")
        error = null
        buffering = true
        swapPlayer()
    }

    /** Liga/desliga o modo jogo: o efeito de cor roda dentro do player (placa de vídeo); o vídeo reabre no mesmo ponto. */
    fun setVivid(on: Boolean) {
        vivid = on
        user.setVivid(on)
        vividAt = SystemClock.elapsedRealtime()
        error = null
        buffering = true
        swapPlayer()
        vividWatch++
    }

    /** Toca o canal a partir de [startMs] (no passado), com a fonte [src]. [variant] escolhe qual formato de link tentar. */
    fun playTimeshift(startMs: Long, src: Source?, variant: Int = 0): Boolean {
        val info = liveInfo ?: return false
        val ts = info.timeshift ?: return false
        val s = src ?: current?.takeIf { it.arch > 0 } ?: ranked.firstOrNull { it.arch > 0 } ?: return false
        val nowMs = System.currentTimeMillis()
        val mins = (((nowMs - startMs) / 60_000L).toInt() + 20).coerceIn(10, 24 * 60)
        val urls = ts(s, startMs, mins)
        if (variant >= urls.size) return false
        tsStart = startMs
        tsVariant = variant
        tsSrc = s
        error = null
        buffering = true
        exo.setMediaItem(MediaItem.fromUri(urls[variant]))
        exo.prepare()
        exo.playWhenReady = true
        return true
    }

    /** Anda [deltaMin] minutos para trás (negativo) ou para a frente. Chegando perto do agora, volta ao vivo. */
    fun shift(deltaMin: Int) {
        val nowMs = System.currentTimeMillis()
        val base = if (tsStart > 0L) tsStart + exo.currentPosition else nowMs
        val target = base + deltaMin * 60_000L
        if (target >= nowMs - 45_000L) {
            val c = current ?: ranked.firstOrNull() ?: return
            playSource(c, tr("Ao vivo."))
            return
        }
        val src = tsSrc ?: current?.takeIf { it.arch > 0 } ?: ranked.firstOrNull { it.arch > 0 }
        if (src == null) {
            note = tr("Este canal não guarda a programação passada.")
            return
        }
        if (nowMs - target > src.arch * 24L * 3_600_000L) {
            note = tr("O provedor guarda só {0} dia(s) deste canal.", src.arch)
            return
        }
        tsTried.clear()
        tsTried.add(src.id)
        if (playTimeshift(target, src)) {
            note = tr("Voltando para ") + SportsTime.clock(target, java.util.TimeZone.getDefault()) + "."
        } else {
            note = tr("Não consegui voltar no tempo neste canal.")
        }
    }

    // relatório detalhado de falha de reprodução, enviado sozinho ao suporte (sem usuário/senha: endereços saem só com o servidor)
    val playReported = remember { HashSet<String>() }

    // sem som porque o aparelho não conhece o formato (DTS, por exemplo): avisa em vez de deixar a pessoa achar que travou
    var muteTold by remember(req) { mutableStateOf(false) }
    fun reportPlayback(e: PlaybackException?, stage: String, extra: String = "") {
        val http = if (e != null) httpCodeOf(e) else null
        val src = current
        val key = stage + "|" + (src?.id ?: "") + "|" + (e?.errorCodeName ?: "") + "|" + (http ?: 0)
        if (!playReported.add(key) || playReported.size > 12) return
        val tx = StringBuilder()
        tx.append("FALHA DE REPRODUCAO (").append(stage).append(")\n")
        tx.append(if (isLive) "ao-vivo" else "video").append(" titulo=").append(req.title.take(60))
        tx.append(" canal-chave=").append(channel?.key ?: "-").append(" categoria=").append((channel?.category ?: "-").take(40)).append('\n')
        tx.append("fonte: ").append(src?.label ?: "-").append(" qualidade=").append(src?.quality ?: "-").append(" id=").append(src?.id ?: "-")
        tx.append(" tentadas=").append(session.tried.size).append(" auto-troca=").append(autoSwitch).append(" modo-jogo=").append(vivid).append('\n')
        tx.append("endereco: ").append(scrubUrls(exoNow.currentMediaItem?.localConfiguration?.uri?.toString() ?: req.url).take(160)).append('\n')
        if (e != null) {
            tx.append("erro: ").append(e.errorCodeName).append(" (").append(e.errorCode).append(") http=").append(http ?: "-").append('\n')
            var c: Throwable? = e
            var depth = 0
            while (c != null && depth < 5) {
                tx.append("  causa: ").append(c.javaClass.simpleName).append(": ").append(scrubUrls((c.message ?: "").take(140))).append('\n')
                if (c is HttpDataSource.InvalidResponseCodeException) {
                    val h = c.headerFields.entries.joinToString("; ") { it.key + "=" + it.value.joinToString(",") }
                    tx.append("  cabecalhos: ").append(scrubUrls(h).take(380)).append('\n')
                    val body = try { String(c.responseBody, Charsets.UTF_8).replace(Regex("\\s+"), " ").take(200) } catch (x: Exception) { "" }
                    if (body.isNotEmpty()) tx.append("  corpo: ").append(scrubUrls(body)).append('\n')
                }
                c = c.cause
                depth++
            }
        }
        tx.append("player: pos=").append(exoNow.currentPosition / 1000).append("s estado=").append(exoNow.playbackState)
        tx.append(" ts=").append(tsStart > 0L).append(" tentativas-normais=").append(session.retries).append(" tentativas-limite=").append(session.limitTries)
        tx.append(" esperando=").append((SystemClock.elapsedRealtime() - session.startedAt) / 1000).append("s\n")
        tx.append("faixas: ").append(trackSummary(exoNow.currentTracks).take(200)).append('\n')
        if (extra.isNotEmpty()) tx.append(extra).append('\n')
        scope.launch {
            val st = try { req.live?.account?.invoke() } catch (x: kotlinx.coroutines.CancellationException) { throw x } catch (x: Exception) { "falhou:" + x.javaClass.simpleName }
            if (st != null) tx.append("conta: ").append(st).append('\n')
            Reports.add(context, "player|" + (if (isLive) "" else req.title) + key, tx.toString())
        }
    }

    /**
     * O servidor recusou (403, endereço de bloqueio...): testa uma vez as outras identificações e formatos, guarda o que abrir
     * e reabre. Devolve true se assumiu o erro. A rota de cada tentativa vai no relatório.
     */
    fun tryGate(e: PlaybackException, code: Int?): Boolean {
        val u = exoNow.currentMediaItem?.localConfiguration?.uri?.toString() ?: return false
        if (!StreamGate.refused(code, e) || !StreamGate.mayProbe(u)) return false
        buffering = true
        error = null
        note = tr("O servidor recusou este canal. Testando outras identificações do app...")
        val src = current
        exoNow.stop() // solta a conexão recusada antes de testar
        scope.launch {
            val (ok, txt) = StreamGate.probe(context, u)
            reportPlayback(e, "teste-de-identificacao", (if (ok) "ABRIU\n" else "nenhuma abriu\n") + txt)
            // a pessoa pode ter trocado de fonte enquanto testava
            if (current != src) return@launch
            if (ok) note = tr("Troquei a identificação do app e reabri o canal.")
            val info = liveInfo
            if (isLive && src != null && info != null) {
                exoNow.setMediaItem(liveItem(info.urlOf(src)))
                session.startedAt = SystemClock.elapsedRealtime()
            }
            exoNow.prepare()
            exoNow.playWhenReady = true
        }
        return true
    }

    /** Filme/série que caiu por causa da internet ou do servidor: tenta de novo do mesmo ponto, com pausas crescentes. */
    fun retryVod(e: PlaybackException, code: Int?): Boolean {
        if (tryGate(e, code)) return true
        val net = e.errorCode in 2000..2003 || e.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS && code != 404
        if (!net) return false
        val pos = exoNow.currentPosition
        if (Math.abs(pos - session.vodErrPos) > 30_000L) session.vodTries = 0 // andou desde a última queda: conta do zero
        session.vodErrPos = pos
        if (session.vodTries >= 5) return false
        val wait = longArrayOf(1_500L, 4_000L, 8_000L, 15_000L, 25_000L)[session.vodTries]
        session.vodTries++
        val n = session.vodTries
        buffering = true
        error = null
        note = tr("A conexão caiu. Tentando de novo do mesmo ponto ({0} de 5)...", n)
        scope.launch {
            delay(wait)
            if (session.vodTries == n && error == null && !exoNow.isPlaying) exoNow.prepare()
        }
        return true
    }

    /** Troca para a próxima fonte ainda não tentada. Devolve false se não deu para trocar. */
    fun failover(reason: String, kind: Int): Boolean {
        val ch = channel ?: return false
        if (!autoSwitch) return false
        recordSession(kind)
        session.tried.add(session.sourceId ?: "")
        val order = user.rank(ch)
        ranked = order
        val next = order.firstOrNull { !session.tried.contains(it.id) } ?: return false
        session.lastSwitchAt = SystemClock.elapsedRealtime()
        playSource(next, reason + tr(" Trocamos para ") + next.label + ".")
        return true
    }

    // o canal "abre", mas é só a tela de indisponível do provedor: olha a imagem e, se ficar parada, troca de fonte
    var surface by remember { mutableStateOf<android.view.SurfaceView?>(null) }
    var stillSeen by remember(req) { mutableIntStateOf(0) }
    LaunchedEffect(current, tsStart, exoGen) {
        val s = current ?: return@LaunchedEffect
        if (!isLive || tsStart > 0L || stillSeen >= 3 || isRadio(channel)) return@LaunchedEffect
        OffAir.watch(context, { surface }, { exoNow.isPlaying && !testing }, {
            OffAir.clear(context, s.id)
            stillSeen = 0
        }) {
            stillSeen++
            OffAir.mark(context, s.id)
            val moved = stillSeen < 3 && failover(tr("Fonte fora do ar (imagem parada)."), 2)
            if (!moved) note = tr("Imagem parada: este canal parece fora do ar no provedor.")
        }
    }

    fun pickSource(s: Source) {
        val ch = channel ?: return
        if (tsStart > 0L) {
            // vendo uma reprise: troca a fonte no mesmo horário
            if (s.arch > 0) {
                val at = tsStart + exo.currentPosition
                tsTried.clear()
                tsTried.add(s.id)
                playTimeshift(at, s)
                note = tr("Fonte: ") + s.label + tr(" (mesmo horário).")
            } else {
                note = tr("Esta fonte não guarda a programação passada.")
            }
            panel = null
            return
        }
        recordSession(0)
        user.setPinned(ch.key, s.id)
        pinnedId = s.id
        session.tried.clear()
        session.tried.add(s.id)
        playSource(s, tr("Fonte fixada: ") + s.label + ".")
        panel = null
    }

    fun backToAuto() {
        val ch = channel ?: return
        recordSession(0)
        user.setPinned(ch.key, null)
        pinnedId = null
        val order = user.rank(ch)
        ranked = order
        val first = order.firstOrNull() ?: return
        session.tried.clear()
        session.tried.add(first.id)
        playSource(first, tr("Automático: ") + first.label + ".")
        panel = null
    }

    fun cancelTest() {
        testJob?.cancel()
        testJob = null
        testing = false
        testingId = null
        val prev = testPrev
        testPrev = null
        val ch = channel
        if (ch != null) ranked = user.rank(ch)
        if (prev != null) playSource(prev, tr("Teste cancelado."))
    }

    fun startTest(pickBest: Boolean = false) {
        val ch = channel ?: return
        val info = liveInfo ?: return
        if (testing) return
        recordSession(0)
        testPrev = current
        bestAfterTest = pickBest
        testing = true
        testResults.clear()
        error = null
        // para o vídeo: a conta só permite 2 telas, então o teste usa a conexão do player
        exo.stop()
        exo.clearMediaItems()
        buffering = false
        testJob = scope.launch {
            try {
                // "melhor fonte": só mede quem ainda não tem nota (no máximo 8, para não demorar demais)
                val all = user.rank(ch)
                val order = if (pickBest) all.filter { user.reliability(it.id) == null }.take(8) else all
                for (s in order) {
                    testingId = s.id
                    val res = Probe.run(info.urlOf(s))
                    testResults[s.id] = res
                    user.record(s.id, res.r, res.startupMs, res.headroom, 0, 0f)
                    ranked = user.rank(ch)
                }
                testingId = null
                testing = false
                testPrev = null
                val best = user.rank(ch)
                ranked = best
                val pin = pinnedId
                val target = if (pickBest) {
                    user.bestBalanced(ch)
                } else {
                    best.firstOrNull { it.id == pin } ?: best.firstOrNull()
                }
                if (target != null) {
                    session.tried.clear()
                    session.tried.add(target.id)
                    playSource(
                        target,
                        if (pickBest) tr("Melhor fonte: ") + target.label + "." else tr("Teste concluído. Reproduzindo ") + target.label + ".",
                    )
                }
                if (pickBest) panel = null
            } finally {
                testingId = null
                testing = false
            }
        }
    }

    /** "Melhor fonte (automático)": mede as que ainda não têm nota e toca a de melhor estabilidade + qualidade. */
    fun playBest() {
        val ch = channel ?: return
        if (testing) return
        if (user.unmeasured(ch) > 0) {
            user.setPinned(ch.key, null)
            pinnedId = null
            startTest(true)
            return
        }
        recordSession(0)
        user.setPinned(ch.key, null)
        pinnedId = null
        val target = user.bestBalanced(ch) ?: return
        ranked = user.rank(ch)
        session.tried.clear()
        session.tried.add(target.id)
        playSource(target, tr("Melhor fonte: ") + target.label + ".")
        panel = null
    }

    // sai do app (Home, YouTube...): pausa o som; ao voltar, retoma (no ao vivo, pulando para o agora)
    val hostCtx = LocalContext.current
    DisposableEffect(exo) {
        var owner: androidx.lifecycle.LifecycleOwner? = null
        var c: android.content.Context? = hostCtx
        while (c != null) {
            if (c is androidx.lifecycle.LifecycleOwner) {
                owner = c
                break
            }
            c = (c as? android.content.ContextWrapper)?.baseContext
        }
        var pausedByUs = false
        val obs = androidx.lifecycle.LifecycleEventObserver { _, ev ->
            try {
                if (ev == androidx.lifecycle.Lifecycle.Event.ON_STOP) {
                    pausedByUs = exo.playWhenReady
                    exo.pause()
                } else if (ev == androidx.lifecycle.Lifecycle.Event.ON_START && pausedByUs) {
                    pausedByUs = false
                    if (isLive) {
                        exo.seekToDefaultPosition()
                        exo.prepare()
                    }
                    exo.play()
                }
            } catch (e: Exception) {
                // player já fechado
            }
        }
        owner?.lifecycle?.addObserver(obs)
        onDispose { owner?.lifecycle?.removeObserver(obs) }
    }

    // ------------------------------------------------------------------ ciclo de vida do player

    DisposableEffect(exo) {
        val listener = object : Player.Listener {
            override fun onTracksChanged(tracks2: Tracks) {
                tracks = tracks2
                val snd = tracks2.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
                if (!muteTold && snd.isNotEmpty() && snd.none { it.isSupported }) {
                    muteTold = true
                    note = tr("O som deste vídeo está num formato que este aparelho não toca. Tente outra versão, se houver.")
                    reportPlayback(null, "som-nao-suportado", "formatos=" + snd.joinToString { g -> (0 until g.length).joinToString { g.getTrackFormat(it).sampleMimeType + "/" + g.getTrackFormat(it).channelCount } })
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                buffering = playbackState == Player.STATE_BUFFERING
                if (playbackState == Player.STATE_READY) {
                    if (!session.ready) {
                        session.ready = true
                        session.startupMs = SystemClock.elapsedRealtime() - session.startedAt
                        val chNow = channel
                        val sid = session.sourceId
                        if (chNow != null && isLive && !sid.isNullOrEmpty()) user.setLastOk(chNow.key, sid)
                    }
                    session.retries = 0
                } else if (playbackState == Player.STATE_ENDED && isLive && tsStart == 0L) {
                    // canal ao vivo não acaba: o servidor é que fechou a conexão. Abre de novo em vez de parar na última imagem
                    buffering = true
                    scope.launch {
                        delay(1_500)
                        if (exoNow.playbackState == Player.STATE_ENDED) {
                            exoNow.seekToDefaultPosition()
                            exoNow.prepare()
                        }
                    }
                }
            }

            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
                if (playing) session.limitTries = 0
            }

            override fun onPlayerError(e: PlaybackException) {
                // erro logo depois de ligar o modo jogo (ou do próprio efeito de cor): a culpa é do efeito, não da fonte.
                // Desliga o modo jogo e reabre a mesma fonte, em vez de trocar de canal ou ficar travado.
                if (vivid && (e.errorCode == PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED ||
                        SystemClock.elapsedRealtime() - vividAt < 15_000L)
                ) {
                    vividFallback()
                    return
                }
                if (tsStart > 0L) {
                    // reprise que não abriu: outro formato de link, depois outra fonte que guarde o passado
                    if (playTimeshift(tsStart, tsSrc, tsVariant + 1)) return
                    val other = ranked.firstOrNull { it.arch > 0 && !tsTried.contains(it.id) }
                    if (other != null) {
                        tsTried.add(other.id)
                        if (playTimeshift(tsStart, other, 0)) return
                    }
                    error = tr("Não consegui abrir esse horário neste canal. Tente outro canal ou volte ao vivo.")
                    reportPlayback(e, "reprise", "horario-pedido=" + tsStart)
                    return
                }
                if (e.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                    exo.seekToDefaultPosition()
                    exo.prepare()
                    return
                }
                if (isLive) {
                    val code = httpCodeOf(e)
                    if (tryGate(e, code)) return
                    if (code != null && code in LIMIT_CODES) {
                        // recusa por limite de telas: o provedor demora a soltar a conexão anterior (troca de canal, outro
                        // aparelho). Tentar outra fonte da mesma conta não adianta, então espera e tenta de novo.
                        if (session.limitTries < 8) {
                            session.limitTries++
                            val n = session.limitTries
                            buffering = true
                            error = null
                            note = tr("O servidor recusou (HTTP {0}), provavelmente limite de telas. Esperando liberar... tentativa {1} de 8", code, n)
                            if (n == 1) reportPlayback(e, "limite-de-telas-inicio")
                            scope.launch {
                                delay(if (n == 1) 1_500L else if (n == 2) 4_000L else 8_000L)
                                if (session.limitTries == n && error == null && !exo.isPlaying) exo.prepare()
                            }
                            return
                        }
                        val base = describeError(e)
                        error = base
                        reportPlayback(e, "limite-de-telas-esgotou")
                        scope.launch {
                            val st = try { req.live?.account?.invoke() } catch (x: kotlinx.coroutines.CancellationException) { throw x } catch (x: Exception) { null }
                            if (st != null && error == base) error = base + "\n" + st
                        }
                        return
                    }
                    // o provedor manda cada pedido para um servidor diferente, e às vezes para um que não existe: pedir de novo
                    // costuma cair num bom. Com uma fonte só insiste mais; com outras, troca logo
                    if (session.retries < (if (e.errorCode in 2000..2004 && (channel?.sources?.size ?: 0) < 2) 5 else 2)) {
                        session.retries++
                        val wait = 700L * session.retries * session.retries
                        buffering = true
                        error = null
                        scope.launch {
                            delay(wait)
                            exo.prepare()
                        }
                        return
                    }
                    reportPlayback(e, "fonte-falhou")
                    if (failover(tr("A fonte falhou."), 1)) return
                }
                if (!isLive && retryVod(e, httpCodeOf(e))) return
                error = describeError(e)
                reportPlayback(e, "erro-final")
            }
        }
        exo.addListener(listener)
        // modo jogo pesado demais para este aparelho (perdendo quadros): desliga sozinho e avisa
        val frames = object : androidx.media3.exoplayer.analytics.AnalyticsListener {
            override fun onDroppedVideoFrames(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, droppedFrames: Int, elapsedMs: Long) {
                if (!vivid || elapsedMs <= 0L) return
                val perSec = droppedFrames * 1000f / elapsedMs
                if (perSec >= 2f) {
                    setVivid(false)
                    note = tr("O modo jogo deixou o vídeo pesado neste aparelho e foi desligado.")
                }
            }
        }
        exo.addAnalyticsListener(frames)
        onDispose {
            exo.removeListener(listener)
            exo.removeAnalyticsListener(frames)
            try {
                if (isLive) {
                    if (!testing) recordSession(0)
                } else {
                    val d = exo.duration
                    if (d != C.TIME_UNSET && d > 0L) req.onProgress?.invoke(exo.currentPosition, d)
                }
            } catch (e: Exception) {
                // sem importância: só deixa de guardar a nota/posição desta vez
            }
            exo.release()
        }
    }

    // som do modo jogo (voz clara + volume parelho): liga junto com o modo jogo e acompanha a troca de player/sessão de áudio
    DisposableEffect(exo, vivid) {
        val fx = GameAudio()
        if (vivid) fx.attach(exo.audioSessionId)
        val l = object : Player.Listener {
            override fun onAudioSessionIdChanged(audioSessionId: Int) {
                if (vivid) fx.attach(audioSessionId)
            }
        }
        exo.addListener(l)
        onDispose {
            exo.removeListener(l)
            fx.release()
        }
    }

    // player novo (troca do modo jogo): retoma de onde estava
    LaunchedEffect(exo) {
        val r = resume ?: return@LaunchedEffect
        resume = null
        exo.trackSelectionParameters = r.params
        if (r.live) exo.setMediaItem(r.item) else exo.setMediaItem(r.item, r.pos)
        exo.prepare()
        exo.playWhenReady = true
    }

    // vigia do modo jogo: se 10 s depois de ligar/desligar o vídeo ainda não voltou a tocar, desliga o efeito e reabre a fonte
    LaunchedEffect(vividWatch) {
        if (vividWatch == 0) return@LaunchedEffect
        delay(10_000)
        if (exo.playbackState != Player.STATE_READY && error == null && !testing) {
            if (vivid) vividFallback() else {
                val c = current
                if (c != null) playSource(c, null) else {
                    exo.prepare()
                    exo.playWhenReady = true
                }
            }
        }
    }

    LaunchedEffect(req) {
        error = null
        if (isLive && channel != null) {
            val order = user.rank(channel)
            ranked = order
            val pin = user.pinnedSource(channel.key)
            // fixada > a melhor pela prioridade escolhida (estabilidade ou qualidade). A última que tocou só vale
            // se estiver entre as 2 melhores dessa ordem: assim a preferência dos Ajustes manda de verdade.
            val start = order.firstOrNull { it.id == pin }
                ?: order.take(2).firstOrNull { it.id == user.lastOkSource(channel.key) }
                ?: order.firstOrNull()
            if (start == null) {
                error = tr("Este canal não tem fontes disponíveis.")
            } else if (req.catchupStartMs > 0L) {
                // rever um jogo: já abre voltando para o horário dele (se a fonte não guardar o passado, tenta outra)
                val arch = order.firstOrNull { it.id == start.id && it.arch > 0 } ?: order.firstOrNull { it.arch > 0 }
                tsTried.clear()
                if (arch != null) tsTried.add(arch.id)
                current = arch ?: start
                if (arch == null || !playTimeshift(req.catchupStartMs, arch)) {
                    session.tried.clear()
                    session.tried.add(start.id)
                    playSource(start, tr("Este canal não guarda a programação passada: abrindo ao vivo."))
                }
            } else {
                session.tried.clear()
                session.tried.add(start.id)
                playSource(start, null)
            }
        } else {
            val item = MediaItem.fromUri(req.url)
            if (req.startMs > 0L) {
                exo.setMediaItem(item, maxOf(0L, req.startMs - 3_000L))
            } else {
                exo.setMediaItem(item)
            }
            exo.prepare()
            exo.playWhenReady = true
        }
    }

    // a cada meio segundo: posição, medição de travadas e (ao vivo) decisão de trocar de fonte
    LaunchedEffect(exo) {
        var progressTick = 0
        while (true) {
            position = exo.currentPosition
            val d = exo.duration
            duration = if (d == C.TIME_UNSET) 0L else d

            if (isLive && !testing && error == null && session.sourceId != null && tsStart == 0L) {
                val now = SystemClock.elapsedRealtime()
                val stalledNow = session.ready && exo.playWhenReady && exo.playbackState == Player.STATE_BUFFERING
                if (stalledNow) {
                    if (!session.inStall) {
                        session.inStall = true
                        session.stalls++
                        session.stallTimes.add(now)
                    }
                    session.stalledMs += 500L
                    session.curStallMs += 500L
                } else {
                    session.inStall = false
                    session.curStallMs = 0L
                    if (exo.isPlaying) session.watchedMs += 500L
                }
                val recent = session.stallTimes.count { now - it < 60_000L }
                val canSwitch = now - session.lastSwitchAt > 20_000L && autoSwitch
                if (canSwitch) {
                    if (!session.ready && now - session.startedAt > 14_000L) {
                        if (!failover(tr("A fonte demorou demais para abrir."), 2)) session.startedAt = now
                    } else if (session.curStallMs > 8_000L) {
                        if (!failover(tr("A fonte travou."), 2)) session.curStallMs = 0L
                    } else if (recent >= 3) {
                        session.stallTimes.clear()
                        failover(tr("A fonte estava oscilando."), 2)
                    }
                }
            } else if (!isLive) {
                progressTick++
                if (progressTick >= 20) {
                    progressTick = 0
                    if (exo.isPlaying && d != C.TIME_UNSET && d > 0L) req.onProgress?.invoke(exo.currentPosition, d)
                }
            }

            // some a mensagem de troca depois de um tempo
            delay(500)
        }
    }

    LaunchedEffect(note) {
        if (note != null) {
            delay(7_000)
            note = null
        }
    }

    // esconde os controles depois de alguns segundos sem mexer
    LaunchedEffect(controls, touch, panel) {
        if (controls && panel == null) {
            delay(5000)
            controls = false
        }
    }

    // mantém o foco no lugar certo: painel > botões > tela inteira
    LaunchedEffect(controls, panel) {
        try {
            if (panel != null) {
                delay(50)
                panelFocus.requestFocus()
            } else if (controls) {
                delay(50)
                if (!isLive) barFocus.requestFocus() else playFocus.requestFocus()
            } else {
                rootFocus.requestFocus()
            }
        } catch (e: Exception) {
            // o elemento ainda não estava na tela; o próximo botão do controle resolve
        }
    }

    // a barra de ajuste some sozinha 7 s depois de parar de mexer (parada numa fala marcada, espera)
    LaunchedEffect(adjust, touch, adjPin) {
        if (adjust && adjPin == null) {
            delay(7000)
            adjust = false
        }
    }
    LaunchedEffect(adjust) {
        if (adjust) {
            controls = false
            panel = null
            try {
                delay(50)
                rootFocus.requestFocus()
            } catch (e: Exception) {
            }
        }
    }

    fun goBack() {
        when {
            testing -> cancelTest()
            adjust && adjPin != null -> adjPin = null
            adjust -> adjust = false
            panel != null -> panel = null
            else -> onExit()
        }
    }
    BackHandler { goBack() }
    // com o foco num botão, o Compose gasta o Voltar só para tirar o foco dele: aqui ele vale sempre no primeiro toque
    val backDown = remember { booleanArrayOf(false) }

    // avanço acelerado: cada toque seguido no mesmo sentido pula mais (10 s, 30 s, 2 min, 10 min, 15 min)
    var seekStreak by remember { mutableIntStateOf(0) }
    var seekDir by remember { mutableIntStateOf(0) }
    var seekAt by remember { mutableLongStateOf(0L) }
    var seekHint by remember { mutableStateOf("") }
    var barFocused by remember { mutableStateOf(false) }

    fun seekBy(ms: Long) {
        if (!isLive && exo.isCurrentMediaItemSeekable) {
            var target = exo.currentPosition + ms
            if (target < 0L) target = 0L
            val d = exo.duration
            if (d != C.TIME_UNSET && target > d) target = d
            exo.seekTo(target)
        }
        controls = true
        touch++
    }

    var subLang by remember(req) { mutableStateOf<String?>(null) }
    var subResults by remember(req) { mutableStateOf<List<SubResult>?>(null) }
    var subMsg by remember(req) { mutableStateOf<String?>(null) }
    val subScope = rememberCoroutineScope()
    var subHash by remember(req) { mutableStateOf<String?>(null) }
    var subGood by remember(req) { mutableStateOf<Set<Long>>(emptySet()) }
    // legenda baixada: o app mesmo desenha as falas por cima do vídeo (mudar o atraso é instantâneo, sem recarregar
    // o vídeo, e nenhuma legenda embutida ou cópia antiga guardada atrapalha)
    var ovCues by remember(req) { mutableStateOf<List<Subs.Cue>?>(null) }
    var ovShift by remember(req) { mutableStateOf(0L) }
    var ovPos by remember(req) { mutableStateOf(0L) }
    // legenda baixada esperando a pergunta "sincronizar com as falas?"
    var subAsk by remember(req) { mutableStateOf<java.io.File?>(null) }
    var subPicked by remember(req) { mutableStateOf<SubResult?>(null) }
    var syncReported by remember(req) { mutableStateOf(false) }
    var syncFalas by remember(req) { mutableStateOf(0) }
    var identified by remember(req) { mutableStateOf(0) }
    var identifiedSeason by remember(req) { mutableStateOf(0) }
    // legenda embutida do vídeo usada só como referência de tempo (fica escondida)
    var refText by remember(req) { mutableStateOf(false) }
    // sincronia pelo som: null = parada; "ouvindo", "ok", "falhou", "semsom"
    var syncState by remember(req) { mutableStateOf<String?>(null) }
    var syncJob by remember(req) { mutableStateOf<Job?>(null) }
    DisposableEffect(req) {
        AudioListen.reset(listen = !isLive)
        onDispose { AudioListen.release() }
    }
    LaunchedEffect(panel) { if (panel != "subsearch") subAsk = null }
    // avisos da sincronia somem sozinhos (o "ouvindo" fica até terminar)
    LaunchedEffect(syncState) {
        if (syncState == "ok" || syncState == "achou") {
            val st = syncState
            delay(if (st == "achou") 15_000 else 6_000)
            if (syncState == st) syncState = "ativo"
        } else if (syncState == "falhou" || syncState == "semsom") {
            delay(10_000)
            if (syncState == "falhou" || syncState == "semsom") syncState = null
        }
    }
    LaunchedEffect(exo) {
        while (true) {
            val p = exo.currentPosition
            AudioListen.update(p)
            if (refText) AudioListen.textTick(p, exo.isPlaying, exo.currentCues.cues.isNotEmpty())
            ovPos = p
            delay(100)
        }
    }

    fun stopOverlay(revertPcm: Boolean = true) {
        syncJob?.cancel()
        syncJob = null
        AudioListen.stopVoice()
        syncState = null
        ovCues = null
        ovShift = 0L
        adjust = false
        adjPin = null
        if (refText) {
            refText = false
            exoNow.trackSelectionParameters = exoNow.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .build()
        }
        if (revertPcm && forcePcm) {
            forcePcm = false
            swapPlayer()
        }
    }

    /** Liga a legenda baixada (desenhada pelo app) e desliga as do vídeo. */
    fun startOverlay(file: java.io.File) {
        stopOverlay(revertPcm = false)
        syncReported = false
        ovCues = Subs.parse(file)
        // se o vídeo tem legenda embutida (já no tempo do áudio), ela fica ligada e escondida: serve de régua para a baixada
        val ref = pickRefTrack(exoNow.currentTracks)
        if (ref != null) {
            exoNow.trackSelectionParameters = exoNow.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                .setOverrideForType(TrackSelectionOverride(ref.first.mediaTrackGroup, ref.second))
                .build()
            refText = true
        } else {
            exoNow.trackSelectionParameters = exoNow.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .build()
        }
    }

    /**
     * Ouve o som do vídeo e encaixa a legenda nas falas; depois segue conferindo (vídeo com cortes muda o atraso).
     * Se o som não passa pelo app (Dolby indo direto para a TV/soundbar), reabre o vídeo no mesmo ponto com o som
     * decodificado pelo aparelho; se o aparelho não souber decodificar esse som, volta ao normal e avisa.
     */
    /** Manda ao suporte um relatório técnico de por que a sincronia não deu (só dados técnicos, uma vez por tentativa). */
    fun reportSync(reason: String, cues: List<Subs.Cue>, elapsedMs: Long, extra: String = "") {
        if (syncReported) return
        syncReported = true
        val q = req.subQuery
        val pk = subPicked
        val tx = StringBuilder()
        tx.append("SINCRONIA DE LEGENDA FALHOU: ").append(reason).append('\n')
        tx.append("titulo=").append(q?.name ?: "?").append(" T").append(q?.season ?: 0).append("E").append(q?.episode ?: 0).append(" | nome-do-episodio-na-lista='").append((q?.epTitle ?: "").take(80)).append("'\n")
        tx.append("legenda: id=").append(pk?.fileId ?: 0).append(" lang=").append(pk?.lang ?: "?").append(" '").append((pk?.release ?: "").take(60)).append("' feita-para=").append(pk?.what ?: "?").append(" exata=").append(pk?.exact ?: false).append('\n')
        tx.append("legenda: falas=").append(cues.size).append(" ultima=").append((cues.lastOrNull()?.end ?: 0L) / 1000).append("s\n")
        tx.append("video: duracao=").append(exoNow.duration / 1000).append("s pos=").append(exoNow.currentPosition / 1000).append("s\n")
        tx.append("som: ").append(AudioListen.format()).append(" ouvido=").append(AudioListen.heardSecs()).append("s pcm-forcado=").append(forcePcm).append(" tentou=").append(elapsedMs / 1000).append("s\n")
        subScope.launch {
            val diag = StringBuilder()
            AudioListen.newSubtitle()
            try {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                    AudioListen.decide(cues.map { Pair(it.start, it.end) }, false, diag)
                }
            } catch (e: Exception) {
                diag.append("erro:").append(e.javaClass.simpleName)
            }
            tx.append("analise: ").append(diag)
            if (refText) {
                val d2 = StringBuilder()
                try {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { AudioListen.decideText(cues.map { Pair(it.start, it.end) }, false, d2) }
                } catch (e: Exception) {
                    d2.append("erro:").append(e.javaClass.simpleName)
                }
                tx.append("\nanalise-legenda-embutida: ").append(d2)
            }
            if (extra.isNotEmpty()) tx.append('\n').append(extra)
            val ok = Reports.add(context, "legenda|" + req.title + "|" + (pk?.fileId ?: 0), tx.toString())
            if (ok) note = tr("Relatório enviado ao suporte.")
        }
    }

    /**
     * O som ouvido não bateu com a legenda deste episódio: confere se o vídeo é outro episódio (mesma temporada ou temporadas vizinhas)
     * (rótulo errado na lista). Usa o som já ouvido contra as legendas dos outros episódios (no máximo 6 downloads).
     * Se um deles encaixa com certeza, troca a legenda e devolve o texto para o relatório; senão devolve o que testou.
     */
    suspend fun identifyOther(): String {
        val q = req.subQuery ?: return "sem titulo"
        if (q.season <= 0) return "nao e serie"
        val lang = subLang ?: "en"
        // mais provável primeiro: mesmo episódio na temporada seguinte/anterior (lista que troca de temporada), depois vizinhos
        val order = ArrayList<Pair<Int, Int>>()
        fun cand(s: Int, e: Int) {
            if (s >= 1 && e >= 1 && !(s == q.season && e == q.episode) && !order.contains(Pair(s, e))) order.add(Pair(s, e))
        }
        cand(q.season + 1, q.episode)
        cand(q.season - 1, q.episode)
        cand(q.season, q.episode + 1)
        cand(q.season, q.episode - 1)
        cand(q.season + 1, q.episode + 1)
        cand(q.season + 1, q.episode - 1)
        cand(q.season, q.episode + 2)
        cand(q.season, q.episode - 2)
        val tested = ArrayList<String>()
        var downloads = 0
        for ((sn, ep) in order) {
            if (downloads >= 6) break
            val sq = SubQuery(q.name, q.year, sn, ep)
            val r = try {
                Subs.search(sq, lang, null).firstOrNull { !it.release.contains("forced", true) }
                    ?: (if (lang != "en") Subs.search(sq, "en", null).firstOrNull { !it.release.contains("forced", true) } else null)
            } catch (e: Exception) {
                null
            } ?: continue
            val f = try {
                Subs.download(context, r)
            } catch (e: Exception) {
                tested.add("T${sn}E$ep:erro-download")
                break
            }
            downloads++
            val cs = Subs.parse(f)
            AudioListen.newSubtitle()
            val off = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { (if (refText) AudioListen.decideText(cs.map { Pair(it.start, it.end) }) else null) ?: AudioListen.decide(cs.map { Pair(it.start, it.end) }) }
            if (off != null) {
                subPicked = r
                ovCues = cs
                ovShift = off
                identified = ep
                identifiedSeason = sn
                return "IDENTIFICOU: o video parece ser T" + sn + "E" + ep + " (atraso " + off + " ms, legenda id=" + r.fileId + ")"
            }
            tested.add("T${sn}E$ep:nao")
        }
        return "testou outros episodios sem encaixe: " + tested.joinToString(" ")
    }

    fun seenSecs(): Int = maxOf(AudioListen.heardSecs(), if (refText) AudioListen.textSecs() else 0)

    fun startSync() {
        val cues = ovCues ?: return
        val spans = cues.map { Pair(it.start, it.end) }
        AudioListen.newSubtitle()
        AudioListen.startVoice(context)
        syncState = "ouvindo"
        exoNow.play()
        syncJob = subScope.launch {
            var t0 = System.currentTimeMillis()
            var locked = false
            var triedPcm = forcePcm
            var gaveUp = false
            while (true) {
                delay(if (locked || gaveUp) 30_000L else 5_000L)
                val p = exoNow
                if (!p.isPlaying) {
                    t0 += if (locked || gaveUp) 30_000L else 5_000L // pausado não conta tempo
                    continue
                }
                val elapsed = System.currentTimeMillis() - t0
                val silentFor = android.os.SystemClock.elapsedRealtime() - AudioListen.lastHeardAt()
                if (!locked && !gaveUp && !refText && elapsed > 12_000L && silentFor > 10_000L) {
                    if (!triedPcm) {
                        triedPcm = true
                        forcePcm = true
                        swapPlayer()
                        t0 = System.currentTimeMillis()
                        continue
                    }
                    // nem decodificando no aparelho o som chega: desfaz e avisa
                    if (forcePcm) {
                        forcePcm = false
                        swapPlayer()
                    }
                    syncState = "semsom"
                    reportSync("sem som chegando ao app", cues, elapsed)
                    return@launch
                }
                // som decodificado à força: se o aparelho não tocar esse áudio, volta ao normal
                if (forcePcm && elapsed > 6_000L) {
                    val audioOk = p.currentTracks.groups.any { it.type == C.TRACK_TYPE_AUDIO && it.isSelected }
                    if (!audioOk) {
                        forcePcm = false
                        swapPlayer()
                        syncState = "semsom"
                        reportSync("aparelho nao toca o som decodificado", cues, elapsed)
                        return@launch
                    }
                }
                if (!locked) syncFalas = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { maxOf(AudioListen.bursts(), if (refText) AudioListen.textCues() else 0) }
                val curSpans = if (locked) (ovCues ?: cues).map { Pair(it.start, it.end) } else spans
                val off = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                    (if (refText && !locked) AudioListen.decideTextFast(curSpans) else null)
                        ?: (if (refText) AudioListen.decideText(curSpans, recentOnly = locked) else null)
                        ?: AudioListen.decide(curSpans, recentOnly = locked)
                }
                if (off != null) {
                    if (!locked) {
                        ovShift = off
                        locked = true
                        gaveUp = false
                        syncState = "ok"
                        if (adjPin == null) adjust = false
                    } else if (Math.abs(off - ovShift) > 700L) {
                        ovShift = off // corte no vídeo: os dois pedaços mais recentes concordam num atraso novo
                    }
                } else if (!locked && !gaveUp && (elapsed > 420_000L || (seenSecs() >= 210 && syncFalas >= 20) || seenSecs() >= 300)) {
                    // poucas falas ouvidas (abertura só com música/narração) não é prova: segue ouvindo até 8 min de som
                    val why = "sem encaixe claro (ouvido " + AudioListen.heardSecs() + " s, " + syncFalas + " falas, legenda-embutida=" + refText + " " + AudioListen.textSecs() + " s)"
                    syncState = "conferindo"
                    val res = identifyOther()
                    if (identified > 0) {
                        syncState = "achou"
                        locked = true
                        reportSync(why, cues, elapsed, res)
                        continue
                    }
                    syncState = "falhou"
                    reportSync(why, cues, elapsed, res)
                    if (forcePcm) {
                        forcePcm = false
                        swapPlayer()
                    }
                    // não larga: continua ouvindo em silêncio e, se mais adiante (cenas com mais fala) o som encaixar, ajusta sozinho
                    gaveUp = true
                    // abre o ajuste à mão sem esperar mais (se mais adiante o som encaixar, ele fecha e ajusta sozinho)
                    if (panel == null) adjust = true
                }
            }
        }
    }

    fun accelSeek(dir: Int) {
        val now = System.currentTimeMillis()
        // segurando o botão a TV repete muito rápido: no máximo um pulo a cada 0,35 s
        if (dir == seekDir && now - seekAt < 350L) return
        seekStreak = if (dir == seekDir && now - seekAt < 1_600L) seekStreak + 1 else 0
        seekDir = dir
        seekAt = now
        // sobe devagar: 4 toques de 10 s, 4 de 30 s, 4 de 1 min, 4 de 2 min, depois 5 min e 10 min
        val steps = longArrayOf(10_000L, 30_000L, 60_000L, 120_000L, 300_000L, 600_000L)
        val step = steps[(seekStreak / 4).coerceIn(0, steps.size - 1)]
        seekBy(dir * step)
        val label = if (step >= 60_000L) tr("{0} min", step / 60_000L) else tr("{0} s", step / 1000L)
        seekHint = (if (dir > 0) "⏩ +" else "⏪ -") + label
    }

    fun togglePlay() {
        if (exo.isPlaying) exo.pause() else exo.play()
        touch++
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .onPreviewKeyEvent { ev ->
                if (ev.key == Key.Back) {
                    if (ev.type == KeyEventType.KeyDown) {
                        backDown[0] = true
                    } else if (ev.type == KeyEventType.KeyUp && backDown[0]) {
                        backDown[0] = false
                        goBack()
                    }
                    return@onPreviewKeyEvent true
                }
                if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                touch++
                val adjOn = adjust && ovCues != null && panel == null
                when {
                    adjOn && (ev.key == Key.DirectionLeft || ev.key == Key.DirectionRight) -> {
                        // quem ajusta à mão assume o controle: a sincronia automática para
                        syncJob?.cancel()
                        syncJob = null
                        syncState = null
                        adjPin = null
                        ovShift += if (ev.key == Key.DirectionRight) adjStep else -adjStep
                        true
                    }
                    adjOn && (ev.key == Key.DirectionUp || ev.key == Key.DirectionDown) -> {
                        val steps = longArrayOf(100L, 500L, 5_000L)
                        val i = steps.indexOf(adjStep).coerceAtLeast(0)
                        adjStep = steps[(if (ev.key == Key.DirectionUp) i + 1 else i - 1).coerceIn(0, steps.size - 1)]
                        true
                    }
                    adjOn && (ev.key == Key.DirectionCenter || ev.key == Key.Enter || ev.key == Key.NumPadEnter) -> {
                        val pin = adjPin
                        val oc2 = ovCues
                        if (pin == null) {
                            // 1º OK: guarda a fala que está na legenda agora (ela fica parada na tela)
                            adjPin = if (oc2 != null) Subs.cueNear(oc2, ovPos - ovShift) else null
                        } else {
                            // 2º OK: é o instante em que a fala foi dita (desconta ~0,4 s do reflexo)
                            syncJob?.cancel()
                            syncJob = null
                            syncState = null
                            ovShift = ovPos - 400L - pin.start
                            adjPin = null
                        }
                        true
                    }
                    else -> when (ev.key) {
                    Key.MediaPlayPause -> {
                        togglePlay()
                        true
                    }
                    Key.MediaPlay -> {
                        exo.play()
                        true
                    }
                    Key.MediaPause -> {
                        exo.pause()
                        true
                    }
                    Key.MediaFastForward -> {
                        seekBy(30_000)
                        true
                    }
                    Key.MediaRewind -> {
                        seekBy(-30_000)
                        true
                    }
                    Key.Menu -> {
                        if (isLive) {
                            panel = "sources"
                            controls = true
                        }
                        true
                    }
                    else -> {
                        if (controls || panel != null) {
                            false
                        } else {
                            when (ev.key) {
                                Key.DirectionLeft -> {
                                    if (isLive) false else {
                                        accelSeek(-1)
                                        controls = true
                                        true
                                    }
                                }
                                Key.DirectionRight -> {
                                    if (isLive) false else {
                                        accelSeek(1)
                                        controls = true
                                        true
                                    }
                                }
                                Key.DirectionCenter, Key.Enter, Key.NumPadEnter, Key.DirectionUp, Key.DirectionDown -> {
                                    controls = true
                                    true
                                }
                                else -> false
                            }
                        }
                    }
                    }
                }
            }
            .focusRequester(rootFocus)
            .focusable(),
    ) {
        androidx.compose.runtime.key(exoGen) {
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    useController = false
                    player = exo
                    isFocusable = false
                    isFocusableInTouchMode = false
                    descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                    resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                    keepScreenOn = true
                    surface = videoSurfaceView as? android.view.SurfaceView
                }
            },
            update = { view ->
                view.resizeMode = if (zoom) AspectRatioFrameLayout.RESIZE_MODE_ZOOM else AspectRatioFrameLayout.RESIZE_MODE_FIT
                view.subtitleView?.visibility = if (ovCues != null) android.view.View.GONE else android.view.View.VISIBLE
            },
            modifier = Modifier.fillMaxSize(),
        )
        }

        // legenda baixada, desenhada pelo app
        val oc = ovCues
        if (oc != null) {
            val pinned = adjPin
            val line = if (adjust && pinned != null) pinned.text else Subs.lineAt(oc, ovPos - ovShift)
            if (line != null) {
                Text(
                    text = line,
                    color = Color.White,
                    fontSize = 26.sp,
                    lineHeight = 32.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(start = 80.dp, end = 80.dp, bottom = 56.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(Color(0xA0000000))
                        .then(if (adjust && pinned != null) Modifier.border(2.dp, Accent, RoundedCornerShape(6.dp)) else Modifier)
                        .padding(horizontal = 14.dp, vertical = 6.dp),
                )
            }
        }
        if (adjust && oc != null) {
            val pinned = adjPin
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 24.dp, start = 80.dp, end = 80.dp)
                    .widthIn(max = 820.dp)
                    .clip(RoundedCornerShape(20.dp))
                    .background(glass(0.95f))
                    .padding(horizontal = 28.dp, vertical = 14.dp),
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
                    Text(tr("◀ Adiantar a legenda"), color = Muted, fontSize = 15.5.sp, modifier = Modifier.weight(1f))
                    Text(
                        String.format(Locale.getDefault(), "%+.1f s", ovShift / 1000.0),
                        color = Accent, fontSize = 40.sp, fontWeight = FontWeight.ExtraBold,
                    )
                    Text(tr("Atrasar a legenda ▶"), color = Muted, fontSize = 15.5.sp, textAlign = TextAlign.End, modifier = Modifier.weight(1f))
                }
                androidx.compose.foundation.Canvas(Modifier.fillMaxWidth().height(34.dp)) {
                    val w = size.width
                    val mid = size.height * 0.62f
                    drawLine(Color(0xFF39404F), Offset(0f, mid), Offset(w, mid), strokeWidth = 2f)
                    for (i in 0..20) {
                        val x = w * i / 20f
                        val big = i % 5 == 0
                        drawLine(if (big) Color(0xFFB9BECB) else Color(0xFF6C7484), Offset(x, mid - (if (big) 10f else 6f)), Offset(x, mid + (if (big) 10f else 6f)), strokeWidth = if (big) 3f else 2f)
                    }
                    // a régua mostra de -60 s a +60 s; fora disso o marcador fica na ponta
                    val f = (ovShift / 60_000f).coerceIn(-1f, 1f)
                    val x = w / 2f + f * w / 2f
                    drawLine(Accent, Offset(x, 2f), Offset(x, size.height), strokeWidth = 4f)
                }
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    for ((st, label) in listOf(100L to tr("Fino · 0,1 s"), 500L to tr("Normal · 0,5 s"), 5_000L to tr("Grande · 5 s"))) {
                        Text(
                            label,
                            color = if (adjStep == st) Color(0xFF16203A) else Muted,
                            fontWeight = if (adjStep == st) FontWeight.SemiBold else FontWeight.Normal,
                            fontSize = 14.5.sp,
                            modifier = Modifier.clip(RoundedCornerShape(50)).background(if (adjStep == st) Color(0xFFE8EEFC) else PanelAlt).padding(horizontal = 12.dp, vertical = 5.dp),
                        )
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    if (pinned == null) tr("▲ ▼ troca o passo · ◀ ▶ move · OK marca a fala que está na legenda · Voltar fecha")
                    else tr("Fala marcada. Quando ouvir essa fala no vídeo, aperte OK. Se ela já passou, use ◀ ▶."),
                    color = TextMain, fontSize = 14.5.sp, textAlign = TextAlign.Center,
                )
            }
        }
        val ss = syncState
        if (ss != null && ss != "ativo" && !adjust) {
            Text(
                text = when (ss) {
                    "ouvindo" -> tr("🎧 Sincronizando a legenda com o áudio do vídeo... {0} de {1} falas ouvidas", minOf(syncFalas, 20), 20)
                    "ok" -> tr("✓ Legenda sincronizada com o áudio")
                    "conferindo" -> tr("Não bateu com este episódio. Conferindo se o vídeo é de outro episódio ou temporada...")
                    "achou" -> tr("Este vídeo parece ser o T{0} E{1}, não o T{2} E{3}. Legenda trocada e sincronizada. Se não estiver certo, escolha outra.", identifiedSeason, identified, req.subQuery?.season ?: 0, req.subQuery?.episode ?: 0)
                    "semsom" -> tr("Não dá para sincronizar: o som deste vídeo vai direto para a TV ou soundbar. Legenda sem ajuste.")
                    else -> tr("Não consegui sincronizar com certeza. Legenda sem ajuste. Dá para ajustar à mão em Legendas > Ajustar o tempo.")
                },
                color = Color.White,
                fontSize = 16.sp,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(24.dp)
                    .widthIn(max = 460.dp)
                    .clip(RoundedCornerShape(20.dp))
                    .background(if (ss == "ouvindo" || ss == "ok" || ss == "conferindo" || ss == "achou") glass(0.92f) else Color(0xE63A1218))
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }

        if (buffering && error == null && !testing) {
            CircularProgressIndicator(color = Accent, modifier = Modifier.align(Alignment.Center))
        }

        val err = error
        if (err != null) {
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .clip(RoundedCornerShape(12.dp))
                    .background(glass(0.92f))
                    .padding(28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(tr("Não foi possível reproduzir"), color = ErrorColor, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(8.dp))
                Text(err, color = TextMain, fontSize = 15.5.sp, textAlign = TextAlign.Center)
                Spacer(Modifier.height(12.dp))
                Text(
                    text = if (isLive) tr("Abra \"Fontes\" para escolher outra, ou aperte Voltar para sair.") else tr("Aperte Voltar para sair."),
                    color = Muted,
                    fontSize = 14.5.sp,
                )
            }
        }

        if (testing) {
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .clip(RoundedCornerShape(12.dp))
                    .background(glass(0.92f))
                    .padding(horizontal = 28.dp, vertical = 18.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(tr("Testando as fontes de ") + req.title, color = TextMain, fontSize = 16.5.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(4.dp))
                Text(tr("O vídeo fica parado enquanto medimos. Voltar cancela."), color = Muted, fontSize = 13.5.sp)
            }
        }

        // aviso rápido de troca automática de fonte
        val n = note
        if (n != null && error == null) {
            Text(
                text = n,
                color = Color.Black,
                fontSize = 15.5.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 26.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(Warn)
                    .padding(horizontal = 18.dp, vertical = 8.dp),
            )
        }

        if (controls || err != null) {
            Column(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .fillMaxWidth()
                    .background(Brush.verticalGradient(listOf(glass(0.82f), Color.Transparent)))
                    .padding(horizontal = 32.dp, vertical = 20.dp),
            ) {
                Text(req.title, color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val cur = current
                if (isLive && cur != null) {
                    Spacer(Modifier.height(2.dp))
                    val rel = user.reliability(cur.id)
                    Text(
                        text = tr("Fonte: ") + cur.label + "  ·  " + statusLabel(rel) + (if (pinnedId == cur.id) tr("  ·  fixada") else tr("  ·  automática")),
                        color = statusColor(rel),
                        fontSize = 14.5.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                if (tsStart > 0L) {
                    Text(
                        text = tr("⏪ Reprise · ") + SportsTime.clock(tsStart + position, java.util.TimeZone.getDefault()),
                        color = Warn,
                        fontSize = 14.5.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
                Spacer(Modifier.height(4.dp))
                Text(trackSummary(tracks), color = Color(0xFFC9C9D8), fontSize = 13.5.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }

        if (controls) {
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .background(Brush.verticalGradient(listOf(Color.Transparent, glass(0.88f))))
                    .padding(horizontal = 32.dp, vertical = 20.dp),
            ) {
                if (isLive) {
                    ProgressRow(position, duration, true)
                } else {
                    // a "linha" do filme: com ela selecionada, ◀ ▶ andam (segurar ou apertar seguido acelera)
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (barFocused) Color(0x33FFFFFF) else Color.Transparent)
                            .border(if (barFocused) 1.dp else 0.dp, if (barFocused) Accent else Color.Transparent, RoundedCornerShape(8.dp))
                            .padding(horizontal = 8.dp, vertical = 8.dp)
                            .onFocusChanged { barFocused = it.isFocused }
                            .focusRequester(barFocus)
                            .onPreviewKeyEvent { ev ->
                                if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                when (ev.key) {
                                    Key.DirectionLeft -> {
                                        touch++
                                        accelSeek(-1)
                                        true
                                    }
                                    Key.DirectionRight -> {
                                        touch++
                                        accelSeek(1)
                                        true
                                    }
                                    Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> {
                                        togglePlay()
                                        true
                                    }
                                    else -> false
                                }
                            }
                            .focusable(),
                    ) {
                        Column {
                            ProgressRow(position, duration, false)
                            val hint = if (seekHint.isNotEmpty() && System.currentTimeMillis() - seekAt < 2_000L) seekHint else ""
                            Text(
                                if (barFocused) (if (hint.isNotEmpty()) hint + "   ·   " else "") + tr("◀ ▶ para andar (aperte seguido para pular mais)   ·   OK pausa")
                                else tr("Suba para a linha do tempo para avançar ou voltar"),
                                color = if (hint.isNotEmpty()) Accent else Color(0xFFC9C9D8),
                                fontSize = 13.5.sp,
                                modifier = Modifier.padding(top = 4.dp),
                            )
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
                if (isLive && channel != null && liveInfo?.timeshift != null && channel.sources.any { it.arch > 0 }) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(bottom = 10.dp),
                    ) {
                        TvButton(text = tr("⏪ 10 min")) { touch++; shift(-10) }
                        TvButton(text = tr("⏪ 2 min")) { touch++; shift(-2) }
                        if (tsStart > 0L) {
                            TvButton(text = tr("2 min ⏩")) { touch++; shift(2) }
                            TvButton(text = tr("10 min ⏩")) { touch++; shift(10) }
                            TvButton(text = tr("AO VIVO"), primary = true) {
                                touch++
                                val c = current ?: ranked.firstOrNull()
                                if (c != null) playSource(c, tr("Ao vivo."))
                            }
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    TvButton(text = if (isPlaying) tr("Pausar") else tr("Reproduzir"), focusRequester = playFocus) { togglePlay() }
                    if (isLive) {
                        TvButton(text = tr("Fontes ({0})", channel?.sources?.size ?: 0), primary = true) {
                            touch++
                            panel = "sources"
                        }
                        if (brand != null && brand.variants.size > 1) {
                            val here = brand.variants.firstOrNull { it.channel.key == channel?.key }
                            TvButton(text = tr("Praça: ") + (here?.label ?: "trocar")) {
                                touch++
                                panel = "variants"
                            }
                        }
                        TvButton(text = tr("Áudio")) {
                            touch++
                            panel = "audio"
                        }
                        TvButton(text = if (favorite) tr("✓ Favorito") else tr("Favoritar")) {
                            touch++
                            if (favKey != null) favorite = user.toggleFavChannel(favKey)
                        }
                        if (channel != null) {
                            if (recActive) {
                                TvButton(text = tr("Tela preta")) {
                                    touch++
                                    recordingId(channel.key)?.let(onRecMode)
                                }
                                TvButton(text = if (recAskStop) tr("Confirmar parar") else tr("■ Parar gravação")) {
                                    touch++
                                    if (!recAskStop) {
                                        recAskStop = true
                                    } else {
                                        recAskStop = false
                                        recordingId(channel.key)?.let(onStopRecord)
                                        recActive = false
                                        note = tr("Gravação parada. Ela fica na aba Gravações.")
                                    }
                                }
                            } else {
                                TvButton(text = tr("● Gravar")) {
                                    touch++
                                    panel = "rec"
                                }
                            }
                        }
                    } else {
                        if (nextEp != null) {
                            TvButton(text = tr("Próximo episódio"), primary = true) { nextEp.go() }
                        }
                        if ((req.versions?.invoke()?.size ?: 0) > 1) {
                            TvButton(text = tr("Idioma / versão")) {
                                touch++
                                panel = "versions"
                            }
                        }
                        TvButton(text = tr("Áudio")) {
                            touch++
                            panel = "audio"
                        }
                        TvButton(text = tr("Legendas")) {
                            touch++
                            panel = "text"
                        }
                    }
                    TvButton(text = if (zoom) tr("Tela: preencher") else tr("Tela: ajustar")) {
                        touch++
                        zoom = !zoom
                    }
                    TvButton(text = if (vivid) tr("Modo jogo: ligado") else tr("Modo jogo")) {
                        touch++
                        setVivid(!vivid)
                        note = if (vivid) tr("Modo jogo ligado: cores mais vivas e mais contraste.") else tr("Modo jogo desligado.")
                    }
                }
            }
        }

        val which = panel
        if (which == "sources" && isLive && channel != null) {
            SourcesPanel(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(24.dp)
                    .width(470.dp),
                channelName = channel.name,
                ranked = ranked,
                currentId = current?.id,
                pinnedId = pinnedId,
                testing = testing,
                testingId = testingId,
                results = testResults,
                user = user,
                autoSwitch = autoSwitch,
                stabilityFirst = stabilityFirst,
                firstFocus = panelFocus,
                onAuto = { backToAuto() },
                onBest = { playBest() },
                onPick = { pickSource(it) },
                onTest = { startTest() },
                onToggleAuto = {
                    user.setAutoSwitch(it)
                    autoSwitch = it
                },
                onToggleStability = {
                    user.setStabilityFirst(it)
                    stabilityFirst = it
                    ranked = user.rank(channel)
                },
            )
        } else if (which == "variants" && isLive && brand != null && channel != null) {
            VariantsPanel(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(24.dp)
                    .width(420.dp),
                brand = brand,
                currentKey = channel.key,
                firstFocus = panelFocus,
                onPick = { v ->
                    panel = null
                    if (v.channel.key != channel.key) onVariant(brand, v)
                },
            )
        } else if (which == "rec" && isLive && channel != null) {
            Column(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(24.dp)
                    .width(340.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(glass(0.95f))
                    .padding(14.dp),
            ) {
                Text(tr("Gravar por quanto tempo?"), color = TextMain, fontSize = 19.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(4.dp))
                Text(tr("Usa mais uma conexão da sua lista."), color = Muted, fontSize = 13.5.sp)
                Spacer(Modifier.height(10.dp))
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    val opts = listOf(30 to tr("30 minutos"), 60 to tr("1 hora"), 120 to tr("2 horas"), 180 to tr("3 horas"), 240 to tr("4 horas"))
                    for ((i, o) in opts.withIndex()) {
                        FocusBox(
                            modifier = Modifier.fillMaxWidth(),
                            focusRequester = if (i == 2) panelFocus else null,
                            onClick = {
                                panel = null
                                val c = current ?: ranked.firstOrNull()
                                val u = if (c != null) liveInfo?.urlOf?.invoke(c) ?: "" else ""
                                val msg = onRecord(channel.key, channel.name, u, o.first)
                                if (msg == null) {
                                    recActive = true
                                    note = tr("Gravando por ") + o.second + tr(". Veja na aba Gravações.")
                                } else {
                                    note = msg
                                }
                            },
                        ) { focused ->
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(if (focused) PanelAlt else Panel.copy(alpha = 0.6f))
                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                            ) {
                                Text(o.second, color = TextMain, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                    FocusBox(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            recQ = (recQ + 1) % 3
                            Recorder.setQuality(context, recQ)
                        },
                    ) { focused ->
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(if (focused) PanelAlt else Panel.copy(alpha = 0.6f))
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                        ) {
                            Text(tr("Qualidade: ") + Recorder.qualityLabel(recQ), color = Accent, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                    Text(
                        tr("Média e Baixa só valem para canais com mais de uma versão da imagem."),
                        color = Muted,
                        fontSize = 12.5.sp,
                    )
                }
            }
        } else if (which == "subsearch" && req.subQuery != null) {
            val q = req.subQuery
            LaunchedEffect(subLang, subResults, subAsk) {
                delay(80)
                try {
                    panelFocus.requestFocus()
                } catch (e: Exception) {
                    // ainda montando a lista
                }
            }
            Column(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(24.dp)
                    .width(440.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(glass(0.95f))
                    .padding(14.dp),
            ) {
                Text(if (subLang == null) tr("Buscar legenda: idioma") else tr("Legendas em ") + Subs.langName(subLang ?: ""), color = TextMain, fontSize = 19.sp, fontWeight = FontWeight.Bold)
                Text(q.name + (if (q.season > 0) tr(" · T{0} E{1}", q.season, q.episode) else if (q.year.isNotEmpty()) tr(" ({0})", q.year) else ""), color = Muted, fontSize = 13.5.sp, maxLines = 1)
                Spacer(Modifier.height(8.dp))
                val m = subMsg
                if (m != null) {
                    Text(m, color = Accent, fontSize = 14.5.sp)
                    Spacer(Modifier.height(6.dp))
                }
                LazyColumn(modifier = Modifier.fillMaxHeight(0.7f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    val res = subResults
                    val ask = subAsk
                    if (ask != null) {
                        item {
                            Text(tr("Sincronizar a legenda com as falas do vídeo? O app ouve o som enquanto você assiste e encaixa a legenda sozinho (leva de 1 a 3 minutos)."), color = TextMain, fontSize = 15.5.sp)
                        }
                        item {
                            FocusBox(
                                modifier = Modifier.fillMaxWidth(),
                                focusRequester = panelFocus,
                                onClick = {
                                    subAsk = null
                                    subMsg = null
                                    panel = null
                                    startOverlay(ask)
                                    startSync()
                                },
                            ) { focused ->
                                Box(Modifier.fillMaxWidth().background(if (focused) PanelAlt else Panel).padding(horizontal = 12.dp, vertical = 10.dp)) {
                                    Text(tr("Sim, sincronizar"), color = TextMain, fontSize = 15.5.sp)
                                }
                            }
                        }
                        item {
                            FocusBox(
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    subAsk = null
                                    subMsg = null
                                    panel = null
                                    startOverlay(ask)
                                    note = tr("Legenda em ") + Subs.langName(subLang ?: "") + tr(" ativada.")
                                },
                            ) { focused ->
                                Box(Modifier.fillMaxWidth().background(if (focused) PanelAlt else Panel).padding(horizontal = 12.dp, vertical = 10.dp)) {
                                    Text(tr("Não, usar como baixada"), color = TextMain, fontSize = 15.5.sp)
                                }
                            }
                        }
                    } else if (subLang == null) {
                        itemsIndexed(Subs.LANGS) { idx, l ->
                            FocusBox(
                                modifier = Modifier.fillMaxWidth(),
                                focusRequester = if (idx == 0) panelFocus else null,
                                onClick = {
                                    subLang = l.first
                                    subResults = null
                                    subMsg = tr("Procurando...")
                                    subScope.launch {
                                        try {
                                            if (subHash == null) subHash = Subs.movieHash(req.url) ?: ""
                                            val main = Subs.search(q, l.first, subHash)
                                            // temporada vizinha só quando a certa não tem nada (numeração da lista diferente da do OpenSubtitles)
                                            val alt = ArrayList<SubResult>()
                                            if (main.isEmpty() && q.season > 0) {
                                                for (ds in intArrayOf(-1, 1)) {
                                                    if (q.season + ds < 1) continue
                                                    try {
                                                        alt.addAll(Subs.search(SubQuery(q.name, q.year, q.season + ds, q.episode), l.first, null))
                                                    } catch (e: Exception) {
                                                    }
                                                }
                                            }
                                            val seen = main.map { it.fileId }.toHashSet()
                                            val r = main + alt.filter { seen.add(it.fileId) }
                                            subResults = r
                                            val dur = exo.duration
                                            var done = false
                                            var mismatch = false
                                            if (r.isNotEmpty()) {
                                                subMsg = tr("Conferindo qual legenda combina com este vídeo...")
                                                // referência: a legenda mais usada deste mesmo episódio em outro idioma. Quem manda legenda às
                                                // vezes coloca a de outro episódio; o ritmo das falas denuncia (vale entre idiomas)
                                                var refRes: SubResult? = null
                                                var ref: LongArray? = null
                                                for (rl in listOf("pt-br", "en", "fr", "es").filter { it != l.first }.take(3)) {
                                                    val cand = try {
                                                        Subs.search(q, rl, subHash).firstOrNull()
                                                    } catch (e: Exception) {
                                                        null
                                                    } ?: continue
                                                    val cs = try {
                                                        Subs.cueStarts(Subs.download(context, cand))
                                                    } catch (e: Exception) {
                                                        break
                                                    }
                                                    if (cs.size >= 200) {
                                                        refRes = cand
                                                        ref = cs
                                                        break
                                                    }
                                                }
                                                val order = r.sortedBy { if (it.exact) -1 else Math.abs(it.season - q.season) }
                                                var tries = 0
                                                var badOther = 0
                                                val good = HashSet<Long>()
                                                for (c in order) {
                                                    if (tries >= 3 || good.isNotEmpty()) break
                                                    tries++
                                                    val f = try {
                                                        Subs.download(context, c)
                                                    } catch (e: Exception) {
                                                        break
                                                    }
                                                    val last = Subs.lastCueMs(f)
                                                    val durOk = dur <= 0L || q.season == 0 || (last > dur * 0.88 && last < dur * 1.04)
                                                    val m = if (ref != null && !c.exact) Subs.rhythmMatch(Subs.cueStarts(f), ref) else Pair(-1.0, 0L)
                                                    val rhythmOk = m.first < 0 || m.first >= 0.45
                                                    if (c.exact || (durOk && rhythmOk) || (m.first >= 0.45)) {
                                                        good.add(c.fileId)
                                                        done = true
                                                    }
                                                    if (!rhythmOk) badOther++
                                                }
                                                subGood = good
                                                if (done) {
                                                    subResults = r.sortedByDescending { it.fileId in good }
                                                    subMsg = tr("As marcadas com ✓ foram conferidas com este episódio. Escolha uma.")
                                                    mismatch = true
                                                }
                                                if (!done) {
                                                    mismatch = true
                                                    subMsg = if (badOther > 0) {
                                                        tr("As legendas em {0} deste episódio no OpenSubtitles são de outro episódio (erro de quem enviou). Tente outro idioma.", Subs.langName(l.first))
                                                    } else if (dur > 0L) {
                                                        tr("Nenhuma legenda combina com a duração deste vídeo ({0} min). Escolha uma e use o ajuste de tempo.", dur / 60_000L)
                                                    } else {
                                                        null
                                                    }
                                                    if (subMsg == null) mismatch = false
                                                }
                                            }
                                            if (!done && r.isEmpty()) subMsg = tr("Nenhuma legenda encontrada nesse idioma.")
                                            else if (!done && !mismatch) subMsg = null
                                        } catch (e: Exception) {
                                            subMsg = e.message ?: tr("Não consegui buscar agora.")
                                            subResults = emptyList()
                                        }
                                    }
                                },
                            ) { focused ->
                                Box(Modifier.fillMaxWidth().background(if (focused) PanelAlt else Panel).padding(horizontal = 12.dp, vertical = 10.dp)) {
                                    Text(tr(l.second), color = TextMain, fontSize = 15.5.sp)
                                }
                            }
                        }
                    } else {
                        // o "voltar" existe sempre (também enquanto procura): o selecionador nunca fica sem lugar
                        item {
                            FocusBox(
                                modifier = Modifier.fillMaxWidth(),
                                focusRequester = if (res.isNullOrEmpty()) panelFocus else null,
                                onClick = {
                                    subLang = null
                                    subResults = null
                                    subMsg = null
                                },
                            ) { focused ->
                                Box(Modifier.fillMaxWidth().background(if (focused) PanelAlt else Panel).padding(horizontal = 12.dp, vertical = 10.dp)) {
                                    Text(tr("‹ Outro idioma"), color = Muted, fontSize = 15.5.sp)
                                }
                            }
                        }
                        itemsIndexed(res ?: emptyList()) { idx, r ->
                            FocusBox(
                                modifier = Modifier.fillMaxWidth(),
                                focusRequester = if (idx == 0) panelFocus else null,
                                onClick = {
                                    subMsg = tr("Baixando...")
                                    subScope.launch {
                                        try {
                                            val f = Subs.download(context, r)
                                            subMsg = null
                                            subPicked = r
                                            subAsk = f
                                        } catch (e: Exception) {
                                            subMsg = e.message ?: tr("Não consegui baixar.")
                                        }
                                    }
                                },
                            ) { focused ->
                                Column(Modifier.fillMaxWidth().background(if (focused) PanelAlt else Panel).padding(horizontal = 12.dp, vertical = 8.dp)) {
                                    Text(r.release.ifEmpty { tr("Legenda ") + (idx + 1) }, color = TextMain, fontSize = 14.5.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    Text((if (r.exact) tr("✓ Sincronizada com este vídeo") + " · " else if (r.fileId in subGood) tr("✓ Conferida com este episódio") + " · " else "") + (if (r.what.isNotEmpty()) r.what + " · " else "") + tr("{0} downloads", r.downloads) + (if (r.hearing) tr(" · para surdos") else ""), color = Muted, fontSize = 12.5.sp)
                                }
                            }
                        }
                    }
                }
                Text(tr("Ficam guardadas por 7 dias e depois são apagadas."), color = Muted, fontSize = 12.5.sp)
            }
        } else if (which == "audio" || which == "text" || which == "versions") {
            val type = if (which == "audio") C.TRACK_TYPE_AUDIO else C.TRACK_TYPE_TEXT
            val options = if (which == "versions") {
                (req.versions?.invoke() ?: emptyList()).map { pv -> TrackOption(pv.label, pv.selected, true, pv.onSelect) }
            } else if (which == "text" && Subs.enabled && req.subQuery != null) {
                // legenda baixada ligada: aparece marcada; escolher qualquer outra desliga a baixada
                val ov = ovCues != null
                val base = buildOptions(exo, tracks, type).map { o -> TrackOption(o.label, o.selected && !ov, o.supported) { stopOverlay(); o.onSelect() } }
                (if (ov) listOf(TrackOption(tr("Baixada: ") + Subs.langName(subLang ?: ""), true, true) {}, TrackOption(tr("⏱ Ajustar o tempo da legenda"), false, true) { adjust = true }) else emptyList()) +
                    base + TrackOption(tr("🔎 Buscar legendas em outros idiomas..."), false, true) { panel = "subsearch" }
            } else {
                buildOptions(exo, tracks, type)
            }
            Column(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(24.dp)
                    .width(380.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(glass(0.95f))
                    .padding(14.dp),
            ) {
                Text(
                    text = if (which == "audio") tr("Áudio") else if (which == "versions") tr("Idioma / versão") else tr("Legendas"),
                    color = TextMain,
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.height(10.dp))
                if (options.isEmpty()) {
                    Text(tr("Nenhuma faixa encontrada neste vídeo."), color = Muted, fontSize = 15.5.sp)
                    // sem opção para focar: Voltar fecha o painel
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxHeight(0.7f),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        itemsIndexed(options) { index, opt ->
                            FocusBox(
                                modifier = Modifier.fillMaxWidth(),
                                focusRequester = if (index == 0) panelFocus else null,
                                onClick = {
                                    val before = panel
                                    opt.onSelect()
                                    if (panel == before) panel = null
                                },
                            ) { focused ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(if (focused) PanelAlt else Panel)
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = if (opt.selected) "●" else "○",
                                        color = if (opt.selected) Accent else Muted,
                                        fontSize = 15.5.sp,
                                        modifier = Modifier.width(26.dp),
                                    )
                                    Text(
                                        text = if (opt.supported) opt.label else opt.label + tr("  (sem suporte neste aparelho)"),
                                        color = if (opt.supported) TextMain else ErrorColor,
                                        fontSize = 15.5.sp,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

// =========================================================================
// Painel de fontes do canal
// =========================================================================

@Composable
private fun SourcesPanel(
    modifier: Modifier,
    channelName: String,
    ranked: List<Source>,
    currentId: String?,
    pinnedId: String?,
    testing: Boolean,
    testingId: String?,
    results: Map<String, ProbeResult>,
    user: UserData,
    autoSwitch: Boolean,
    stabilityFirst: Boolean,
    firstFocus: FocusRequester,
    onAuto: () -> Unit,
    onBest: () -> Unit,
    onPick: (Source) -> Unit,
    onTest: () -> Unit,
    onToggleAuto: (Boolean) -> Unit,
    onToggleStability: (Boolean) -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxHeight()
            .clip(RoundedCornerShape(14.dp))
            .background(glass(0.95f))
            .padding(14.dp),
    ) {
        Text(tr("Fontes · ") + channelName, color = TextMain, fontSize = 19.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(2.dp))
        Text(
            text = if (stabilityFirst) tr("Ordenadas por estabilidade (a melhor primeiro)") else tr("Ordenadas por qualidade de imagem"),
            color = Muted,
            fontSize = 13.5.sp,
        )
        Text(
            tr("Imagem = qualidade do vídeo (Mbps). O \"x\" mostra quanto a conexão sobra: acima de 3x já é bom, abaixo de 1x trava."),
            color = Muted,
            fontSize = 12.5.sp,
            modifier = Modifier.padding(top = 3.dp),
        )
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            TvButton(
                text = if (testing) tr("Testando...") else tr("Testar fontes"),
                primary = true,
                focusRequester = firstFocus,
            ) { if (!testing) onTest() }
            if (pinnedId != null) {
                TvButton(text = tr("Voltar ao automático")) { if (!testing) onAuto() }
            }
        }
        Spacer(Modifier.height(8.dp))
        TvButton(text = tr("Melhor fonte (automático)")) { if (!testing) onBest() }
        Text(
            tr("Escolhe a de maior estabilidade e qualidade. Se ainda não mediu alguma, mede antes."),
            color = Muted,
            fontSize = 12.5.sp,
            modifier = Modifier.padding(top = 3.dp),
        )
        Spacer(Modifier.height(8.dp))
        LazyColumn(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            itemsIndexed(ranked, key = { _, s -> s.id }) { index, s ->
                val rel = user.reliability(s.id)
                val res = results[s.id]
                val shownR: Float? = if (res != null) res.r else rel
                val detail = when {
                    testing && testingId == s.id -> tr("testando agora...")
                    res != null -> if (res.ok) res.note else tr("sem resposta: ") + res.note
                    else -> {
                        val ob = user.lastObs(s.id)
                        if (ob != null && ob.headroom > 0f) {
                            tr("conexão {0}x mais rápida que o necessário (última medição)", String.format(Locale.US, "%.1f", ob.headroom))
                        } else if (ob != null && ob.stalls > 0) {
                            tr("travou {0}x na última vez", ob.stalls)
                        } else {
                            ""
                        }
                    }
                }
                FocusBox(
                    modifier = Modifier.fillMaxWidth(),
                    focusScale = 1.02f,
                    onClick = { if (!testing) onPick(s) },
                ) { focused ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(if (focused) PanelAlt else Panel)
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = if (s.id == currentId) "▶" else if (index == 0) "★" else "",
                            color = if (s.id == currentId) Accent else Warn,
                            fontSize = 14.5.sp,
                            modifier = Modifier.width(22.dp),
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = s.label + (if (s.id == pinnedId) tr("  (fixada)") else ""),
                                color = TextMain,
                                fontSize = 15.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (detail.isNotEmpty()) {
                                Text(detail, color = Muted, fontSize = 12.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        Spacer(Modifier.width(8.dp))
                        Column(horizontalAlignment = Alignment.End) {
                            StabilityBars(shownR)
                            Spacer(Modifier.height(2.dp))
                            Text(statusLabel(shownR), color = statusColor(shownR), fontSize = 12.5.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(tr("Priorizar"), color = Muted, fontSize = 13.5.sp)
            ChipItem(text = tr("Estabilidade"), selected = stabilityFirst) { onToggleStability(true) }
            ChipItem(text = tr("Qualidade"), selected = !stabilityFirst) { onToggleStability(false) }
        }
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(tr("Trocar sozinho se travar"), color = Muted, fontSize = 13.5.sp)
            ChipItem(text = tr("Sim"), selected = autoSwitch) { onToggleAuto(true) }
            ChipItem(text = tr("Não"), selected = !autoSwitch) { onToggleAuto(false) }
        }
    }
}

// =========================================================================
// Painel de praças (Globo São Paulo, Globo Rio...)
// =========================================================================

@Composable
private fun VariantsPanel(
    modifier: Modifier,
    brand: Channel,
    currentKey: String,
    firstFocus: FocusRequester,
    onPick: (Variant) -> Unit,
) {
    // linhas: cabeçalho da região (quando houver) e depois as praças
    val rows = remember(brand) {
        val out = ArrayList<Any>()
        var last: String? = null
        for (v in brand.variants) {
            if (v.region.isNotEmpty() && v.region != last) {
                out.add(v.region)
                last = v.region
            }
            out.add(v)
        }
        out
    }
    val startAt = remember(brand, currentKey) {
        val i = rows.indexOfFirst { it is Variant && it.channel.key == currentKey }
        if (i < 0) 0 else maxOf(0, i - 2)
    }
    val state = rememberLazyListState(initialFirstVisibleItemIndex = startAt)
    Column(
        modifier = modifier
            .fillMaxHeight()
            .clip(RoundedCornerShape(14.dp))
            .background(glass(0.95f))
            .padding(14.dp),
    ) {
        Text(tr("Praça · ") + brand.name, color = TextMain, fontSize = 19.sp, fontWeight = FontWeight.ExtraBold)
        Spacer(Modifier.height(2.dp))
        Text(tr("Escolha a sua região. Fica salva para a próxima vez."), color = Muted, fontSize = 13.5.sp)
        Spacer(Modifier.height(8.dp))
        LazyColumn(
            state = state,
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            items(rows.size) { i ->
                val r = rows[i]
                if (r is String) {
                    Text(
                        r.uppercase(),
                        color = Accent,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.ExtraBold,
                        modifier = Modifier.padding(top = 6.dp, start = 4.dp),
                    )
                } else if (r is Variant) {
                    val isCur = r.channel.key == currentKey
                    FocusBox(
                        modifier = Modifier.fillMaxWidth(),
                        focusScale = 1.02f,
                        focusRequester = if (isCur) firstFocus else null,
                        onClick = { onPick(r) },
                    ) { focused ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(if (focused) PanelAlt else Panel)
                                .padding(horizontal = 12.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = if (isCur) "▶" else "",
                                color = Accent,
                                fontSize = 14.5.sp,
                                modifier = Modifier.width(22.dp),
                            )
                            Text(
                                text = r.label,
                                color = TextMain,
                                fontSize = 15.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = tr("{0} fontes", r.channel.sources.size),
                                color = Muted,
                                fontSize = 12.5.sp,
                            )
                        }
                    }
                }
            }
        }
    }
}

// =========================================================================
// Barra de progresso e utilidades de faixas
// =========================================================================

@Composable
private fun ProgressRow(position: Long, duration: Long, live: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = if (live) tr("AO VIVO") else formatTime(position),
            color = Color.White,
            fontSize = 14.5.sp,
            modifier = Modifier.width(76.dp),
        )
        Box(
            modifier = Modifier
                .weight(1f)
                .height(5.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(Color(0x55FFFFFF)),
        ) {
            if (!live && duration > 0L) {
                val frac = (position.toFloat() / duration.toFloat()).coerceIn(0f, 1f)
                Box(
                    modifier = Modifier
                        .fillMaxWidth(frac)
                        .fillMaxHeight()
                        .background(Accent),
                )
            }
        }
        Text(
            text = if (live || duration <= 0L) "" else formatTime(duration),
            color = Color.White,
            fontSize = 14.5.sp,
            textAlign = TextAlign.End,
            modifier = Modifier.width(76.dp),
        )
    }
}

private fun formatTime(ms: Long): String {
    val total = if (ms < 0L) 0L else ms / 1000L
    val h = total / 3600L
    val m = (total % 3600L) / 60L
    val s = total % 60L
    return if (h > 0L) String.format(Locale.US, "%d:%02d:%02d", h, m, s) else String.format(Locale.US, "%02d:%02d", m, s)
}

private fun langName(code: String?): String {
    if (code.isNullOrBlank() || code == "und") return tr("Idioma não informado")
    val name = Locale.forLanguageTag(code).getDisplayLanguage(I18n.locale())
    return if (name.isNullOrBlank() || name.equals(code, ignoreCase = true)) code else name.replaceFirstChar { it.uppercase() }
}

private fun codecName(mime: String?): String {
    if (mime == null) return "?"
    return when (val sub = mime.substringAfter('/').lowercase()) {
        "mp4a-latm" -> "AAC"
        "ac3" -> "AC3"
        "eac3" -> tr("EAC3 (Dolby Digital+)")
        "eac3-joc" -> tr("Dolby Atmos")
        "true-hd" -> "TrueHD"
        "vnd.dts" -> "DTS"
        "vnd.dts.hd" -> "DTS-HD"
        "avc" -> "H.264"
        "hevc" -> "H.265"
        "mpeg" -> "MP3"
        else -> sub.uppercase()
    }
}

private fun trackLabel(f: Format, type: Int): String {
    val parts = ArrayList<String>()
    parts.add(langName(f.language))
    val title = f.label
    if (!title.isNullOrBlank()) parts.add(title)
    if (type == C.TRACK_TYPE_AUDIO) {
        val ch = if (f.channelCount > 0) tr(" {0}ch", f.channelCount) else ""
        parts.add(codecName(f.sampleMimeType) + ch)
    }
    return parts.joinToString(" • ")
}

/** Melhor legenda embutida para servir de régua de tempo: completa (não "forçada"), no idioma do áudio, de preferência sem "para surdos". */
private fun pickRefTrack(tracks: Tracks): Pair<Tracks.Group, Int>? {
    var audioLang = ""
    for (g in tracks.groups) if (g.type == C.TRACK_TYPE_AUDIO && g.isSelected) audioLang = (g.getTrackFormat(0).language ?: "").lowercase(Locale.ROOT).take(2)
    var best: Pair<Tracks.Group, Int>? = null
    var bestScore = -1
    for (g in tracks.groups) {
        if (g.type != C.TRACK_TYPE_TEXT) continue
        for (i in 0 until g.length) {
            if (!g.isTrackSupported(i)) continue
            val f = g.getTrackFormat(i)
            val lab = (f.label ?: "").lowercase(Locale.ROOT)
            val forced = (f.selectionFlags and C.SELECTION_FLAG_FORCED) != 0 || lab.contains("forced") || lab.contains("forçad")
            if (forced) continue
            val sdh = lab.contains("sdh") || (f.roleFlags and C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND) != 0
            var sc = 1
            if (audioLang.isNotEmpty() && (f.language ?: "").lowercase(Locale.ROOT).take(2) == audioLang) sc += 30
            if (!sdh) sc += 10
            if (g.isTrackSelected(i)) sc += 3
            if (sc > bestScore) {
                bestScore = sc
                best = Pair(g, i)
            }
        }
    }
    return best
}

private fun buildOptions(exo: ExoPlayer, tracks: Tracks, type: Int): List<TrackOption> {
    val list = ArrayList<TrackOption>()
    if (type == C.TRACK_TYPE_TEXT) {
        var anySelected = false
        for (g in tracks.groups) {
            if (g.type == C.TRACK_TYPE_TEXT && g.isSelected) anySelected = true
        }
        list.add(
            TrackOption(
                label = tr("Desligadas"),
                selected = !anySelected,
                supported = true,
                onSelect = {
                    exo.trackSelectionParameters = exo.trackSelectionParameters
                        .buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                        .build()
                },
            ),
        )
    }
    if (type == C.TRACK_TYPE_TEXT) {
        // legendas: uma opção por idioma (+ "só falas estrangeiras" e "para surdos" à parte), escolhendo a melhor cópia
        class Cand(val g: Tracks.Group, val i: Int, val f: Format)
        val groups = LinkedHashMap<String, ArrayList<Cand>>()
        for (g in tracks.groups) {
            if (g.type != type) continue
            for (i in 0 until g.length) {
                val f = g.getTrackFormat(i)
                val lab = (f.label ?: "").lowercase(Locale.ROOT)
                val forced = (f.selectionFlags and C.SELECTION_FLAG_FORCED) != 0 || lab.contains("forced") || lab.contains("forçad")
                val sdh = lab.contains("sdh") || lab.contains("cc") && lab.split(' ', ':', '-').contains("cc") || (f.roleFlags and C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND) != 0
                val key = (f.language ?: "und").lowercase(Locale.ROOT).take(2) + (if (forced) "|f" else if (sdh) "|s" else "")
                groups.getOrPut(key) { ArrayList() }.add(Cand(g, i, f))
            }
        }
        fun rank(c: Cand): Int {
            var r = 0
            if (c.g.isTrackSupported(c.i)) r += 100
            val m = c.f.sampleMimeType ?: ""
            if (m.contains("subrip") || m.contains("vtt") || m.contains("ssa") || m.contains("ttml") || m.contains("tx3g")) r += 10
            return r
        }
        val ordered = groups.entries.sortedWith(compareBy({ it.key.contains("|") }, { langName(it.value.first().f.language) }))
        for ((key, cands) in ordered) {
            val best = cands.maxByOrNull { rank(it) } ?: continue
            val selected = cands.any { it.g.isTrackSelected(it.i) }
            val extra = when {
                key.endsWith("|f") -> tr(" (só falas em outra língua)")
                key.endsWith("|s") -> tr(" (para surdos)")
                else -> ""
            }
            list.add(
                TrackOption(
                    label = langName(best.f.language) + extra,
                    selected = selected,
                    supported = best.g.isTrackSupported(best.i),
                    onSelect = {
                        exo.trackSelectionParameters = exo.trackSelectionParameters
                            .buildUpon()
                            .setTrackTypeDisabled(type, false)
                            .setOverrideForType(TrackSelectionOverride(best.g.mediaTrackGroup, best.i))
                            .build()
                    },
                ),
            )
        }
        return list
    }
    for (g in tracks.groups) {
        if (g.type != type) continue
        for (i in 0 until g.length) {
            val f = g.getTrackFormat(i)
            val index = i
            list.add(
                TrackOption(
                    label = trackLabel(f, type),
                    selected = g.isTrackSelected(i),
                    supported = g.isTrackSupported(i),
                    onSelect = {
                        exo.trackSelectionParameters = exo.trackSelectionParameters
                            .buildUpon()
                            .setTrackTypeDisabled(type, false)
                            .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, index))
                            .build()
                    },
                ),
            )
        }
    }
    return list
}

private fun trackSummary(t: Tracks): String {
    var video = tr("vídeo: ?")
    var audioSel = "nenhum"
    var audioCount = 0
    var textCount = 0
    var textSel = "desligadas"
    for (g in t.groups) {
        for (i in 0 until g.length) {
            val f = g.getTrackFormat(i)
            when (g.type) {
                C.TRACK_TYPE_VIDEO -> if (g.isTrackSelected(i)) {
                    val size = if (f.width > 0) tr("{0}x{1} ", f.width, f.height) else ""
                    video = tr("vídeo: ") + size + codecName(f.sampleMimeType)
                }
                C.TRACK_TYPE_AUDIO -> {
                    audioCount++
                    if (g.isTrackSelected(i)) audioSel = trackLabel(f, C.TRACK_TYPE_AUDIO)
                }
                C.TRACK_TYPE_TEXT -> {
                    textCount++
                    if (g.isTrackSelected(i)) textSel = trackLabel(f, C.TRACK_TYPE_TEXT)
                }
            }
        }
    }
    return "$video  |  áudio: $audioSel ($audioCount faixa(s))  |  legendas: $textSel ($textCount faixa(s))"
}

internal val LIMIT_CODES = setOf(401, 403, 429, 458, 509, 884)

internal fun httpCodeOf(e: PlaybackException): Int? {
    var cause: Throwable? = e.cause
    while (cause != null) {
        if (cause is HttpDataSource.InvalidResponseCodeException) return cause.responseCode
        cause = cause.cause
    }
    return null
}

private fun describeError(e: PlaybackException): String {
    val http = httpCodeOf(e)
    var blockHost: String? = null
    var cz: Throwable? = e.cause
    while (cz != null) {
        val m = cz.message ?: ""
        if (cz is java.net.UnknownHostException && m.contains(".invalid")) {
            blockHost = Regex("\"([^\"]+\\.invalid)\"").find(m)?.groupValues?.get(1) ?: ".invalid"
            break
        }
        cz = cz.cause
    }
    val base = when {
        blockHost != null -> tr("O servidor do provedor recusou este canal: ele manda para um endereço de bloqueio ({0}). Isso vem do provedor da lista, não do app; peça a ele para liberar a conta ou o canal.", blockHost)
        http != null && http in LIMIT_CODES ->
            tr("O servidor recusou (HTTP {0}). Pode ser o limite de telas da assinatura: feche o outro aparelho que estiver assistindo e tente de novo.", http)
        http != null -> tr("O servidor respondeu HTTP {0}.", http)
        e.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED -> tr("Falha de rede ao conectar.")
        e.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> tr("Tempo esgotado ao conectar.")
        e.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED -> tr("Formato de arquivo não suportado.")
        e.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED -> tr("O aparelho não conseguiu decodificar este vídeo.")
        e.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED -> tr("O aparelho não tem decodificador para este vídeo.")
        else -> tr("Erro de reprodução.")
    }
    return base + "\n(" + e.errorCodeName + ")"
}


/**
 * Modo jogo: cores mais vivas (saturação +30) e um pouco mais de contraste (+0,07), como as TVs fazem no modo
 * "esporte/vívido". Aplicado pela placa de vídeo dentro do player. Não é HDR de verdade (o canal manda imagem comum).
 * Só esses dois ajustes de cor (sem nitidez): um filtro de nitidez de verdade amostra os pixels vizinhos, o que pesa
 * bem mais na placa de vídeo — é o tipo de efeito que já deixou o Modo jogo travando antes, então não vale o risco.
 */
private fun vividEffects(): List<androidx.media3.common.Effect> = listOf(
    androidx.media3.effect.HslAdjustment.Builder().adjustSaturation(10f).build(),
    androidx.media3.effect.Contrast(0.03f),
)

/** Onde retomar quando o player é trocado (modo jogo): o item, o ponto, se era ao vivo e as faixas escolhidas. */
private class ResumePoint(
    val item: MediaItem,
    val pos: Long,
    val live: Boolean,
    val params: androidx.media3.common.TrackSelectionParameters,
)
