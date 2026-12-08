#!/usr/bin/env python3
"""Sonda de hosts de PelisJuanita: Vimeus (película/serie) y Savefiles.

Estos tres "servidores" dejan de entregar enlaces en la sonda de reproducción. Aquí se
inspeccionan las respuestas reales (estado, redirecciones, HTML) para saber si el host cambió
su reproductor, si bloquea por UA/Referer o si el enlace de muestra ya caducó.

Uso: python3 scripts/probe_pelisjuanita_hosts.py
Escribe `PelisJuanita/probe/hosts-report.json` y emite anotaciones para el log de CI.
"""
from __future__ import annotations

import hashlib
import json
import pathlib
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import http.cookiejar

COOKIES = http.cookiejar.CookieJar()
OPENER = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(COOKIES))

BASE = "https://pelisjuanita.com/tv/app"
MAIN = "https://pelisjuanita.com"
UA = (
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
)
CERT = "9381e4d77c1d42a3d02472331249bed8e76a8df6af7082214ea8fcfc30aa653d"
PACKAGE = "com.pelisjuanita.app"
DEFAULT_SEED = "pj_sec_seed_2026_init"

REPORT: dict[str, object] = {}


def notice(text: str) -> None:
    print("::notice::" + text.replace("%", "%25").replace("\n", " ")[:900], flush=True)


def token(seed: str) -> str:
    minute = int(time.time()) // 60
    material = f"{CERT}:{PACKAGE}::{seed}:{minute}"
    return hashlib.sha256(material.encode()).hexdigest() + f".{minute}"


def fetch(url: str, referer: str = MAIN + "/") -> tuple[int, str, str]:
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
        with OPENER.open(req, timeout=25) as res:
            body = res.read().decode("utf-8", "replace")
            return res.status, res.geturl(), body
    except urllib.error.HTTPError as exc:
        return exc.code, url, exc.read().decode("utf-8", "replace")[:4000]
    except Exception as exc:  # noqa: BLE001
        return 0, url, f"EXC {type(exc).__name__}: {exc}"


def summarize(label: str, url: str, referer: str = MAIN + "/") -> dict[str, object]:
    code, final, body = fetch(url, referer)
    lower = body.lower()
    info: dict[str, object] = {
        "url": url,
        "http": code,
        "final_url": final,
        "bytes": len(body),
        "title": (re.search(r"<title[^>]*>(.*?)</title>", body, re.S | re.I) or [None, ""])[1][:120].strip(),
        "cloudflare": "just a moment" in lower or "challenge-platform" in lower,
        "has_script_data": 'id="data"' in lower or "id='data'" in lower,
        "has_packer": "eval(function(p,a,c,k,e" in lower,
        "m3u8": len(re.findall(r"\.m3u8", body)),
        "sources": 'sources' in lower,
        "file_key": bool(re.search(r"\bfile\s*:", body)),
        "iframe": len(re.findall(r"<iframe", body, re.I)),
        "preview": re.sub(r"\s+", " ", body)[:600],
        "body": body[:3000],
    }
    REPORT.setdefault("hosts", {})[label] = info
    notice(
        f"{label} http={code} bytes={info['bytes']} cf={info['cloudflare']} "
        f"data={info['has_script_data']} packer={info['has_packer']} m3u8={info['m3u8']} "
        f"iframe={info['iframe']} title={str(info['title'])[:60]}"
    )
    return info


def vimeus_embeds(html: str) -> list[dict[str, str]]:
    match = re.search(r'<script[^>]*id="data"[^>]*>(.*?)</script>', html, re.S)
    if not match:
        return []
    try:
        node = json.loads(match.group(1))
    except Exception:  # noqa: BLE001
        return []
    embeds = node.get("embeds") or []
    return [e for e in embeds if isinstance(e, dict) and str(e.get("url", "")).startswith("http")]


