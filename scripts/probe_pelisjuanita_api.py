#!/usr/bin/env python3
"""Sonda del canal APK de PelisJuanita (/tv/app/*.php con pj_token).

Replica en Python exactamente lo que hace `PelisJuanitaApi.kt` para verificar contra el
servidor real: token sha256, endpoints JSON y descifrado AES-128/256-CBC de `servidores`.
Escribe `PelisJuanita/probe/api-report.json` y emite anotaciones cortas para el log de CI.
"""
from __future__ import annotations

import base64
import hashlib
import json
import pathlib
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

BASE = "https://pelisjuanita.com/tv/app"
UA = (
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
)
CERT = "9381e4d77c1d42a3d02472331249bed8e76a8df6af7082214ea8fcfc30aa653d"
PACKAGE = "com.pelisjuanita.app"
DEFAULT_SEED = "pj_sec_seed_2026_init"
AES_KEY = "TuClaveSecretaSuperSeguraParaServidores2026!#"[:32].encode()
AES_IV = b"1234567890123456"

REPORT: dict[str, object] = {}


def notice(text: str) -> None:
    print("::notice::" + text.replace("%", "%25").replace("\n", " ")[:900], flush=True)


def token(seed: str, rule: str = "r1", path: str = "") -> str:
    minute = int(time.time()) // 60
    if rule == "r2":
        payload = f"{seed}:{minute}:{CERT}:{path}:{PACKAGE}"
    elif rule == "r3":
        payload = f"{PACKAGE}:{path}:{minute}:{seed}:{CERT}"
    elif rule == "r4":
        payload = f"{CERT}#{seed}#{path}#{minute}"
    else:
        payload = f"{CERT}:{PACKAGE}:{path}:{seed}:{minute}"
    return hashlib.sha256(payload.encode()).hexdigest() + f".{minute}"


def build(endpoint: str, query: dict[str, str], seed: str) -> str:
    params = dict(query)
    params["app_version"] = "9"
    params["pj_token"] = token(seed)
    return f"{BASE}/{endpoint}?" + "&".join(
        f"{k}={urllib.parse.quote(v, safe='')}" for k, v in params.items()
    )


def get(url: str, accept: str = "application/json") -> tuple[int, str]:
    req = urllib.request.Request(
        url,
        headers={
            "User-Agent": UA,
            "Accept": accept,
            "Accept-Language": "es-MX,es;q=0.9,en;q=0.8",
            "Referer": "https://pelisjuanita.com/",
        },
    )
    try:
        with urllib.request.urlopen(req, timeout=25) as res:
            return res.status, res.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as exc:
        return exc.code, exc.read().decode("utf-8", "replace")[:2000]
    except Exception as exc:  # noqa: BLE001
        return 0, f"EXC {type(exc).__name__}: {exc}"


def aes_decrypt(blob: str) -> str | None:
    try:
        from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes

        inner = base64.b64decode(re.sub(r"\s+", "", blob))
        cipher_bytes = base64.b64decode(re.sub(r"\s+", "", inner.decode("latin-1")))
        dec = Cipher(algorithms.AES(AES_KEY), modes.CBC(AES_IV)).decryptor()
        return (dec.update(cipher_bytes) + dec.finalize()).decode("utf-8", "replace")
    except Exception:  # noqa: BLE001
        return None


def check_servers_shape(body: str, tag: str) -> None:
    """Diagnóstico: cómo viene `servidores` (string, array, escapado...)."""
    out: dict[str, object] = {}
    m = re.search(r'"servidores"\s*:\s*(.)', body)
    if not m:
        out["shape"] = "ausente"
        REPORT.setdefault("servers_shape", {})[tag] = out
        return
    kind = m.group(1)
    out["shape"] = {"\"": "string", "[": "array", "{": "object", "n": "null"}.get(kind, kind)
    if kind == '"':
        raw = re.search(r'"servidores"\s*:\s*"((?:[^"\\]|\\.)*)"', body)
        value = raw.group(1) if raw else ""
        out["len"] = len(value)
        out["prefix"] = value[:80]
        out["html_escaped"] = "&amp;" in value or "&#" in value
        single = aes_decrypt(value)
        out["single_base64"] = bool(single)
        if single:
            out["single_preview"] = re.sub(r"\s+", " ", single)[:160]
        out["servers_single"] = len(decrypt_servers(body))
    elif kind == "[":
        arr = re.search(r'"servidores"\s*:\s*\[(.*?)\]', body, re.S)
        literals = re.findall(r'"((?:[^"\\]|\\.)*)"', arr.group(1)) if arr else []
        out["items"] = len(literals)
        out["decoded"] = sum(1 for item in literals if aes_decrypt(item))
    REPORT.setdefault("servers_shape", {})[tag] = out
    notice(f"servidores[{tag}] shape={out['shape']} len={out.get('len')} single={out.get('single_base64')} items={out.get('items')}")
    notice(f"  prefix={str(out.get('prefix'))[:120]}")


