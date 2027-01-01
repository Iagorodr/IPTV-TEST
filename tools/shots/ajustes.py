#!/usr/bin/env python3
"""Mexe em cada opção dos Ajustes só com o controle (setas, OK, Voltar) e confere se ela foi mesmo gravada no aparelho.
Roda dentro do emulador, com o app já aberto no Início. Resultado em shots/ajustes.txt; uma captura por assunto."""
import re, subprocess, sys, time, xml.etree.ElementTree as ET

PKG = "app.iptvtest"
log = open("shots/ajustes.txt", "w", encoding="utf-8")
bad = 0

def sh(*a, t=40):
    try:
        return subprocess.run(["adb", *a], capture_output=True, timeout=t).stdout
    except subprocess.TimeoutExpired:
        return b""

def say(ok, what, extra=""):
    global bad
    bad += 0 if ok else 1
    line = ("OK     " if ok else "FALHOU ") + what + ("  [" + str(extra)[:260] + "]" if extra and not ok else "")
    print(line, flush=True); log.write(line + "\n"); log.flush()

def key(k, wait=0.6): sh("shell", "input", "keyevent", str(k)); time.sleep(wait)
UP, DOWN, LEFT, RIGHT, OK, BACK = 19, 20, 21, 22, 23, 4

def dump():
    """[(texto, x1, y1, x2, y2)] e a caixa de quem está com o foco."""
    for _ in range(5):
        sh("shell", "rm", "-f", "/sdcard/u.xml"); sh("shell", "uiautomator", "dump", "/sdcard/u.xml")
        raw = sh("exec-out", "cat", "/sdcard/u.xml").decode("utf-8", "replace")
        if "<hierarchy" in raw:
            break
        time.sleep(1)
    else:
        return [], None
    items, foc = [], None
    for n in ET.fromstring(raw[raw.index("<"):]).iter("node"):
        b = tuple(map(int, re.findall(r"-?\d+", n.get("bounds"))))
        t = n.get("text") or ""
        if t: items.append((t, *b))
        if n.get("focused") == "true":
            if foc is None or (b[2]-b[0])*(b[3]-b[1]) <= (foc[2]-foc[0])*(foc[3]-foc[1]): foc = b
    return items, foc

def texts(): return " | ".join(i[0] for i in dump()[0])

def focused():
    it, f = dump()
    return " ".join(i[0] for i in it if f and i[1] >= f[0]-2 and i[2] >= f[1]-2 and i[3] <= f[2]+2 and i[4] <= f[3]+2) if f else ""

SIDE = 470  # à esquerda disto fica o menu lateral; acima de TOPO, o menu do topo
TOPO = 130

def goto(label, exact=True, steps=40, where="conteudo"):
    """Leva o cursor até o texto só com as setas, como uma pessoa faria. Devolve True se chegou."""
    last, stuck = None, 0
    def area(x, y): return "topo" if y < TOPO else "menu" if x < SIDE else "conteudo"
    for _ in range(steps):
        it, f = dump()
        if not f: key(DOWN); continue
        m = [i for i in it if (i[0] == label if exact else label in i[0]) and area(i[1], i[2]) == where]
        here = area(f[0], f[1])
        if here != where:
            if where == "topo": key(UP)
            elif here == "topo": key(DOWN)
            else: key(RIGHT if where == "conteudo" else LEFT)
            continue
        if not m: key(DOWN); continue
        x, y = (m[0][1]+m[0][3])/2, (m[0][2]+m[0][4])/2
        if f[0]-2 <= x <= f[2]+2 and f[1]-2 <= y <= f[3]+2: return True
        stuck = stuck+1 if last == f else 0
        last = f
        if y > f[3]: k = DOWN
        elif y < f[1]: k = UP
        else: k = RIGHT if x > (f[0]+f[2])/2 else LEFT
        if stuck % 2: k = {DOWN: RIGHT, UP: LEFT, RIGHT: DOWN, LEFT: UP}[k]
        key(k)
    return False

def press(label, wait=1.5, **kw):
    if not goto(label, **kw): return False
    key(OK, wait); return True

def pref(f="iptv_user"): return sh("shell", "run-as " + PKG + " cat shared_prefs/" + f + ".xml").decode("utf-8", "replace")
def shot(n): open("shots/" + n + ".png", "wb").write(sh("exec-out", "screencap", "-p"))
def section(name):
    r = goto(name, where="menu"); time.sleep(1.2); return r
def ajustes():
    goto("Infantil", where="topo"); key(LEFT); key(OK, 2.5)
def saved(what, pat, f="iptv_user"):
    time.sleep(0.8); p = pref(f); say(re.search(pat, p) is not None, what, p)

# ------- chega nos Ajustes
for _ in range(7): key(UP, 0.4)
say(goto("Infantil", where="topo"), "menu do topo alcança o botão Infantil")
say("Gravações" not in texts(), "Gravações saiu do menu do topo")
key(LEFT); key(OK, 2.5)
say("Fale com a gente" in texts(), "engrenagem abre os Ajustes", texts())
key(DOWN); say(focused() == "+ Adicionar outra lista", "do topo, o cursor desce para o conteúdo", focused())
key(LEFT); key(LEFT); say(focused() == "Listas", "Esquerda leva ao menu lateral", focused())
shot("40_listas")

# ------- País
if section("País"):
    shot("41_pais")
    it, _ = dump(); c = next((i[0] for i in it if "canais" in i[0] and "·" in i[0]), None)
    say(c and press(c, 3), "País: escolher um país", c); saved("País: ficou gravado", r'cfilter">\s*<string>')
    say(press("Mostrar tudo", 3), "País: Mostrar tudo"); say(not re.search(r'cfilter">\s*<string>', pref()), "País: filtro desfeito")
