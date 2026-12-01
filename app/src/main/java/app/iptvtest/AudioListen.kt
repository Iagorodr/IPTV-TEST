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
            // as vozes ficam no canal central (5.1/7.1: o 3º canal); em estéreo usa a média dos dois.
            // A diferença entre amostras vizinhas tira os graves (música, explosões) e deixa a faixa da voz
            val center = channels >= 3
            var acc = 0.0
            var prev = 0f
            for (fr in 0 until frames) {
                var v = 0f
                for (ch in 0 until channels) {
                    val x = if (bytesPer == 2) b.short.toFloat() / 32768f else b.float
                    if (center) {
                        if (ch == 2) v = x
                    } else {
                        v += x / channels
                    }
                }
                val d = v - 0.95f * prev
                prev = v
                acc += d * d
            }
            val rmsVal = Math.sqrt(acc / frames).toFloat()
            val t = posMs + (SystemClock.elapsedRealtime() - posAt) + LATENCY
            val i = (t / STEP).toInt()
            if (i in 0 until MAX) synchronized(this@AudioListen) {
                sum[i] += rmsVal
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

    class Fit(val offsetMs: Long, val sure: Boolean)

    /**
     * Procura o atraso (ms) que encaixa as legendas [spans] (início, fim em ms) no som dos últimos ~3 min ouvidos.
     * Só diz [Fit.sure] quando o encaixe é claro E as duas metades do trecho ouvido, cada uma sozinha, dão o mesmo
     * resultado (em teste com 32 casos simulados: nenhuma resposta errada aceita; com 3 min ouvidos acerta 14 de 16).
     */
    fun fit(spans: List<Pair<Long, Long>>, rangeMs: Long = 600_000L): Fit? {
        val a: FloatArray
        val idx: IntArray
        synchronized(this) {
            var last = MAX - 1
            while (last > 0 && cnt[last] == 0) last--
            val n = last + 1
            a = FloatArray(n) { if (cnt[it] > 0) Math.log(1e-4 + sum[it] / cnt[it]).toFloat() else 0f }
            idx = (0 until n).filter { cnt[it] > 0 }.takeLast(1800).toIntArray()
        }
        if (idx.size < 600 || spans.size < 20) return null
        val heard = HashSet<Int>(idx.size * 2).also { h -> idx.forEach { h.add(it) } }
        // tira o "fundo" (média dos 30 s em volta): sobra o sobe-e-desce das falas
        val hp = HashMap<Int, Float>(idx.size * 2)
        for (i in idx) {
            var sm = 0f
            var c = 0
            var j = maxOf(0, i - 150)
            while (j < minOf(a.size, i + 150)) {
                if (j in heard) {
                    sm += a[j]
                    c++
                }
                j++
            }
            hp[i] = a[i] - sm / c
        }
        var sd = 0.0
        for (i in idx) sd += (hp[i]!! * hp[i]!!).toDouble()
        val lim = (3 * Math.sqrt(sd / idx.size)).toFloat()
        val v = FloatArray(idx.size) { hp[idx[it]]!!.coerceIn(-lim, lim) }
        val end = (spans.maxOf { it.second } / STEP).toInt() + 1
        val sub = FloatArray(end + 1)
        for ((s0, e0) in spans) for (k in (s0 / STEP).toInt()..minOf((e0 / STEP).toInt(), end)) sub[k] = 1f
        val mean = sub.average().toFloat()
        for (k in sub.indices) sub[k] -= mean
        val r = (rangeMs / STEP).toInt()
        fun best(from: Int, to: Int): Pair<Int, Float> {
            val sc = FloatArray(2 * r + 1)
            for (d in -r..r) {
                var t = 0f
                for (q in from until to) {
                    val k = idx[q] - d
                    if (k in 0..end) t += v[q] * sub[k]
                }
                sc[d + r] = t
            }
            var bi = 0
            for (k in sc.indices) if (sc[k] > sc[bi]) bi = k
            var second = Float.NEGATIVE_INFINITY
            for (k in sc.indices) if (Math.abs(k - bi) > 30 && sc[k] > second) second = sc[k]
            val ratio = if (second > 0f) sc[bi] / second else 9f
            return Pair(bi - r, if (sc[bi] > 0f) ratio else 0f)
        }
        val full = best(0, idx.size)
        val h1 = best(0, idx.size / 2)
        val h2 = best(idx.size / 2, idx.size)
        val sure = full.second >= 1.3f && Math.abs(h1.first - full.first) <= 5 && Math.abs(h2.first - full.first) <= 5
        return Fit(full.first.toLong() * STEP, sure)
    }
}