def entry_to_dict(entry: object) -> dict[str, str] | None:
    if not isinstance(entry, dict):
        return None
    url = entry.get("url") or ""
    if not url:
        return None
    return {
        "server": entry.get("ServerName") or entry.get("server_name") or entry.get("server-name") or "",
        "audio": entry.get("audio") or entry.get("idioma") or "",
        "quality": entry.get("quality") or entry.get("calidad") or "",
        "url": url,
    }


def decrypt_servers(body: str) -> list[dict[str, str]]:
    """`servidores` llega como string (películas) o como array de blobs (episodios)."""
    out: list[dict[str, str]] = []
    match = re.search(r'"servidores"\s*:\s*"((?:[^"\\]|\\.)*)"', body)
    if match:
        blobs = [match.group(1)]
    else:
        arr = re.search(r'"servidores"\s*:\s*\[(.*?)\]', body, re.S)
        blobs = re.findall(r'"((?:[^"\\]|\\.)*)"', arr.group(1)) if arr else []
    for blob in blobs:
        plain = aes_decrypt(blob)
        if not plain:
            continue
        cleaned = plain.strip("\x00\x01\x02\x03\x04\x05\x06\x07\x08\x0b\x0c\x0e\x0f\x10")
        try:
            data = json.loads(cleaned)
        except json.JSONDecodeError:
            continue
        for item in data if isinstance(data, list) else [data]:
            entry = entry_to_dict(item)
            if entry:
                out.append(entry)
    return out


def _legacy_decrypt_servers(body: str) -> list[dict[str, str]]:
    match = re.search(r'"servidores"\s*:\s*"((?:[^"\\]|\\.)*)"', body)
    out: list[dict[str, str]] = []
    if not match:
        return out
    plain = aes_decrypt(match.group(1))
    if not plain:
        return out
    cleaned = plain.strip("\x00\x01\x02\x03\x04\x05\x06\x07\x08\x0b\x0c\x0e\x0f\x10")
    try:
        data = json.loads(cleaned)
    except json.JSONDecodeError:
        return out
    entries = data if isinstance(data, list) else [data]
    for entry in entries:
        if not isinstance(entry, dict):
            continue
        url = entry.get("url") or ""
        if not url:
            continue
        out.append(
            {
                "server": entry.get("ServerName") or entry.get("server_name") or entry.get("server-name") or "",
                "audio": entry.get("audio") or entry.get("idioma") or "",
                "quality": entry.get("quality") or entry.get("calidad") or "",
                "url": url,
            }
        )
    return out


