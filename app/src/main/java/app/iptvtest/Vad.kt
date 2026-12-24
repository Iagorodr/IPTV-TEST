package app.iptvtest

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Detector de voz: diz a chance (0..1) de haver alguém falando em cada 32 ms de som (512 amostras a 16 kHz, mono).
 * É a rede neural do Silero VAD v6 (https://github.com/snakers4/silero-vad, licença MIT, © Silero Team), com os pesos
 * originais em assets/vad.bin e a conta escrita em Kotlin puro: não precisa de biblioteca nativa e roda em qualquer TV.
 * Diferente do volume, ela não confunde música e efeitos com fala.
 */
class Vad(input: InputStream) {
    private val stft: FloatArray
    private val c1: Conv
    private val c2: Conv
    private val c3: Conv
    private val c4: Conv
    private val wih: FloatArray
    private val bih: FloatArray
    private val whh: FloatArray
    private val bhh: FloatArray
    private val fw: FloatArray
    private val fb: Float

    /** Convolução de janela 3 com borda de zeros. Entrada e saída ficam organizadas por instante: x[t * canais + c]. */
    private class Conv(val nIn: Int, val nOut: Int, val stride: Int, weight: FloatArray, val bias: FloatArray) {
        // pesos reorganizados para [saída][instante][entrada]: a conta anda reto pela memória
        private val w = FloatArray(weight.size).also { d ->
            for (o in 0 until nOut) for (i in 0 until nIn) for (k in 0 until 3) d[(o * 3 + k) * nIn + i] = weight[(o * nIn + i) * 3 + k]
        }

        fun run(x: FloatArray, tIn: Int, y: FloatArray): Int {
            val tOut = (tIn - 1) / stride + 1
            for (t in 0 until tOut) for (o in 0 until nOut) {
                var acc = bias[o]
                for (k in 0 until 3) {
                    val ti = t * stride + k - 1
                    if (ti < 0 || ti >= tIn) continue
                    acc += dot(w, (o * 3 + k) * nIn, x, ti * nIn, nIn)
                }
                y[t * nOut + o] = if (acc > 0f) acc else 0f
            }
            return tOut
        }
    }

    init {
        val bytes = input.use { it.readBytes() }
        val fbuf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        fun take(n: Int) = FloatArray(n).also { fbuf.get(it) }
        stft = take(258 * 256)
        c1 = Conv(129, 128, 1, take(128 * 129 * 3), take(128))
        c2 = Conv(128, 64, 2, take(64 * 128 * 3), take(64))
        c3 = Conv(64, 64, 2, take(64 * 64 * 3), take(64))
        c4 = Conv(64, 128, 1, take(128 * 64 * 3), take(128))
        wih = take(512 * 128)
        bih = take(512)
        whh = take(512 * 128)
        bhh = take(512)
        fw = take(128)
        fb = take(1)[0]
    }

    private val x = FloatArray(640)
    private val ctx = FloatArray(64)
    private val mag = FloatArray(4 * 129)
    private val y1 = FloatArray(4 * 128)
    private val y2 = FloatArray(2 * 64)
    private val y3 = FloatArray(64)
    private val y4 = FloatArray(128)
    private var h = FloatArray(128)
    private var c = FloatArray(128)
    private val g = FloatArray(512)

    /** Som novo sem ligação com o anterior (pulou de ponto no vídeo): esquece o que vinha antes. */
    fun reset() {
        ctx.fill(0f)
        h.fill(0f)
        c.fill(0f)
    }

    /** [pcm]: 512 amostras (16 kHz, mono, 16 bits) a partir de [off]. */
    fun chunk(pcm: ShortArray, off: Int): Float {
        ctx.copyInto(x)
        for (i in 0 until 512) x[64 + i] = pcm[off + i] / 32768f
        for (i in 0 until 64) x[576 + i] = x[574 - i] // borda espelhada
        x.copyInto(ctx, 0, 512, 576)
        for (t in 0 until 4) for (b in 0 until 129) {
            val re = dot(stft, b * 256, x, t * 128, 256)
            val im = dot(stft, (b + 129) * 256, x, t * 128, 256)
            mag[t * 129 + b] = Math.sqrt((re * re + im * im).toDouble()).toFloat()
        }
        c1.run(mag, 4, y1)
        c2.run(y1, 4, y2)
        c3.run(y2, 2, y3)
        c4.run(y3, 1, y4)
        for (i in 0 until 512) g[i] = bih[i] + bhh[i] + dot(wih, i * 128, y4, 0, 128) + dot(whh, i * 128, h, 0, 128)
        var out = fb
        for (i in 0 until 128) {
            c[i] = sig(g[128 + i]) * c[i] + sig(g[i]) * Math.tanh(g[256 + i].toDouble()).toFloat()
            h[i] = sig(g[384 + i]) * Math.tanh(c[i].toDouble()).toFloat()
            if (h[i] > 0f) out += fw[i] * h[i]
        }
        return sig(out)
    }

    companion object {
        private fun sig(v: Float): Float = (1.0 / (1.0 + Math.exp(-v.toDouble()))).toFloat()

        private fun dot(a: FloatArray, ao: Int, b: FloatArray, bo: Int, n: Int): Float {
            var s0 = 0f
            var s1 = 0f
            var s2 = 0f
            var s3 = 0f
            var i = 0
            val m = n - 3
            while (i < m) {
                s0 += a[ao + i] * b[bo + i]
                s1 += a[ao + i + 1] * b[bo + i + 1]
                s2 += a[ao + i + 2] * b[bo + i + 2]
                s3 += a[ao + i + 3] * b[bo + i + 3]
                i += 4
            }
            while (i < n) {
                s0 += a[ao + i] * b[bo + i]
                i++
            }
            return s0 + s1 + s2 + s3
        }
    }
}

/** Baixa o som para 16 kHz mono (filtro sinc curto), pedaço a pedaço. [emit] recebe cada amostra pronta. */
class To16k(private val rate: Int) {
    private val taps = 24
    private val phases = 64
    private val step = rate / 16000.0
    private val bank = Array(phases + 1) { p ->
        val fc = minOf(1.0, 16000.0 / rate) * 0.92
        val f = FloatArray(taps * width)
        var sum = 0.0
        for (i in f.indices) {
            val d = i - (f.size / 2 - 1) - p / phases.toDouble()
            val s = if (Math.abs(d) < 1e-9) fc else Math.sin(Math.PI * fc * d) / (Math.PI * d)
            val win = 0.5 + 0.5 * Math.cos(Math.PI * d / (f.size / 2.0)).coerceIn(-1.0, 1.0)
            f[i] = (s * win).toFloat()
            sum += f[i]
        }
        for (i in f.indices) f[i] = (f[i] / sum).toFloat()
        f
    }
    private val width: Int get() = maxOf(1, Math.ceil(rate / 16000.0).toInt())
    private val len = bank[0].size
    private val hist = FloatArray(len * 2)
    private var hi = 0
    private var need = 0.0

    fun reset() {
        hist.fill(0f)
        hi = 0
        need = 0.0
    }

    /** Uma amostra de entrada; chama [emit] 0 ou mais vezes. */
    inline fun push(v: Float, emit: (Float) -> Unit) {
        add(v)
        while (ready()) emit(next())
    }

    fun add(v: Float) {
        hist[hi] = v
        hist[hi + len] = v
        hi = if (hi + 1 == len) 0 else hi + 1
        need -= 1.0
    }

    fun ready(): Boolean = need < 0.0

    fun next(): Float {
        val frac = -need // 0..1: quanto o ponto pedido ficou para trás da última amostra
        need += step
        val f = bank[((1.0 - frac.coerceIn(0.0, 1.0)) * phases).toInt()]
        var s = 0f
        for (i in 0 until len) s += f[i] * hist[hi + i]
        return s
    }
}
