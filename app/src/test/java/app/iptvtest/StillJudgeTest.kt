package app.iptvtest

import org.junit.Assert.assertEquals
import org.junit.Test

class StillJudgeTest {
    private val n = StillJudge.W * StillJudge.H
    private val rnd = java.util.Random(7)

    /** Cartela com texto + ruído de compressão. */
    private fun card(noise: Int, seed: Int = 1): ByteArray {
        val r = java.util.Random(seed.toLong())
        return ByteArray(n) { i -> (30 + (if ((i / 7 + i / StillJudge.W * seed) % 5 == 0) 150 else 0) + r.nextInt(3) + (if (noise > 0) rnd.nextInt(noise) else 0)).toByte() }
    }

    private fun run(count: Int, f: (Int) -> ByteArray): Pair<StillJudge.Verdict, Int> {
        val j = StillJudge()
        var alive = false
        for (i in 0 until count) {
            val v = j.add(f(i))
            if (v == StillJudge.Verdict.STILL) return Pair(v, i)
            if (v == StillJudge.Verdict.ALIVE) alive = true
        }
        return Pair(if (alive) StillJudge.Verdict.ALIVE else StillJudge.Verdict.UNKNOWN, count)
    }

    @Test
    fun imagemParada() = assertEquals(StillJudge.Verdict.STILL, run(40) { card(3) }.first)

    @Test
    fun videoCurtoRepetindo() = assertEquals(StillJudge.Verdict.STILL, run(60) { card(2, 1 + it % 8) }.first)

    @Test
    fun programaDeVerdade() {
        // apresentador num fundo fixo: só uma parte pequena da imagem mexe
        assertEquals(StillJudge.Verdict.ALIVE, run(400) { t ->
            card(2).also { f -> val r = java.util.Random(t * 31L); for (y in 10 until 16) for (x in 20 until 27) f[y * StillJudge.W + x] = r.nextInt(200).toByte() }
        }.first)
    }

    @Test
    fun telaPretaNaoProvaNada() = assertEquals(StillJudge.Verdict.UNKNOWN, run(60) { ByteArray(n) { 16 } }.first)
}
