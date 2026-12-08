#!/usr/bin/env python3
"""Diagnóstico en vivo de sololatino.net para la extensión CloudStream SoloLatino.

Recorre la cadena completa que usa la extensión:

  1. Listados (peliculas/series/animes) + paginación (rel=next).
  2. Búsqueda (/buscar?q=...).
  3. Detalle de serie (temporadas + episodios) y de película (JSON-LD).
  4. Botones de reproductor (data-player-token por grupo de idioma).
  5. Escudo X-SL-Render: SHA-256(token:MINUTO:sololatino_render_shield_2026)[:16]
     con el minuto calculado sobre la hora del SERVIDOR (cabecera Date).
  6. POST /api/player-url con X-XSRF-TOKEN + X-SL-Render.
  7. Player propio (player.pelisserieshoy.com): POST /s.php (a=1, click, a=2) y
     proxy /p.php?url=...&sig=...
  8. embed69.org: iframe -> espejo de VOE -> descifrado F7 del payload
     rot13 + tokens -> base64 -> shift -3 -> reverse -> base64 -> JSON.

IMPORTANTE: sololatino.net bloquea IPs de datacenter con reto de Cloudflare.
Ejecuta este script desde una IP residencial (tu máquina o datos móviles).
"""
import hashlib
import json
import sys
import time
import urllib.parse
import urllib.request

try:
    from bs4 import BeautifulSoup
except ImportError:
    print("Falta beautifulsoup4: pip install beautifulsoup4")
    sys.exit(1)

MAIN_URL = "https://sololatino.net"
SALT = "sololatino_render_shield_2026"
UA = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
      "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36")

PASS, FAIL = 0, 0


def check(label, ok, detail=""):
    global PASS, FAIL
    tag = "OK " if ok else "FALLO"
    print(f"  [{tag}] {label}" + (f" — {detail}" if detail else ""))
    if ok:
        PASS += 1
    else:
        FAIL += 1


class Jar:
    def __init__(self):
        self.cookies = {}

    def absorb(self, headers):
        for raw in headers.get_all("Set-Cookie") or []:
            name, _, value = raw.partition("=")
            value = value.split(";", 1)[0]
            self.cookies[name.strip()] = value

    def header(self):
        return "; ".join(f"{k}={v}" for k, v in self.cookies.items())


JAR = Jar()


def http(url, data=None, headers=None, method=None):
    req = urllib.request.Request(url, data=data, method=method)
    req.add_header("User-Agent", UA)
    req.add_header("Accept", "text/html,application/json,*/*;q=0.8")
    req.add_header("Accept-Language", "es-419,es;q=0.9,en;q=0.8")
    if JAR.cookies:
        req.add_header("Cookie", JAR.header())
    for k, v in (headers or {}).items():
        req.add_header(k, v)
    res = urllib.request.urlopen(req, timeout=30)
    JAR.absorb(res.headers)
    return res.status, res.read().decode("utf-8", "replace"), res.headers


def get_soup(url):
    status, body, headers = http(url)
    return status, body, headers, BeautifulSoup(body, "html.parser")


def parse_cards(soup):
    cards = []
    for card in soup.select(".card"):
        link = card.select_one("a[href]")
        if not link:
            continue
        href = link.get("href", "")
        title = (card.select_one(".card__title") or card.select_one("img"))
        title = (card.select_one(".card__title").get_text(strip=True)
                 if card.select_one(".card__title")
                 else (title.get("alt") if title else ""))
        badge = card.select_one(".card__badge")
        kind = None
        if badge:
            cls = badge.get("class", [])
            for k, kind_ in (("badge-movie", "movie"), ("badge-series", "series"),
                             ("badge-anime", "anime"), ("badge-dorama", "dorama")):
                if k in cls:
                    kind = kind_
        if title and href:
            cards.append((title, href, kind))
    return cards


def looks_like_challenge(status, body, headers):
    if (headers.get("cf-mitigated") or "").lower() == "challenge":
        return True
    if status not in (403, 429, 503):
        return False
    lowered = body.lower()
    return any(m in lowered for m in (
        "just a moment", "challenge-platform", "attention required", "cloudflare ray id",
    ))


