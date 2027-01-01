#!/usr/bin/env python3
"""Agenda dos próximos 14 dias e conferência das tabelas de transmissão (data/broadcasts*.json).

  python3 tools/agenda.py            -> lista os jogos reais dos próximos 14 dias (dia, competição, times)
  python3 tools/agenda.py faltam BR  -> os jogos da agenda que ainda não têm canal na tabela daquele país
  python3 tools/agenda.py conferir   -> valida os arquivos e mostra a cobertura; sai com erro se algo estiver errado
Os jogos vêm da mesma fonte que o app usa, então os nomes dos times casam com os da tela.
"""
import datetime as dt
import json
import os
import re
import sys
import unicodedata
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from zoneinfo import ZoneInfo

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DIAS = 14
# o que interessa em cada país; o resto da agenda vale para todos, mas não é cobrado
GERAIS = ["uefa.champions", "uefa.europa", "uefa.europa.conf", "eng.1", "esp.1", "ita.1", "ger.1", "fra.1"]
SAUDITA = ["ksa.1", "ksa.kings.cup", "afc.champions"]
PAIS = {
    "BR": GERAIS + SAUDITA + ["bra.1", "bra.2", "bra.copa_do_brazil", "conmebol.libertadores", "conmebol.sudamericana", "esp.copa_del_rey", "eng.fa", "eng.league_cup", "ita.coppa_italia"],
    "PT": GERAIS + SAUDITA + ["por.1", "esp.copa_del_rey", "eng.fa", "eng.league_cup"],
    "BE": GERAIS + ["bel.1", "ned.1"],
    "ES": GERAIS + ["esp.copa_del_rey"],
    "UK": GERAIS + ["eng.fa", "eng.league_cup", "sco.1"],
    "FR": GERAIS + ["fra.coupe_de_france", "ksa.1"],
    "US": GERAIS + ["usa.1", "mex.1", "ksa.1", "afc.champions"],
    "DE": GERAIS + ["ger.dfb_pokal", "ksa.1", "afc.champions"],
    "IT": GERAIS + ["ita.coppa_italia", "ksa.1"],
    "NL": GERAIS + ["ned.1"],
}


def arquivo(cc):
    return os.path.join(ROOT, "data", "broadcasts.json" if cc == "BR" else f"broadcasts-{cc.lower()}.json")


def fold(s):
    s = "".join(c for c in unicodedata.normalize("NFD", s.lower()) if unicodedata.category(c) != "Mn")
    return re.sub(r"[^a-z0-9]+", " ", s).strip()


def busca(slug, mes):
    u = f"https://site.api.espn.com/apis/site/v2/sports/soccer/{slug}/scoreboard?limit=400&dates={mes}"
    for _ in range(3):
        try:
            return json.load(urllib.request.urlopen(u, timeout=30)).get("events", [])
        except urllib.error.HTTPError as e:
            if e.code in (400, 404):
                return []
        except Exception:
            pass
    print(f"AVISO: não consegui buscar {slug} {mes}", file=sys.stderr)
    return []


def agenda():
    hoje = dt.datetime.now(dt.timezone.utc)
    fim = hoje + dt.timedelta(days=DIAS)
    slugs = sorted({s for l in PAIS.values() for s in l})
    meses = sorted({hoje.strftime("%Y%m"), fim.strftime("%Y%m")})
    out = {}
    with ThreadPoolExecutor(6) as ex:
        for slug, evs in ex.map(lambda p: (p[0], busca(*p)), [(s, m) for s in slugs for m in meses]):
            for e in evs:
                t = dt.datetime.fromisoformat(e["date"].replace("Z", "+00:00"))
                if not (hoje - dt.timedelta(hours=3) <= t <= fim):
                    continue
                c = {x["homeAway"]: x["team"] for x in e["competitions"][0]["competitors"]}
                out[e["id"]] = (t, slug, c["home"]["displayName"], c["away"]["displayName"])
    return sorted(out.values())


def casa(a, b):
    """Mesmo time, mesmo escrito de outro jeito ("Bayern" ~ "Bayern Munich")."""
    a, b = fold(a), fold(b)
    if a == b or f" {a} " in f" {b} " or f" {b} " in f" {a} ":
        return True
    return bool({w for w in a.split() if len(w) >= 5} & {w for w in b.split() if len(w) >= 5})


def cobertura(cc, jogos):
    d = json.load(open(arquivo(cc), encoding="utf-8"))
    tz = ZoneInfo(d["tz"])
    tem, falta = [], []
    for t, slug, h, a in jogos:
        if slug not in PAIS[cc]:
            continue
        dia = t.astimezone(tz).date()
        perto = {str(dia + dt.timedelta(days=k)) for k in (-1, 0, 1)}
        g = next((g for g in d["games"] if g["d"] in perto and casa(g["h"], h) and casa(g["a"], a)), None)
        (tem if g else falta).append((t.astimezone(tz), slug, h, a, g))
    return tem, falta


def conferir():
    erros = []
    jogos = agenda()
    hoje = dt.date.today()
    print(f"agenda: {len(jogos)} jogos de {hoje} a {hoje + dt.timedelta(days=DIAS)}")
    for cc in PAIS:
        try:
            d = json.load(open(arquivo(cc), encoding="utf-8"))
            assert d["country"] == cc, "country errado"
            for k, v in d["comps"].items():
                assert v.get("label") and v.get("options"), f"competição {k} sem nome ou opção"
            for g in d["games"]:
                dt.date.fromisoformat(g["d"])
                assert g["h"] and g["a"] and g["tv"] and g["ok"] in (0, 1), f"jogo incompleto: {g}"
        except Exception as e:
            erros.append(f"{cc}: {e}")
            continue
        tem, falta = cobertura(cc, jogos)
        conf = sum(1 for x in tem if x[4]["ok"] == 1)
        tot = len(tem) + len(falta)
        so_comp = sum(1 for x in falta if x[1] in d["comps"])
        print(f"{cc}: {tot} jogos na agenda | com canal do jogo {len(tem)} (confirmados {conf}) | só o canal da competição {so_comp} | sem nada {len(falta) - so_comp} | atualizado {d['updated']}")
    for e in erros:
        print("ERRO", e)
    sys.exit(1 if erros else 0)


if __name__ == "__main__":
    cmd = sys.argv[1] if len(sys.argv) > 1 else "agenda"
    if cmd == "conferir":
        conferir()
    elif cmd == "faltam":
        cc = sys.argv[2].upper()
        for t, slug, h, a, _ in cobertura(cc, agenda())[1]:
            print(t.strftime("%Y-%m-%d %H:%M"), slug, f"{h} x {a}", sep=" | ")
    else:
        for t, slug, h, a in agenda():
            print(t.strftime("%Y-%m-%d %H:%M UTC"), slug, f"{h} x {a}", sep=" | ")
