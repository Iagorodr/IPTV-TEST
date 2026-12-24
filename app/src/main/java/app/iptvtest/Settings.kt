package app.iptvtest

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

// =========================================================================
// Ajustes: menu à esquerda, blocos à direita. Só entra aqui o que muda alguma coisa de verdade.
// =========================================================================

/** Bloco de um assunto: título, uma linha de explicação e os controles. */
@Composable
private fun Block(title: String, sub: String? = null, content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Panel.copy(alpha = 0.55f))
            .padding(horizontal = 18.dp, vertical = 14.dp),
    ) {
        Text(title, color = TextMain, fontSize = 17.sp, fontWeight = FontWeight.Bold)
        if (sub != null) {
            Spacer(Modifier.height(3.dp))
            Text(sub, color = Muted, fontSize = 14.sp, lineHeight = 19.sp)
        }
        Spacer(Modifier.height(10.dp))
        content()
    }
}

/** Liga/desliga: a linha inteira é o botão, com a chavinha à direita. */
@Composable
private fun SwitchRow(title: String, sub: String, on: Boolean, onChange: (Boolean) -> Unit) {
    val knob by animateDpAsState(if (on) 20.dp else 2.dp, label = "knob")
    FocusBox(shape = RoundedCornerShape(14.dp), focusScale = 1f, onClick = { onChange(!on) }) { focused ->
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(if (focused) PanelAlt else Panel.copy(alpha = 0.55f))
                .padding(horizontal = 18.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(title, color = TextMain, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(3.dp))
                Text(sub, color = if (focused) TextSoft else Muted, fontSize = 14.sp, lineHeight = 19.sp)
            }
            Spacer(Modifier.width(18.dp))
            Box(modifier = Modifier.width(44.dp).height(26.dp).clip(CircleShape).background(if (on) Accent else Color(0xFF3A4356))) {
                Box(Modifier.offset(x = knob, y = 2.dp).size(22.dp).clip(CircleShape).background(if (on) Color(0xFF2A0B14) else TextSoft))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Chips(content: @Composable () -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }
}

@Composable
private fun SectionList(content: LazyListScope.() -> Unit) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(end = 44.dp, top = 4.dp, bottom = 36.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        content = content,
    )
}

/** Botão que pede um segundo toque. Sem o segundo toque em 5 s, volta ao normal (antes ficava armado para sempre). */
@Composable
private fun ConfirmButton(text: String, ask: String, onConfirm: () -> Unit) {
    var armed by remember { mutableStateOf(false) }
    LaunchedEffect(armed) {
        if (armed) {
            delay(5_000)
            armed = false
        }
    }
    TvButton(text = if (armed) ask else text) {
        if (armed) {
            armed = false
            onConfirm()
        } else {
            armed = true
        }
    }
}

private fun listLabel(a: Account, i: Int): String {
    val link = if (a.m3u.isNotEmpty()) a.m3u else a.server
    val host = try {
        java.net.URI(link).host ?: ""
    } catch (e: Exception) {
        ""
    }
    val kind = if (a.m3u.isNotEmpty()) "M3U" else tr("Xtream")
    return tr("Lista {0}  ·  {1}", i + 1, kind) + (if (host.isNotEmpty()) tr("  ·  {0}", host) else "") +
        (if (a.m3u.isEmpty() && a.user.isNotEmpty()) tr("  ·  {0}", a.user) else "")
}

/** Listas guardadas: atualizar, usar, juntar, adicionar e remover. */
@Composable
private fun ListsSection(vm: MainViewModel) {
    val lists = vm.lists
    val cat = vm.catalog
    SectionList {
        item(key = "cat") {
            Block(
                tr("Catálogo"),
                if (cat == null) {
                    tr("Ainda não carregado.")
                } else {
                    tr("{0} filmes · {1} séries · {2} canais · atualizado {3}", cat.movies.size, cat.series.size, cat.channels.size, vm.catalogAgeText())
                },
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    TvButton(text = if (vm.refreshing) tr("Atualizando...") else tr("Atualizar catálogo agora")) {
                        if (!vm.refreshing) vm.loadCatalog(force = true)
                    }
                    TvButton(text = if (lists.isEmpty()) tr("Adicionar lista") else tr("+ Adicionar outra lista")) { vm.startAddList() }
                }
            }
        }
        if (lists.size > 1) {
            item(key = "merge") {
                SwitchRow(tr("Juntar listas"), tr("Mostra o conteúdo de todas as listas num catálogo só."), vm.mergeLists) { vm.setMerge(it) }
            }
        }
        itemsIndexed(lists, key = { i, a -> "list|$i|" + CatalogCache.accKey(a) }) { i, a ->
            val inUse = vm.mergeLists || i == vm.activeList
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(Panel.copy(alpha = 0.55f))
                    .padding(horizontal = 18.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(listLabel(a, i), color = TextMain, fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(2.dp))
                    val empty = vm.mergeLists && vm.listChannelCounts()?.getOrNull(i) == 0
                    Text(
                        if (empty) tr("Lista {0}: {1} canais", i + 1, 0) else if (inUse) tr("Em uso") else tr("Guardada"),
                        color = if (empty) Warn else if (inUse) Accent else Muted,
                        fontSize = 14.sp,
                    )
                    if (inUse && !vm.mergeLists && vm.accountInfo.isNotEmpty()) {
                        Text(vm.accountInfo, color = Muted, fontSize = 13.5.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    }
                }
                if (!vm.mergeLists && i != vm.activeList) TvButton(text = tr("Usar esta")) { vm.selectList(i) }
                ConfirmButton(tr("Remover"), tr("Confirmar remover?")) { vm.removeList(i) }
            }
        }
    }
}

