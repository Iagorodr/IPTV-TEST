package app.iptvtest

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.SurfaceView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Decide, só pelas imagens, se um canal está de verdade no ar. Tela de "canal indisponível" é uma imagem parada ou um
 * videozinho curto que se repete; programa de verdade nunca mostra de novo exatamente o mesmo quadro.
 * Recebe um quadro minúsculo em tons de cinza a cada 1,5 s. Sem nada de Android: testado em app/src/test.
 */
class StillJudge {
    enum class Verdict { UNKNOWN, ALIVE, STILL }

    private val past = ArrayList<ByteArray>()
    private var same = 0
    private var fresh = 0

    /** Alguma vez a imagem mudou? (prova de que este aparelho deixa o app enxergar o vídeo) */
    var moved = false
        private set

    fun add(frame: ByteArray): Verdict {
        // quadro todo escuro/liso: intervalo, ou aparelho que não deixa copiar o vídeo. Não prova nada
        var lo = 255
        var hi = 0
        for (b in frame) {
            val v = b.toInt() and 255
            if (v < lo) lo = v
            if (v > hi) hi = v
        }
        if (hi - lo < 24) {
            same = 0
            return Verdict.UNKNOWN
        }
        // compara com o que passou há 3 s ou mais (até 1 min atrás: pega vídeo curto em repetição)
        var seen = false
        for (i in 0 until past.size - 1) if (equal(past[i], frame)) { seen = true; break }
        if (past.isNotEmpty() && !equal(past.last(), frame)) moved = true
        past.add(frame)
        if (past.size > 40) past.removeAt(0)
        if (seen) {
            same++
            fresh = 0
        } else if (past.size > 2) {
            fresh++
            same = 0
        }
        return if (same >= NEED) Verdict.STILL else if (fresh >= 5) Verdict.ALIVE else Verdict.UNKNOWN
    }

    fun reset() {
        past.clear()
        same = 0
        fresh = 0
    }

    companion object {
        const val W = 48
        const val H = 27
        const val STEP_MS = 1_500L
        private const val NEED = 14 // 21 s só com quadros já vistos

        /** Iguais a menos do ruído da compressão: diferença média mínima e quase nenhum ponto realmente mudado. */
        private fun equal(a: ByteArray, b: ByteArray): Boolean {
            var sum = 0
            var big = 0
            for (i in a.indices) {
                val d = Math.abs((a[i].toInt() and 255) - (b[i].toInt() and 255))
                sum += d
                if (d > 14 && ++big > 4) return false
            }
            return sum < a.size * 1.2f
        }
    }
}

/** Fontes que o app viu fora do ar há pouco: vão para o fim da fila e o canal ganha um aviso na lista. */
object OffAir {
    private const val KEEP_MS = 3L * 3_600_000L
    private val at = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** Muda quando uma fonte entra ou sai (a lista de canais se redesenha). */
    var rev by mutableIntStateOf(0)
        private set

    // este aparelho deixa o app enxergar o vídeo? (alguns mandam a imagem direto para a TV e a cópia vem sempre igual)
    private var eyes = false

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("iptv_offair", Context.MODE_PRIVATE)

    fun load(ctx: Context) {
        val now = System.currentTimeMillis()
        for ((k, v) in prefs(ctx).all) {
            if (k == "eyes") eyes = v == true else if (v is Long && now - v in 0..KEEP_MS) at[k] = v
        }
    }

    fun has(id: String): Boolean {
        val t = at[id] ?: return false
        return System.currentTimeMillis() - t in 0..KEEP_MS
    }

    /** Todas as fontes do canal foram vistas fora do ar? */
    fun allOf(ch: Channel): Boolean = ch.sources.isNotEmpty() && ch.sources.all { has(it.id) }

    fun mark(ctx: Context, id: String) {
        at[id] = System.currentTimeMillis()
        save(ctx)
    }

    fun clear(ctx: Context, id: String) {
        if (at.remove(id) != null) save(ctx)
    }

    private fun save(ctx: Context) {
        val now = System.currentTimeMillis()
        val e = prefs(ctx).edit().clear().putBoolean("eyes", eyes)
        for ((k, v) in at) if (now - v < KEEP_MS) e.putLong(k, v)
        e.apply()
        rev++
    }

    /**
     * Olha a imagem de [view] enquanto o canal toca e chama [onStill] uma vez se ele parecer fora do ar, ou [onAlive]
     * quando confirmar que está passando programa. Nada é guardado nem sai do aparelho.
     */
    suspend fun watch(ctx: Context, view: () -> SurfaceView?, playing: () -> Boolean, onAlive: () -> Unit, onStill: () -> Unit) {
        if (Build.VERSION.SDK_INT < 24) return
        val judge = StillJudge()
        val bmp = Bitmap.createBitmap(StillJudge.W, StillJudge.H, Bitmap.Config.ARGB_8888)
        val px = IntArray(StillJudge.W * StillJudge.H)
        val main = Handler(Looper.getMainLooper())
        var toldAlive = false
        delay(2_500)
        while (true) {
            delay(StillJudge.STEP_MS)
            if (!playing()) {
                judge.reset()
                continue
            }
            val v = view() ?: continue
            if (!v.holder.surface.isValid) continue
            val ok = suspendCancellableCoroutine<Boolean> { c ->
                try {
                    PixelCopy.request(v, bmp, { r -> if (c.isActive) c.resume(r == PixelCopy.SUCCESS) }, main)
                } catch (e: Exception) {
                    if (c.isActive) c.resume(false)
                }
            }
            if (!ok) continue
            bmp.getPixels(px, 0, StillJudge.W, 0, 0, StillJudge.W, StillJudge.H)
            val gray = ByteArray(px.size) { i ->
                val p = px[i]
                (((p shr 16 and 255) * 3 + (p shr 8 and 255) * 6 + (p and 255)) / 10).toByte()
            }
            val r = judge.add(gray)
            if (judge.moved && !eyes) {
                eyes = true
                save(ctx)
            }
            if (r == StillJudge.Verdict.ALIVE && !toldAlive) {
                toldAlive = true
                onAlive()
            }
            if (r == StillJudge.Verdict.STILL && eyes) {
                onStill()
                return
            }
        }
    }
}
