package app.iptvtest

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Teste com um filme de verdade (Tears of Steel, da Blender, licença livre): som Dolby 5.1, som estéreo e legendas
 * oficiais em inglês e português. O CI baixa os arquivos e converte o som; sem eles, o teste não roda.
 * Simula vídeos "editados" (com sobra ou falta de tempo, e com um corte no meio), escuta trechos de 1,5 e 3 min
 * e confere: o app nunca pode aceitar um atraso errado.
 */
class SyncTest {
    private val dir = System.getenv("SYNC_TEST_DIR")?.let { File(it) }

    private fun ts(s: String): Long {
        val m = Regex("(\\d+):(\\d+):(\\d+)[,.](\\d+)").find(s) ?: return -1
        val (h, mi, se, fr) = m.destructured
        return h.toLong() * 3_600_000 + mi.toLong() * 60_000 + se.toLong() * 1000 + fr.padEnd(3, '0').take(3).toLong()
    }

    private fun srt(f: File): List<Pair<Long, Long>> = f.readLines(Charsets.ISO_8859_1).mapNotNull { l ->
        val i = l.indexOf("-->")
        if (i > 0) Pair(ts(l.substring(0, i)), ts(l.substring(i + 3))) else null
    }

    /** Volume da voz a cada 0,1 s do arquivo .f32 (float32 intercalado), em blocos de 1024 quadros como na TV. */
    private fun levels(f: File, rate: Int, ch: Int): FloatArray {
        val perStep = rate / 10
        val sums = ArrayList<Float>()
        val cnts = ArrayList<Int>()
        val block = 1024
        val bytes = ByteArray(block * ch * 4)
        val x = FloatArray(block * ch)
        var frame = 0L
        DataInputStream(BufferedInputStream(FileInputStream(f), 1 shl 20)).use { inp ->
            while (true) {
                val n = try {
                    inp.readFully(bytes)
                    block
                } catch (e: EOFException) {
                    break
                }
                val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                for (k in 0 until n * ch) x[k] = bb.float
                val lv = SyncMath.blockLevel(x, n, ch)
                val i = (frame / perStep).toInt()
                while (sums.size <= i) {
                    sums.add(0f)
                    cnts.add(0)
                }
                sums[i] = sums[i] + lv
                cnts[i] = cnts[i] + 1
                frame += n
            }
        }
        return FloatArray(sums.size) { if (cnts[it] > 0) sums[it] / cnts[it] else Float.NaN }
    }

    /** Por 0,1 s: energia do meio e do lado (pré-ênfase) e do meio filtrado 300-3400 Hz. */
    private fun midSide(f: File): List<FloatArray> {
        val rate = 16000
        val perStep = rate / 10
        val out = ArrayList<FloatArray>()
        val bytes = ByteArray(perStep * 2 * 4)
        var pm = 0f
        var ps = 0f
        // passa-faixa simples: dois filtros de 1ª ordem
        var hpPrevIn = 0f
        var hpPrevOut = 0f
        var lp = 0f
        val aHp = 0.89f // ~300 Hz
        val aLp = 0.75f // ~3400 Hz
        DataInputStream(BufferedInputStream(FileInputStream(f), 1 shl 20)).use { inp ->
            while (true) {
                try {
                    inp.readFully(bytes)
                } catch (e: EOFException) {
                    break
                }
                val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                var em = 0.0
                var es = 0.0
                var eb = 0.0
                for (k in 0 until perStep) {
                    val l = bb.float
                    val r = bb.float
                    val m = (l + r) / 2
                    val sd = (l - r) / 2
                    val dm = m - 0.95f * pm
                    val ds = sd - 0.95f * ps
                    pm = m
                    ps = sd
                    em += dm * dm
                    es += ds * ds
                    val hp = aHp * (hpPrevOut + m - hpPrevIn)
                    hpPrevIn = m
                    hpPrevOut = hp
                    lp += (1 - aLp) * (hp - lp)
                    eb += lp * lp
                }
                out.add(floatArrayOf(Math.sqrt(em / perStep).toFloat(), Math.sqrt(es / perStep).toFloat(), Math.sqrt(eb / perStep).toFloat()))
            }
        }
        return out
    }

    /**
     * Monta o som de um "vídeo editado": [extra] s a mais no começo (negativo = faltando) e, se [cut], 30 s cortados
     * a partir dos 4 min do filme. Só os passos de [w0] a [w0]+[len] (tempo do vídeo) foram "ouvidos".
     */
    private fun scenario(film: FloatArray, extra: Double, cut: Boolean, w0: Int, len: Int): FloatArray {
        val n = film.size + 3000
        val out = FloatArray(n) { Float.NaN }
        for (vi in w0 * 10 until minOf(n, (w0 + len) * 10)) {
            var t = vi - Math.round(extra * 10).toInt() // tempo do filme
            if (cut && t >= 2400) t += 300
            if (t in film.indices) out[vi] = film[t]
        }
        return out
    }

