#!/usr/bin/env python3
"""Últimos respaldos antes de dar Vidsrc por imposible sin navegador.

1. ¿El `corsproxy.php` de PelisJuanita puede pedir `data.vidsrc.sh` por nosotros
   (misma IP del sitio, posible token añadido por su lado)?
2. ¿Los mirrors con más HTML (111movies, nontongo, 2embed) traen algún `.m3u8`
   o endpoint de API aprovechable?

Uso: python3 scripts/probe_last_resorts.py
Escribe `PelisJuanita/probe/last-resorts.json`.
"""
from __future__ import annotations

import json
import pathlib
import re
import time
import urllib.error
import urllib.parse
import urllib.request

UA = (
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
)
TMDB = "1629109"
REPORT: dict[str, object] = {}


def notice(text: str) -> None:
    print("::notice::" + text.replace("%", "%25").replace("\n", " ")[:900], flush=True)


def get(url: str, referer: str = "") -> tuple[int, str]:
    headers = {"User-Agent": UA, "Accept": "*/*", "Accept-Language": "es-MX,es;q=0.9,en;q=0.8"}
    if referer:
        headers["Referer"] = referer
    req = urllib.request.Request(url, headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=25) as res:
            return res.status, res.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as exc:
        return exc.code, exc.read().decode("utf-8", "replace")
    except Exception as exc:  # noqa: BLE001
        return 0, f"ERR {type(exc).__name__}: {exc}"


def contexts(body: str, needle: str, width: int = 120, limit: int = 3) -> list[str]:
    out = []
    for m in list(re.finditer(re.escape(needle), body))[:limit]:
        out.append(re.sub(r"\s+", " ", body[max(0, m.start() - width) : m.start() + width]))
    return out


def main() -> int:
    # 1) corsproxy del propio sitio
    targets = {
        "streams": "https://data.vidsrc.sh/api.php?type=movie&tmdb=%s&stream_urls" % TMDB,
        "meta": "https://data.vidsrc.sh/api.php?type=movie&tmdb=%s" % TMDB,
    }
    proxy: dict[str, object] = {}
    for name, target in targets.items():
        for variant, template in (
            ("plain", "https://pelisjuanita.com/vidsrc/corsproxy.php?url={u}"),
            ("enc", "https://pelisjuanita.com/vidsrc/corsproxy.php?url={ue}"),
        ):
            url = template.format(
                u=target,
                ue=urllib.parse.quote(target, safe=""),
            )
            code, body = get(url, referer="https://pelisjuanita.com/")
            proxy[f"{name}_{variant}"] = {
                "url": url[:160],
                "http": code,
                "bytes": len(body),
                "preview": re.sub(r"\s+", " ", body)[:260],
                "m3u8": body.count(".m3u8"),
            }
            notice(f"corsproxy {name}/{variant} http={code} bytes={len(body)} m3u8={body.count('.m3u8')}")
            time.sleep(0.2)
    REPORT["corsproxy"] = proxy

    # 2) mirrors con más HTML: buscar m3u8 y APIs reales
    mirrors = {
        "111movies": f"https://111movies.net/movie/{TMDB}",
        "nontongo": f"https://www.nontongo.win/embed/movie/{TMDB}",
        "2embed": f"https://2embed.stream/embed/movie/{TMDB}",
        "vidy.st": f"https://www.vidy.st/movie/{TMDB}",
        "cinemaos": f"https://cinemaos.tech/player/{TMDB}",
        "primesrc": f"https://primesrc.me/embed/movie?tmdb={TMDB}",
    }
    found: dict[str, object] = {}
    for name, url in mirrors.items():
        code, body = get(url, referer="https://pelisjuanita.com/")
        found[name] = {
            "http": code,
            "bytes": len(body),
            "m3u8_ctx": contexts(body, ".m3u8", 140, 3),
            "api_ctx": [c for c in contexts(body, "/api/", 90, 4)],
            "embed_urls": sorted(
                set(re.findall(r"https?://[A-Za-z0-9.-]+/(?:embed|e|v|player)/[^\s\"'<>]{0,80}", body))
            )[:6],
        }
        notice(f"mirror {name} http={code} bytes={len(body)} m3u8={body.count('.m3u8')}")
        time.sleep(0.25)
    REPORT["mirrors"] = found

    out = pathlib.Path("PelisJuanita/probe/last-resorts.json")
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps(REPORT, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    notice(f"reporte escrito en {out} ({out.stat().st_size} B)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
