#!/usr/bin/env python3
"""Genera el icono y la pantalla de inicio de las dos apps. Necesita rsvg-convert.

Todo sale de la misma forma, en un lienzo de 108 como el de Android (visible: 18..90).
"""
import json, math, subprocess
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
RES = ROOT / "android/app/src/main/res"
IOS = ROOT / "ios/PhotoBridge"
RED, YELLOW, GREEN, BLUE = "#FA4340", "#FFC800", "#00AC4E", "#2B7FFB"
DARK, WHITE = "#3C4043", "#FFFFFF"


def rounded(points, r):
    """Contorno de un polígono convexo (en sentido horario) agrandado con esquinas de radio r."""
    out = []
    for i, (x, y) in enumerate(points):
        for (ax, ay), (bx, by) in ((points[i - 1], (x, y)), ((x, y), points[(i + 1) % len(points)])):
            length = math.hypot(bx - ax, by - ay)
            out.append((x + (by - ay) / length * r, y - (bx - ax) / length * r))
    d = f"M{out[0][0]:.2f},{out[0][1]:.2f}"
    for i in range(1, len(out)):
        d += (f" A{r},{r} 0 0 1 " if i % 2 else " L") + f"{out[i][0]:.2f},{out[i][1]:.2f}"
    return d + " Z"


# Las puntas sobresalen a los lados: el marco va un 4 % más alto que ancho para que el conjunto se vea cuadrado.
SIDE, EDGE = 74.75, 32.25  # Centro del trazo derecho y del trazo de arriba.


def arrow(flip):
    """Medio marco con su punta; el otro medio es el mismo girado 180°."""
    p = (lambda x, y: (108 - x, 108 - y)) if flip else (lambda x, y: (x, y))
    c = lambda x, y: "{:g},{:g}".format(*p(x, y))
    left, right, corner = 108 - SIDE, SIDE, EDGE + 11
    line = (
        f"M{c(left - 2.5, 45)} L{c(left - 2.5, corner)} A13.5,13.5 0 0 1 {c(left + 11, EDGE - 2.5)} "
        f"L{c(right - 11, EDGE - 2.5)} A13.5,13.5 0 0 1 {c(right + 2.5, corner)} "
        f"L{c(right + 2.5, 48)} A2.5,2.5 0 0 1 {c(right - 2.5, 48)} L{c(right - 2.5, corner)} "
        f"A8.5,8.5 0 0 0 {c(right - 11, EDGE + 2.5)} L{c(left + 11, EDGE + 2.5)} "
        f"A8.5,8.5 0 0 0 {c(left + 2.5, corner)} L{c(left + 2.5, 45)} A2.5,2.5 0 0 1 {c(left - 2.5, 45)} Z "
    )
    return line + rounded([p(right + 4.2, 50), p(right, 55.2), p(right - 4.2, 50)], 1.5)


TOP, BOTTOM = arrow(False), arrow(True)
PEAK = [(50 + 2 * t, 53 - 3 * t * (1 - t)) for t in (0, .2, .4, .6, .8, 1)]
PHOTO = rounded([(43.5, 63), *PEAK, (58.5, 63)], 1.5) + " M57.9,47 A3.6,3.6 0 1 1 65.1,47 A3.6,3.6 0 1 1 57.9,47 Z"


# --- SVG ---
def svg(*parts, view="18 18 72 72", size=1024):
    return f'<svg xmlns="http://www.w3.org/2000/svg" width="{size}" height="{size}" viewBox="{view}">{"".join(parts)}</svg>\n'


def svg_gradient(name, d, left, right):
    return (
        f'<defs><linearGradient id="{name}" gradientUnits="userSpaceOnUse" x1="33" y1="54" x2="75" y2="54">'
        f'<stop offset="0.15" stop-color="{left}"/><stop offset="0.85" stop-color="{right}"/></linearGradient></defs>'
        f'<path d="{d}" fill="url(#{name})"/>'
    )


ARROWS = svg_gradient("top", TOP, YELLOW, RED), svg_gradient("bottom", BOTTOM, GREEN, BLUE)


