package app.iptvtest

/**
 * Conta da sincronia de legenda, sem nada de Android (testada em app/src/test com um filme de verdade). Há duas réguas:
 * a voz ouvida pelo detector ([decideVoice]) e a legenda embutida no próprio vídeo ([decideFast], depois [decide]).
 * O atraso certo é o que faz a régua e a legenda subirem e descerem juntas; na dúvida, nenhum é aceito.
 */
object SyncMath {
    const val STEP = 100L
    const val CHUNK = 450
    const val MIN_Z = 4.5f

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

    /** Um encaixe pelo detector de voz: [r] = quanto a voz e a legenda andam juntas (0..1); [gap] = folga sobre o 2º melhor. */
    class Match(val offsetSteps: Int, val r: Float, val gap: Float)

    private const val RANGE = 6_000 // procura atrasos de até 10 min

    /** Melhor atraso para os passos ouvidos [idx]. */
    private fun match(idx: IntArray, level: FloatArray, sub: FloatArray): Match {
        val n = idx.size
        var mean = 0f
        for (i in idx) mean += level[i]
        mean /= n
        var sd = 0f
        val v = FloatArray(n) { level[idx[it]] - mean }
        for (x in v) sd += x * x
        val den = Math.sqrt((sd / n).toDouble()).toFloat() + 0.05f
        val last = sub.size - 1
        val rs = FloatArray(2 * RANGE + 1)
        var bi = 0
        for (d in -RANGE..RANGE) {
            var acc = 0f
            var on = 0f
            for (q in 0 until n) {
                val k = idx[q] - d
                if (k in 0..last) {
                    val s = sub[k]
                    acc += v[q] * s
                    on += s
                }
            }
            val mu = on / n
            val r = acc / n / Math.sqrt(maxOf(mu * (1 - mu), 0.03f).toDouble()).toFloat() / den
            rs[d + RANGE] = r
            if (r > rs[bi]) bi = d + RANGE
        }
        var second = -1f
        for (k in rs.indices) if (Math.abs(k - bi) > 15 && rs[k] > second) second = rs[k]
        return Match(bi - RANGE, rs[bi], rs[bi] - second)
    }

    private fun clear(m: Match, n: Int): Boolean = when {
        n < 450 -> false
        n < 900 -> m.r >= 0.50f && m.gap >= 0.20f
        n < 1200 -> m.r >= 0.46f && m.gap >= 0.18f
        else -> m.r >= 0.42f && m.gap >= 0.13f
    }

    /**
     * Procura o atraso (ms) a partir da chance de voz por passo de 0,1 s ([level], NaN = não ouvido). Compara os últimos
     * 3 min ouvidos com a legenda inteira; a exigência cai conforme se ouve mais. Só aceita se o mesmo atraso já tinha
     * vencido com folga também 10, 20 ou 30 s antes: um encaixe por acaso não se repete.
     * [recentOnly]: olha só o último minuto (para notar um corte no meio do vídeo).
     */
    fun decideVoice(level: FloatArray, spans: List<Pair<Long, Long>>, recentOnly: Boolean = false, cache: HashMap<Long, Match>? = null, diag: StringBuilder? = null): Long? {
        if (spans.size < 15) return null
        val heard = IntArray(level.size)
        var nh = 0
        for (i in level.indices) if (!level[i].isNaN()) heard[nh++] = i
        if (nh < 450) {
            diag?.append("pouco som (" + nh / 10 + "s)")
            return null
        }
        val end = (spans.maxOf { it.second } / STEP).toInt() + 1
        val sub = FloatArray(end + 1)
        for ((s0, e0) in spans) {
            if (s0 < 0) continue
            for (k in (s0 / STEP).toInt()..minOf((e0 / STEP).toInt(), end)) sub[k] = 1f
        }
        val win = if (recentOnly) 600 else 1800
        val top = nh / 100 * 100 // conta nova só a cada 10 s de som
        val found = ArrayList<Pair<Match, Int>>()
        for (e in top downTo maxOf(450, top - 300) step 100) {
            val n = minOf(e, win)
            val idx = heard.copyOfRange(e - n, e)
            val key = idx[0] * 200_000L + idx[n - 1]
            val m = cache?.get(key) ?: match(idx, level, sub).also { cache?.put(key, it) }
            found.add(Pair(m, n))
            diag?.append(String.format(java.util.Locale.US, "%.2f/%.2f@%.1fs(%ds) ", m.r, m.gap, m.offsetSteps / 10.0, n / 10))
        }
        val (m, n) = found.firstOrNull() ?: return null
        if (!clear(m, n)) return null
        fun agrees(k: Int): Boolean {
            val o = found.getOrNull(k) ?: return false
            return clear(o.first, o.second) && Math.abs(o.first.offsetSteps - m.offsetSteps) <= 5
        }
        val votes = (1..3).count { agrees(it) }
        if (votes >= 2 || (n >= 1500 && agrees(1))) return m.offsetSteps.toLong() * STEP
        return null
    }

    /** Quantas falas já foram ouvidas (trechos de voz de 0,3 s ou mais, separados por 0,5 s): é o contador da tela. */
    fun bursts(level: FloatArray): Int {
        var count = 0
        var run = 0
        var quiet = 99
        for (x in level) {
            if (!x.isNaN() && x > 0.5f) {
                run++
                if (run == 3 && quiet >= 5) count++
                if (run >= 3) quiet = 0
            } else {
                if (run < 3) quiet += run
                run = 0
                quiet++
            }
        }
        return count
    }
}
