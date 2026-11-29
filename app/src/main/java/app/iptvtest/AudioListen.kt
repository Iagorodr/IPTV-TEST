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
            var acc = 0.0
            for (i in 0 until frames * channels) {
                val v = if (bytesPer == 2) b.short.toFloat() / 32768f else b.float
                acc += v * v
            }
            val rms = Math.sqrt(acc / (frames * channels)).toFloat()
            val t = posMs + (SystemClock.elapsedRealtime() - posAt) + LATENCY
            val i = (t / STEP).toInt()
            if (i in 0 until MAX) synchronized(this@AudioListen) {
                sum[i] += rms
                cnt[i]++
            }
        }
    }

    fun factory(ctx: Context): DefaultRenderersFactory = object : DefaultRenderersFactory(ctx) {
        override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink =
            DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(enableFloatOutput)
                .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                .setAudioProcessors(arrayOf(TeeAudioProcessor(sink)))
                .build()
    }

    /** Quantos segundos de som já foram ouvidos. */
    fun heardSecs(): Int = synchronized(this) { cnt.count { it > 0 } / 10 }

    /**
     * Procura o atraso (ms) que melhor encaixa as legendas [spans] (início, fim em ms) no som ouvido.
     * Devolve null se não ouviu o bastante ou se o resultado não é claro.
     */
    fun bestOffset(spans: List<Pair<Long, Long>>, rangeMs: Long = 600_000L): Long? {
        val n: Int
        val a: FloatArray
        val heard: BooleanArray
        synchronized(this) {
            var last = MAX - 1
            while (last > 0 && cnt[last] == 0) last--
            n = last + 1
            a = FloatArray(n) { if (cnt[it] > 0) Math.log(1e-4 + sum[it] / cnt[it]).toFloat() else 0f }
            heard = BooleanArray(n) { cnt[it] > 0 }
        }
        // os últimos ~5 min ouvidos bastam (e mantêm a conta rápida na TV)
        val idx = (0 until n).filter { heard[it] }.takeLast(3000)
        if (idx.size < 600) return null
        // tira o "fundo" (média dos 30 s em volta) para sobrar só o sobe-e-desce das falas
        val hp = FloatArray(n)
        val w = 150
        for (i in idx) {
            var s = 0f
            var c = 0
            var j = maxOf(0, i - w)
            while (j < minOf(n, i + w)) {
                if (heard[j]) {
                    s += a[j]
                    c++
                }
                j += 5
            }
            hp[i] = a[i] - (if (c > 0) s / c else 0f)
        }
        // legenda em passos de 0,1 s
        val end = (spans.maxOfOrNull { it.second } ?: return null) / STEP + 1
        val sub = FloatArray(end.toInt() + 1)
        for ((s, e) in spans) for (k in (s / STEP).toInt()..minOf((e / STEP).toInt(), sub.size - 1)) sub[k] = 1f
        val mean = sub.average().toFloat()
        for (k in sub.indices) sub[k] -= mean
        val r = (rangeMs / STEP).toInt()
        val scores = FloatArray(2 * r + 1)
        for (d in -r..r) {
            var s = 0f
            for (i in idx) {
                val k = i - d
                if (k >= 0 && k < sub.size) s += hp[i] * sub[k]
            }
            scores[d + r] = s
        }
        var bi = 0
        for (k in scores.indices) if (scores[k] > scores[bi]) bi = k
        // o segundo melhor longe do primeiro: se for quase igual, não dá para confiar
        var second = Float.NEGATIVE_INFINITY
        for (k in scores.indices) if (Math.abs(k - bi) > 30 && scores[k] > second) second = scores[k]
        if (scores[bi] <= 0f || (second > 0f && scores[bi] < second * 1.25f)) return null
        return (bi - r).toLong() * STEP
    }
}