    @Test
    fun filmeDeVerdade() {
        val d = dir ?: return
        val films = mapOf(
            "5.1" to levels(File(d, "tos51.f32"), 16000, 6),
            "estereo" to levels(File(d, "tosst.f32"), 16000, 2),
        )
        val noVoice = levels(File(d, "tosmfx.f32"), 16000, 2)
        for ((k, v) in films + mapOf("mfx" to noVoice)) File(d, "lv_$k.txt").writeText(v.joinToString("\n"))
        // dados para estudar som estéreo: volume do meio (L+R) e do lado (L-R), com e sem filtro de voz
        for (name in listOf("tosst", "tos51down", "tosmfx")) {
            val f = File(d, "$name.f32")
            if (!f.exists()) continue
            File(d, "ms_$name.txt").writeText(midSide(f).joinToString("\n") { it.joinToString(",") })
        }
        val subs = mapOf("en" to srt(File(d, "en.srt")), "pt-br" to srt(File(d, "ptbr.srt")))
        val dur = films.values.first().size * 100L
        val reversed = subs["en"]!!.map { Pair(dur - it.second, dur - it.first) }.sortedBy { it.first }
        println("falas: en=${subs["en"]!!.size} pt-br=${subs["pt-br"]!!.size}; filme ${dur / 1000} s")

        var ok = 0
        var refused = 0
        var wrong = 0
        var t = 0L
        for ((fname, film) in films) for ((sname, sp) in subs) for (extra in doubleArrayOf(0.0, 4.3, -37.6, 125.2)) for (cut in booleanArrayOf(false, true)) {
            for (w0 in intArrayOf(60, 200, 330, 450)) for (len in intArrayOf(90, 180)) {
                val lv = scenario(film, extra, cut, w0, len)
                // depois do corte, o vídeo está 30 s "adiantado" em relação ao filme
                val filmAtEnd = (w0 + len) - extra
                val expected = Math.round((extra - (if (cut && filmAtEnd > 240) 30.0 else 0.0)) * 1000)
                val crosses = cut && (w0 - extra) < 270 && filmAtEnd > 240
                val t0 = System.nanoTime()
                val f = SyncMath.fit(lv, sp)
                t += System.nanoTime() - t0
                val tag = "$fname $sname extra=$extra corte=$cut ouvindo=${w0}s+${len}s"
                if (f == null || !f.sure) {
                    refused++
                    println("RECUSOU  $tag  (melhor=${f?.offsetMs} r=${f?.ratio} metades=${f?.half1Ms}/${f?.half2Ms})")
                } else if (Math.abs(f.offsetMs - expected) <= 500 || crosses) {
                    ok++
                    println("ACERTOU  $tag  achou=${f.offsetMs} certo=$expected r=${f.ratio}")
                } else {
                    wrong++
                    println("ERROU!!  $tag  achou=${f.offsetMs} certo=$expected r=${f.ratio}")
                }
            }
        }
        // sem voz (só música e efeitos) e legenda de outro filme: nada pode ser aceito
        var falsePos = 0
        var neg = 0
        for (w0 in intArrayOf(60, 200, 330, 450)) for (len in intArrayOf(90, 180)) {
            for ((name, lv, sp) in listOf(
                Triple("sem-voz", scenario(noVoice, 0.0, false, w0, len), subs["en"]!!),
                Triple("legenda-errada", scenario(films["5.1"]!!, 0.0, false, w0, len), reversed),
            )) {
                neg++
                val f = SyncMath.fit(lv, sp)
                if (f != null && f.sure && !(name == "sem-voz" && Math.abs(f.offsetMs) <= 500)) {
                    falsePos++
                    println("FALSO!!  $name ${w0}s+${len}s achou=${f.offsetMs} r=${f.ratio}")
                } else {
                    println("ok-neg   $name ${w0}s+${len}s (r=${f?.ratio} sure=${f?.sure})")
                }
            }
        }
        val total = ok + refused + wrong
        println("RESUMO: acertou $ok de $total, recusou $refused, ERROU $wrong; negativos aceitos $falsePos de $neg; tempo médio ${t / total / 1_000_000} ms")
        assertEquals("aceitou atraso errado", 0, wrong)
        assertEquals("aceitou sem ter voz/legenda certa", 0, falsePos)
    }
}
