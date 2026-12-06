#!/usr/bin/env python3
"""Sonda del guard de reproducción de Vimeos (AllCalidad).

1. Pide el embed, envía el formulario `pg_*` por POST y lee el `credential` que publica
   `XVSPlaybackGuard.create({...})`.
2. Prueba el master playlist con distintas cabeceras/parámetros para descubrir cuál exige
   el CDN, que es lo que rompe la reproducción con 403.
"""

from __future__ import annotations

import http.cookiejar
import json
import re
import urllib.error
import urllib.request
from urllib.parse import urlencode, urljoin

UA = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
)
EMBEDS = [
    "https://vimeos.net/embed-1yw8z6t2l5zo.html",
    "https://vimeos.net/embed-oal7xdj7st0c.html",
    "https://vimeos.net/embed-yp4mqhfaxkr1.html",
]
FORM_REGEX = re.compile(r'<form[^>]+id="playback"[^>]*action="([^"]*)"[^>]*>(.*?)</form>', re.S)
INPUT_REGEX = re.compile(r'<input[^>]*name="([^"]+)"[^>]*value="([^"]*)"', re.I)
GUARD_REGEX = re.compile(r"XVSPlaybackGuard\.create\(\s*\{(.*?)\}\s*\)", re.S)


JAR = http.cookiejar.CookieJar()
OPENER = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(JAR))


def cookie_header() -> str:
    return "; ".join(f"{cookie.name}={cookie.value}" for cookie in JAR)


def request(url: str, headers: dict | None = None, data: dict | None = None, timeout: int = 40):
    payload = urlencode(data).encode() if data else None
    hdrs = {"User-Agent": UA, "Accept-Encoding": "identity", "Connection": "close"}
    hdrs.update(headers or {})
    req = urllib.request.Request(url, data=payload, headers=hdrs, method="POST" if data else "GET")
    try:
        with OPENER.open(req, timeout=timeout) as response:
            response.read()
        return response.status, ""
    except urllib.error.HTTPError as error:
        return error.code, error.read().decode("utf-8", "replace")
    except Exception as error:  # noqa: BLE001
        return 0, f"{type(error).__name__}: {error}"


def fetch_text(url: str, headers: dict | None = None, data: dict | None = None, timeout: int = 40):
    payload = urlencode(data).encode() if data else None
    hdrs = {"User-Agent": UA, "Accept-Encoding": "identity", "Connection": "close"}
    hdrs.update(headers or {})
    req = urllib.request.Request(url, data=payload, headers=hdrs, method="POST" if data else "GET")
    try:
        with OPENER.open(req, timeout=timeout) as response:
            return response.status, response.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as error:
        return error.code, error.read().decode("utf-8", "replace")
    except Exception as error:  # noqa: BLE001
        return 0, f"{type(error).__name__}: {error}"


def resolve_guard(embed: str):
    status, html = fetch_text(embed, {"Referer": "https://allcalidad.re/"})
    form = FORM_REGEX.search(html)
    if not form:
        return {"embed": embed, "gate": False, "http": status, "bytes": len(html)}
    action = urljoin(embed, form.group(1))
    fields = dict(INPUT_REGEX.findall(form.group(2)))
    origin = embed.split("/embed-")[0]
    status, html = fetch_text(
        action,
        {
            "Content-Type": "application/x-www-form-urlencoded",
            "Referer": embed,
            "Origin": origin,
        },
        data=fields,
    )
    guard = GUARD_REGEX.search(html)
    payload = {}
    if guard:
        payload = {
            key: value
            for key, value in re.findall(r'"([^"]+)"\s*:\s*"([^"]*)"', guard.group(1))
        }
    return {
        "embed": embed,
        "gate": True,
        "gateFields": sorted(fields),
        "postHttp": status,
        "postBytes": len(html),
        "credential": payload.get("credential"),
        "url": payload.get("url"),
        "guardKeys": sorted(payload),
    }


def probe_stream(url: str, credential: str, origin: str) -> None:
    base = {"Referer": f"{origin}/", "Origin": origin}
    variants = {
        "sin-cabeceras": {},
        "ua": {},
        "ua+referer+origin": base,
        "header-x-xvs-credential": dict(base, **{"x-xvs-credential": credential}),
        "header-x-credential": dict(base, **{"X-Credential": credential}),
        "header-credential": dict(base, **{"Credential": credential}),
        "header-authorization": dict(base, **{"Authorization": f"Bearer {credential}"}),
        "cookie-xvs": dict(base, **{"Cookie": f"xvs_credential={credential}"}),
        "cookie-credential": dict(base, **{"Cookie": f"credential={credential}"}),
        "query-credential": dict(base, **{"x-query": "1"}),
        "header-x-playback-credential": dict(base, **{"x-playback-credential": credential}),
        "header-x-guard": dict(base, **{"x-guard": credential}),
        "header-x-xvs-playback": dict(base, **{"X-XVS-Playback": credential}),
        "header-x-xvs-playback-solo": {"X-XVS-Playback": credential},
    }
    cookies = cookie_header()
    if cookies:
        variants["cookies"] = {}
        variants["cookies+referer+origin"] = dict(base, **{"Cookie": cookies})
        variants["cookies+credential"] = dict(base, **{"Cookie": cookies, "x-xvs-credential": credential})
    for name, headers in variants.items():
        target = url
        if name == "query-credential":
            target = f"{url}&credential={credential}"
        status, body = fetch_text(target, headers)
        ok = "#EXTM3U" in body[:400]
        print(f"    {name}: http={status} exthls={ok} head={body[:60]!r}")


def main() -> int:
    for embed in EMBEDS:
        info = resolve_guard(embed)
        print("=====", embed)
        print("  guard:", json.dumps({k: v for k, v in info.items() if k != "url"}, ensure_ascii=False)[:400])
        print("  cookies:", cookie_header()[:200] or "(ninguna)")
        url = info.get("url")
        credential = info.get("credential")
        if not url or not credential:
            continue
        origin = embed.split("/embed-")[0]
        print("  master:", url[:160])
        probe_stream(url, credential, origin)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
