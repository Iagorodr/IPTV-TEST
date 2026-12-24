#!/usr/bin/env python3
"""
Desenha o ícone do app (launcher): o D da marca (tools/brandmark.py), iluminado, num selo escuro.

Uso:  python3 tools/make_icon.py            -> escreve app/src/main/res/mipmap-xxxhdpi/ic_launcher.png
Precisa só do Pillow:  pip install pillow
"""
import os
import sys

from PIL import Image, ImageDraw

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from brandmark import d_image, glow  # noqa: E402

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
OUT = os.path.join(ROOT, "app/src/main/res/mipmap-xxxhdpi/ic_launcher.png")

SIZE = 192
S = 4  # desenha em maior resolução e reduz no fim (bordas lisas)
BG = (9, 9, 14)


def main(size=SIZE, out_path=OUT):
    w = size * S
    r = int(w * 0.24)
    img = Image.new("RGBA", (w, w), BG + (255,))
    img = Image.alpha_composite(img, glow((w, w), (int(w * 0.26), int(w * 0.10)), int(w * 0.80), (150, 34, 62), 120))
    # borda fina, para o selo aparecer também em fundo preto
    ImageDraw.Draw(img, "RGBA").rounded_rectangle([0, 0, w - 1, w - 1], radius=r, outline=(58, 34, 42, 255), width=max(1, int(w * 0.009)))
    dm = d_image(int(w * 0.60))
    img.alpha_composite(dm, ((w - dm.width) // 2 + int(w * 0.012), (w - dm.height) // 2))
    mask = Image.new("L", (w, w), 0)
    ImageDraw.Draw(mask).rounded_rectangle([0, 0, w - 1, w - 1], radius=r, fill=255)
    img.putalpha(mask)
    os.makedirs(os.path.dirname(out_path), exist_ok=True)
    img.resize((size, size), Image.LANCZOS).save(out_path)
    print("ícone gerado ->", out_path)


if __name__ == "__main__":
    main()
