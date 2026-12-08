#!/usr/bin/env python3
"""Genera el icono de la extensión SoloLatino (256x256 RGBA).

Se ejecuta desde el workflow `.github/workflows/sololatino-icon.yml` para publicar
`assets/icons/sololatino.png` sin necesidad de subir binarios desde el equipo local
(la herramienta de subida solo acepta texto).
"""
from PIL import Image, ImageDraw, ImageFont

SIZE = 256
img = Image.new("RGBA", (SIZE, SIZE), (0, 0, 0, 0))
draw = ImageDraw.Draw(img)

# Fondo: cuadrado redondeado con degradado azul-noche -> violeta
mask = Image.new("L", (SIZE, SIZE), 0)
mdraw = ImageDraw.Draw(mask)
mdraw.rounded_rectangle([0, 0, SIZE - 1, SIZE - 1], radius=52, fill=255)

gradient = Image.new("RGBA", (SIZE, SIZE))
gdraw = ImageDraw.Draw(gradient)
top = (17, 26, 64)      # azul noche
bottom = (99, 42, 129)  # violeta
for y in range(SIZE):
    t = y / (SIZE - 1)
    color = tuple(int(top[i] + (bottom[i] - top[i]) * t) for i in range(3)) + (255,)
    gdraw.line([(0, y), (SIZE, y)], fill=color)

img.paste(gradient, (0, 0), mask)

# Triángulo de reproducción blanco
tri = [(92, 78), (92, 178), (182, 128)]
overlay = Image.new("RGBA", (SIZE, SIZE), (0, 0, 0, 0))
odraw = ImageDraw.Draw(overlay)
odraw.polygon(tri, fill=(255, 255, 255, 240))
img = Image.alpha_composite(img, overlay)

# Rótulo "SL" abajo a la derecha en píldora
draw = ImageDraw.Draw(img)
font = None
for path in (
    "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf",
    "/usr/share/fonts/dejavu/DejaVuSans-Bold.ttf",
    "/usr/share/fonts/TTF/DejaVuSans-Bold.ttf",
):
    try:
        font = ImageFont.truetype(path, 42)
        break
    except OSError:
        continue
if font is None:
    font = ImageFont.load_default()
text = "SL"
bbox = draw.textbbox((0, 0), text, font=font)
tw, th = bbox[2] - bbox[0], bbox[3] - bbox[1]
px, py = SIZE - 22 - tw, SIZE - 26 - th
draw.rounded_rectangle(
    [px - 14, py - 10, px + tw + 14, py + th + 10],
    radius=20,
    fill=(255, 255, 255, 235),
)
draw.text((px, py - bbox[1]), text, font=font, fill=(40, 20, 70, 255))

img.save("assets/icons/sololatino.png")
print("icono generado: assets/icons/sololatino.png", img.size, img.mode)