/** Países do conteúdo: só aparece quando a lista realmente tem mais de um. */
@Composable
private fun CountrySection(vm: MainViewModel) {
    val stats = remember(vm.catalog) { vm.countryStats() }
    @Suppress("UNUSED_VARIABLE") val rev = vm.dataRev // refaz a tela quando a escolha muda
    val picked = vm.user.countryFilter.toSet()
    SectionList {
        item(key = "pais") {
            Block(tr("País"), tr("Escolha o que quer ver: o resto da lista fica escondido.")) {
                Chips {
                    ChipItem(text = tr("Mostrar tudo"), selected = picked.isEmpty()) { vm.setCountryFilter(emptySet()) }
                    for ((code, n) in stats) {
                        val on = picked.contains(code)
                        ChipItem(text = Countries.label(code) + "  ·  " + n.first + tr(" títulos, ") + n.second + tr(" canais"), selected = on) {
                            vm.setCountryFilter(if (on) picked - code else picked + code)
                        }
                    }
                }
            }
        }
    }
}

/** Jogos: times, ligas e países das emissoras. */
@Composable
private fun GamesSection(vm: MainViewModel) {
    @Suppress("UNUSED_VARIABLE") val rev = vm.dataRev
    val t = remember(BroadcastStore.rev) { BroadcastStore.table }
    val manual = vm.user.bcCountries.toList()
    SectionList {
        item(key = "times") {
            val none = vm.favTeams.isEmpty() && vm.favLeagues.isEmpty()
            Block(
                tr("Times e ligas favoritos"),
                if (none) tr("Nada escolhido. Os jogos de times e ligas aparecem no topo do Início.")
                else tr("{0}/5 times · {1}/{2} ligas · os jogos aparecem no topo do Início.", vm.favTeams.size, vm.favLeagues.size, SportsData.MAX_LEAGUES),
            ) {
                if (!none) {
                    Text(
                        (vm.favTeams.map { it.short } + vm.favLeagues.map { SportsData.leagueLabel(it, it) }).joinToString("  ·  "),
                        color = TextMain,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(bottom = 10.dp),
                    )
                }
                TvButton(text = if (none) tr("Escolher times e ligas") else tr("Trocar times e ligas")) { vm.openPicker() }
            }
        }
        item(key = "onde") {
            Block(
                tr("Onde passa"),
                tr("De quais países mostrar as emissoras de cada jogo (até 3). No automático, valem os países dos seus canais.") +
                    "\n" + tr("Agora: {0} · tabela de {1}", BroadcastStore.countriesLine(), t.updatedPretty()),
            ) {
                Chips {
                    ChipItem(text = tr("Automático"), selected = manual.isEmpty()) { vm.setBroadcastCountries(emptyList()) }
                    for (c in BroadcastStore.COUNTRIES.distinctBy { it.first }) {
                        val on = manual.contains(c.first)
                        ChipItem(text = c.second, selected = on) {
                            vm.setBroadcastCountries(if (on) manual - c.first else if (manual.size >= 3) manual else manual + c.first)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LiveSection(vm: MainViewModel) {
    @Suppress("UNUSED_VARIABLE") val rev = vm.dataRev
    // lidos aqui fora de propósito: dentro da lista a tela não se refazia quando a escolha mudava
    val stable = vm.user.stabilityFirst
    val auto = vm.user.autoSwitch
    SectionList {
        item(key = "prio") {
            Block(tr("Priorizar"), tr("Quando um canal tem várias fontes, o app escolhe a melhor para você.")) {
                Chips {
                    ChipItem(text = tr("Estabilidade"), selected = stable) { vm.setStabilityFirst(true) }
                    ChipItem(text = tr("Qualidade máxima"), selected = !stable) { vm.setStabilityFirst(false) }
                }
            }
        }
        item(key = "auto") {
            SwitchRow(tr("Trocar de fonte sozinho se travar"), tr("Desligado, o app espera na mesma fonte até você trocar."), auto) { vm.setAutoSwitch(it) }
        }
    }
}

@Composable
private fun ProfileSection(vm: MainViewModel) {
    @Suppress("UNUSED_VARIABLE") val rev = vm.dataRev
    var name by rememberSaveable { mutableStateOf(vm.user.profileName) }
    var lang by rememberSaveable { mutableStateOf(vm.user.profileLang.ifEmpty { detectLang(vm.deviceLang()) }) }
    var saved by remember { mutableStateOf(vm.user.profileName) }
    val tz = vm.user.tzId
    val clock = remember(AppTz.rev) { SportsTime.clock(System.currentTimeMillis(), java.util.TimeZone.getDefault()) }
    SectionList {
        item(key = "nome") {
            Block(tr("Seu nome")) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(value = name, onValueChange = { name = it }, singleLine = true, colors = fieldColors(), modifier = Modifier.width(320.dp))
                    val same = name.trim() == saved.trim()
                    TvButton(text = if (same && saved.isNotBlank()) tr("Salvo.") else tr("Salvar"), primary = !same && name.isNotBlank()) {
                        if (name.isNotBlank()) {
                            vm.updateProfile(name.trim(), lang)
                            saved = name.trim()
                        }
                    }
                }
            }
        }
        item(key = "idioma") {
            Block(tr("Idioma")) {
                Chips {
                    for ((tag, label) in APP_LANGS) ChipItem(text = label, selected = lang == tag) {
                        lang = tag
                        vm.updateProfile(vm.user.profileName, tag)
                    }
                }
            }
        }
        item(key = "fuso") {
            Block(tr("Fuso horário"), tr("Agora são {0}. Mude só se os jogos aparecerem na hora errada.", clock)) {
                Chips {
                    for (o in AppTz.OPTIONS.distinctBy { it.first }) ChipItem(text = tr(o.second), selected = tz == o.first) { vm.setTimeZone(o.first) }
                }
            }
        }
        item(key = "generos") { Block(tr("Gêneros preferidos (até 3)")) { GenreChips(vm) } }
    }
}

/** Rótulo mostrado para cada tipo de mensagem do Fale com a gente. */
private fun feedbackKindLabel(kind: String): String = when (kind) {
    "problema" -> tr("Problema")
    "melhoria" -> tr("Melhoria")
    "elogio" -> tr("Elogio")
    else -> tr("Outro")
}

/** "03/11 20:49" na hora do aparelho, a partir de milissegundos UTC. */
private fun feedbackWhen(ms: Long): String {
    if (ms <= 0L) return ""
    return java.text.SimpleDateFormat("dd/MM HH:mm", java.util.Locale.getDefault()).format(java.util.Date(ms))
}

/** Fale com a gente: QR code que abre a página no celular e o que este aparelho já mandou (com a resposta). */
@Composable
private fun FeedbackSection(vm: MainViewModel) {
    // confere ao abrir e de novo a cada 20 s, para a resposta aparecer sozinha
    LaunchedEffect(Unit) {
        while (true) {
            vm.loadFeedbackHistory()
            delay(20_000)
        }
    }
    SectionList {
        item(key = "qr") {
            Block(tr("Fale com a gente"), tr("Problema, ideia, elogio ou apoio a quem fez o app.")) {
                Row(horizontalArrangement = Arrangement.spacedBy(26.dp), verticalAlignment = Alignment.CenterVertically) {
                    QrCode(text = vm.feedbackUrl(), modifier = Modifier.size(168.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(9.dp), modifier = Modifier.widthIn(max = 420.dp)) {
                        Text(tr("1. Aponte a câmera do celular para o QR code."), color = TextMain, fontSize = 15.5.sp)
                        Text(tr("2. Escreva sua mensagem e toque em Enviar."), color = TextMain, fontSize = 15.5.sp)
                        Text(tr("3. A resposta aparece aqui na TV e na mesma página do celular."), color = TextMain, fontSize = 15.5.sp)
                    }
                }
            }
        }
        // cada mensagem recebe o foco, para dar para descer a lista com o controle
        items(vm.feedbackHistory) { f ->
            FocusBox(shape = RoundedCornerShape(14.dp), focusScale = 1f, onClick = {}) { focused ->
                Column(modifier = Modifier.fillMaxWidth().background(if (focused) PanelAlt else Panel.copy(alpha = 0.55f)).padding(horizontal = 18.dp, vertical = 14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(feedbackKindLabel(f.kind), color = Accent, fontSize = 13.5.sp, fontWeight = FontWeight.Bold)
                        Spacer(Modifier.weight(1f))
                        Text(feedbackWhen(f.createdAt), color = Muted, fontSize = 13.5.sp)
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(f.message, color = TextMain, fontSize = 15.sp, maxLines = 6, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(6.dp))
                    val reply = f.reply
                    if (reply != null) {
                        Text(tr("Resposta") + " · " + feedbackWhen(f.repliedAt), color = Accent, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        Text(reply, color = TextMain, fontSize = 15.sp)
                    } else {
                        Text(tr("Aguardando resposta"), color = Muted, fontSize = 13.5.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun AboutSection(vm: MainViewModel) {
    SectionList {
        item(key = "versao") {
            Block(tr("Versão instalada: build ") + vm.installedBuild(), vm.updateMsg) {
                TvButton(text = tr("Procurar atualização")) { vm.checkUpdate(manual = true) }
            }
        }
        item(key = "codigo") {
            Block(tr("Código deste aparelho"), tr("Se precisar de ajuda, passe este código a quem te deu o app.")) {
                Text(vm.deviceCode(), color = TextMain, fontSize = 24.sp, fontWeight = FontWeight.Medium, letterSpacing = 4.sp)
            }
        }
        item(key = "apoio") {
            Row(
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Panel.copy(alpha = 0.55f)).padding(horizontal = 18.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(tr("Apoiar o projeto"), color = TextMain, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(3.dp))
                    Text(tr("Curtiu o app? Aponte o celular aqui e doe pelo PayPal. Qualquer valor ajuda a manter tudo no ar."), color = Muted, fontSize = 14.sp, lineHeight = 19.sp)
                }
                Spacer(Modifier.width(24.dp))
                QrCode(text = DONATE_URL, modifier = Modifier.size(104.dp))
            }
        }
        item(key = "tmdb") {
            Text(tr("Capas e sinopses extras: este produto usa a API do TMDB, mas não é endossado nem certificado pelo TMDB."), color = Muted, fontSize = 12.5.sp)
        }
    }
}

/** Um item do menu lateral: o conteúdo ao lado muda assim que o cursor chega nele. */
@Composable
private fun SideItem(text: String, selected: Boolean, focusRequester: FocusRequester, onFocus: () -> Unit) {
    Box(modifier = Modifier.onFocusChanged { if (it.hasFocus) onFocus() }) {
        FocusBox(shape = RoundedCornerShape(10.dp), focusScale = 1f, focusRequester = focusRequester, onClick = onFocus) { focused ->
            Text(
                text,
                color = if (selected || focused) TextMain else Muted,
                fontSize = 16.sp,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .fillMaxWidth()
                    .background(if (focused) PanelAlt else if (selected) Accent.copy(alpha = 0.20f) else Color.Transparent)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            )
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun SettingsTab(vm: MainViewModel) {
    @Suppress("UNUSED_VARIABLE") val rev = vm.dataRev
    val kids = vm.user.kidsMode
    val manyCountries = remember(vm.catalog) { vm.countryStats().size > 1 }
    val menu = buildList {
        add("listas" to tr("Listas"))
        if (manyCountries || vm.user.countryFilter.isNotEmpty()) add("pais" to tr("País"))
        if (!kids) add("jogos" to tr("Jogos"))
        add("vivo" to tr("Canais ao vivo"))
        if (!kids) add("gravacoes" to tr("Gravações"))
        add("perfil" to tr("Perfil"))
        add("fale" to tr("Fale com a gente"))
        add("sobre" to tr("Sobre"))
    }
    val section = if (menu.any { it.first == vm.settingsSection }) vm.settingsSection else menu[0].first
    val fr = remember { HashMap<String, FocusRequester>() }
    Column(modifier = Modifier.fillMaxSize()) {
        TopNav(vm)
        Row(modifier = Modifier.fillMaxSize().padding(start = 40.dp, top = 10.dp)) {
            Column(
                // ao entrar no menu (vindo de cima ou do conteúdo), o cursor cai no item aberto, sem trocar de assunto sem querer
                modifier = Modifier
                    .width(204.dp)
                    .padding(end = 18.dp)
                    .focusProperties { enter = { fr[section] ?: FocusRequester.Default } }
                    .focusGroup(),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                for ((id, label) in menu) SideItem(label, section == id, fr.getOrPut(id) { FocusRequester() }) { vm.settingsSection = id }
            }
            Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                when (section) {
                    "listas" -> ListsSection(vm)
                    "pais" -> CountrySection(vm)
                    "jogos" -> GamesSection(vm)
                    "vivo" -> LiveSection(vm)
                    "gravacoes" -> RecordingsSection(vm)
                    "perfil" -> ProfileSection(vm)
                    "fale" -> FeedbackSection(vm)
                    else -> AboutSection(vm)
                }
            }
        }
    }
}
