#!/usr/bin/env python3
"""Sonda de los reproductores de SoloLatino.

Reproduce en CI lo que hacen los extractores del complemento contra
`player.pelisserieshoy.com` y `embed69.org`, y deja el resultado en disco para
leerlo con calma (HTML, respuestas de `/s.php`, cabeceras y códigos).

Uso: python3 scripts/sl-player-probe.py slplayer
"""

import json
import os
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

OUT = sys.argv[1] if len(sys.argv) > 1 else "slplayer"
UA = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
)
ID = os.environ.get("SL_ID", "tt34890576")
BASE_HEADERS = {
    "User-Agent": UA,
    "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
    "Accept-Language": "es-419,es;q=0.9,en;q=0.8",
    "Sec-Fetch-Site": "cross-site",
    "Sec-Fetch-Mode": "navigate",
    "Sec-Fetch-Dest": "document",
}

os.makedirs(OUT, exist_ok=True)


def save(name, text):
    path = os.path.join(OUT, name)
    with open(path, "w", encoding="utf-8", errors="replace") as fh:
        fh.write(text)
    print(f"::notice::{name} -> {len(text)} bytes", flush=True)


def request(url, data=None, referer=None, extra=None, timeout=30):
    headers = dict(BASE_HEADERS)
    if referer:
        headers["Referer"] = referer
    if extra:
        headers.update(extra)
    body = None
    if data is not None:
        body = urllib.parse.urlencode(data).encode()
        headers["Content-Type"] = "application/x-www-form-urlencoded"
        headers["Accept"] = "application/json, text/plain, */*"
        headers["Sec-Fetch-Site"] = "same-origin"
        headers["Sec-Fetch-Mode"] = "cors"
        headers["Sec-Fetch-Dest"] = "empty"
        headers["Origin"] = re.match(r"^(https?://[^/]+)", referer or url).group(1)
    req = urllib.request.Request(url, data=body, headers=headers, method="POST" if body else "GET")
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read()
            info = {
                "status": resp.status,
                "headers": dict(resp.headers),
                "url": resp.geturl(),
            }
            return info, raw.decode("utf-8", "replace")
    except urllib.error.HTTPError as exc:
        raw = exc.read().decode("utf-8", "replace")
        return {"status": exc.code, "headers": dict(exc.headers), "url": url, "error": True}, raw
    except Exception as exc:  # noqa: BLE001
        return {"status": 0, "error": f"{type(exc).__name__}: {exc}", "url": url}, ""


def dump(label, info, text):
    head = json.dumps({k: info[k] for k in ("status", "url") if k in info}, ensure_ascii=False)
    extra = info.get("error")
    save(f"{label}.meta.txt", head + (f"\nerror={extra}" if extra else "") + "\n\n" + text[:200000])


def norm(url, base):
    return urllib.parse.urljoin(base, url)


# --------------------------------------------------------------- pelisserieshoy
PELIS = "https://player.pelisserieshoy.com"
page_url = f"{PELIS}/f/{ID}"
info, html = request(page_url, referer="https://sololatino.net/")
dump("01-pelis-page", info, html)

tokens = re.findall(r"_t\s*=\s*['\"]([^'\"]{8,})['\"]", html)
tokens += re.findall(r"tok\s*[:=]\s*['\"]([^'\"]{8,})['\"]", html)
save("02-pelis-tokens.txt", "\n".join(tokens) or "(sin token)")
print(f"::notice::tokens={len(tokens)}", flush=True)

iframes = re.findall(r"<iframe[^>]+src=[\"']([^\"']+)", html, re.I)
save("03-pelis-iframes.txt", "\n".join(iframes) or "(sin iframes)")

if tokens:
    tok = tokens[0]
    time.sleep(1)
    info, scan = request(f"{PELIS}/s.php", data={"a": "1", "tok": tok}, referer=page_url)
    dump("04-pelis-scan", info, scan)
    try:
        parsed = json.loads(scan)
    except Exception:  # noqa: BLE001
        parsed = {}
    servers = []
    for row in parsed.get("s") or []:
        if isinstance(row, list) and len(row) >= 2:
            servers.append((str(row[0]), str(row[1])))
        elif isinstance(row, str):
            servers.append(("", row))
    save("05-pelis-servers.txt", "\n".join(f"{a} | {b}" for a, b in servers) or "(ninguno)")

    time.sleep(1)
    info, click = request(
        f"{PELIS}/s.php", data={"a": "click", "tok": tok, "ts": "0"}, referer=page_url
    )
    dump("06-pelis-click", info, click)

    for idx, (label, surl) in enumerate(servers[:4], start=1):
        time.sleep(1)
        info, res = request(
            f"{PELIS}/s.php", data={"a": "2", "v": surl, "tok": tok}, referer=page_url
        )
        dump(f"07-pelis-resolve-{idx}", info, res)

    # El player suele cargar también su propio JS: se guarda para leer el protocolo real.
    for idx, src in enumerate(iframes[:3], start=1):
        time.sleep(1)
        info, sub = request(norm(src, PELIS), referer=page_url)
        dump(f"08-pelis-frame-{idx}", info, sub)

# ---------------------------------------------------------------------- embed69
EMB = "https://embed69.org"
emb_url = f"{EMB}/f/{ID}"
time.sleep(1)
info, ehtml = request(emb_url, referer="https://sololatino.net/")
dump("10-embed69-page", info, ehtml)
eframes = re.findall(r"<iframe[^>]+src=[\"']([^\"']+)", ehtml, re.I)
save("11-embed69-iframes.txt", "\n".join(eframes) or "(sin iframes)")

for idx, src in enumerate(eframes[:3], start=1):
    time.sleep(1)
    info, sub = request(norm(src, EMB), referer=emb_url)
    dump(f"12-embed69-frame-{idx}", info, sub)
    for jdx, inner in enumerate(re.findall(r"<iframe[^>]+src=[\"']([^\"']+)", sub, re.I)[:2], start=1):
        time.sleep(1)
        info2, sub2 = request(norm(inner, norm(src, EMB)), referer=norm(src, EMB))
        dump(f"13-embed69-inner-{idx}-{jdx}", info2, sub2)

print("::notice::sonda terminada", flush=True)
