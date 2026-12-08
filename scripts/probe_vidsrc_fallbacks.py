#!/usr/bin/env python3
"""Sondas de respaldo para servidores Vidsrc: ¿algún mirror o API entrega HLS sin navegador?

Dos frentes, medidos contra `unholy-night` (tmdb 1629109):

1. `data.vidsrc.sh` sin token: variantes públicas del endpoint de metadatos/streams.
2. `vidrock.net`: su API cifra el id con AES-256-CBC y clave fija
   (`x7k9mPqT2rWvY8zA5bC3nF6hJ2lK4mN9`, IV = primeros 16 bytes), base64url sin relleno.

Uso: python3 scripts/probe_vidsrc_fallbacks.py
Escribe `PelisJuanita/probe/vidsrc-fallbacks.json` y emite anotaciones para CI.
"""
from __future__ import annotations

import base64
import json
import pathlib
import re
import time
import urllib.error
import urllib.parse
import urllib.request

UA = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
)
TMDB = "1629109"
REPORT: dict[str, object] = {}


def notice(text: str) -> None:
    print("::notice::" + text.replace("%", "%25").replace("\n", " ")[:900], flush=True)


def get(url: str, referer: str = "", origin: str = "") -> tuple[int, str]:
    headers = {
        "User-Agent": UA,
        "Accept": "application/json, text/plain, */*",
        "Accept-Language": "es-MX,es;q=0.9,en;q=0.8",
    }
    if referer:
        headers["Referer"] = referer
    if origin:
        headers["Origin"] = origin
    req = urllib.request.Request(url, headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=25) as res:
            return res.status, res.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as exc:
        return exc.code, exc.read().decode("utf-8", "replace")
    except Exception as exc:  # noqa: BLE001
        return 0, f"ERR {type(exc).__name__}: {exc}"


def summarize(code: int, body: str) -> dict[str, object]:
    low = body.lower()
    return {
        "http": code,
        "bytes": len(body),
        "m3u8": body.count(".m3u8"),
        "json": low.lstrip().startswith(("{", "[")),
        "words": [w for w in ("playlist", "sources", "stream", "hls", "url") if w in low],
        "preview": re.sub(r"\s+", " ", body)[:260],
    }


# ---------- 1) data.vidsrc.sh sin token ----------
def vidsrc_api_variants() -> dict[str, object]:
    base = "https://data.vidsrc.sh/api.php?type=movie&tmdb=" + TMDB
    variants = {
        "meta": base,
        "meta_lang": base + "&lang=es",
        "streams_no_token": base + "&stream_urls",
        "streams_empty_token": base + "&stream_urls&api_token=",
        "streams_null_token": base + "&stream_urls&api_token=null",
        "streams_src_token": base + "&stream_urls&api_token=vidsrc",
        "meta_sub": base + "&sub_url=1",
    }
    out = {}
    for name, url in variants.items():
        code, body = get(url, referer="https://stellarconductornexus.com/", origin="https://stellarconductornexus.com")
        out[name] = summarize(code, body)
        notice(f"vidsrc api {name} http={code} bytes={len(body)}")
        time.sleep(0.2)
    return out


# ---------- 2) vidrock con id cifrado ----------
def vidrock() -> dict[str, object]:
    from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes

    passphrase = b"x7k9mPqT2rWvY8zA5bC3nF6hJ2lK4mN9"
    iv = passphrase[:16]
    pad = 16 - (len(TMDB.encode()) % 16)
    data = TMDB.encode() + bytes([pad]) * pad
    enc = Cipher(algorithms.AES(passphrase), modes.CBC(iv)).encryptor()
    token = base64.urlsafe_b64encode(enc.update(data) + enc.finalize()).decode().rstrip("=")
    url = f"https://vidrock.net/api/movie/{token}"
    out: dict[str, object] = {"encoded": token, "url": url}
    for ref in ("https://vidrock.net/", f"https://vidrock.net/embed/movie/{TMDB}"):
        code, body = get(url, referer=ref, origin="https://vidrock.net")
        entry = summarize(code, body)
        if entry["json"]:
            try:
                payload = json.loads(body)
                entry["servers"] = {
                    k: {"url": (v.get("url") or "")[:140], "type": v.get("type"), "lang": v.get("language")}
                    for k, v in payload.items()
                    if isinstance(v, dict)
                }
            except Exception:  # noqa: BLE001
                pass
        out[ref] = entry
        notice(f"vidrock {ref[:34]} http={code} bytes={len(body)} json={entry['json']}")
        time.sleep(0.2)
    return out


def main() -> int:
    REPORT["vidsrc_api"] = vidsrc_api_variants()
    REPORT["vidrock"] = vidrock()
    out = pathlib.Path("PelisJuanita/probe/vidsrc-fallbacks.json")
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps(REPORT, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    notice(f"reporte escrito en {out} ({out.stat().st_size} B)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
