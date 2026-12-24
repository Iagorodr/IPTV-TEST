@file:OptIn(androidx.media3.common.util.UnstableApi::class)

package app.iptvtest

import android.content.Context
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * "Escuta" o som do vídeo enquanto toca, para encaixar a legenda nas falas sozinho. Guarda na memória só os últimos
 * 4 minutos de som, em qualidade de telefone (nada vai para o disco nem sai do aparelho), e o detector de voz ([Vad])
 * marca onde há gente falando. Como os últimos minutos já estão guardados, ao escolher a legenda quase não há espera.
 */
object AudioListen {
    const val STEP = 100L
    private const val MAX = 4 * 36_000 // 4 h em passos de 0,1 s
    private const val CH = 512 // amostras por pedaço (32 ms a 16 kHz)
    private const val RING = 7_500 // pedaços guardados = 4 min
    private const val CH_US = 32_000L

    // chance de voz por passo de 0,1 s
    private var sum = FloatArray(0)
    private var cnt = ByteArray(0)
    // legenda embutida no vídeo (a que já está no tempo do áudio): 0 = não visto, 1 = sem texto na tela, 2 = com texto
    private val txt = ByteArray(MAX)
    private val tcache = HashMap<Int, SyncMath.Piece>()
    private val vcache = HashMap<Long, SyncMath.Match>()

    @Volatile private var posMs = 0L
    @Volatile private var enabled = false
    @Volatile private var lastAt = 0L
    @Volatile private var fmtText = "nenhum"

    // som guardado (escrito pela linha de execução do player, lido pela do detector)
    private var pcm: ShortArray? = null
    private val chunkUs = LongArray(RING)
    @Volatile private var wrote = 0L
    private var read = 0L
    private val cur = ShortArray(CH)
    private var curN = 0
    private var curUs = 0L
    private var nextUs = -1L
    private var conv: To16k? = null
    private var convRate = 0

    private var worker: Thread? = null
    @Volatile private var working = false
    @Volatile private var costUs = 0L

    /** Filme/episódio novo. [listen] = false no ao vivo (lá não há legenda para sincronizar). */
    fun reset(listen: Boolean = true) {
        stopVoice()
        synchronized(this) {
            enabled = listen
            sum = FloatArray(0)
            cnt = ByteArray(0)
            txt.fill(0)
            tcache.clear()
            vcache.clear()
            wrote = 0L
            read = 0L
            curN = 0
            nextUs = -1L
            lastAt = 0L
            if (!listen) pcm = null
        }
    }

    /** Saiu do player: devolve a memória. */
    fun release() = reset(listen = false)

    fun update(pos: Long) {
        posMs = pos
    }

    /** O som passa por aqui com o tempo exato do vídeo ([ptsUs]), antes de ir para o alto-falante. */
    private fun onPcm(buffer: ByteBuffer, ptsUs: Long, rate: Int, channels: Int, enc: Int) {
        if (!enabled || rate < 8_000 || channels <= 0) return
        val bytesPer = when (enc) {
            C.ENCODING_PCM_16BIT -> 2
            C.ENCODING_PCM_FLOAT -> 4
            else -> return
        }
        // o relógio do player começa em 1.000.000 s: tira isso para ter o tempo do vídeo
        var us = ptsUs - 1_000_000_000_000L
        if (Math.abs(us / 1000 - posMs) > 20_000L) us = if (Math.abs(ptsUs / 1000 - posMs) <= 20_000L) ptsUs else return
        lastAt = SystemClock.elapsedRealtime()
        val b = buffer.duplicate().order(ByteOrder.nativeOrder())
        val frames = b.remaining() / (bytesPer * channels)
        if (frames <= 0) return
        synchronized(this) {
            if (!enabled) return
            val ring = pcm ?: ShortArray(RING * CH).also { pcm = it }
            if (conv == null || convRate != rate) {
                conv = To16k(rate)
                convRate = rate
                nextUs = -1L
            }
            val rs = conv!!
            if (nextUs < 0L || Math.abs(us - nextUs) > 60_000L) {
                rs.reset()
                curN = 0
                nextUs = us
            }
            for (f in 0 until frames) {
                var v = 0f
                for (c in 0 until channels) {
                    val x = if (bytesPer == 2) b.short / 32768f else b.float
                    // 5.1/7.1: as falas ficam quase sempre no canal do meio
                    v += if (channels >= 3) (if (c == 2) 0.5f * x else if (c < 2) 0.25f * x else 0f) else x / channels
                }
                rs.push(v) { s ->
                    if (curN == 0) curUs = nextUs + f * 1_000_000L / rate
                    cur[curN++] = (s * 32767f).coerceIn(-32768f, 32767f).toInt().toShort()
                    if (curN == CH) {
                        val slot = (wrote % RING).toInt()
                        cur.copyInto(ring, slot * CH)
                        chunkUs[slot] = curUs
                        wrote++
                        curN = 0
                    }
                }
            }
            nextUs += frames * 1_000_000L / rate
        }
    }

