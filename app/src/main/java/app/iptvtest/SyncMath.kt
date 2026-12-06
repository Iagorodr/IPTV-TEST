package app.iptvtest

/**
 * Conta da sincronia de legenda pelo som, sem nada de Android (é testada no CI com um filme de verdade, em
 * app/src/test). O som vira um "volume da voz" a cada 0,1 s; a legenda vira "tem fala / não tem fala" a cada 0,1 s;
 * o atraso certo é o que faz os dois subirem e descerem juntos.
 *
 * Regra de segurança: o som ouvido é dividido em pedaços de 45 s; cada pedaço acha o seu atraso sozinho, e só se
 * aceita um atraso quando DOIS pedaços diferentes, cada um com um encaixe claro, dão o mesmo resultado (±0,5 s).
 * No teste com o filme (som 5.1, 5.1 convertido para estéreo e mixagem estéreo; legendas em inglês e português;
 * vídeos com 0 s, +4,3 s, −37,6 s e +125,2 s de diferença): 92 de 120 acertos, o resto recusado, nenhum erro; com som
 * sem voz ou legenda de outro filme, nenhum aceito.
 */
object SyncMath {
    const val STEP = 100L
    const val CHUNK = 450
    const val MIN_Z = 4.5f

    /**
     * Volume da voz num bloco de som ([frames] quadros intercalados, valores -1..1).
     * 5.1/7.1: energia do canal central (o das falas). Estéreo: energia do meio (L+R) dividida pela do lado (L−R): a
     * voz fica no meio, música e efeitos se espalham. A diferença entre amostras vizinhas corta graves.
     */
    fun blockLevel(x: FloatArray, frames: Int, channels: Int): Float {
        if (frames <= 0 || channels <= 0) return 0f
        if (channels >= 3) {
            var acc = 0.0
            var prev = 0f
            for (f in 0 until frames) {
                val v = x[f * channels + 2]
                val d = v - 0.95f * prev
                prev = v
                acc += d * d
            }
            return Math.sqrt(acc / frames).toFloat()
        }
        if (channels == 1) {
            var acc = 0.0
            var prev = 0f
            for (f in 0 until frames) {
                val v = x[f]
                val d = v - 0.95f * prev
                prev = v
                acc += d * d
            }
            return Math.sqrt(acc / frames).toFloat()
        }
        var em = 0.0
        var es = 0.0
        var pm = 0f
        var ps = 0f
        for (f in 0 until frames) {
            val l = x[f * channels]
            val r = x[f * channels + 1]
            val m = (l + r) / 2
            val s = (l - r) / 2
            val dm = m - 0.95f * pm
            val ds = s - 0.95f * ps
            pm = m
            ps = s
            em += dm * dm
            es += ds * ds
        }
        return (Math.sqrt(em / frames) / (Math.sqrt(es / frames) + 1e-4)).toFloat()
    }

    class Piece(val offsetSteps: Int, val z: Float)

    /** Atraso de um pedaço: [idx] passos ouvidos (em ordem), [v] som já sem o "fundo", [sub] legenda (média zero). */
    private fun piece(idx: IntArray, v: FloatArray, sub: FloatArray, r: Int): Piece {
        var sd = 0.0
        for (q in idx) sd += (v[q] * v[q]).toDouble()
        val lim = (3 * Math.sqrt(sd / idx.size + 1e-12)).toFloat()
        val vv = FloatArray(idx.size) { v[idx[it]].coerceIn(-lim, lim) }
        val sc = FloatArray(2 * r + 1)
        val last = sub.size - 1
        for (d in -r..r) {
            var t = 0f
            for (q in idx.indices) {
                val k = idx[q] - d
                if (k in 0..last) t += vv[q] * sub[k]
            }
            sc[d + r] = t
        }
        var bi = 0
        var mean = 0.0
        for (k in sc.indices) {
            if (sc[k] > sc[bi]) bi = k
            mean += sc[k]
        }
        mean /= sc.size
        var varr = 0.0
        for (x in sc) varr += (x - mean) * (x - mean)
        val z = ((sc[bi] - mean) / (Math.sqrt(varr / sc.size) + 1e-12)).toFloat()
        return Piece(bi - r, z)
    }