else: say(False, "seção País aparece")

# ------- Jogos
say(section("Jogos"), "seção Jogos"); shot("42_jogos")
say(press("Portugal"), "Jogos: país Portugal"); saved("Jogos: país gravado", r'"bcs">[^<]*PT')
say(press("Automático"), "Jogos: país automático"); say(not re.search(r'"bcs">[^<]', pref()), "Jogos: automático gravado", pref())
say(press("Escolher times e ligas", 3), "Jogos: abre a escolha de times"); say("Concluir" in texts(), "Jogos: tela de times aberta", texts()); shot("42b_times")
say(goto("Arábia Saudita", steps=60), "Jogos: Arábia Saudita na escolha de times"); key(OK, 7); t = texts(); shot("42c_saudita")
say("Liga Saudita" in t and ("Nassr" in t or "Hilal" in t or "Ahli" in t), "Jogos: times sauditas carregam", t); key(BACK, 2)
key(BACK, 2); say("Onde passa" in texts(), "Jogos: Voltar retorna aos Ajustes", texts())

# ------- Ao vivo
say(section("Canais ao vivo"), "seção Canais ao vivo"); shot("43_vivo")
say(press("Qualidade máxima"), "Ao vivo: priorizar qualidade"); saved("Ao vivo: qualidade gravada", r'"stab" value="false"')
say(press("Estabilidade"), "Ao vivo: priorizar estabilidade"); saved("Ao vivo: estabilidade gravada", r'"stab" value="true"')
say(press("Trocar de fonte sozinho se travar"), "Ao vivo: chavinha da troca"); saved("Ao vivo: troca desligada", r'"auto" value="false"'); shot("43b_vivo")
key(OK, 1); saved("Ao vivo: troca ligada de novo", r'"auto" value="true"')
key(LEFT); say(focused() == "Canais ao vivo", "voltar ao menu lateral cai no mesmo assunto", focused())

# ------- Gravações
say(section("Gravações"), "seção Gravações"); say("Agendar gravação" in texts(), "Gravações: mostra a página", texts()); shot("44_gravacoes")
say(press("+ Agendar gravação", 3), "Gravações: abre o agendamento"); shot("44b_agendar"); say("Fale com a gente" not in texts(), "Gravações: pede o canal")
key(BACK, 2.5); say("Fale com a gente" in texts() and "Agendar gravação" in texts(), "Gravações: Voltar retorna à seção", texts())

# ------- Perfil
say(section("Perfil"), "seção Perfil"); shot("45_perfil")
say(press("English", 3), "Perfil: trocar idioma"); saved("Perfil: idioma gravado", r'"plang">en'); say("Recordings" in texts(), "Perfil: menus em inglês na hora", texts()); shot("45b_ingles")
say(press("Português", 3, exact=False), "Perfil: voltar ao português"); saved("Perfil: português gravado", r'"plang">pt-BR')
say(press("Lisboa"), "Perfil: fuso Lisboa"); saved("Perfil: fuso gravado", r'"tz">Europe/Lisbon')
say(press("Automático (do aparelho)"), "Perfil: fuso automático"); say(not re.search(r'"tz">[^<]', pref()), "Perfil: fuso automático gravado")
a = pref(); say(press("Terror"), "Perfil: gênero preferido"); time.sleep(1); say("Terror" in pref() and pref() != a, "Perfil: gênero gravado"); shot("45c_perfil")

# ------- Fale e Sobre
say(section("Fale com a gente"), "seção Fale com a gente"); shot("46_fale")
say(section("Sobre"), "seção Sobre"); shot("47_sobre")
say(press("Procurar atualização", 5), "Sobre: procurar atualização"); t = texts(); shot("47b_sobre")
say("Atualizar agora" in t or "mais recente" in t, "Sobre: responde com a versão", t)
if "Atualizar agora" in t: key(BACK, 2)
sh("shell", "svc", "wifi", "disable"); sh("shell", "svc", "data", "disable"); time.sleep(3)
press("Procurar atualização", 8); t = texts()
say("Não consegui conferir" in t, "Sobre: sem internet avisa a verdade", t); shot("47c_sem_internet")
sh("shell", "svc", "wifi", "enable"); sh("shell", "svc", "data", "enable"); time.sleep(8)

# ------- Listas (por último: juntar recarrega tudo)
say(section("Listas"), "seção Listas")
say(press("Atualizar catálogo agora", 1), "Listas: atualizar catálogo"); shot("48_atualizando"); time.sleep(25)
say(press("Juntar listas", 2), "Listas: juntar"); saved("Listas: juntar gravado", r'"merge" value="true"', "iptv_account"); time.sleep(40); shot("48b_juntas")
if "Fale com a gente" not in texts(): ajustes()
section("Listas")
say(press("Juntar listas", 2), "Listas: separar"); saved("Listas: separar gravado", r'"merge" value="false"', "iptv_account"); time.sleep(35)
if "Fale com a gente" not in texts():
    ajustes()
section("Listas"); shot("48c_listas")
say(press("Remover", 0.5), "Listas: remover pede confirmação"); say("Confirmar remover?" in texts(), "Listas: confirmação na tela")
time.sleep(6); say("Confirmar remover?" not in texts(), "Listas: confirmação se desarma sozinha")
say(press("+ Adicionar outra lista", 3), "Listas: adicionar outra"); say("Entrar" in texts(), "Listas: tela de entrada aberta", texts()); shot("48d_adicionar")
key(BACK, 2.5)
if "Fale com a gente" not in texts() and "Entrar" in texts(): key(BACK, 2.5)  # o primeiro só fechou o teclado
say("Fale com a gente" in texts(), "Listas: Voltar retorna aos Ajustes", texts())
print("falhas:", bad); log.write(f"falhas: {bad}\n")
