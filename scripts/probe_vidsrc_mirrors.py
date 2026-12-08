#!/usr/bin/env python3
"""¿Se pueden sacar enlaces de los mirrors que ofrece el reproductor de Vidsrc?

Para una película cuyo único servidor es Vidsrc/vsembed, el player abre
`/embed/iframe_player/multi.html` con una tabla de ~25 mirrors (vidlink, vidfast,
nxsha, 2embed, vidnest, vidrock, 111movies…). Aquí se comprueba, por HTTP puro:

1. qué servidores lista la propia página de PelisJuanita para la película,
2. qué mirrors anuncia Vidsrc,
3. qué devuelve cada mirror al pedirle la película,
4. si alguno responde con un JSON/HLS utilizable sin navegador.

Uso: python3 scripts/probe_vidsrc_mirrors.py
Escribe `PelisJuanita/probe/vidsrc-mirrors.json` y emite anotaciones para CI.
"""
from __future__ import annotations

import http.cookiejar
import json
import pathlib
import re
import time
import urllib.error
import urllib.parse
import urllib.request

COOKIES = http.cookiejar.CookieJar()
OPENER = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(COOKIES))

MAIN = "https://pelisjuanita.com"
UA = (
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
)
TMDB = "1629109"  # unholy-night
SLUG = "unholy-night"

REPORT: dict[str, object] = {}


def notice(text: str) -> None:
    print("::notice::" + text.replace("%", "%25").replace("\n", " ")[:900], flush=True)


def fetch(
    url: str,
    referer: str = MAIN + "/",
    method: str = "GET",
    body: bytes | None = None,
    extra: dict[str, str] | None = None,
    timeout: int = 25,
) -> tuple[int, str, str]:
    headers = {
        "User-Agent": UA,
        "Accept": "*/*",
        "Accept-Language": "es-MX,es;q=0.9,en;q=0.8",
        "Referer": referer,
    }
    if body is not None:
        headers["Content-Type"] = "application/json"
    if extra:
        headers.update(extra)
    req = urllib.request.Request(url, data=body, headers=headers, method=method)
    try:
        with OPENER.open(req, timeout=timeout) as res:
            raw = res.read()
            return res.status, res.geturl(), raw.decode("utf-8", "replace")
    except urllib.error.HTTPError as exc:
        return exc.code, url, exc.read().decode("utf-8", "replace")
    except Exception as exc:  # noqa: BLE001 - red/timeout: se reporta, no se corta
        return 0, url, f"ERR {type(exc).__name__}: {exc}"


def uniq(items, limit: int = 30):
    seen, out = set(), []
    for item in items:
        if item in seen or not item:
            continue
        seen.add(item)
        out.append(item)
        if len(out) >= limit:
            break
    return out


def clues(body: str) -> dict[str, object]:
    """Pistas de la página: iframes, scripts, m3u8 y llamadas a APIs."""
    text = body.replace("&amp;", "&")
    return {
        "iframes": uniq(re.findall(r"<iframe[^>]+src=[\"']([^\"']+)[\"']", text, re.I), 6),
        "scripts": uniq(re.findall(r"<script[^>]+src=[\"']([^\"']+)[\"']", text, re.I), 8),
        "m3u8": uniq(re.findall(r"https?://[^\s\"'<>\\]+\.m3u8[^\s\"'<>\\]*", text), 6),
        "api_hits": uniq(
            re.findall(r"(?:fetch|axios\.get|axios\.post|\\$\.get|\\$\.ajax)\(\s*[\"'`]([^\"'`]+)", text),
            8,
        ),
        "paths": uniq(re.findall(r"[\"'](/(?:api|embed|v|e|stream|src)/[A-Za-z0-9._/-]+)[\"']", text), 10),
        "has_playlist_word": any(
            word in text.lower() for word in ("m3u8", "playlist", "\"sources\"", "\"stream\"")
        ),
    }


# Mirror -> URL del reproductor (plantillas sacadas del propio multi.html de Vidsrc).
MIRRORS: dict[str, str] = {
    "vidy.st": "https://www.vidy.st/movie/{id}?color=8B5CF6&autoplay=true",
    "vidrift": "https://embed.vidrift.net/embed/movie/{id}?autoplay=true",
    "vidnest.pro": "https://vidnest.pro/movie/{id}?autoplay=true",
    "vidfast": "https://vidfast.vc/movie/{id}?autoplay=true",
    "nxsha_es": "https://nxsha.space/embed/movie/{id}?lang=es&autoplay=true&sub=es",
    "nxsha_en": "https://nxsha.space/embed/movie/{id}?lang=en&autoplay=true&sub=en",
    "vidcore": "https://vidcore.net/movie/{id}?autoPlay=true&sub=es",
    "vidrock": "https://vidrock.net/embed/movie/{id}?autoplay=true",
    "primesrc": "https://primesrc.me/embed/movie?tmdb={id}",
    "2embed": "https://2embed.stream/embed/movie/{id}",
    "cinemaos": "https://cinemaos.tech/player/{id}",
    "vidnest.fun": "https://vidnest.fun/movie/{id}",
    "nontongo": "https://www.nontongo.win/embed/movie/{id}",
    "vidlink": "https://vidlink.pro/movie/{id}?primaryColor=8B5CF6&autoplay=true",
    "modiplay": "https://rozgarlelo.modiplay.xyz/embed/tmdb/movie?id={id}",
    "xpass": "https://play.xpass.top/e/movie/{id}",
    "111movies": "https://111movies.net/movie/{id}",
    "rivestream": "https://www.rivestream.app/embed?type=movie&id={id}",
    "frembed": "https://frembed.uno/embed/movie/{id}",
}