    /**
     * Procura o atraso (ms, a somar na legenda) a partir do som ouvido até agora. [level]: volume da voz por passo de
     * 0,1 s do vídeo (NaN = não ouvido). [spans]: falas (início, fim em ms). Devolve null enquanto não houver dois
     * pedaços concordando. Com [recentOnly], só os pedaços mais recentes contam (para notar um corte no vídeo).
     */
    fun decide(level: FloatArray, spans: List<Pair<Long, Long>>, recentOnly: Boolean = false, rangeMs: Long = 600_000L, cache: HashMap<Int, Piece>? = null, diag: StringBuilder? = null): Long? {
        if (spans.size < 15) return null
        val heard = ArrayList<Int>()
        for (i in level.indices) if (!level[i].isNaN()) heard.add(i)
        if (heard.size < 2 * CHUNK) return null
        val a = FloatArray(level.size) { if (level[it].isNaN()) 0f else Math.log(1e-4 + level[it]).toFloat() }
        // tira o "fundo": média dos 30 s em volta (só do que foi ouvido)
        val cs = DoubleArray(a.size + 1)
        val cc = IntArray(a.size + 1)
        for (i in a.indices) {
            val h = !level[i].isNaN()
            cs[i + 1] = cs[i] + (if (h) a[i] else 0f)
            cc[i + 1] = cc[i] + (if (h) 1 else 0)
        }
        val v = FloatArray(a.size)
        for (i in heard) {
            val lo = maxOf(0, i - 150)
            val hi = minOf(a.size, i + 150)
            v[i] = (a[i] - (cs[hi] - cs[lo]) / maxOf(1, cc[hi] - cc[lo])).toFloat()
        }
        val end = (spans.maxOf { it.second } / STEP).toInt() + 1
        val sub = FloatArray(end + 1)
        for ((s0, e0) in spans) {
            if (s0 < 0) continue
            for (k in (s0 / STEP).toInt()..minOf((e0 / STEP).toInt(), end)) sub[k] = 1f
        }
        val mean = sub.average().toFloat()
        for (k in sub.indices) sub[k] -= mean
        val r = (rangeMs / STEP).toInt()
        val nChunks = heard.size / CHUNK
        val pieces = ArrayList<Piece>()
        val first = if (recentOnly) maxOf(0, nChunks - 2) else 0
        for (c in first until nChunks) {
            val idx = IntArray(CHUNK) { heard[c * CHUNK + it] }
            val key = idx[0] * 31 + idx[CHUNK - 1]
            val p = cache?.get(key) ?: piece(idx, v, sub, r).also { cache?.put(key, it) }
            pieces.add(p)
        }
        if (diag != null) {
            diag.append("pedacos=").append(pieces.size).append(" [")
            for (p in pieces) diag.append(String.format(java.util.Locale.US, "%.1f@%.1fs ", p.z, p.offsetSteps / 10.0))
            diag.append("]")
        }
        // o par concordante mais recente
        for (j in pieces.indices.reversed()) {
            if (pieces[j].z < MIN_Z) continue
            for (i in j - 1 downTo 0) {
                if (pieces[i].z >= MIN_Z && Math.abs(pieces[i].offsetSteps - pieces[j].offsetSteps) <= 5) {
                    return pieces[j].offsetSteps.toLong() * STEP
                }
            }
        }
        return null
    }


