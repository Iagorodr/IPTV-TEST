#!/usr/bin/env python3
"""
Desenha o cartão (banner) do app na tela inicial da Android TV.

O nome que aparece no cartão é lido de app/src/main/res/values/strings.xml (app_name): é o mesmo nome do app na
tela inicial e dentro do app. Mudou o nome lá? O cartão acompanha na próxima compilação (o GitHub Actions roda este
script antes de compilar).

Uso:  python3 tools/make_banner.py            -> escreve app/src/main/res/drawable-xhdpi/tv_banner.png
Precisa só do Pillow:  pip install pillow
"""
import os
import re
import sys

from PIL import Image, ImageDraw, ImageFont

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from brandmark import d_image, glow, lerp  # noqa: E402

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
STRINGS = os.path.join(ROOT, "app/src/main/res/values/strings.xml")
OUT = os.path.join(ROOT, "app/src/main/res/drawable-xhdpi/tv_banner.png")
BOLD = os.path.join(ROOT, "app/src/main/res/font/figtree_extrabold.ttf")
MEDIUM = os.path.join(ROOT, "app/src/main/res/font/figtree_bold.ttf")

BRAND_TAG = "PRO"  # selinho que acompanha o nome só na logo

W, H = 640, 360  # banner de TV: 320x180 dp em xhdpi
S = 2  # desenha em dobro e reduz no fim (bordas lisas)

NIGHT = (7, 9, 14)
WINE = (30, 10, 19)
TEXT = (244, 238, 234)
ACCENT = (245, 154, 123)


def app_name() -> str:
    txt = open(STRINGS, encoding="utf-8").read()
    m = re.search(r'<string name="app_name">(.*?)</string>', txt, re.S)
    if not m:
        sys.exit("app_name não encontrado em strings.xml")
    name = m.group(1).strip()
    for a, b in (("&amp;", "&"), ("&lt;", "<"), ("&gt;", ">"), ("\\'", "'"), ("&apos;", "'")):
        name = name.replace(a, b)
    return name


def main():
    name = app_name()
    # fundo: noite à esquerda (onde fica o nome) -> vinho bem escuro à direita
    strip = Image.new("RGB", (W, 1))
    strip.putdata([lerp(NIGHT, WINE, max(0.0, (x / W - 0.35) / 0.65)) for x in range(W)])
    img = strip.resize((W * S, H * S), Image.BICUBIC).convert("RGBA")

    # o D da marca, grande e inteiro, à direita, com a luz dele atrás
    big = d_image(216 * S)
    bx, by = 408 * S, (H * S - big.height) // 2
    img = Image.alpha_composite(img, glow(img.size, (bx + big.width // 2, H * S // 2), 240 * S, (190, 34, 56), 92))
    img.alpha_composite(big, (bx, by))
    d = ImageDraw.Draw(img)

    # nome: a primeira palavra; se termina em "D", o D vira o símbolo da marca. As outras palavras (ou BRAND_TAG)
    # viram um selinho ao lado. Encolhe se o nome for comprido.
    words = name.split()
    first = words[0] if words else name
    tag = " ".join(words[1:]).upper() or BRAND_TAG  # o selinho da logo (ex.: PRO) não faz parte do nome do app
    use_mark = first.upper().endswith("D") and len(first) > 1
    letters = first[:-1] if use_mark else first
    x0, max_w = 36 * S, 344 * S

    def measure(sz):
        f = ImageFont.truetype(BOLD, sz)
        top, bot = f.getbbox("H")[1], f.getbbox("H")[3]
        cap = bot - top
        mark_w = int(cap * 73 / 80) if use_mark else 0
        gap = int(cap * 0.13) if use_mark else 0
        ft = ImageFont.truetype(MEDIUM, max(9 * S, int(cap * 0.30)))
        sp = ft.size * 0.12
        tag_w = int(sum(ft.getlength(c) + sp for c in tag) - sp + ft.size * 0.9) if tag else 0
        total = f.getlength(letters) + gap + mark_w + (cap * 0.2 + tag_w if tag else 0)
        return f, ft, top, cap, mark_w, gap, sp, tag_w, total

    size = 62 * S
    while True:
        f, ft, top, cap, mark_w, gap, sp, tag_w, total = measure(size)
        if total <= max_w or size <= 24 * S:
            break
        size -= S

    y = (H * S - cap) // 2
    d.text((x0, y - top), letters, font=f, fill=TEXT + (255,))
    x = x0 + f.getlength(letters)
    if use_mark:
        x += gap
        img.alpha_composite(d_image(cap), (int(x), y))
        x += mark_w
    if tag:
        x += cap * 0.2
        th = int(ft.size * 1.6)
        d.rounded_rectangle([x, y, x + tag_w, y + th], radius=5 * S, outline=ACCENT + (255,), width=int(1.5 * S))
        tb = ft.getbbox(tag)
        tx, ty = x + ft.size * 0.45, y + (th - (tb[3] - tb[1])) / 2 - tb[1]
        for ch in tag:
            d.text((tx, ty), ch, font=ft, fill=ACCENT + (255,))
            tx += ft.getlength(ch) + sp

    os.makedirs(os.path.dirname(OUT), exist_ok=True)
    img.convert("RGB").resize((W, H), Image.LANCZOS).save(OUT)
    print("banner gerado para:", name, "->", OUT)


if __name__ == "__main__":
    main()