    private class ListenSink(sink: AudioSink) : ForwardingAudioSink(sink) {
        private var rate = 0
        private var ch = 0
        private var enc = 0
        private var lastPts = Long.MIN_VALUE

        override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {
            val pcm = inputFormat.sampleMimeType == MimeTypes.AUDIO_RAW
            rate = if (pcm) inputFormat.sampleRate else 0
            ch = if (pcm) inputFormat.channelCount else 0
            enc = if (pcm) inputFormat.pcmEncoding else 0
            fmtText = if (pcm) "pcm rate=$rate canais=$ch codificacao=$enc" else "direto (" + inputFormat.sampleMimeType + ")"
            super.configure(inputFormat, specifiedBufferSize, outputChannels)
        }

        override fun flush() {
            lastPts = Long.MIN_VALUE
            super.flush()
        }

        override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
            // o mesmo pedaço volta várias vezes enquanto o alto-falante não tem espaço: só conta a primeira
            if (rate > 0 && presentationTimeUs != lastPts) {
                lastPts = presentationTimeUs
                try { onPcm(buffer, presentationTimeUs, rate, ch, enc) } catch (e: Exception) { /* o som do filme vem antes de tudo */ }
            }
            return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
        }
    }

    /**
     * [forcePcm]: o som é sempre decodificado pelo aparelho (sem mandar Dolby direto para a TV/soundbar), para o app
     * poder ouvir. Só é usado durante a sincronia, quando o som normal não passa pelo app.
     */
    @Suppress("DEPRECATION")
    fun factory(ctx: Context, forcePcm: Boolean = false): DefaultRenderersFactory = object : DefaultRenderersFactory(ctx) {
        override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink =
            ListenSink(
                (if (forcePcm) DefaultAudioSink.Builder().setAudioCapabilities(androidx.media3.exoplayer.audio.AudioCapabilities.DEFAULT_AUDIO_CAPABILITIES) else DefaultAudioSink.Builder(context))
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .build(),
            )
    }

    // ---- detector de voz: só trabalha enquanto uma legenda está sendo sincronizada

    fun startVoice(ctx: Context) {
        if (working) return
        working = true
        val app = ctx.applicationContext
        worker = Thread({
            try {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                val vad = Vad(app.assets.open("vad.bin"))
                val buf = ShortArray(CH)
                var prevUs = Long.MIN_VALUE
                while (working && Thread.currentThread() === worker) {
                    var us = -1L
                    synchronized(this) {
                        val ring = pcm
                        if (ring != null && read < wrote) {
                            if (read < wrote - RING) read = wrote - RING
                            val slot = (read % RING).toInt()
                            ring.copyInto(buf, 0, slot * CH, slot * CH + CH)
                            us = chunkUs[slot]
                            read++
                        }
                    }
                    if (us < 0L) {
                        Thread.sleep(60)
                        continue
                    }
                    if (Math.abs(us - prevUs - CH_US) > 60_000L) vad.reset()
                    prevUs = us
                    val t0 = System.nanoTime()
                    val p = vad.chunk(buf, 0)
                    costUs = (costUs * 31 + (System.nanoTime() - t0) / 1000) / 32
                    val i = ((us + CH_US / 2) / 1000 / STEP).toInt()
                    if (i in 0 until MAX) synchronized(this) {
                        if (i >= sum.size) {
                            val n = minOf(MAX, maxOf(i + 1, sum.size * 2, 6_000))
                            sum = sum.copyOf(n)
                            cnt = cnt.copyOf(n)
                        }
                        // ouviu este ponto de novo (voltou o vídeo): vale o mais novo
                        if (cnt[i] >= 5) { sum[i] = 0f; cnt[i] = 0 }
                        sum[i] += p
                        cnt[i]++
                    }
                }
            } catch (e: InterruptedException) {
                // encerrado
            } catch (e: Throwable) {
                fmtText += " detector-parou:" + e.javaClass.simpleName
            }
        }, "detector-de-voz").also { it.isDaemon = true; it.start() }
    }

    fun stopVoice() {
        working = false
        worker?.interrupt()
        worker = null
    }

    private fun voice(): FloatArray = synchronized(this) {
        var last = cnt.size - 1
        while (last >= 0 && cnt[last].toInt() == 0) last--
        FloatArray(last + 1) { if (cnt[it] > 0) sum[it] / cnt[it] else Float.NaN }
    }

    /** Quantos segundos de som já foram analisados. */
    fun heardSecs(): Int = synchronized(this) { cnt.count { it > 0 } / 10 }

    /** Legenda nova: os resultados guardados valiam para a anterior. */
    fun newSubtitle() {
        synchronized(this) {
            tcache.clear()
            vcache.clear()
        }
    }

    /** Atraso (ms) das falas [spans] pela voz ouvida, ou null se ainda não há certeza (veja [SyncMath.decideVoice]). */
    fun decide(spans: List<Pair<Long, Long>>, recentOnly: Boolean = false, diag: StringBuilder? = null): Long? =
        SyncMath.decideVoice(voice(), spans, recentOnly, if (recentOnly || diag != null) null else vcache, diag)

    /** Anota se a legenda embutida está na tela agora (chamado a cada 0,1 s, só com o vídeo tocando). */
    fun textTick(pos: Long, isPlaying: Boolean, hasText: Boolean) {
        if (!isPlaying) return
        val i = (pos / STEP).toInt()
        if (i in 0 until MAX) synchronized(this) { txt[i] = if (hasText) 2 else 1 }
    }

    private fun textLevel(): FloatArray = synchronized(this) {
        var last = MAX - 1
        while (last > 0 && txt[last].toInt() == 0) last--
        FloatArray(last + 1) { when (txt[it].toInt()) { 0 -> Float.NaN; 1 -> 0f; else -> 1f } }
    }

    /** Segundos de vídeo já vistos com a legenda embutida ligada. */
    fun textSecs(): Int = synchronized(this) { txt.count { it.toInt() != 0 } / 10 }

    /** Quantas falas da legenda embutida já apareceram. */
    fun textCues(): Int = synchronized(this) {
        var n = 0
        var prev = 0
        for (i in txt.indices) {
            val v = txt[i].toInt()
            if (v == 0) { prev = 0; continue }
            if (v == 2 && prev != 2) n++
            prev = v
        }
        n
    }

    /** Atraso (ms) das falas [spans] pela legenda embutida (mesma conta do som, com "tem texto / não tem"). */
    fun decideText(spans: List<Pair<Long, Long>>, recentOnly: Boolean = false, diag: StringBuilder? = null): Long? =
        SyncMath.decide(textLevel(), spans, recentOnly, cache = tcache, diag = diag)

    /** Versão rápida da legenda embutida: junta tudo o que foi visto numa conta só (veja [SyncMath.decideFast]). */
    fun decideTextFast(spans: List<Pair<Long, Long>>, diag: StringBuilder? = null): Long? = SyncMath.decideFast(textLevel(), spans, diag = diag)

    /** Falas ouvidas até agora (para o contador na tela). */
    fun bursts(): Int = SyncMath.bursts(voice())

    /** Formato do som que chegou ao app (para o relatório de erro). */
    fun format(): String = fmtText + " detector=" + costUs + "us/32ms"

    /** Quando chegou som decodificado pela última vez (sem isso, o som está indo direto para a TV/soundbar). */
    fun lastHeardAt(): Long = lastAt
}
