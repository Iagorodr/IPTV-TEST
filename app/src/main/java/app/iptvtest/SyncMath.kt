package app.iptvtest

/**
 * Conta da sincronia de legenda pelo som, sem nada de Android (assim é testada no computador com um filme de verdade,
 * em app/src/test). O som vira um "volume da voz" a cada 0,1 s; a legenda vira "tem fala / não tem fala" a cada 0,1 s;
 * o atraso certo é o que faz os dois subirem e descerem juntos.
 */
object SyncMath {
    const val STEP = 100L

    /**
     * Volume da voz num bloco de som ([frames] quadros intercalados, valores -1..1). Em 5.1/7.1 usa só o canal central
     * (o das falas); em estéreo, a média. A diferença entre amostras vizinhas corta graves (música, explosões).
     */
    fun blockLevel(x: FloatArray, frames: Int, channels: Int): Float {
        if (frames <= 0 || channels <= 0) return 0f
        val center = channels >= 3
        var acc = 0.0
        var prev = 0f
        for (f in 0 until frames) {
            val v = if (center) {
                x[f * channels + 2]
            } else {
                var s = 0f
                for (c in 0 until channels) s += x[f * channels + c]
                s / channels
            }
            val d = v - 0.95f * prev
            prev = v
            acc += d * d
        }
        return Math.sqrt(acc / frames).toFloat()
    }

    class Fit(val offsetMs: Long, val sure: Boolean, val ratio: Float, val half1Ms: Long, val half2Ms: Long, val heardSecs: Int)

    /**
     * [level]: volume da voz por passo de 0,1 s do vídeo (NaN = esse pedaço não foi ouvido). [spans]: falas da legenda
     * (início, fim em ms). Usa os últimos [windowSteps] passos ouvidos. Devolve o atraso (ms) a somar na legenda.
     * Só marca [Fit.sure] quando o encaixe se destaca (o melhor é 1,3 vez o segundo melhor fora dele) e cada metade do
     * trecho ouvido, sozinha, cai no mesmo atraso (±0,5 s).
     */
    fun fit(level: FloatArray, spans: List<Pair<Long, Long>>, rangeMs: Long = 600_000L, windowSteps: Int = 1800): Fit? {
        val all = ArrayList<Int>()
        for (i in level.indices) if (!level[i].isNaN()) all.add(i)
        val idx = all.takeLast(windowSteps).toIntArray()
        if (idx.size < 600 || spans.size < 15) return null
        val a = FloatArray(level.size) { if (level[it].isNaN()) 0f else Math.log(1e-4 + level[it]).toFloat() }
        val heard = BooleanArray(level.size) { !level[it].isNaN() }
        // tira o "fundo" (média dos 30 s em volta): sobra o sobe-e-desce das falas
        val v = FloatArray(idx.size)
        for (q in idx.indices) {
            val i = idx[q]
            var sm = 0f
            var c = 0
            for (j in maxOf(0, i - 150) until minOf(a.size, i + 150)) if (heard[j]) {
                sm += a[j]
                c++
            }
            v[q] = a[i] - sm / c
        }
        var sd = 0.0
        for (x in v) sd += (x * x).toDouble()
        val lim = (3 * Math.sqrt(sd / v.size)).toFloat()
        for (q in v.indices) v[q] = v[q].coerceIn(-lim, lim)
        val end = (spans.maxOf { it.second } / STEP).toInt() + 1
        val sub = FloatArray(end + 1)
        for ((s0, e0) in spans) {
            if (s0 < 0) continue
            for (k in (s0 / STEP).toInt()..minOf((e0 / STEP).toInt(), end)) sub[k] = 1f
        }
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
            val ratio = if (sc[bi] <= 0f) 0f else if (second > 0f) sc[bi] / second else 9f
            return Pair(bi - r, ratio)
        }
        val full = best(0, idx.size)
        val h1 = best(0, idx.size / 2)
        val h2 = best(idx.size / 2, idx.size)
        val sure = full.second >= 1.3f && Math.abs(h1.first - full.first) <= 5 && Math.abs(h2.first - full.first) <= 5
        return Fit(full.first.toLong() * STEP, sure, full.second, h1.first.toLong() * STEP, h2.first.toLong() * STEP, idx.size / 10)
    }
}
