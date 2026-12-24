"""
O símbolo da marca IPTVROD: o "D que aponta" (a curva do D fecha numa ponta, como um play, e o miolo vazado tem
forma de play). Usado por make_icon.py e make_banner.py; o mesmo desenho está no app (AppLogoMark, em Screens.kt).

As cores: a metade de cima é iluminada (pêssego -> coral) e a de baixo é a dobra (vinho -> vermelho).
Quem mudar aqui muda também DMark (Screens.kt), painel/index.html e fale/index.html.

O D é descrito numa grade de 100x100; a caixa dele vai de x 18 a 91 e de y 10 a 90.
"""
from PIL import Image, ImageDraw, ImageFilter

BOX = (18.0, 10.0, 91.0, 90.0)  # x0, y0, x1, y1 do D na grade de 100


def _cubic(p0, p1, p2, p3, n=48):
    out = []
    for i in range(1, n + 1):
        t = i / n
        a = (1 - t) ** 3
        b = 3 * (1 - t) ** 2 * t
        c = 3 * (1 - t) * t ** 2
        d = t ** 3
        out.append((a * p0[0] + b * p1[0] + c * p2[0] + d * p3[0], a * p0[1] + b * p1[1] + c * p2[1] + d * p3[1]))
    return out


def _quad(p0, p1, p2, n=16):
    out = []
    for i in range(1, n + 1):
        t = i / n
        a = (1 - t) ** 2
        b = 2 * (1 - t) * t
        c = t ** 2
        out.append((a * p0[0] + b * p1[0] + c * p2[0], a * p0[1] + b * p1[1] + c * p2[1]))
    return out


def outline():
    """Contorno de fora do D (pontos na grade de 100)."""
    pts = [(25, 10), (50, 10)]
    pts += _cubic((50, 10), (72, 10), (86, 30), (91, 50))
    pts += _cubic((91, 50), (86, 70), (72, 90), (50, 90))
    pts += [(25, 90)]
    pts += _quad((25, 90), (18, 90), (18, 83))
    pts += [(18, 17)]
    pts += _quad((18, 17), (18, 10), (25, 10))
    return pts


def counter():
    """Miolo vazado em forma de play (pontos na grade de 100)."""
    pts = [(38, 31)]
    pts += _quad((38, 31), (35, 29.5), (35, 33))
    pts += [(35, 67)]
    pts += _quad((35, 67), (35, 70.5), (38, 69))
    pts += [(64, 52)]
    pts += _quad((64, 52), (66.5, 50), (64, 48))
    return pts


def d_mask(height):
    """Máscara (modo L) só do D, recortada na caixa dele, com `height` px de altura."""
    x0, y0, x1, y1 = BOX
    k = height / (y1 - y0)
    w = int(round((x1 - x0) * k))
    m = Image.new("L", (w, int(height)), 0)
    dr = ImageDraw.Draw(m)
    tr = lambda pts: [((x - x0) * k, (y - y0) * k) for x, y in pts]
    dr.polygon(tr(outline()), fill=255)
    dr.polygon(tr(counter()), fill=0)
    return m


TOP = ((255, 211, 190), (255, 154, 122), (244, 96, 78))  # de cima à esquerda até a ponta (posições 0, .55 e 1)
BOTTOM = ((165, 21, 46), (226, 59, 67))  # de baixo à esquerda até a ponta


def lerp(a, b, t):
    return tuple(int(round(a[i] + (b[i] - a[i]) * t)) for i in range(3))


def d_image(height):
    """O D colorido (RGBA) com `height` px de altura."""
    ss = 4
    m = d_mask(height * ss)
    w, h = max(1, m.width // ss), int(height)
    x0, y0, x1, y1 = BOX
    dx, dy = 67.0, 40.0  # do canto (18, 10) até perto da ponta (85, 50)
    px = []
    for j in range(h):
        gy = y0 + (j + 0.5) * (y1 - y0) / h
        v = gy - y0 if gy < 50 else y1 - gy
        for i in range(w):
            u = (i + 0.5) * (x1 - x0) / w
            t = min(1.0, max(0.0, (u * dx + v * dy) / (dx * dx + dy * dy)))
            if gy < 50:
                px.append(lerp(TOP[0], TOP[1], t / 0.55) if t < 0.55 else lerp(TOP[1], TOP[2], (t - 0.55) / 0.45))
            else:
                px.append(lerp(BOTTOM[0], BOTTOM[1], t))
    img = Image.new("RGB", (w, h))
    img.putdata(px)
    img.putalpha(m.resize((w, h), Image.LANCZOS))
    return img


def glow(size, center, radius, color, alpha):
    """Camada RGBA com uma luz redonda e suave."""
    q = 4  # luz não tem detalhe: desenha pequeno e amplia
    a = Image.new("L", (size[0] // q, size[1] // q), 0)
    cx, cy, r = center[0] / q, center[1] / q, radius / q * 0.62
    ImageDraw.Draw(a).ellipse([cx - r, cy - r, cx + r, cy + r], fill=alpha)
    a = a.filter(ImageFilter.GaussianBlur(radius / q * 0.30)).resize(size, Image.BICUBIC)
    out = Image.new("RGBA", size, color + (0,))
    out.putalpha(a)
    return out
