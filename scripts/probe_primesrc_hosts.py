#!/usr/bin/env python3
"""primesrc.me entrega (host, key); ¿qué URL de cada host responde y reproduce?

La API `https://primesrc.me/api/v1/s?type=movie&tmdb=<id>` devuelve `servers`
(Filemoon, Voe, Dood, Mixdrop… con una `key`). Aquí se prueban las plantillas de
URL habituales de cada host para saber cuál entrega el reproductor.

Uso: python3 scripts/probe_primesrc_hosts.py
Escribe `PelisJuanita/probe/primesrc-hosts.json`.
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
API = f"https://primesrc.me/api/v1/s?type=movie&tmdb={TMDB}"
REPORT: dict[str, object] = {}

TEMPLATES: dict[str, list[str]] = {
    "Mixdrop": [
        "https://mixdrop.co/e/{k}",
        "https://mixdrop.ag/e/{k}",
        "https://mixdrop.top/e/{k}",
        "https://mixdrop.sx/e/{k}",
        "https://mixdrop.ps/e/{k}",
    ],
    "Voe": ["https://voe.sx/e/{k}", "https://voe.sx/{k}", "https://voe.sx/e/{k}/"],
    "Dood": [
        "https://dood.wf/e/{k}",
        "https://dood.la/e/{k}",
        "https://doodstream.com/e/{k}",
        "https://dood.so/e/{k}",
    ],
    "Filemoon": [
        "https://filemoon.sx/e/{k}",
        "https://filemoon.to/e/{k}",
        "https://filemoon.link/e/{k}",
        "https://filemoon.sx/d/{k}",
    ],
}

MARKERS = {
    "Mixdrop": ("MDCore", "wurl", "m3u8", ".mp4"),
    "Voe": ("window.location.href", "hls", "m3u8", "'f7'", '"f7"', "mp4"),
    "Dood": ("pass_md5", "token", "download", "mp4"),
    "Filemoon": ("m3u8", "sources", "eval(", "packed"),
}


def notice(text: str) -> None:
    print("::notice::" + text.replace("%", "%25").replace("\n", " ")[:900], flush=True)


def get(url: str, referer: str = "https://primesrc.me/") -> tuple[int, str, str]:
    req = urllib.request.Request(
        url,
        headers={
            "User-Agent": UA,
            "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Accept-Language": "es-MX,es;q=0.9,en;q=0.8",
            "Referer": referer,
        },
    )
    try:
        with urllib.request.urlopen(req, timeout=25) as res:
            return res.status, res.geturl(), res.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as exc:
        return exc.code, url, exc.read().decode("utf-8", "replace")
    except Exception as exc:  # noqa: BLE001
        return 0, url, f"ERR {type(exc).__name__}: {exc}"


def main() -> int:
    code, final, body = get(API, referer="https://primesrc.me/")
    REPORT["api"] = {"http": code, "bytes": len(body), "final": final}
    if code != 200:
        REPORT["api"]["preview"] = body[:300]
        notice(f"primesrc api http={code}")
        out = pathlib.Path("PelisJuanita/probe/primesrc-hosts.json")
        out.write_text(json.dumps(REPORT, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        return 1

    servers = json.loads(body).get("servers") or []
    REPORT["servers"] = servers
    notice(f"primesrc servers={len(servers)}")

    results: dict[str, object] = {}
    for srv in servers:
        name = srv.get("name") or ""
        key = srv.get("key") or ""
        templates = TEMPLATES.get(name) or []
        if not templates or not key:
            continue
        entry: dict[str, object] = {"key": key, "tries": {}}
        for tpl in templates:
            url = tpl.format(k=key)
            tcode, tfinal, tbody = get(url)
            low = tbody.lower()
            marks = [m for m in MARKERS.get(name, ()) if m.lower() in low]
            entry["tries"][url] = {
                "http": tcode,
                "final": tfinal,
                "bytes": len(tbody),
                "marks": marks,
                "m3u8": tbody.count(".m3u8"),
                "preview": re.sub(r"\s+", " ", tbody)[:160],
            }
            notice(f"{name} {url[:60]} http={tcode} bytes={len(tbody)} marks={marks}")
            time.sleep(0.25)
        results[f"{name}:{key}"] = entry
    REPORT["hosts"] = results

    out = pathlib.Path("PelisJuanita/probe/primesrc-hosts.json")
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps(REPORT, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    notice(f"reporte escrito en {out} ({out.stat().st_size} B)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
