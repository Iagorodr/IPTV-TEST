package app.iptvtest

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp

/**
 * Liga o tema do modo infantil: é um estado do Compose, então toda tela que lê uma cor abaixo se refaz
 * sozinha quando a chave muda (antes o app lia um Boolean comum e nada era redesenhado na hora).
 */
object KidsTheme {
    var on by androidx.compose.runtime.mutableStateOf(false)
}

// "Noite carmim" em versão sala escura: quase preto, com um resto de vinho num canto; salmão e vermelho só nos detalhes.
// No infantil o fundo é igualmente escuro (azul-petróleo que vira laranja: duas cores que servem para menina e menino) e a alegria vem dos detalhes coloridos ([KidColors]).
val Bg: Color get() = if (KidsTheme.on) Color(0xFF05131A) else Color(0xFF07090E)
val Panel: Color get() = if (KidsTheme.on) Color(0xFF0D2530) else Color(0xFF12161F)
val PanelAlt: Color get() = if (KidsTheme.on) Color(0xFF17414F) else Color(0xFF232A38)
val Accent: Color get() = if (KidsTheme.on) Color(0xFFFFCB47) else Color(0xFFF59A7B)
val AccentDark: Color get() = if (KidsTheme.on) Color(0xFF6E3D0E) else Color(0xFF45172A)
val Red = Color(0xFFB51A2B)
val Wine = Color(0xFF541A2E)
/** Hierarquia dos textos: título (quase branco, sem ofuscar), leitura (sinopse, explicações) e apoio ([Muted]). */
val TextMain = Color(0xFFF4EEEA)
val TextSoft: Color get() = if (KidsTheme.on) Color(0xFFD2E4E8) else Color(0xFFCBC8CC)
val Gold = Color(0xFFF2C14E)
val Muted: Color get() = if (KidsTheme.on) Color(0xFF9DBFC8) else Color(0xFF9AA1B1)
val ErrorColor = Color(0xFFFF8A8A)
val Good = Color(0xFF3DDC84)
val Lime = Color(0xFF9BE15D)
val Warn = Color(0xFFFFC21A)
val Orange = Color(0xFFFF8A3D)
val FocusRing: Color get() = if (KidsTheme.on) Color(0xFFFFCB47) else Color(0xFFEDE4DF)

/** Fundo dos painéis e etiquetas por cima do vídeo ou de uma capa ([a] = o quanto cobre). */
fun glass(a: Float): Color = Bg.copy(alpha = a)

/** As cores do modo infantil: amarelo, azul, laranja, verde e coral, em rodízio pelos títulos e enfeites. */
val KidColors = listOf(Color(0xFFFFCB47), Color(0xFF4CC9F0), Color(0xFFFF9447), Color(0xFF7BE07B), Color(0xFFFF7D7D))

private val NormalBackground: Brush =
    Brush.linearGradient(colorStops = arrayOf(0f to Color(0xFF07090E), 0.6f to Color(0xFF0A0C13), 1f to Color(0xFF1A0911)))
private val KidsBackground: Brush =
    Brush.linearGradient(colorStops = arrayOf(0f to Color(0xFF05131A), 0.55f to Color(0xFF08202A), 1f to Color(0xFF2E1706)))

/** Fundo de todas as telas: quase preto → um toque de vinho; no modo infantil, azul-petróleo → laranja. */
val AppBackground: Brush get() = if (KidsTheme.on) KidsBackground else NormalBackground

/** Enfeites do modo infantil, bem discretos: faixa colorida no topo e bolinhas nos cantos. No modo normal não faz nada. */
fun Modifier.kidsDecor(): Modifier = drawBehind {
    if (!KidsTheme.on) return@drawBehind
    val w = size.width
    val h = size.height
    val strip = h * 0.008f
    val part = w / KidColors.size
    KidColors.forEachIndexed { i, c ->
        drawRect(c, topLeft = Offset(i * part, 0f), size = Size(part + 1f, strip))
    }
    // x, y e raio em frações da tela; a cor segue o rodízio
    val dots = floatArrayOf(
        0.965f, 0.20f, 0.030f, 0.90f, 0.93f, 0.060f, 0.985f, 0.74f, 0.022f, 0.80f, 0.985f, 0.024f,
        0.012f, 0.90f, 0.036f, 0.10f, 0.985f, 0.018f, 0.55f, 0.99f, 0.020f,
    )
    for (i in 0 until dots.size / 3) {
        drawCircle(KidColors[i % KidColors.size].copy(alpha = 0.16f), radius = dots[i * 3 + 2] * h, center = Offset(dots[i * 3] * w, dots[i * 3 + 1] * h))
    }
}

/**
 * Figtree (Erik Kennedy, licença OFL): letras abertas e números claros, feita para tela. Vem dentro do app, então fica igual
 * em qualquer TV. Só os estilos que o app usa mudam: sem o espaçamento largo do Material e com linhas mais juntas.
 */
private val AppFont = FontFamily(
    Font(R.font.figtree_regular, FontWeight.Normal),
    Font(R.font.figtree_medium, FontWeight.Medium),
    Font(R.font.figtree_semibold, FontWeight.SemiBold),
    Font(R.font.figtree_bold, FontWeight.Bold),
    Font(R.font.figtree_extrabold, FontWeight.ExtraBold),
)

private val AppType: Typography = Typography().let { t ->
    fun TextStyle.app() = copy(fontFamily = AppFont, letterSpacing = 0.1.sp, lineHeight = 1.3.em)
    t.copy(bodyLarge = t.bodyLarge.app(), bodyMedium = t.bodyMedium.app(), bodySmall = t.bodySmall.app(), labelLarge = t.labelLarge.app(), titleMedium = t.titleMedium.app())
}

@Composable
fun AppTheme(content: @Composable () -> Unit) {
    // visual minimalista: todo o texto do app um pouco menor
    val d = androidx.compose.ui.platform.LocalDensity.current
    androidx.compose.runtime.CompositionLocalProvider(
        androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(d.density, d.fontScale * 0.9f),
    ) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Accent,
            background = Bg,
            surface = Panel,
            onSurface = TextMain,
            onBackground = TextMain,
        ),
        typography = AppType,
        content = content,
    )
    }
}
