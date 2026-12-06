#!/usr/bin/env python3
"""Sonda del player de cinecalidad.am.

Comprueba qué devuelven las opciones `data-option="/zopass/?zopass=<base64>"` de la ficha,
si `vimeos.net` entrega la antesala con formulario `pg_*` (guard) y si el master HLS exige la
cabecera `X-XVS-Playback`.
"""

from __future__ import annotations

import base64
import json
import re
import urllib.error
import urllib.parse
import urllib.request

BASE = "https://www.cinecalidad.am"
UA = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
)
PAGES = [
    "/ver-pelicula/el-ultimo-gran-golpe/",
    "/ver-pelicula/clayface/",
    "/ver-serie/el-mentalista/",
    "/ver-el-episodio/el-mentalista-6x22/",
]
FORM_REGEX = re.compile(r'<form[^>]+id="playback"[^>]*action="([^"]*)"[^>]*>(.*?)</form>', re.S)
INPUT_REGEX = re.compile(r'<input[^>]*name="([^"]+)"[^>]*value="([^"]*)"', re.I)
GUARD_REGEX = re.compile(r"XVSPlaybackGuard\.create\(\s*\{(.*?)\}\s*\)", re.S)
OPTION_REGEX = re.compile(r'data-option="([^"]+)"')


def request(url: str, headers: dict | None = None, data: dict | None = None, timeout: int = 40):
    payload = urllib.parse.urlencode(data).encode() if data else None
    hdrs = {"User-Agent": UA, "Accept-Encoding": "identity", "Accept": "*/*"}
    hdrs.update(headers or {})
    req = urllib.request.Request(url, data=payload, headers=hdrs, method="POST" if data else "GET")
    try:
        with urllib.request.urlopen(req, timeout=timeout) as response:
            return response.status, response.geturl(), response.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as error:
        return error.code, url, error.read().decode("utf-8", "replace")
    except Exception as error:  # noqa: BLE001
        return 0, url, f"{type(error).__name__}: {error}"


def decode_option(raw: str) -> str | None:
    query = raw.split("?", 1)[1] if "?" in raw else ""
    for pair in query.split("&"):
        key, _, value = pair.partition("=")
        if key.lower() == "zopass" and value:
            try:
                decoded = base64.b64decode(urllib.parse.unquote(value) + "===").decode("utf-8", "replace")
            except Exception:  # noqa: BLE001
                continue
            if decoded.startswith("http"):
                return decoded
    return raw if raw.startswith("http") else None


def probe_page(path: str) -> None:
    status, final, html = request(BASE + path, {"Referer": f"{BASE}/"})
    title = (re.search(r"<title[^>]*>([^<]{0,90})", html) or [None, ""])[1].strip()
    print(f"===== {path} http={status} bytes={len(html)} title={title!r}")
    options = OPTION_REGEX.findall(html)
    print(f"  data-option: {len(options)}")
    for raw in options[:5]:
        target = decode_option(raw)
        print(f"    raw={raw[:80]} -> {target}")
        if not target:
            continue
        code, final_url, body = request(target, {"Referer": f"{BASE}{path}"})
        markers = [
            m for m in (
                "Loading video", 'id="playback"', "eval(function(p,a,c,k,e", "XVSPlaybackGuard",
                "#EXTM3U", ".m3u8", "<iframe",
            ) if m in body
        ]
        print(f"      http={code} bytes={len(body)} final={final_url[:90]} markers={markers}")
        iframe = re.search(r'<iframe[^>]+src="([^"]+)"', body)
        if iframe:
            print(f"      iframe={iframe.group(1)[:120]}")


BODIES = None


def dump(name: str, body: str) -> None:
    if BODIES is None:
        return
    path = BODIES / name
    path.write_text(body, errors="replace")
    print(f"      dumped {path.name} {len(body)} B")


