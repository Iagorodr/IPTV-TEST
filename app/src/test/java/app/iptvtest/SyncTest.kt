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
        // a legenda em português deste filme usa "->" em vez de "-->"
        val i = l.indexOf("->")
        if (i > 0 && Regex("\\d+:\\d+:\\d+").containsMatchIn(l)) Pair(ts(l.substring(0, i)), ts(l.substring(i + 2))) else null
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

    /** Simula o app: ouve a partir de [w0] e, a cada 10 s, tenta decidir (até 6 min). Devolve (atraso, segundos) ou null. */
    private fun listen(film: FloatArray, sp: List<Pair<Long, Long>>, extra: Double, cut: Boolean, w0: Int): Pair<Long, Int>? {
        val cache = HashMap<Int, SyncMath.Piece>()
        var t = 60
        while (t <= 360) {
            val off = SyncMath.decide(scenario(film, extra, cut, w0, t), sp, cache = cache)
            if (off != null) return Pair(off, t)
            t += 10
        }
        return null
    }

    @Test
    fun filmeDeVerdade() {
        val d = dir ?: return
        val films = linkedMapOf(
            "5.1" to levels(File(d, "tos51.f32"), 16000, 6),
            "5.1-em-estereo" to levels(File(d, "tos51down.f32"), 16000, 2),
            "mix-estereo" to levels(File(d, "tosst.f32"), 16000, 2),
        )
        val noVoice = levels(File(d, "tosmfx.f32"), 16000, 2)
        val subs = mapOf("en" to srt(File(d, "en.srt")), "pt-br" to srt(File(d, "ptbr.srt")))
        val dur = films.values.first().size * 100L
        val reversed = subs["en"]!!.map { Pair(dur - it.second, dur - it.first) }.sortedBy { it.first }
        println("falas: en=${subs["en"]!!.size} pt-br=${subs["pt-br"]!!.size}; filme ${dur / 1000} s")

        var wrong = 0
        for ((fname, film) in films) {
            var ok = 0
            var refused = 0
            val times = ArrayList<Int>()
            for ((sname, sp) in subs) for (extra in doubleArrayOf(0.0, 4.3, -37.6, 125.2)) for (w0 in intArrayOf(0, 100, 200, 300, 400)) {
                val r = listen(film, sp, extra, false, w0)
                val expected = Math.round(extra * 1000)
                val tag = "$fname $sname diferença=${extra}s começou=${w0}s"
                if (r == null) {
                    refused++
                    println("RECUSOU  $tag")
                } else if (Math.abs(r.first - expected) <= 500) {
                    ok++
                    times.add(r.second)
                    println("ACERTOU  $tag  achou=${r.first} ms em ${r.second}s")
                } else {
                    wrong++
                    println("ERROU!!  $tag  achou=${r.first} certo=$expected")
                }
            }
            times.sort()
            println("RESUMO $fname: acertou $ok, recusou $refused; tempo típico ${times.getOrNull(times.size / 2)} s")
        }
        // vídeo com 30 s cortados aos 4 min: ouvindo depois do corte, o atraso tem que ser o de depois do corte
        for ((fname, film) in films) for (w0 in intArrayOf(300, 400)) {
            val r = listen(film, subs["en"]!!, 0.0, true, w0)
            val tag = "$fname corte começou=${w0}s"
            if (r == null) println("RECUSOU  $tag")
            else if (Math.abs(r.first + 30_000) <= 500) println("ACERTOU  $tag achou=${r.first}")
            else {
                wrong++
                println("ERROU!!  $tag achou=${r.first} certo=-30000")
            }
        }
        var falsePos = 0
        var neg = 0
        for (w0 in intArrayOf(0, 100, 200, 300, 400)) {
            for ((name, lv, sp) in listOf(
                Triple("sem-voz", noVoice, subs["en"]!!),
                Triple("legenda-errada(5.1)", films["5.1"]!!, reversed),
                Triple("legenda-errada(estereo)", films["mix-estereo"]!!, reversed),
            )) {
                neg++
                val r = listen(lv, sp, 0.0, false, w0)
                if (r != null) {
                    falsePos++
                    println("FALSO!!  $name ${w0}s achou=${r.first}")
                } else {
                    println("ok-neg   $name ${w0}s")
                }
            }
        }
        println("RESUMO FINAL: erros $wrong; negativos aceitos $falsePos de $neg")
        assertEquals("aceitou atraso errado", 0, wrong)
        assertEquals("aceitou sem ter voz/legenda certa", 0, falsePos)
    }

    /**
     * Legenda embutida no vídeo como régua (aparece/some junto com a fala): usa as legendas oficiais do filme, a inglesa
     * como se fosse a embutida do vídeo "editado" e a portuguesa como a baixada. Nunca pode aceitar atraso errado.
     */
    @Test
    fun legendaEmbutida() {
        val d = dir ?: return
        val en = srt(File(d, "en.srt"))
        val pt = srt(File(d, "ptbr.srt"))
        val dur = en.maxOf { it.second }
        val reversed = en.map { Pair(dur - it.second, dur - it.first) }.sortedBy { it.first }
        fun present(sp: List<Pair<Long, Long>>, extra: Double, w0: Int, len: Int): FloatArray {
            val n = (dur / 100).toInt() + 3000
            val out = FloatArray(n) { Float.NaN }
            val on = BooleanArray(n + 1)
            for ((a, b) in sp) for (k in (a / 100).toInt()..minOf((b / 100).toInt(), n - 1)) on[k] = true
            for (vi in w0 * 10 until minOf(n, (w0 + len) * 10)) {
                val t = vi - Math.round(extra * 10).toInt()
                out[vi] = if (t in 0 until n && on[t]) 1f else 0f
            }
            return out
        }
        var ok = 0
        var refused = 0
        var wrong = 0
        val times = ArrayList<Int>()
        for (extra in doubleArrayOf(0.0, 4.3, -37.6, 125.2)) for (w0 in intArrayOf(0, 100, 200, 300, 400)) {
            val cache = HashMap<Int, SyncMath.Piece>()
            var got: Pair<Long, Int>? = null
            var t = 60
            while (t <= 360 && got == null) {
                val off = SyncMath.decide(present(en, extra, w0, t), pt, cache = cache)
                if (off != null) got = Pair(off, t)
                t += 10
            }
            val expected = Math.round(extra * 1000)
            if (got == null) { refused++; println("TEXTO RECUSOU diferença=${extra}s começou=${w0}s") }
            else if (Math.abs(got.first - expected) <= 500) { ok++; times.add(got.second); println("TEXTO ACERTOU diferença=${extra}s começou=${w0}s em ${got.second}s") }
            else { wrong++; println("TEXTO ERROU!! diferença=${extra}s começou=${w0}s achou=${got.first} certo=$expected") }
        }
        times.sort()
        println("RESUMO TEXTO: acertou $ok, recusou $refused, errou $wrong; tempo típico ${times.getOrNull(times.size / 2)} s")
        var falsePos = 0
        for (w0 in intArrayOf(0, 100, 200, 300, 400)) {
            val cache = HashMap<Int, SyncMath.Piece>()
            var t = 60
            while (t <= 360) {
                if (SyncMath.decide(present(reversed, 0.0, w0, t), pt, cache = cache) != null) { falsePos++; println("TEXTO FALSO!! legenda-errada ${w0}s em ${t}s"); break }
                t += 10
            }
        }
        println("RESUMO TEXTO NEGATIVOS aceitos: $falsePos de 5")
        // versão rápida (tudo numa conta só, atrasos até 150 s): os casos com diferença de até 150 s
        var fastOk = 0
        var fastRefused = 0
        var fastWrong = 0
        val ft = ArrayList<Int>()
        for (extra in doubleArrayOf(0.0, 4.3, -37.6, 125.2, 25.5)) for (w0 in intArrayOf(0, 100, 200, 300, 400)) {
            var got: Pair<Long, Int>? = null
            var t = 30
            while (t <= 240 && got == null) {
                val off = SyncMath.decideFast(present(en, extra, w0, t), pt)
                if (off != null) got = Pair(off, t)
                t += 10
            }
            val expected = Math.round(extra * 1000)
            if (got == null) { fastRefused++; println("RAPIDO RECUSOU diferença=${extra}s começou=${w0}s") }
            else if (Math.abs(got.first - expected) <= 500) { fastOk++; ft.add(got.second); println("RAPIDO ACERTOU diferença=${extra}s começou=${w0}s em ${got.second}s") }
            else { fastWrong++; println("RAPIDO ERROU!! diferença=${extra}s começou=${w0}s achou=${got.first} certo=$expected") }
        }
        ft.sort()
        println("RESUMO RAPIDO: acertou $fastOk, recusou $fastRefused, errou $fastWrong; tempo típico ${ft.getOrNull(ft.size / 2)} s")
        var fastFalse = 0
        for (w0 in intArrayOf(0, 100, 200, 300, 400)) {
            var t = 30
            while (t <= 240) {
                if (SyncMath.decideFast(present(reversed, 0.0, w0, t), pt) != null) { fastFalse++; println("RAPIDO FALSO!! legenda-errada ${w0}s em ${t}s"); break }
                t += 10
            }
        }
        println("RESUMO RAPIDO NEGATIVOS aceitos: $fastFalse de 5")
        assertEquals("rápido aceitou atraso errado", 0, fastWrong)
        assertEquals("rápido aceitou legenda errada", 0, fastFalse)
        assertEquals("aceitou atraso errado (texto)", 0, wrong)
        assertEquals("aceitou legenda errada (texto)", 0, falsePos)
    }
}