def real_servers() -> list[dict[str, str]]:
    """Servidores reales de una película reciente (para probar enlaces frescos de Vimeus/Savefiles)."""
    code, body = fetch(f"{BASE}/version.php?app_version=9")
    seed = DEFAULT_SEED
    match = re.search(r'"sec_seed"\s*:\s*"([^"]*)"', body)
    if code == 200 and match and match.group(1):
        seed = match.group(1)

    def signed(endpoint: str, query: dict[str, str]) -> str:
        params = dict(query)
        params["app_version"] = "9"
        params["pj_token"] = token(seed)
        return f"{BASE}/{endpoint}?" + "&".join(f"{k}={urllib.parse.quote(v, safe='')}" for k, v in params.items())

    out: list[dict[str, str]] = []
    seen: set[str] = set()
    for orden in ("recientes", "estrenos", "populares"):
        code, body = fetch(signed("movies.php", {"orden": orden, "pagina": "1"}))
        if code != 200:
            continue
        for slug in re.findall(r'"slug"\s*:\s*"([^"]+)"', body)[:12]:
            if slug in seen:
                continue
            seen.add(slug)
            _, detail = fetch(signed("movies.php", {"slug": slug}))
            blob = re.search(r'"servidores"\s*:\s*"([^"]+)"', detail)
            if not blob:
                continue
            decoded = decode_servers(blob.group(1))
            names = {s["server"].lower() for s in decoded}
            if names & {"vimeus", "savefiles"} or any(
                "vimeus" in s["url"] or "savefiles" in s["url"] for s in decoded
            ):
                out.extend(decoded)
                break
        if out:
            break
    return out


def decode_servers(blob: str) -> list[dict[str, str]]:
    import base64

    try:
        first = base64.b64decode(blob + "=" * (-len(blob) % 4))
        raw = base64.b64decode(first + b"=" * (-len(first) % 4))
        key = b"TuClaveSecretaSuperSeguraParaSer"
        from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes

        decryptor = Cipher(algorithms.AES(key), modes.CBC(b"1234567890123456")).decryptor()
        plain = decryptor.update(raw) + decryptor.finalize()
        plain = plain[: -plain[-1]]
        data = json.loads(plain.decode("utf-8", "replace"))
    except Exception:  # noqa: BLE001
        return []
    out = []
    for entry in data if isinstance(data, list) else []:
        if isinstance(entry, dict) and entry.get("url"):
            out.append(
                {
                    "server": str(entry.get("server-name") or entry.get("ServerName") or ""),
                    "audio": str(entry.get("idioma") or ""),
                    "quality": str(entry.get("calidad") or ""),
                    "url": str(entry["url"]),
                }
            )
    return out


