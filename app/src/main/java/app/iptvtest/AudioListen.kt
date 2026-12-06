package app.iptvtest

import android.content.Context
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * "Escuta" o som do vídeo enquanto toca: guarda só o volume de cada 0,1 s (nada é gravado nem sai do aparelho).
 * Serve para encaixar a legenda nas falas sozinho: onde há fala, o volume sobe junto com as legendas.
 */
object AudioListen {
    const val STEP = 100L
    private const val MAX = 4 * 36_000 // 4 h em passos de 0,1 s
    private val sum = FloatArray(MAX)
    private val cnt = IntArray(MAX)
    // legenda embutida no vídeo (a que já está no tempo do áudio): 0 = não visto, 1 = sem texto na tela, 2 = com texto
    private val txt = ByteArray(MAX)
    private val tcache = HashMap<Int, SyncMath.Piece>()

    // posição do vídeo informada pela tela (a escuta roda em outra linha de execução)
    @Volatile var posMs = 0L
    @Volatile var posAt = 0L
    @Volatile var playing = false

    // o som processado agora sai do alto-falante um pouco depois
    private const val LATENCY = 250L

    @Volatile private var rate = 0
    @Volatile private var channels = 0
    @Volatile private var encoding = 0

    fun reset() {
        synchronized(this) {
            sum.fill(0f)
            cnt.fill(0)
            txt.fill(0)
            cache.clear()
            tcache.clear()
        }
    }

    fun update(pos: Long, isPlaying: Boolean) {
        posMs = pos
        posAt = SystemClock.elapsedRealtime()
        playing = isPlaying
    }

    private val sink = object : TeeAudioProcessor.AudioBufferSink {
        override fun flush(sampleRateHz: Int, channelCount: Int, enc: Int) {
            rate = sampleRateHz
            channels = channelCount
            encoding = enc
        }

        override fun handleBuffer(buffer: ByteBuffer) {
            if (!playing || rate <= 0 || channels <= 0) return
            val b = buffer.duplicate().order(ByteOrder.nativeOrder())
            val bytesPer = when (encoding) {
                C.ENCODING_PCM_16BIT -> 2
                C.ENCODING_PCM_FLOAT -> 4
                else -> return
            }
            val frames = b.remaining() / (bytesPer * channels)
            if (frames <= 0) return
            val x = FloatArray(frames * channels) { if (bytesPer == 2) b.short.toFloat() / 32768f else b.float }
            val rmsVal = SyncMath.blockLevel(x, frames, channels)
            val t = posMs + (SystemClock.elapsedRealtime() - posAt) + LATENCY
            val i = (t / STEP).toInt()
            lastAt = SystemClock.elapsedRealtime()
            if (i in 0 until MAX) synchronized(this@AudioListen) {
                sum[i] += rmsVal
                cnt[i]++
            }
        }
    }

    /**
     * [forcePcm]: o som é sempre decodificado pelo aparelho (sem mandar Dolby direto para a TV/soundbar), para o app
     * poder ouvir. Só é usado durante a sincronia, quando o som normal não passa pelo app.
     */
    @Suppress("DEPRECATION")
    fun factory(ctx: Context, forcePcm: Boolean = false): DefaultRenderersFactory = object : DefaultRenderersFactory(ctx) {
        override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink =
            (if (forcePcm) DefaultAudioSink.Builder().setAudioCapabilities(androidx.media3.exoplayer.audio.AudioCapabilities.DEFAULT_AUDIO_CAPABILITIES) else DefaultAudioSink.Builder(context))
                .setEnableFloatOutput(enableFloatOutput)
                .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                .setAudioProcessors(arrayOf(TeeAudioProcessor(sink)))
                .build()
    }

    /** Quantos segundos de som já foram ouvidos. */
    fun heardSecs(): Int = synchronized(this) { cnt.count { it > 0 } / 10 }

    private val cache = HashMap<Int, SyncMath.Piece>()

    /** Legenda nova: os resultados guardados dos pedaços valiam para a anterior. */
    fun newSubtitle() {
        synchronized(this) {
            cache.clear()
            tcache.clear()
        }
    }

    /** Atraso (ms) das falas [spans] pelo som ouvido, ou null se ainda não há certeza (veja [SyncMath.decide]). */
    fun decide(spans: List<Pair<Long, Long>>, recentOnly: Boolean = false, diag: StringBuilder? = null): Long? {
        val level: FloatArray
        synchronized(this) {
            var last = MAX - 1
            while (last > 0 && cnt[last] == 0) last--
            level = FloatArray(last + 1) { if (cnt[it] > 0) sum[it] / cnt[it] else Float.NaN }
        }
        return SyncMath.decide(level, spans, recentOnly, cache = cache, diag = diag)
    }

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

    /** Trechos de voz ouvidos até agora (aproximado, para o contador na tela). */
    fun bursts(): Int {
        val level: FloatArray
        synchronized(this) {
            var last = MAX - 1
            while (last > 0 && cnt[last] == 0) last--
            level = FloatArray(last + 1) { if (cnt[it] > 0) sum[it] / cnt[it] else Float.NaN }
        }
        return SyncMath.bursts(level)
    }

    /** Formato do som que chegou ao app (para o relatório de erro). */
    fun format(): String = "rate=$rate canais=$channels codificacao=$encoding"

    /** Recebeu algum som decodificado nos últimos segundos? (sem isso, o som está indo direto para a TV/soundbar) */
    fun lastHeardAt(): Long = lastAt

    @Volatile private var lastAt = 0L
}