def main() -> int:
    code, body = get(f"{BASE}/version.php?app_version=9")
    seed = DEFAULT_SEED
    rule = "r1"
    if code == 200:
        seed = re.search(r'"sec_seed"\s*:\s*"([^"]*)"', body)
        rule = re.search(r'"sec_rule"\s*:\s*"([^"]*)"', body)
        seed = seed.group(1) if seed and seed.group(1) else DEFAULT_SEED
        rule = rule.group(1) if rule and rule.group(1) else "r1"
    REPORT["version"] = {"http": code, "sec_rule": rule, "seed_len": len(seed), "bytes": len(body)}
    notice(f"version http={code} rule={rule} seed={seed[:6]}…{len(seed)}b")

    code, body = get(build("movies.php", {"pagina": "1"}, seed))
    total_pages = re.search(r'"total_paginas"\s*:\s*(\d+)', body)
    first_slug = re.search(r'"slug"\s*:\s*"([^"]+)"', body)
    items = len(re.findall(r'"slug"\s*:\s*"', body))
    REPORT["catalog"] = {
        "http": code,
        "items": items,
        "total_paginas": int(total_pages.group(1)) if total_pages else None,
        "first": first_slug.group(1) if first_slug else None,
    }
    notice(f"movies http={code} items={items} paginas={REPORT['catalog']['total_paginas']}")

    slug = REPORT["catalog"]["first"] or "dreamquil"
    code, body = get(build("movies.php", {"slug": slug}, seed))
    title = re.search(r'"titulo"\s*:\s*"([^"]+)"', body)
    servers = decrypt_servers(body)
    check_servers_shape(body, "movie")
    REPORT["movie"] = {
        "http": code,
        "slug": slug,
        "titulo": title.group(1) if title else None,
        "servers": servers,
        "raw_len": len(body),
    }
    notice(f"movie {slug} http={code} titulo={REPORT['movie']['titulo']} servers={len(servers)}")
    for entry in servers[:4]:
        notice(f"  server {entry['server']} {entry['audio']}/{entry['quality']} {entry['url'][:80]}")

    code, body = get(build("series.php", {"slug": "el-don", "t": "1"}, seed))
    episodes = re.findall(r'"enum"\s*:\s*(\d+)', body)
    REPORT["series"] = {"http": code, "episodes": len(episodes), "first": episodes[:3]}
    notice(f"series el-don t=1 http={code} episodios={len(episodes)}")

    code, body = get(build("series.php", {"slug": "el-don", "t": "1", "e": "1"}, seed))
    ep_servers = decrypt_servers(body)
    keys = re.findall(r'"([a-zA-Z_]+)"\s*:', body)
    check_servers_shape(body, "episode")
    arr = re.search(r'"servidores"\s*:\s*\[(.*?)\]', body, re.S)
    REPORT["episode_blobs"] = re.findall(r'"((?:[^"\\]|\\.)*)"', arr.group(1))[:2] if arr else []
    REPORT["episode"] = {
        "http": code,
        "servers": ep_servers,
        "has_servidores": '"servidores"' in body,
        "keys": sorted(set(keys))[:24],
        "preview": re.sub(r"\s+", " ", body)[:300],
    }
    notice(f"episode el-don 1x1 http={code} servers={len(ep_servers)} servidores_key={'servidores' in body}")

    # Variantes por si el episodio necesita otro slug/parámetros.
    for label, query in (
        ("slug-compuesto", {"slug": "el-don-1x1", "t": "1", "e": "1"}),
        ("temporada-episodio", {"slug": "el-don", "temporada": "1", "episodio": "1"}),
        ("slug-episodio", {"slug": "el-don-1x1"}),
    ):
        c2, b2 = get(build("series.php", query, seed))
        s2 = decrypt_servers(b2)
        REPORT.setdefault("episode_variants", {})[label] = {
            "http": c2,
            "servers": len(s2),
            "has_servidores": '"servidores"' in b2,
        }
        notice(f"episodio {label} http={c2} servers={len(s2)} servidores_key={'servidores' in b2}")

    code, body = get(build("home.php", {}, seed))
    sections = re.findall(r'"categoria"\s*:\s*"([^"]+)"', body)
    cat_idx = body.find('"categoria"')
    first_section = body[max(0, cat_idx - 60) : cat_idx + 420] if cat_idx >= 0 else ""
    REPORT["home"] = {
        "http": code,
        "sections": sections,
        "first_section_keys": sorted(set(re.findall(r'"([a-zA-Z_]+)"\s*:', first_section)))[:16],
        "first_section_preview": re.sub(r"\s+", " ", first_section)[:300],
    }
    notice(f"home http={code} secciones={len(sections)}")

    code, body = get(f"{BASE}/buscar.php?q=dune")
    total = re.search(r'"total_registros"\s*:\s*(\d+)', body)
    REPORT["search"] = {"http": code, "results": len(re.findall(r'"slug"\s*:\s*"', body))}
    notice(f"buscar dune http={code} resultados={REPORT['search']['results']} total={total.group(1) if total else '?'}")

    # Comparativa de parámetros de orden: `orden=` (lo que usa el complemento) vs `filtro=` (port1).
    variants = {}
    for label, query in (
        ("orden-recientes", {"orden": "recientes", "pagina": "1"}),
        ("orden-estrenos", {"orden": "estrenos", "pagina": "1"}),
        ("filtro-recientes", {"filtro": "recientes", "pagina": "1"}),
        ("filtro-estrenos", {"filtro": "estrenos", "pagina": "1"}),
        ("solo-pagina", {"pagina": "1"}),
    ):
        c, b = get(build("movies.php", query, seed))
        first = re.search(r'"slug"\s*:\s*"([^"]+)"', b)
        variants[label] = {
            "http": c,
            "items": len(re.findall(r'"slug"\s*:\s*"', b)),
            "first": first.group(1) if first else None,
            "total": (re.search(r'"total_registros"\s*:\s*(\d+)', b) or [None, None])[1],
        }
        notice(
            f"movies {label} http={c} items={variants[label]['items']} "
            f"first={variants[label]['first']} total={variants[label]['total']}"
        )
    REPORT["param_variants"] = variants

    # ---------------------------------------------------------------- secciones del home
    # ¿De dónde salen las filas de la portada (géneros, populares…)? `home.php` es la portada
    # de la app; `movies.php`/`series.php` podrían aceptar filtros por género. Se comparan
    # primeras posiciones con la línea base (`orden=recientes`) para detectar filtros ignorados.
    home_sections: list[dict[str, object]] = []
    try:
        c, b = get(build("home.php", {}, seed))
        parsed = json.loads(b)
    except Exception:  # noqa: BLE001
        c, b, parsed = 0, "", None
    if isinstance(parsed, dict):
        REPORT["home_parsed_keys"] = sorted(parsed.keys())[:12]
    for entry in (parsed.get("sections") or parsed.get("secciones") or parsed.get("datos") or []) if isinstance(parsed, dict) else []:
        if not isinstance(entry, dict):
            continue
        name = entry.get("categoria") or entry.get("nombre") or entry.get("titulo") or ""
        data = entry.get("data") or entry.get("datos") or entry.get("items") or entry.get("peliculas") or []
        slugs = [d.get("slug") for d in data if isinstance(d, dict) and d.get("slug")][:3]
        home_sections.append({"name": name, "items": len(data), "slugs": slugs})
    REPORT["home_sections"] = home_sections
    notice(
        "home secciones="
        + " | ".join(f"{h['name']}({h['items']}):{','.join(str(x) for x in h['slugs'])}" for h in home_sections)[:800]
    )

    # Campos por ítem (¿hay género por registro para filtrar en el cliente?).
    for label, endpoint in (("movie", "movies.php"), ("series", "series.php")):
        c, b = get(build(endpoint, {"pagina": "1"}, seed))
        try:
            node = json.loads(b)
            first_item = (node.get("datos") or [{}])[0]
            REPORT.setdefault("item_fields", {})[label] = sorted(first_item.keys())
            REPORT.setdefault("item_genero", {})[label] = first_item.get("genero")
        except Exception:  # noqa: BLE001
            REPORT.setdefault("item_fields", {})[label] = []
    notice(
        "campos movie="
        + ",".join(str(x) for x in REPORT.get("item_fields", {}).get("movie", []))[:400]
    )

    # Filtros candidatos por género / populares.
    genre_queries = [
        ("genero-accion", {"genero": "accion", "pagina": "1"}),
        ("genero-accion-tilde", {"genero": "Acción", "pagina": "1"}),
        ("categoria-accion", {"categoria": "accion", "pagina": "1"}),
        ("genre-accion", {"genre": "accion", "pagina": "1"}),
        ("genero-id28", {"genero": "28", "pagina": "1"}),
        ("orden-populares", {"orden": "populares", "pagina": "1"}),
        ("orden-estrenos", {"orden": "estrenos", "pagina": "1"}),
        ("orden-recientes", {"orden": "recientes", "pagina": "1"}),
    ]
    for endpoint in ("movies.php", "series.php"):
        baseline = None
        table: dict[str, object] = {}
        for label, query in genre_queries:
            c, b = get(build(endpoint, query, seed))
            slugs = re.findall(r'"slug"\s*:\s*"([^"]+)"', b)[:3]
            total = re.search(r'"total_registros"\s*:\s*(\d+)', b)
            if label == "orden-recientes":
                baseline = slugs
            table[label] = {
                "http": c,
                "items": len(re.findall(r'"slug"\s*:\s*"', b)),
                "first": slugs,
                "total": int(total.group(1)) if total else None,
            }
            time.sleep(0.35)
        for label, row in table.items():
            row["same_as_baseline"] = row["first"] == baseline
        REPORT.setdefault("section_variants", {})[endpoint] = table
        notice(
            endpoint + " "
            + " | ".join(
                f"{k}:{v['items']}i/{v['total']}t/{','.join(v['first'][:1])}"
                + ("" if k == "orden-recientes" else ("=base" if v["same_as_baseline"] else "*"))
                for k, v in table.items()
            )
        )

    # Valores de `genero=` (etiquetas del APK) y filtros de audio/plataforma.
    candidate_genres = [
        "accion", "animacion", "anime", "aventura", "ciencia ficcion", "comedia",
        "crimen", "drama", "fantasia", "suspense", "terror", "dorama",
    ]
    genre_probe: dict[str, object] = {}
    for value in candidate_genres:
        c, b = get(build("movies.php", {"genero": value, "pagina": "1"}, seed))
        total = re.search(r'"total_registros"\s*:\s*(\d+)', b)
        genres = re.findall(r'"genero"\s*:\s*"([^"]{0,80})"', b)[:2]
        genre_probe[value] = {
            "http": c,
            "items": len(re.findall(r'"slug"\s*:\s*"', b)),
            "total": int(total.group(1)) if total else None,
            "first": re.findall(r'"slug"\s*:\s*"([^"]+)"', b)[:2],
            "generos": genres,
        }
        time.sleep(0.3)
    REPORT["genre_probe"] = genre_probe
    notice(
        "generos pelis: "
        + " | ".join(f"{k}={v['items']}i/{v['total']}t" for k, v in genre_probe.items())[:800]
    )

    series_genre: dict[str, object] = {}
    for value in ("accion", "anime", "dorama"):
        c, b = get(build("series.php", {"genero": value, "pagina": "1"}, seed))
        total = re.search(r'"total_registros"\s*:\s*(\d+)', b)
        series_genre[value] = {
            "http": c,
            "items": len(re.findall(r'"slug"\s*:\s*"', b)),
            "total": int(total.group(1)) if total else None,
            "generos": re.findall(r'"genero"\s*:\s*"([^"]{0,80})"', b)[:2],
        }
        time.sleep(0.3)
    REPORT["series_genre_probe"] = series_genre
    notice("generos series: " + " | ".join(f"{k}={v['items']}i/{v['total']}t" for k, v in series_genre.items()))

    for label, query in (
        ("audio-latino", {"audio": "latino", "pagina": "1"}),
        ("idioma-latino", {"idioma": "latino", "pagina": "1"}),
        ("plataforma-netflix", {"plataforma": "netflix", "pagina": "1"}),
        ("tipo-anime", {"tipo": "anime", "pagina": "1"}),
    ):
        c, b = get(build("movies.php", query, seed))
        total = re.search(r'"total_registros"\s*:\s*(\d+)', b)
        REPORT.setdefault("extra_filters", {})[label] = {
            "http": c,
            "items": len(re.findall(r'"slug"\s*:\s*"', b)),
            "total": int(total.group(1)) if total else None,
            "first": re.findall(r'"slug"\s*:\s*"([^"]+)"', b)[:2],
        }
        notice(f"{label} http={c} items={REPORT['extra_filters'][label]['items']}")

    # Paginación de los órdenes "populares" (¿sirve pagina=2?).
    for endpoint in ("movies.php", "series.php"):
        c2, b2 = get(build(endpoint, {"orden": "populares", "pagina": "2"}, seed))
        REPORT.setdefault("populares_page2", {})[endpoint] = {
            "http": c2,
            "items": len(re.findall(r'"slug"\s*:\s*"', b2)),
            "first": re.findall(r'"slug"\s*:\s*"([^"]+)"', b2)[:2],
            "total_paginas": (re.search(r'"total_paginas"\s*:\s*(\d+)', b2) or [None, None])[1],
        }
        notice(f"{endpoint} populares p2 items={REPORT['populares_page2'][endpoint]['items']}")
        time.sleep(0.3)

    # Valores de filtros que usa el home del complemento (audio, plataforma, ordenes).
    home_filters: dict[str, object] = {}
    for label, endpoint, query in (
        ("pelis-audio-latino", "movies.php", {"audio": "latino"}),
        ("pelis-audio-espanol", "movies.php", {"audio": "espanol"}),
        ("pelis-audio-castellano", "movies.php", {"audio": "castellano"}),
        ("pelis-audio-subtitulado", "movies.php", {"audio": "subtitulado"}),
        ("series-audio-latino", "series.php", {"audio": "latino"}),
        ("series-plataforma-netflix", "series.php", {"plataforma": "netflix"}),
        ("series-plataforma-hbo", "series.php", {"plataforma": "hbo max"}),
        ("series-plataforma-disney", "series.php", {"plataforma": "disney plus"}),
        ("series-plataforma-amazon", "series.php", {"plataforma": "amazon video"}),
        ("series-plataforma-prime", "series.php", {"plataforma": "prime video"}),
        ("series-orden-ultimos-episodios", "series.php", {"orden": "ultimos-episodios"}),
        ("series-orden-recientes", "series.php", {"orden": "recientes"}),
        ("pelis-orden-recientes", "movies.php", {"orden": "recientes"}),
        ("pelis-genero-ciencia-ficcion", "movies.php", {"genero": "ciencia ficcion"}),
        ("pelis-genero-animacion-p2", "movies.php", {"genero": "animacion", "pagina": "2"}),
    ):
        q = dict(query)
        q.setdefault("pagina", "1")
        c, b = get(build(endpoint, q, seed))
        total = re.search(r'"total_registros"\s*:\s*(\d+)', b)
        first = re.findall(r'"slug"\s*:\s*"([^"]+)"', b)[:2]
        home_filters[label] = {
            "endpoint": endpoint,
            "query": q,
            "http": c,
            "items": len(re.findall(r'"slug"\s*:\s*"', b)),
            "total": int(total.group(1)) if total else None,
            "first": first,
        }
        notice(f"{label} http={c} items={home_filters[label]['items']} total={home_filters[label]['total']} first={first[:1]}")
        time.sleep(0.35)
    REPORT["home_filters"] = home_filters

    # Caso concreto: película que falla en el complemento («enlaces no encontrados»).
    focus_slugs = ("unholy-night", "ray-gunn")
    focus: dict[str, object] = {}
    for slug in focus_slugs:
        c, b = get(build("movies.php", {"slug": slug}, seed))
        servers_focus = decrypt_servers(b)
        try:
            node = json.loads(b).get("datos") or {}
        except Exception:  # noqa: BLE001
            node = {}
        shape = "string" if '"servidores":"' in b or '"servidores": "' in b else (
            "array" if re.search(r'"servidores"\s*:\s*\[', b) else "none"
        )
        focus[slug] = {
            "http": c,
            "titulo": node.get("titulo") or node.get("nombre"),
            "servidores_shape": shape,
            "servidores_len": len(node.get("servidores") or ""),
            "idiomas": sorted({s["audio"] for s in servers_focus}),
            "servers": servers_focus,
            "keys": sorted(node.keys())[:40] if isinstance(node, dict) else [],
        }
        notice(
            f"focus {slug} http={c} shape={shape} servers={len(servers_focus)} "
            f"idiomas={','.join(sorted({s['audio'] for s in servers_focus}))} "
            f"urls={' | '.join(s['url'][:60] for s in servers_focus[:4])}"
        )
        time.sleep(0.4)
    REPORT["focus"] = focus

    # ¿buscar.php acepta filtros de género sin consulta?
    for label, query in (
        ("buscar-genero", {"q": "", "genero": "accion", "pagina": "1"}),
        ("buscar-vacio", {"q": "", "pagina": "1"}),
    ):
        c, b = get(build("buscar.php", query, seed))
        REPORT.setdefault("search_filters", {})[label] = {
            "http": c,
            "items": len(re.findall(r'"slug"\s*:\s*"', b)),
            "first": re.findall(r'"slug"\s*:\s*"([^"]+)"', b)[:3],
        }
        notice(f"{label} http={c} items={REPORT['search_filters'][label]['items']}")

    # Control negativo: token inválido debe ser 403.
    bad = f"{BASE}/movies.php?app_version=9&pj_token=deadbeef.1"
    code_bad, _ = get(bad)
    REPORT["negative"] = {"http": code_bad}
    notice(f"token inválido http={code_bad} (esperado 403)")

    dest = pathlib.Path("PelisJuanita/probe/api-report.json")
    dest.parent.mkdir(parents=True, exist_ok=True)
    dest.write_text(json.dumps(REPORT, indent=1, ensure_ascii=False))

    ok = (
        REPORT["version"]["http"] == 200
        and REPORT["catalog"]["http"] == 200
        and REPORT["catalog"]["items"] > 0
        and code_bad in (401, 403)
    )
    print(f"::notice::resultado={'OK' if ok else 'REVISAR'}")
    return 0 if ok else 0  # nunca bloquea: el reporte es el resultado


if __name__ == "__main__":
    sys.exit(main())
