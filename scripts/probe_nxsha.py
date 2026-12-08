#!/usr/bin/env python3
"""Sonda de nxsha.space (mirror en español del reproductor de Vidsrc).

El player de Vidsrc abre un `multi.html` con ~25 mirrors. Uno de ellos es nxsha
(`https://nxsha.space/embed/movie/<tmdb>?lang=es`), que sí expone una API propia sin
Turnstile: el payload va cifrado con el esquema de CryptoJS («passphrase», OpenSSL
EVP_BytesToKey + AES-256-CBC) y se envía como `?q=<base64url>`; la respuesta llega
como `{"_hash": "<base64url>"}`.

Uso: python3 scripts/probe_nxsha.py
Escribe `PelisJuanita/probe/nxsha-report.json` y emite anotaciones para CI.
"""
from __future__ import annotations

import base64
import hashlib
import json
import os
import pathlib
import random
import re
import string
import time
import urllib.error
import urllib.parse
import urllib.request

BASE = "https://nxsha.space"
PASSPHRASE = "S8x!Jk4ZP1uG8$my"
UA = (
    "Mozilla/5.0 (Linux, Android 14; Pixel 8) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
)
TMDB = "1629109"  # unholy-night

REPORT: dict[str, object] = {}


def notice(text: str) -> None:
    print("::notice::" + text.replace("%", "%25").replace("\n", " ")[:900], flush=True)


def evp_bytes_to_key(password: bytes, salt: bytes, key_len: int = 32, iv_len: int = 16):
    out = b""
    prev = b""
    while len(out) < key_len + iv_len:
        prev = hashlib.md5(prev + password + salt).digest()
        out += prev
    return out[:key_len], out[key_len : key_len + iv_len]


def aes_encrypt(plain: str) -> str:
    from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes

    salt = os.urandom(8)
    key, iv = evp_bytes_to_key(PASSPHRASE.encode(), salt)
    pad = 16 - (len(plain.encode()) % 16)
    data = plain.encode() + bytes([pad]) * pad
    enc = Cipher(algorithms.AES(key), modes.CBC(iv)).encryptor()
    ct = enc.update(data) + enc.finalize()
    raw = b"Salted__" + salt + ct
    return base64.b64encode(raw).decode().replace("+", "-").replace("/", "_").replace("=", "")


def aes_decrypt(token: str) -> str | None:
    from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes

    token = token.strip().replace("-", "+").replace("_", "/")
    token += "=" * (-len(token) % 4)
    raw = base64.b64decode(token)
    if len(raw) < 17 or raw[:8] != b"Salted__":
        return None
    salt = raw[8:16]
    key, iv = evp_bytes_to_key(PASSPHRASE.encode(), salt)
    dec = Cipher(algorithms.AES(key), modes.CBC(iv)).decryptor()
    plain = dec.update(raw[16:]) + dec.finalize()
    return plain[: -plain[-1]].decode("utf-8", "replace")


def get(url: str, referer: str) -> tuple[int, str]:
    req = urllib.request.Request(
        url,
        headers={
            "User-Agent": UA,
            "Accept": "application/json, text/plain, */*",
            "Accept-Language": "es-MX,es;q=0.9,en;q=0.8",
            "Referer": referer,
            "Origin": BASE,
        },
    )
    try:
        with urllib.request.urlopen(req, timeout=25) as res:
            return res.status, res.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as exc:
        return exc.code, exc.read().decode("utf-8", "replace")
    except Exception as exc:  # noqa: BLE001
        return 0, f"ERR {type(exc).__name__}: {exc}"


def api(path: str, payload: dict[str, str], referer: str) -> object:
    data = dict(payload)
    data["_req_ts"] = str(int(time.time() * 1000))
    data["_req_salt"] = "".join(random.choice(string.ascii_lowercase + string.digits) for _ in range(10))
    q = urllib.parse.quote(aes_encrypt(json.dumps(data, separators=(",", ":"))))
    code, body = get(f"{BASE}{path}?q={q}", referer)
    entry = {"path": path, "payload": payload, "http": code, "bytes": len(body)}
    m = re.search(r'"_hash"\s*:\s*"([^"]+)"', body)
    if not m:
        entry["raw"] = body[:300]
        return entry
    plain = aes_decrypt(m.group(1))
    if plain is None:
        entry["decrypt"] = "fallo"
        entry["raw"] = body[:200]
        return entry
    try:
        entry["json"] = json.loads(plain)
    except Exception:  # noqa: BLE001
        entry["plain"] = plain[:400]
    return entry


KEYWORDS = ("passphrase", "CryptoJS", "Salted__", "aesEncrypt", "AES", "encrypt(", "_req_salt", "secret")


def scan_scripts(referer: str) -> dict[str, object]:
    """Busca la contraseña/esquema real en los chunks JS del embed."""
    code, body = get(referer, referer)
    scripts = []
    for src in re.findall(r"<script[^>]+src=[\"']([^\"']+)[\"']", body, re.I):
        url = urllib.parse.urljoin(BASE, src)
        if not url.startswith("http"):
            continue
        scripts.append(url)
    found: dict[str, object] = {"embed_http": code, "scripts": scripts[:10], "hits": {}}
    for url in scripts[:10]:
        scode, sbody = get(url, referer)
        snippets = []
        for kw in KEYWORDS:
            for m in list(re.finditer(re.escape(kw), sbody))[:2]:
                snippets.append(kw + ": " + sbody[max(0, m.start() - 120) : m.start() + 160].replace("\n", " "))
        if snippets:
            found["hits"][url] = {"http": scode, "bytes": len(sbody), "snippets": snippets[:6]}
    return found


def main() -> int:
    referer = f"{BASE}/embed/movie/{TMDB}?lang=es&autoplay=true&sub=es"
    REPORT["scripts"] = scan_scripts(referer)
    common = {"tmdbId": TMDB, "imdb_id": "", "type": "movie", "season": "", "episode": ""}

    servers = api("/api/servers", common, referer)
    REPORT["servers"] = servers
    names = []
    if isinstance(servers, dict) and isinstance(servers.get("json"), dict):
        for srv in servers["json"].get("servers") or []:
            names.append(f"{srv.get('name')}|{srv.get('scraper')}|web={srv.get('webSupport')}")
    notice(f"nxsha servers http={servers.get('http')} n={len(names)} {names[:6]}")

    sources_report = {}
    for line in names[:8]:
        name, _, scraper = line.split("|")[0], None, line.split("|")[1]
        payload = dict(common)
        payload.update({"ex_lang": "false", "provider": scraper})
        res = api("/api/sources", payload, referer)
        urls = []
        if isinstance(res, dict) and isinstance(res.get("json"), dict):
            for src in res["json"].get("sources") or []:
                urls.append(
                    {
                        "url": (src.get("url") or "")[:120],
                        "type": src.get("type"),
                        "quality": src.get("quality"),
                        "label": src.get("label"),
                        "embed": src.get("isEmbed"),
                    }
                )
        sources_report[name] = {"http": res.get("http"), "urls": urls}
        notice(f"nxsha {name} http={res.get('http')} urls={len(urls)}")

    subs = api("/api/subtitles", common, referer)
    REPORT["subtitles"] = subs if isinstance(subs, dict) and "json" in subs else {"http": subs.get("http")}
    REPORT["sources"] = sources_report

    out = pathlib.Path("PelisJuanita/probe/nxsha-report.json")
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps(REPORT, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    notice(f"reporte escrito en {out} ({out.stat().st_size} B)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