    /**
     * Para a legenda embutida (régua limpa, só "tem texto / não tem"): em vez de exigir dois pedaços de 45 s que
     * concordem, junta tudo o que foi visto (até os últimos 4 min) numa conta só e olha só atrasos de até [rangeMs].
     * Aceita se o encaixe for bem acima do acaso ([minZ]) e não estiver na borda da faixa. Testado no CI.
     */
    fun decideFast(level: FloatArray, spans: List<Pair<Long, Long>>, rangeMs: Long = 150_000L, minZ: Float = 6.0f, minSteps: Int = 600, diag: StringBuilder? = null): Long? {
        if (spans.size < 15) return null
        val heardAll = ArrayList<Int>()
        for (i in level.indices) if (!level[i].isNaN()) heardAll.add(i)
        if (heardAll.size < minSteps) return null
        val a = FloatArray(level.size) { if (level[it].isNaN()) 0f else Math.log(1e-4 + level[it]).toFloat() }
        val cs = DoubleArray(a.size + 1)
        val cc = IntArray(a.size + 1)
        for (i in a.indices) {
            val h = !level[i].isNaN()
            cs[i + 1] = cs[i] + (if (h) a[i] else 0f)
            cc[i + 1] = cc[i] + (if (h) 1 else 0)
        }
        val v = FloatArray(a.size)
        for (i in heardAll) {
            val lo = maxOf(0, i - 150)
            val hi = minOf(a.size, i + 150)
            v[i] = (a[i] - (cs[hi] - cs[lo]) / maxOf(1, cc[hi] - cc[lo])).toFloat()
        }
        val end = (spans.maxOf { it.second } / STEP).toInt() + 1
        val sub = FloatArray(end + 1)
        for ((s0, e0) in spans) {
            if (s0 < 0) continue
            for (k in (s0 / STEP).toInt()..minOf((e0 / STEP).toInt(), end)) sub[k] = 1f
        }
        val mean = sub.average().toFloat()
        for (k in sub.indices) sub[k] -= mean
        val r = (rangeMs / STEP).toInt()
        val use = minOf(heardAll.size, 2400)
        val idx = IntArray(use) { heardAll[heardAll.size - use + it] }
        val p = piece(idx, v, sub, r)
        diag?.append(String.format(java.util.Locale.US, "rapido=%.1f@%.1fs(%ds) ", p.z, p.offsetSteps / 10.0, use / 10))
        if (p.z < minZ || Math.abs(p.offsetSteps) >= r - 5) return null
        return p.offsetSteps.toLong() * STEP
    }

    /**
     * Conta quantos trechos de voz (aproximado: música e efeitos também podem contar) já foram ouvidos. Serve só para
     * mostrar o progresso à pessoa; quem decide o ajuste é [decide].
     */
    fun bursts(level: FloatArray): Int {
        val heard = ArrayList<Int>()
        for (i in level.indices) if (!level[i].isNaN()) heard.add(i)
        if (heard.size < 100) return 0
        val a = FloatArray(level.size) { if (level[it].isNaN()) 0f else Math.log(1e-4 + level[it]).toFloat() }
        val cs = DoubleArray(a.size + 1)
        val cc = IntArray(a.size + 1)
        for (i in a.indices) {
            val h = !level[i].isNaN()
            cs[i + 1] = cs[i] + (if (h) a[i] else 0f)
            cc[i + 1] = cc[i] + (if (h) 1 else 0)
        }
        val v = FloatArray(heard.size)
        var sd = 0.0
        for (q in heard.indices) {
            val i = heard[q]
            val lo = maxOf(0, i - 150)
            val hi = minOf(a.size, i + 150)
            v[q] = (a[i] - (cs[hi] - cs[lo]) / maxOf(1, cc[hi] - cc[lo])).toFloat()
            sd += (v[q] * v[q]).toDouble()
        }
        val th = (0.6 * Math.sqrt(sd / v.size)).toFloat()
        var count = 0
        var q = 0
        var lastEnd = -1000
        while (q < v.size) {
            if (v[q] > th) {
                var e = q
                while (e < v.size && v[e] > th) e++
                // trecho de pelo menos 0,4 s e separado do anterior por mais de 0,8 s
                if (e - q >= 4 && q - lastEnd >= 8) count++
                else if (e - q >= 4 && q - lastEnd < 8) { /* mesma fala */ }
                if (e - q >= 4) lastEnd = e
                q = e
            } else q++
        }
        return count
    }
}