# --- iOS ---
def ios():
    icon = IOS / "AppIcon.icon"
    (icon / "Assets").mkdir(parents=True, exist_ok=True)
    (icon / "Assets/arrow-top.svg").write_text(svg(ARROWS[0]))
    (icon / "Assets/arrow-bottom.svg").write_text(svg(ARROWS[1]))
    (icon / "Assets/photo.svg").write_text(svg(f'<path d="{PHOTO}" fill="{DARK}"/>'))
    white = {"solid": "extended-gray:1.00000,1.00000"}
    tinted = {"appearance": "tinted", "value": white}

    def group(layers, translucent):
        return {
            "layers": layers,
            "shadow": {"kind": "neutral", "opacity": 0.5},
            "specular": True,
            "translucency": {"enabled": translucent, "value": 0.3},
        }

    def layer(name, *fills):
        return {"fill-specializations": list(fills), "glass": True, "image-name": f"{name}.svg", "name": name}

    # El primer grupo es el de delante. iOS deriva el modo transparente del teñido.
    document = {
        "fill-specializations": [{"value": "system-light"}, {"appearance": "dark", "value": "system-dark"}],
        "groups": [
            group([layer("photo", {"appearance": "dark", "value": white}, tinted)], translucent=True),
            # Translúcidas, las flechas perderían la viveza de los colores.
            group([layer("arrow-top", tinted), layer("arrow-bottom", tinted)], translucent=False),
        ],
        "supported-platforms": {"squares": ["iOS"]},
    }
    (icon / "icon.json").write_text(json.dumps(document, indent=2) + "\n")

    launch = IOS / "Assets.xcassets/LaunchIcon.imageset"
    launch.mkdir(exist_ok=True)
    images = []
    for dark in (False, True):
        art = svg(*ARROWS, f'<path d="{PHOTO}" fill="{WHITE if dark else DARK}"/>', view="24 24 60 60")
        for scale in (2, 3):
            name = f"launch{'-dark' if dark else ''}@{scale}x.png"
            size = str(150 * scale)
            subprocess.run(["rsvg-convert", "-w", size, "-h", size, "-o", launch / name], input=art.encode(), check=True)
            image = {"filename": name, "idiom": "universal", "scale": f"{scale}x"}
            if dark:
                image["appearances"] = [{"appearance": "luminosity", "value": "dark"}]
            images.append(image)
    write_contents(launch, images=images)

    background = IOS / "Assets.xcassets/LaunchBackground.colorset"
    background.mkdir(exist_ok=True)

    def color(v):
        return {"color-space": "srgb", "components": dict(red=v, green=v, blue=v, alpha="1.000")}

    write_contents(background, colors=[
        {"idiom": "universal", "color": color("1.000")},
        {"idiom": "universal", "color": color("0.000"),
         "appearances": [{"appearance": "luminosity", "value": "dark"}]},
    ])


def write_contents(folder, **content):
    content["info"] = {"author": "xcode", "version": 1}
    (folder / "Contents.json").write_text(json.dumps(content, indent=2) + "\n")


# --- Android ---
def path(d, fill):
    if isinstance(fill, str):
        return f'    <path android:fillColor="{fill}" android:pathData="{d}" />\n'
    return f'''    <path android:pathData="{d}">
        <aapt:attr name="android:fillColor">
            <gradient android:type="linear" android:startX="33" android:startY="54" android:endX="75" android:endY="54">
                <item android:offset="0.15" android:color="{fill[0]}" />
                <item android:offset="0.85" android:color="{fill[1]}" />
            </gradient>
        </aapt:attr>
    </path>
'''


def vector(name, note, body, size=108, viewport=108):
    aapt = '\n    xmlns:aapt="http://schemas.android.com/aapt"' if "aapt:" in body else ""
    (RES / f"drawable/{name}.xml").write_text(f'''<!-- {note} Generado por design/icon.py. -->
<vector xmlns:android="http://schemas.android.com/apk/res/android"{aapt}
    android:width="{size}dp" android:height="{size}dp"
    android:viewportWidth="{viewport}" android:viewportHeight="{viewport}">
{body}</vector>
''')


def android():
    arrows = path(TOP, (YELLOW, RED)) + path(BOTTOM, (GREEN, BLUE))
    shape = path(TOP, WHITE) + path(BOTTOM, WHITE) + path(PHOTO, WHITE)
    vector("ic_launcher_foreground", "Dos flechas forman el marco de una foto.", arrows + path(PHOTO, DARK))
    vector("ic_launcher_monochrome", "Para Material You, que pone sus colores a esta forma.", shape)
    vector("ic_splash", "Como el icono, pero la foto cambia en modo oscuro.", arrows + path(PHOTO, "@color/splash_photo"))
    cropped = '    <group android:translateX="-26" android:translateY="-26">\n' + shape + "    </group>\n"
    vector("ic_notification", "La misma forma, recortada para la barra de estado.", cropped, 24, 56)


if __name__ == "__main__":
    ios()
    android()
