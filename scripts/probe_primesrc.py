#!/usr/bin/env python3
"""primesrc.me: mirror de Vidsrc con API JSON propia (`/api/v1/s?…`).

Si esta API entrega HLS sin navegador, es el respaldo ideal para las películas
que sólo tienen el servidor Vidsrc (como `unholy-night`).

Uso: python3 scripts/probe_primesrc.py
Escribe `PelisJuanita/probe/primesrc-report.json`.
"""
from __future__ import annotations

import json
import pathlib
import re
import time
import urllib.error
import urllib.request

UA = (
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
)
TMDB = "1629109"
IMDB = "tt39386269"
EMBED = f"https://primesrc.me/embed/movie?tmdb={TMDB}"
REPORT: dict[str, object] = {}


def notice(text: str) -> None:
    print("::notice::" + text.replace("%", "%25").replace("\n", " ")[:900], flush=True)


def get(url: str, referer: str = "https://primesrc.me/") -> tuple[int, str]:
    req = urllib.request.Request(
        url,
        headers={
            "User-Agent": UA,
            "Accept": "application/json, text/plain, */*",
            "Accept-Language": "es-MX,es;q=0.9,en;q=0.8",
            "Referer": referer,
            "Origin": "https://primesrc.me",
        },
    )
    try:
        with urllib.request.urlopen(req, timeout=25) as res:
            return res.status, res.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as exc:
        return exc.code, exc.read().decode("utf-8", "replace")
    except Exception as exc:  # noqa: BLE001
        return 0, f"ERR {type(exc).__name__}: {exc}"


def contexts(body: str, needle: str, width: int = 400, limit: int = 4) -> list[str]:
    out = []
    for m in list(re.finditer(re.escape(needle), body))[:limit]:
        out.append(re.sub(r"\s+", " ", body[max(0, m.start() - width) : m.start() + width]))
    return out


def main() -> int:
    code, body = get(EMBED, referer="https://pelisjuanita.com/")
    scripts = re.findall(r"<script[^>]+src=[\"']([^\"']+)[\"']", body, re.I)
    REPORT["embed"] = {"http": code, "bytes": len(body), "scripts": scripts[:6]}

    js_report: dict[str, object] = {}
    for src in scripts[:6]:
        url = src if src.startswith("http") else "https://primesrc.me" + src
        jcode, jbody = get(url)
        if "/api/v1/s" in jbody or "tmdb" in jbody:
            js_report[url] = {
                "http": jcode,
                "bytes": len(jbody),
                "api_ctx": contexts(jbody, "/api/v1/s"),
                "param_ctx": contexts(jbody, "paramObj[", 240, 6),
            }
        time.sleep(0.2)
    REPORT["js"] = js_report

    variants = {
        "tmdb": f"https://primesrc.me/api/v1/s?type=movie&tmdb={TMDB}",
        "id": f"https://primesrc.me/api/v1/s?type=movie&id={TMDB}",
        "tmdbId": f"https://primesrc.me/api/v1/s?type=movie&tmdbId={TMDB}",
        "imdb": f"https://primesrc.me/api/v1/s?type=movie&imdb={IMDB}",
        "imdb_id": f"https://primesrc.me/api/v1/s?type=movie&imdb_id={IMDB}",
        "bare": f"https://primesrc.me/api/v1/s?tmdb={TMDB}",
        "id_only": f"https://primesrc.me/api/v1/s?id={TMDB}",
    }
    results: dict[str, object] = {}
    for name, url in variants.items():
        vcode, vbody = get(url, referer=EMBED)
        results[name] = {
            "url": url,
            "http": vcode,
            "bytes": len(vbody),
            "m3u8": vbody.count(".m3u8"),
            "preview": re.sub(r"\s+", " ", vbody)[:300],
            "body": vbody[:1600] if vcode == 200 else "",
        }
        notice(f"primesrc {name} http={vcode} bytes={len(vbody)} m3u8={vbody.count('.m3u8')}")
        time.sleep(0.2)
    REPORT["api"] = results

    out = pathlib.Path("PelisJuanita/probe/primesrc-report.json")
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps(REPORT, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    notice(f"reporte escrito en {out} ({out.stat().st_size} B)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