def probe_archives() -> None:
    """Comprueba las secciones del `mainPage` que la sonda de reproducción marcó como vacías."""
    status, _, home = request(f"{BASE}/", {"Referer": f"{BASE}/"})
    genres = sorted(set(re.findall(r'href="(https://www\.cinecalidad\.am/genero[^"]*)"', home)))
    print(f"===== home http={status} generos={len(genres)}")
    for url in genres:
        code, _, body = request(url, {"Referer": f"{BASE}/"})
        items = len(re.findall(r'class="item[^"]*"', body))
        print(f"  genero {url} http={code} items={items} bytes={len(body)}")
    for anchor in re.findall(r'<a[^>]+href="([^"]+)"[^>]*>([^<]{0,40})</a>', home):
        href, text = anchor
        if re.search(r"marvel|dc comics|dc-comics", href + " " + text, re.I):
            print(f"  menu {text.strip()[:30]!r} -> {href[:110]}")
    for guess in (
        "/peliculas-de-dc-comics/",
        "/peliculas-marvel/",
        "/tag/marvel/",
        "/genero-de-la-pelicula/accion/",
    ):
        code, final, body = request(BASE + guess, {"Referer": f"{BASE}/"})
        print(
            f"  prueba {guess} http={code} items={len(re.findall(r'class=.item[^"]*.', body))} "
            f"final={final[:70]}",
        )
    for url in genres:
        if "dc" not in url.lower() and "marvel" not in url.lower():
            continue
        code, final, body = request(url, {"Referer": f"{BASE}/"})
        items = len(re.findall(r'article class="item', body))
        print(f"  {url} http={code} items={items} bytes={len(body)} final={final[:80]}")
    for path in (
        "/genero-de-la-pelicula/peliculas-de-dc-comics-online-cinecalidad/",
        "/genero-de-la-pelicula/universo-marvel/",
    ):
        code, final, body = request(BASE + path, {"Referer": f"{BASE}/"})
        print(f"  legacy {path} http={code} items={len(re.findall(r'article class=.item', body))} final={final[:80]}")


def probe_vimeos(embed: str) -> None:
    print(f"===== vimeos: {embed}")
    status, final, html = request(embed, {"Referer": f"{BASE}/"})
    print(f"  GET http={status} bytes={len(html)} interstitial={'Loading video' in html} m3u8={'.m3u8' in html}")
    code_tag = re.sub(r"[^a-z0-9]+", "_", embed.rsplit("/", 1)[-1].split(".")[0].lower())
    if "Loading video" in html:
        dump(f"vimeos_{code_tag}_gate.html", html)
    form = FORM_REGEX.search(html)
    if not form:
        print("  sin formulario de reproducción")
        return
    action = urllib.parse.urljoin(final, form.group(1))
    fields = dict(INPUT_REGEX.findall(form.group(2)))
    print(f"  form action={action} fields={sorted(fields)}")
    status, final, html = request(
        action,
        {
            "Content-Type": "application/x-www-form-urlencoded",
            "Referer": embed,
            "Origin": "https://vimeos.net",
        },
        data=fields,
    )
    if "XVSPlaybackGuard" in html:
        dump(f"vimeos_{code_tag}_player.html", html)
    guard = GUARD_REGEX.search(html)
    payload = {}
    if guard:
        payload = dict(re.findall(r'"([^"]+)"\s*:\s*"([^"]*)"', guard.group(1)))
    print(
        f"  POST http={status} bytes={len(html)} guardKeys={sorted(payload)} "
        f"credential={payload.get('credential', '')[:12]}…",
    )
    master = payload.get("url", "")
    credential = payload.get("credential", "")
    if not master:
        return
    for name, headers in {
        "sin-cabecera": {"Referer": "https://vimeos.net/", "Origin": "https://vimeos.net"},
        "x-xvs-playback": {
            "Referer": "https://vimeos.net/",
            "Origin": "https://vimeos.net",
            "X-XVS-Playback": credential,
        },
    }.items():
        code, _, body = request(master, headers)
        print(f"    master[{name}] http={code} exthls={'#EXTM3U' in body[:200]} head={body[:40]!r}")


def main() -> int:
    global BODIES
    import pathlib

    BODIES = pathlib.Path("CinecalidadAM/probe/bodies")
    BODIES.mkdir(parents=True, exist_ok=True)
    probe_archives()
    for path in PAGES:
        try:
            probe_page(path)
        except Exception as error:  # noqa: BLE001
            print(f"  error {path}: {type(error).__name__}: {error}")
    for embed in (
        "https://vimeos.net/embed-snbp116qwmhw.html",
        "https://vimeos.net/embed-mqz9wq5d9y6t.html",
        "https://videoapp.zip/e/movie/1400940",
        "https://videoapp.zip/e/tv/5920/6/22",
    ):
        try:
            probe_vimeos(embed)
        except Exception as error:  # noqa: BLE001
            print(f"  error {embed}: {type(error).__name__}: {error}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