def preflight_ok():
    """Comprueba si la IP actual puede hablar con el sitio.

    En IPs de datacenter (runners de CI) Cloudflare lanza su reto y el diagnóstico
    completo no puede ejecutarse: se informa y se sale con 0 para no marcar en rojo
    una limitación de red conocida. Ejecuta el probe desde una IP residencial.
    """
    try:
        status, body, headers = http(MAIN_URL + "/peliculas")
    except urllib.error.HTTPError as exc:
        status, body, headers = exc.code, exc.read().decode("utf-8", "replace"), exc.headers
    except Exception as exc:
        print(f"::notice::Sin acceso a sololatino.net ({type(exc).__name__}); probe omitido")
        return False
    if looks_like_challenge(status, body, headers):
        print(
            "::notice::Cloudflare retó esta IP (reto gestionado a IPs de datacenter). "
            "El diagnóstico en vivo requiere una IP residencial: ejecuta "
            "`python3 scripts/sololatino_probe.py` desde tu máquina o con datos móviles. "
            "La extensión en la app resuelve el reto automáticamente con CloudflareKiller."
        )
        return False
    return True


def main():
    if not preflight_ok():
        return 0

    print("== 1. Listados y paginación ==")
    for path in ("/peliculas", "/series", "/animes"):
        status, _, _, soup = get_soup(MAIN_URL + path)
        cards = parse_cards(soup)
        has_next = soup.select_one("a[rel=next]") is not None
        check(f"{path} -> {len(cards)} tarjetas (status {status})",
              status == 200 and len(cards) > 0,
              f"rel=next={has_next}")

    print("== 2. Búsqueda ==")
    status, _, _, soup = get_soup(MAIN_URL + "/buscar?q=dragon")
    results = parse_cards(soup)
    check(f"/buscar?q=dragon -> {len(results)} resultados", status == 200 and len(results) > 0)

    print("== 3. Detalle de serie ==")
    status, body, _, soup = get_soup(MAIN_URL + "/serie/the-boys-2019")
    episodes = soup.select("a.ep-item")
    season_opts = soup.select("#season-select option")
    check(f"The Boys: {len(episodes)} episodios, {len(season_opts)} temporadas",
          status == 200 and len(episodes) >= 40 and len(season_opts) >= 5)

    print("== 4. Botones de reproductor ==")
    status, body, date_header, soup = get_soup(MAIN_URL + "/serie/the-boys-2019/temporada-1/episodio-1")
    servers = []
    for group in soup.select("[data-lang-group]"):
        lang = group.get("data-lang-group")
        for btn in group.select("[data-server-btn]"):
            token = btn.get("data-player-token", "")
            label = btn.get_text(strip=True)
            if token and "trailer" not in label.lower():
                servers.append((lang, label, token))
    check(f"T1E1 expone {len(servers)} servidores con token", len(servers) >= 1,
          ", ".join(f"{l}:{t[:12]}…" for _, l, t in servers))

    if not servers:
        print("No hay tokens; abortando la parte del player.")
        return summary()

    print("== 5-6. Escudo X-SL-Render + /api/player-url ==")
    lang, label, token = servers[0]
    minute = int(time.time() / 60)  # se corrige con la hora del servidor abajo
    server_date = date_header.get("Date")
    offset = 0.0
    if server_date:
        import email.utils
        server_ms = email.utils.parsedate_to_datetime(server_date).timestamp()
        offset = server_ms - time.time()
        minute = int((time.time() + offset) / 60)
    shield = hashlib.sha256(f"{token}:{minute}:{SALT}".encode()).hexdigest()[:16]
    print(f"  token={token[:24]}… minuto(servidor)={minute} X-SL-Render={shield}")

    xsrf = urllib.parse.unquote(JAR.cookies.get("XSRF-TOKEN", ""))
    check("cookie XSRF-TOKEN presente", bool(xsrf))

    payload = json.dumps({"t": token}).encode()
    status, body, headers = http(
        MAIN_URL + "/api/player-url",
        data=payload,
        headers={
            "Content-Type": "application/json",
            "Accept": "application/json",
            "Origin": MAIN_URL,
            "Referer": MAIN_URL + "/serie/the-boys-2019/temporada-1/episodio-1",
            "X-Requested-With": "XMLHttpRequest",
            "X-XSRF-TOKEN": xsrf,
            "X-SL-Render": shield,
        },
    )
    try:
        player_url = json.loads(body).get("url", "")
    except json.JSONDecodeError:
        player_url = ""
    check(f"POST /api/player-url -> {player_url[:80]}",
          status == 200 and player_url.startswith("http"),
          f"status={status} body={body[:120]}")

    print("== 7. Player pelisserieshoy (/s.php + /p.php) ==")
    if "player.pelisserieshoy.com" in player_url:
        status, body, _, _ = http(player_url)
        import re
        m = re.search(r"const\s+_t\s*=\s*['\"]([A-Za-z0-9]+)['\"]", body)
        check("player expone const _t", m is not None)
        if m:
            tok = m.group(1)
            def spost(fields):
                data = urllib.parse.urlencode(fields).encode()
                return http(
                    "https://player.pelisserieshoy.com/s.php",
                    data=data,
                    headers={
                        "Content-Type": "application/x-www-form-urlencoded",
                        "Referer": player_url,
                        "Origin": "https://player.pelisserieshoy.com",
                    },
                )
            _, scan, _, _ = spost({"a": "1", "tok": tok})
            try:
                servers_pelis = json.loads(scan).get("s", [])
            except json.JSONDecodeError:
                servers_pelis = []
            check(f"/s.php a=1 -> {len(servers_pelis)} servidores", len(servers_pelis) > 0,
                  scan[:100])
            if servers_pelis:
                spost({"a": "click", "tok": tok, "ts": "0"})
                name, url = servers_pelis[0][0], servers_pelis[0][1]
                _, resolved, _, _ = spost({"a": "2", "v": url, "tok": tok})
                try:
                    node = json.loads(resolved)
                    stream, sig = node.get("u", ""), node.get("sig", "")
                except json.JSONDecodeError:
                    stream, sig = "", ""
                check(f"/s.php a=2 [{name}] -> {stream[:70]}",
                      stream.startswith("http"), resolved[:120])
                if stream.startswith("http"):
                    proxy = ("https://player.pelisserieshoy.com/p.php?url="
                             + urllib.parse.quote(stream, safe="")
                             + "&sig=" + urllib.parse.quote(sig, safe=""))
                    print(f"  URL jugable: {proxy[:110]}…")
    else:
        print(f"  (el server principal no es pelisserieshoy: {player_url[:60]})")

    print("== 8. embed69 -> VOE F7 ==")
    if "embed69.org" in player_url:
        status, body, _, _ = http(player_url)
        soup = BeautifulSoup(body, "html.parser")
        iframe = soup.select_one("iframe[src]")
        check("embed69 embebe un iframe", iframe is not None)
        if iframe:
            inner = urllib.parse.urljoin(player_url, iframe["src"])
            print(f"  iframe -> {inner[:90]}")
            if "voe" in inner.lower() or "avoid" in inner.lower():
                status, body, _, _ = http(inner)
                payload_html = BeautifulSoup(body, "html.parser").select_one(
                    'script[type="application/json"]')
                check("player VOE con payload F7", payload_html is not None)
                if payload_html:
                    decoded = voe_f7(json.loads(payload_html.string)[0])
                    if decoded:
                        src = decoded.get("source", "")
                        check(f"VOE F7 descifrado -> {src[:70]}", src.startswith("http"))
    else:
        print("  (el server no era embed69)")

    return summary()


def voe_f7(encoded):
    import base64, codecs
    s = codecs.encode(encoded, "rot13")
    for tok in ("@$", "^^", "~@", "%?", "*~", "!!", "#&"):
        s = s.replace(tok, "_")
    s = s.replace("_", "")
    b1 = base64.b64decode(s + "=" * (-len(s) % 4)).decode("utf-8", "replace")
    shifted = "".join(chr(ord(c) - 3) for c in b1)
    b2 = base64.b64decode(shifted[::-1] + "=" * (-len(shifted[::-1]) % 4))
    try:
        return json.loads(b2.decode("utf-8", "replace"))
    except json.JSONDecodeError:
        return None


def summary():
    print(f"\nRESULTADO: {PASS} OK, {FAIL} fallos")
    return 0 if FAIL == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