def main() -> int:
    # 1) Enlaces de muestra de la sonda de reproducción.
    vimeus_movie = (
        "https://vimeus.net/e/movie?tmdb=1131943&view_key=D3dX7LTo6CgnhLGPyKahD9gDNZ2n82wJ2mpWu-SjS0M"
        "&title=Pelisjuanita&theme=minimal&autoplay=1"
    )
    vimeus_serie = (
        "https://vimeus.net/e/serie?tmdb=247718&se=1&ep=1&view_key=D3dX7LTo6CgnhLGPyKahD9gDNZ2n82wJ2mpWu-SjS0M"
        "&title=Pelisjuanita&theme=minimal&autoplay=1"
    )
    summarize("vimeus-movie", vimeus_movie)
    summarize("vimeus-serie", vimeus_serie)
    summarize("savefiles", "https://savefiles.com/e/lpkobe2ki65z")

    # 2) ¿El HTML de Vimeus trae `script#data` con embeds?
    code, final, body = fetch(vimeus_movie)
    embeds = vimeus_embeds(body)
    REPORT["vimeus_embeds"] = embeds[:6]
    notice(f"vimeus embeds={len(embeds)} " + ",".join(e.get("url", "")[:60] for e in embeds[:3]))
    for index, embed in enumerate(embeds[:3]):
        summarize(f"vimeus-embed-{index}", embed["url"], referer=final)

    # 2b) Variantes del reproductor de Vimeos (el embed devuelve "Loading video" sin packer).
    for variant, extra in (
        ("vimeos-origin", {"Origin": "https://vimeus.net"}),
        ("vimeos-xhr", {"X-Requested-With": "XMLHttpRequest", "Accept": "application/json, text/plain, */*"}),
    ):
        code, final, body = fetch(embeds[0]["url"] if embeds else vimeus_movie, referer=vimeus_movie)
        req_headers = extra
        try:
            req = urllib.request.Request(
                embeds[0]["url"] if embeds else vimeus_movie,
                headers={
                    "User-Agent": UA,
                    "Referer": "https://vimeus.net/",
                    "Accept-Language": "es-MX,es;q=0.9,en;q=0.8",
                    **req_headers,
                },
            )
            with urllib.request.urlopen(req, timeout=25) as res:
                body = res.read().decode("utf-8", "replace")
                code = res.status
        except Exception as exc:  # noqa: BLE001
            code, body = 0, f"EXC {exc}"
        REPORT.setdefault("vimeos_variants", {})[variant] = {
            "http": code,
            "bytes": len(body),
            "m3u8": len(re.findall(r"\.m3u8", body)),
            "script_src": re.findall(r'<script[^>]+src="([^"]+)"', body)[:4],
            "body": body[:2500],
        }
        srcs = ",".join(re.findall(r'<script[^>]+src="([^"]+)"', body)[:2])
        notice(f"{variant} http={code} bytes={len(body)} m3u8={body.count('.m3u8')}")
        notice(f"{variant} src_detail={srcs}")

    # 2c) Savefiles: el host responde con desafío de Cloudflare; se prueban endpoints alternos.
    sf_code = "lpkobe2ki65z"
    for label, url in (
        ("savefiles-api", f"https://savefiles.com/api/source/{sf_code}"),
        ("savefiles-dl", f"https://savefiles.com/dl?op=view&file_code={sf_code}"),
        ("savefiles-v", f"https://savefiles.com/v/{sf_code}"),
        ("savefiles-e-post", f"https://savefiles.com/e/{sf_code}"),
    ):
        summarize(label, url)
        time.sleep(0.4)

    # 2d) Flujo completo del challenge pg: GET (cookie) → POST del formulario → HTML del player.
    if embeds:
        embed_url = embeds[0]["url"]
        code, final, body = fetch(embed_url, referer=vimeus_movie)
        form = re.search(r'<form[^>]+action="([^"]+)"[^>]*>(.*?)</form>', body, re.S)
        fields: dict[str, str] = {}
        action = embed_url
        if form:
            action = urllib.parse.urljoin(final, form.group(1))
            for name, value in re.findall(r'<input[^>]+name="([^"]+)"[^>]*value="([^"]*)"', form.group(2)):
                fields[name] = value
        REPORT["pg_flow"] = {"action": action, "fields": sorted(fields), "cookies": list(COOKIES)}
        notice(f"pg form action={action[:80]} campos={','.join(sorted(fields))}")
        post_body = urllib.parse.urlencode(fields).encode()
        try:
            req = urllib.request.Request(
                action,
                data=post_body,
                headers={
                    "User-Agent": UA,
                    "Referer": final,
                    "Origin": "https://vimeos.net",
                    "Content-Type": "application/x-www-form-urlencoded",
                    "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                    "Accept-Language": "es-MX,es;q=0.9,en;q=0.8",
                },
                method="POST",
            )
            with OPENER.open(req, timeout=25) as res:
                posted = res.read().decode("utf-8", "replace")
                pcode = res.status
        except Exception as exc:  # noqa: BLE001
            posted, pcode = f"EXC {exc}", 0
        REPORT["pg_flow"].update(
            {
                "post_http": pcode,
                "post_bytes": len(posted),
                "post_m3u8": posted.count(".m3u8"),
                "post_packer": "eval(function(p,a,c,k,e" in posted.lower(),
                "post_has_pg": "pg_challenge" in posted,
                "post_body": posted[:2500],
            }
        )
        notice(
            f"pg post http={pcode} bytes={len(posted)} m3u8={posted.count('.m3u8')} "
            f"packer={'eval(function(p,a,c,k,e' in posted.lower()} pg={'pg_challenge' in posted}"
        )

    # 2e) El master.m3u8 de Vimeos devuelve 403 desde Media3: probar cabeceras.
    posted = pg_flow_body = REPORT.get("pg_flow", {}).get("post_body", "")
    master = re.search(r'"url"\s*:\s*"([^"]+\.m3u8[^"]*)"', posted)
    if master:
        master_url = master.group(1).replace("\\/", "/")
        REPORT["vimeos_master"] = {"url": master_url}
        for label, headers in (
            ("sin-cabeceras", {}),
            ("referer-origin", {"Referer": "https://vimeos.net/"}),
            ("referer-embed", {"Referer": embed_url if embeds else "https://vimeos.net/", "Origin": "https://vimeos.net"}),
            (
                "xvs-playback",
                {
                    "Referer": embed_url if embeds else "https://vimeos.net/",
                    "Origin": "https://vimeos.net",
                    "X-XVS-Playback": (re.search(r'"credential"\s*:\s*"([0-9a-f]{64})"', posted) or [None, ""])[1],
                },
            ),
        ):
            req = urllib.request.Request(
                master_url,
                headers={
                    "User-Agent": UA,
                    "Accept": "*/*",
                    "Accept-Language": "es-MX,es;q=0.9,en;q=0.8",
                    **headers,
                },
            )
            try:
                with OPENER.open(req, timeout=20) as res:
                    data = res.read()
                    code, size = res.status, len(data)
            except urllib.error.HTTPError as exc:
                code, size = exc.code, 0
            except Exception:  # noqa: BLE001
                code, size = 0, 0
            REPORT["vimeos_master"][label] = {"http": code, "bytes": size}
            notice(f"vimeos master {label} http={code} bytes={size}")
            time.sleep(0.3)
    else:
        notice("vimeos master no encontrado en el HTML del POST")

    # 2f) Guard del player de Vimeos: el master.m3u8 exige algo más (403 en los 3 intentos).
    for label, js_url in (
        ("xvs-guard", "https://vimeos.net/js/xvs-playback-guard-02p.js"),
        ("xvs-embed-js", "https://vimeos.net/la/video_embed.js?v=embed1"),
    ):
        jcode, jfinal, jbody = fetch(js_url, referer=vimeus_movie)
        REPORT[label] = {"http": jcode, "bytes": len(jbody), "body": jbody[:4000]}
        notice(f"{label} http={jcode} bytes={len(jbody)}")
        if "credential" in jbody or "m3u8" in jbody:
            snippet = re.sub(r"\s+", " ", jbody)
            for keyword in ("credential", "fetch(", "XMLHttpRequest", "cookie", "setRequestHeader"):
                idx = snippet.find(keyword)
                if idx >= 0:
                    notice(f"{label} {keyword}: {snippet[max(0, idx - 120):idx + 200]}")

    # 2g) Película «unholy-night»: su único servidor es Vidsrc (vsembed.su). Recorrer el flujo
    # del extractor paso a paso para ver dónde se pierde.
    vs_embed = (
        "https://vsembed.su/embed/movie?tmdb=1629109&ds_lang=es&sub_url="
        "https%3A%2F%2Fpelisjuanita.com%2Fvidsrc%2Fcorsproxy.php%3Furl%3Dhttps%253A%252F%252Fwww.subtitlecat.com"
        "%252Fsubs%252F1826%252FUnholy.Night.2026.720p.WEBRip.x264.AAC-%255BYTS.GG%2520-%2520YTS.BZ%255D-es-419.srt"
        "&sub_label=Espa%C3%B1ol&sub_lang=es&utm_source=pelisjuanita.com"
    )
    vs: dict[str, object] = {"embed": vs_embed}
    ecode, efinal, ebody = fetch(vs_embed, referer=MAIN + "/")
    vs["embed_http"] = ecode
    vs["embed_final"] = efinal
    vs["embed_bytes"] = len(ebody)
    vs["embed_flags"] = {
        "data_api": "data-api" in ebody,
        "iframe": "<iframe" in ebody.lower(),
        "cfg": "CFG" in ebody,
        "config": "CONFIG" in ebody,
        "player_iframe": "player_iframe" in ebody,
        "turnstile": "turnstile" in ebody.lower(),
        "maintenance": "maintenance" in ebody.lower(),
        "m3u8": ebody.count(".m3u8"),
        "pl_path": "/pl/" in ebody,
    }
    notice(f"vsembed embed http={ecode} bytes={len(ebody)} flags={vs['embed_flags']}")

    api_match = re.search(r'data-api=["\']([^"\']+)["\']', ebody)
    iframe_match = re.search(r'<iframe[^>]+src=["\']([^"\']+)["\']', ebody, re.I)
    vs["data_api"] = api_match.group(1) if api_match else None
    vs["iframe"] = iframe_match.group(1) if iframe_match else None

    landing = None
    if vs["data_api"]:
        api_url = urllib.parse.urljoin(efinal, vs["data_api"].replace("&amp;", "&"))
        variants = {
            "solo-referer": {},
            "origin": {"Origin": "https://vsembed.su"},
            "xhr": {"X-Requested-With": "XMLHttpRequest", "Accept": "application/json, text/plain, */*"},
            "fetch-meta": {
                "Sec-Fetch-Site": "same-origin",
                "Sec-Fetch-Mode": "cors",
                "Sec-Fetch-Dest": "empty",
                "Accept": "application/json, text/plain, */*",
            },
            "completo": {
                "Origin": "https://vsembed.su",
                "X-Requested-With": "XMLHttpRequest",
                "Sec-Fetch-Site": "same-origin",
                "Sec-Fetch-Mode": "cors",
                "Sec-Fetch-Dest": "empty",
                "Accept": "application/json, text/plain, */*",
            },
        }
        vs["data_api_variants"] = {}
        for label, extra in variants.items():
            req = urllib.request.Request(
                api_url,
                headers={
                    "User-Agent": UA,
                    "Referer": efinal,
                    "Accept-Language": "es-MX,es;q=0.9,en;q=0.8",
                    **extra,
                },
            )
            try:
                with OPENER.open(req, timeout=25) as res:
                    body = res.read().decode("utf-8", "replace")
                    code = res.status
            except urllib.error.HTTPError as exc:
                code, body = exc.code, exc.read().decode("utf-8", "replace")[:400]
            except Exception as exc:  # noqa: BLE001
                code, body = 0, f"EXC {exc}"
            vs["data_api_variants"][label] = {"http": code, "bytes": len(body), "body": body[:200]}
            notice(f"vsembed data-api {label} http={code} body={body[:120]}")
            if code == 200:
                try:
                    landing = json.loads(body).get("src") or landing
                except Exception:  # noqa: BLE001
                    pass
            time.sleep(0.3)
        vs["data_api"] = api_url
    if not landing and vs["iframe"]:
        landing = urllib.parse.urljoin(efinal, vs["iframe"])
    vs["landing"] = landing
    notice(f"vsembed landing={str(landing)[:120]}")

    def assigned_object(text: str, marker: str) -> str | None:
        idx = text.find(marker)
        if idx < 0:
            return None
        start = text.find("{", idx)
        if start < 0:
            return None
        depth = 0
        for pos in range(start, min(len(text), start + 20000)):
            char = text[pos]
            if char == "{":
                depth += 1
            elif char == "}":
                depth -= 1
                if depth == 0:
                    return text[start : pos + 1]
        return None

    if landing:
        lcode, lfinal, lbody = fetch(landing, referer=efinal)
        vs["landing_http"] = lcode
        vs["landing_final"] = lfinal
        vs["landing_bytes"] = len(lbody)
        vs["landing_flags"] = {
            "cfg": "CFG" in lbody,
            "config": "CONFIG" in lbody,
            "m3u8": lbody.count(".m3u8"),
            "pl": "/pl/" in lbody,
            "turnstile": "turnstile" in lbody.lower(),
        }
        notice(f"vsembed landing http={lcode} bytes={len(lbody)} flags={vs['landing_flags']}")
        cfg_raw = assigned_object(lbody, "CONFIG") or assigned_object(lbody, "CFG")
        if cfg_raw:
            try:
                cfg = json.loads(cfg_raw)
                vs["config"] = {
                    k: (v if isinstance(v, (int, float, bool)) else str(v)[:160])
                    for k, v in cfg.items()
                    if k in ("api", "apiToken", "turnstile", "cstCaptcha", "streamBase", "mediaType", "playerUrl", "season", "episode")
                }
            except Exception:  # noqa: BLE001
                vs["config"] = {"raw": cfg_raw[:400]}
            notice(f"vsembed config={json.dumps(vs.get('config'), ensure_ascii=False)[:400]}")
            # Intentar la API de streams con el token (lo que hace el extractor sin WebView).
            cfg = vs.get("config") or {}
            api_url = cfg.get("api") or cfg.get("streamBase")
            token = cfg.get("apiToken")
            if isinstance(api_url, str) and api_url.startswith("http"):
                sep = "&" if "?" in api_url else "?"
                full = api_url if not isinstance(token, str) or not token else f"{api_url}{sep}api_token={urllib.parse.quote(token)}"
                scode, sfinal, sbody = fetch(full, referer=lfinal)
                vs["stream_api"] = {"url": full[:200], "http": scode, "bytes": len(sbody), "body": sbody[:600]}
                notice(f"vsembed stream-api http={scode} bytes={len(sbody)}")
    # 2h) Cadena completa: landing (CFG) → player (CONFIG) → API de streams.
    if landing:
        cfg2_raw = assigned_object(lbody, "CONFIG") or assigned_object(lbody, "CFG")
        player_path = None
        if cfg2_raw:
            try:
                cfg2 = json.loads(cfg2_raw)
                vs["landing_config_keys"] = sorted(cfg2.keys())
                player_path = cfg2.get("playerUrl")
            except Exception:  # noqa: BLE001
                pass
        if not player_path:
            m2 = re.search(r"""(/embed/player/[^"'\s<>]+)""", lbody)
            player_path = m2.group(1) if m2 else None
        vs["player_path"] = str(player_path)[:200]
        if player_path:
            player_full = urllib.parse.urljoin(lfinal, player_path)
            pcode, pfinal, pbody = fetch(player_full, referer=lfinal)
            vs["player_http"] = pcode
            vs["player_final"] = pfinal
            vs["player_bytes"] = len(pbody)
            vs["player_flags"] = {
                "cfg": "CFG" in pbody,
                "config": "CONFIG" in pbody,
                "turnstile": "turnstile" in pbody.lower(),
                "m3u8": pbody.count(".m3u8"),
                "pl": "/pl/" in pbody,
                "wasm": ".wasm" in pbody,
            }
            notice(f"vsembed player http={pcode} bytes={len(pbody)} flags={vs['player_flags']}")
            pcfg_raw = assigned_object(pbody, "CONFIG") or assigned_object(pbody, "CFG")
            if pcfg_raw:
                try:
                    pcfg = json.loads(pcfg_raw)
                except Exception:  # noqa: BLE001
                    pcfg = {}
                vs["player_config_keys"] = sorted(pcfg.keys())
                vs["player_config"] = {
                    k: (v if isinstance(v, (int, float, bool)) else str(v)[:400])
                    for k, v in pcfg.items()
                }
                # Los «backup*» pueden ser reproductores alternativos sin Turnstile.
                vs["backup_candidates"] = {
                    k: str(pcfg.get(k))[:300]
                    for k in ("backupPlayer", "backupPrimary", "backupMulti", "spinnerSrc", "landing")
                    if pcfg.get(k)
                }
                for bkey in ("backupPlayer", "backupPrimary", "cacheBase"):
                    raw = pcfg.get(bkey)
                    if not isinstance(raw, str) or not raw:
                        continue
                    if not raw.startswith("http"):
                        raw = urllib.parse.urljoin(pfinal, raw)
                    bcode, bfinal, bbody = fetch(raw, referer=pfinal)
                    if bkey == "backupPlayer":
                        vs["multi_body"] = bbody[:20000]
                        providers = sorted(set(re.findall(r"https?://[A-Za-z0-9.-]+/(?:embed/)?(?:movie|tv)/?", bbody)))
                        vs["multi_providers"] = providers
                        tested = []
                        for base in providers[:6]:
                            target = base if base.endswith("/") else base + "/"
                            target = target + "1629109"
                            tcode, tfinal, tbody = fetch(target, referer=raw)
                            tested.append(
                                {
                                    "url": target,
                                    "http": tcode,
                                    "bytes": len(tbody),
                                    "m3u8": tbody.count(".m3u8"),
                                    "iframe": len(re.findall(r"<iframe", tbody, re.I)),
                                    "config": "CONFIG" in tbody,
                                    "ts": "turnstile" in tbody.lower(),
                                    "preview": re.sub(r"\s+", " ", tbody)[:260],
                                }
                            )
                            notice(
                                f"multi {target[:70]} http={tcode} bytes={len(tbody)} "
                                f"m3u8={tbody.count('.m3u8')} iframe={len(re.findall(chr(60)+'iframe', tbody, re.I))}",
                            )
                            time.sleep(0.3)
                        vs["multi_tested"] = tested
                    vs[f"{bkey}_probe"] = {
                        "url": raw[:250],
                        "http": bcode,
                        "bytes": len(bbody),
                        "turnstile": "turnstile" in bbody.lower(),
                        "m3u8": bbody.count(".m3u8"),
                        "config": "CONFIG" in bbody,
                        "iframes": re.findall(r'<iframe[^>]+src=["\']([^"\']+)["\']', bbody)[:8],
                        "http_urls": re.findall(r"https?://[A-Za-z0-9.-]+/[A-Za-z0-9._/?=&%-]{0,120}", bbody)[:12],
                        "preview": re.sub(r"\s+", " ", bbody)[:900],
                    }
                    notice(f"vsembed {bkey} http={bcode} bytes={len(bbody)} ts={'turnstile' in bbody.lower()}")
                notice(
                    "vsembed player config="
                    + json.dumps(vs.get("player_config"), ensure_ascii=False)[:700]
                )
                api_url2 = pcfg.get("api") or pcfg.get("streamBase")
                token2 = pcfg.get("apiToken") or ""
                if isinstance(api_url2, str) and api_url2.startswith("http"):
                    full2 = api_url2
                    if token2 and "api_token=" not in full2:
                        full2 += ("&" if "?" in full2 else "?") + "api_token=" + urllib.parse.quote(str(token2))
                    scode2, sfinal2, sbody2 = fetch(full2, referer=pfinal)
                    vs["stream_api2"] = {
                        "url": full2[:220],
                        "http": scode2,
                        "bytes": len(sbody2),
                        "m3u8": sbody2.count(".m3u8"),
                        "body": sbody2[:900],
                    }
                    notice(f"vsembed stream-api2 http={scode2} bytes={len(sbody2)} m3u8={sbody2.count('.m3u8')}")

    # 2i) Mirrors del multi-player: ¿alguno entrega HLS por HTTP sin Turnstile?
    mirrors: dict[str, object] = {}
    for label, url in (
        ("2embed", "https://2embed.stream/embed/movie/1629109"),
        ("vidrift", "https://embed.vidrift.net/embed/movie/1629109"),
        ("vidnest", "https://vidnest.pro/movie/1629109"),
        ("vidcore", "https://vidcore.net/movie/1629109"),
        ("nxsha", "https://nxsha.space/embed/movie/1629109"),
        ("vidfast", "https://vidfast.vc/movie/1629109"),
        ("vidrock", "https://vidrock.net/embed/movie/1629109"),
        ("primesrc", "https://primesrc.me/embed/movie/1629109"),
    ):
        mcode, mfinal, mbody = fetch(url, referer=MAIN + "/")
        info: dict[str, object] = {
            "url": url,
            "http": mcode,
            "bytes": len(mbody),
            "m3u8": mbody.count(".m3u8"),
            "iframes": re.findall(r'<iframe[^>]+src=["\']([^"\']+)["\']', mbody)[:4],
            "config": "CONFIG" in mbody,
            "ts": "turnstile" in mbody.lower(),
            "api": sorted(set(re.findall(r"/(?:api|embed)/[A-Za-z0-9._-]+(?:\.php)?", mbody)))[:6],
            "preview": re.sub(r"\s+", " ", mbody)[:260],
        }
        # Si hay iframe propio, seguirlo un nivel.
        if info["iframes"]:
            child = urllib.parse.urljoin(mfinal, str(info["iframes"][0]))
            ccode, cfinal, cbody = fetch(child, referer=mfinal)
            info["child"] = {
                "url": child,
                "http": ccode,
                "bytes": len(cbody),
                "m3u8": cbody.count(".m3u8"),
                "config": "CONFIG" in cbody,
                "preview": re.sub(r"\s+", " ", cbody)[:260],
            }
        mirrors[label] = info
        notice(f"mirror {label} http={mcode} bytes={len(mbody)} m3u8={info['m3u8']} iframe={len(info['iframes'])}")
        time.sleep(0.3)
    REPORT["vidsrc_mirrors"] = mirrors

    REPORT["vsembed_flow"] = vs

    # 3) Enlaces reales de la API (por si las muestras fijas caducaron).
    try:
        servers = real_servers()
    except Exception as exc:  # noqa: BLE001
        servers = []
        notice(f"real_servers EXC {type(exc).__name__}: {exc}")
    REPORT["live_servers"] = servers[:12]
    notice("servidores reales=" + ",".join(f"{s['server']}:{s['url'][:40]}" for s in servers[:6]))
    for index, srv in enumerate(servers[:4]):
        summarize(f"live-{index}-{srv['server'] or '?'}", srv["url"])

    dest = pathlib.Path("PelisJuanita/probe/hosts-report.json")
    dest.parent.mkdir(parents=True, exist_ok=True)
    dest.write_text(json.dumps(REPORT, indent=1, ensure_ascii=False))
    notice("reporte hosts escrito")
    return 0


if __name__ == "__main__":
    import traceback

    try:
        sys.exit(main())
    except Exception:  # noqa: BLE001
        lines = traceback.format_exc().strip().splitlines()[-6:]
        joined = "@@".join(line.replace("%", "%25").replace("\r", "%0D") for line in lines)
        print("::error::sonda hosts: " + joined.replace("\n", "%0A"), flush=True)
        raise