# APIs conocidas/plausibles por mirror (se prueban todas contra la película).
API_GUESSES: dict[str, list[str]] = {
    "vidlink.pro": [
        "https://vidlink.pro/api/b/movie/{id}",
        "https://vidlink.pro/api/movie/{id}",
        "https://vidlink.pro/api/b/tv/{id}/1/1",
    ],
    "vidfast.vc": [
        "https://vidfast.vc/api/movie/{id}",
        "https://vidfast.vc/api/streams/{id}",
    ],
    "vidnest.pro": ["https://vidnest.pro/api/movie/{id}"],
    "vidcore.net": ["https://vidcore.net/api/movie/{id}"],
    "vidrock.net": ["https://vidrock.net/api/movie/{id}", "https://vidrock.net/embed/movie/{id}"],
    "111movies.net": ["https://111movies.net/api/movie/{id}", "https://111movies.net/api/v1/movie/{id}"],
    "vidnest.fun": ["https://vidnest.fun/api/movie/{id}"],
}


def looks_streamable(status: int, body: str) -> dict[str, object]:
    low = body.lower()
    return {
        "http": status,
        "bytes": len(body),
        "m3u8": body.count(".m3u8"),
        "json": low.lstrip().startswith("{") or low.lstrip().startswith("["),
        "stream_words": any(w in low for w in ("playlist", "sources", "\"stream\"", "m3u8", "hls")),
        "preview": re.sub(r"\s+", " ", body)[:200],
    }


def main() -> int:
    # 1) ¿Qué servidores da la propia página de PelisJuanita para esta película?
    page_url = f"{MAIN}/movies/pelicula/{SLUG}"
    code, final, body = fetch(page_url)
    rows = re.findall(r"cargarServior\(\s*'([^']+)'", body.replace("&amp;", "&"))
    REPORT["page"] = {
        "url": final,
        "http": code,
        "bytes": len(body),
        "rows": uniq(rows, 20),
        "rows_count": len(rows),
        "server_labels": uniq(re.findall(r"<td[^>]*>\s*([A-Za-z0-9 ._/-]{3,24})\s*</td>", body), 20),
    }
    notice(f"pelisjuanita {code} rows={len(rows)} first={uniq(rows, 3)}")

    # 2) Tabla de mirrors del multi.html de Vidsrc.
    embed = f"https://vsembed.su/embed/movie?tmdb={TMDB}&ds_lang=es"
    ecode, efinal, ebody = fetch(embed)
    api_path = re.search(r"data-api=[\"']([^\"']+)[\"']", ebody)
    report: dict[str, object] = {"embed": {"http": ecode, "bytes": len(ebody), "api": None}}
    if api_path:
        api_url = urllib.parse.urljoin(efinal, api_path.group(1).replace("&amp;", "&"))
        scode, _, sbody = fetch(api_url, referer=efinal)
        try:
            src = json.loads(sbody).get("src", "")
        except Exception:  # noqa: BLE001
            src = ""
        report["embed"]["api"] = {"http": scode, "src": bool(src)}
        if src:
            lcode, lfinal, lbody = fetch(src, referer=efinal)
            player = re.search(r"playerUrl:\s*[\"']([^\"']+)[\"']", lbody)
            report["landing"] = {"http": lcode, "bytes": len(lbody), "player": bool(player)}
            if player:
                purl = urllib.parse.urljoin(lfinal, player.group(1))
                pcode, pfinal, pbody = fetch(purl, referer=lfinal)
                multi = re.search(r"backupPlayer:\s*[\"']([^\"']+)[\"']", pbody)
                report["player"] = {"http": pcode, "bytes": len(pbody), "multi": bool(multi)}
                if multi:
                    murl = urllib.parse.urljoin(pfinal, multi.group(1))
                    mcode, _, mbody = fetch(murl, referer=pfinal)
                    names = re.findall(r'name:"([^"]+)"', mbody)
                    report["multi"] = {
                        "http": mcode,
                        "bytes": len(mbody),
                        "names": uniq(names, 40),
                    }
                    notice(f"multi {mcode} mirrors={len(set(names))}")

    # 3) Cada mirror: página + pistas.
    mirrors: dict[str, object] = {}
    for name, tpl in MIRRORS.items():
        url = tpl.format(id=TMDB)
        code, final, body = fetch(url)
        info = {"url": url, "http": code, "bytes": len(body), "final": final}
        info.update(clues(body))
        mirrors[name] = info
        notice(
            f"mirror {name} http={code} bytes={len(body)} "
            f"m3u8={body.count('.m3u8')} iframes={len(info['iframes'])}",
        )
        time.sleep(0.25)
    REPORT["mirrors"] = mirrors

    # 4) APIs conocidas por mirror (GET y POST).
    apis: dict[str, object] = {}
    for host, guesses in API_GUESSES.items():
        referer = f"https://{host}/"
        for tpl in guesses:
            url = tpl.format(id=TMDB)
            for method, body in (("GET", None), ("POST", b'{"id":"' + TMDB.encode() + b'","tmdbId":' + TMDB.encode() + b"}")):
                code, final, rbody = fetch(url, referer=referer, method=method, body=body)
                key = f"{host} {method} {tpl.replace('{id}', TMDB)}"
                info = looks_streamable(code, rbody)
                apis[key] = info
                if info["m3u8"] or (info["json"] and info["stream_words"]):
                    notice(f"API {key} -> http={code} m3u8={info['m3u8']} bytes={info['bytes']}")
                time.sleep(0.2)
    REPORT["apis"] = apis

    out = pathlib.Path("PelisJuanita/probe/vidsrc-mirrors.json")
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps(REPORT, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    notice(f"reporte escrito en {out} ({out.stat().st_size} B)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
