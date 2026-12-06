#!/usr/bin/env python3
"""Sonda de servidores de AllCalidad: compara la API `player` con el HTML de la ficha.

Uso:
    python3 scripts/allcalidad_servers_probe.py [slug ...]
"""

from __future__ import annotations

import json
import pathlib
import re
import sys
import urllib.error
import urllib.request
from urllib.parse import urlencode, urljoin, urlsplit

ROOT = "https://allcalidad.re"
API = ROOT + "/api/rest"
UA = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
)

TARGETS = [
    ("movies", "el-corazon-de-la-bestia-2026"),
    ("movies", "la-odisea-2026"),
    ("movies", "spider-man-un-nuevo-dia-2026"),
    ("tvshows", "palacio-2026"),
    ("animes", "arcane-2021"),
]


def fetch(url: str, timeout: int = 45, referer: str = ROOT + "/") -> tuple[int, str]:
    request = urllib.request.Request(
        url,
        headers={
            "User-Agent": UA,
            "Referer": referer,
            "Accept": "application/json, text/html, */*",
            "Accept-Language": "es-MX,es;q=0.9,en;q=0.8",
        },
    )
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            return response.status, response.read().decode("utf-8", "replace")
    except Exception as exc:  # noqa: BLE001 - la sonda informa el error tal cual
        return 0, f"{type(exc).__name__}: {exc}"


def post_id(post_type: str, slug: str) -> int | None:
    status, body = fetch(f"{API}/single?post_name={slug}&post_type={post_type}")
    if status != 200:
        print(f"single {slug} -> HTTP {status}")
        return None
    try:
        data = json.loads(body).get("data") or {}
    except json.JSONDecodeError:
        return None
    return data.get("_id")


def player_embeds(post: int) -> tuple[list[dict], dict]:
    out: list[dict] = []
    raw: dict = {}
    for query in (f"_any=1", "", "&all=1", "&_all=1"):
        url = f"{API}/player?post_id={post}{query}" if query else f"{API}/player?post_id={post}"
        status, body = fetch(url)
        try:
            payload = json.loads(body)
        except json.JSONDecodeError:
            print(f"player {url} -> HTTP {status} sin JSON")
            continue
        if query in ("_any=1", ""):
            shape = "list" if isinstance(payload.get("data"), list) else "dict"
            out_dir = pathlib.Path("AllCalidad/probe")
            out_dir.mkdir(parents=True, exist_ok=True)
            (out_dir / f"player-{post}-{shape}.json").write_text(body)
        data = payload.get("data")
        key = query or "(sin extra)"
        if isinstance(data, dict):
            embeds = data.get("embeds") or []
            raw[key] = {
                "status": status,
                "shape": "dict",
                "keys": sorted(data.keys()),
                "count": len(embeds),
                "hosts": [urlsplit(e.get("url", "")).hostname for e in embeds],
                "sample": embeds[:4],
            }
            if query in ("_any=1", ""):
                out = embeds
        elif isinstance(data, list):
            flat = [i for i in data if isinstance(i, dict) and i.get("url")]
            if query in ("_any=1", "") and flat and not out:
                out = flat
            hosts = []
            for item in data:
                if isinstance(item, dict):
                    embeds = item.get("embeds") or []
                    hosts.extend(urlsplit(e.get("url", "")).hostname for e in embeds if isinstance(e, dict))
                    if not embeds and item.get("url"):
                        hosts.append(urlsplit(item["url"]).hostname)
                elif isinstance(item, str):
                    hosts.append(urlsplit(item).hostname or item[:40])
            raw[key] = {
                "status": status,
                "shape": "list",
                "count": len(data),
                "hosts": hosts,
                "sample": json.dumps(data[:3], ensure_ascii=False)[:400],
            }
        else:
            raw[key] = {"status": status, "shape": type(data).__name__, "sample": json.dumps(payload, ensure_ascii=False)[:300]}
    return out, raw


def page_servers(url: str) -> list[str]:
    status, html = fetch(url)
    if status != 200:
        return [f"HTTP {status}"]
    block = re.search(r'<section id="servers".*?</section>', html, re.S)
    if not block:
        return ["(sin bloque de servidores en el HTML)"]
    hosts = re.findall(r"<li class=\"server[^\"]*\"><span>([^<]+)</span>", block.group(0))
    if hosts:
        return hosts
    return ["(bloque sin <span>)"]


def post(url: str, form: dict, referer: str = ROOT + "/", timeout: int = 45) -> tuple[int, str]:
    payload = urlencode(form).encode()
    host = urlsplit(url).hostname or ""
    request = urllib.request.Request(
        url,
        data=payload,
        headers={
            "User-Agent": UA,
            "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Accept-Language": "es-MX,es;q=0.9,en;q=0.8",
            "Content-Type": "application/x-www-form-urlencoded",
            "Referer": referer,
            "Origin": "https://" + host,
        },
        method="POST",
    )
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            return response.status, response.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as error:
        return error.code, error.read().decode("utf-8", "replace")


def embed_status(embed: dict) -> dict:
    url = embed.get("url", "")
    status, html = fetch(url, referer=ROOT + "/")
    host = (urlsplit(url).hostname or "embed").replace(".", "_")
    stem = (urlsplit(url).path or "/").strip("/").replace("/", "_") or "root"
    out_dir = pathlib.Path("AllCalidad/probe")
    out_dir.mkdir(parents=True, exist_ok=True)
    (out_dir / f"{host}__{stem}.html").write_text(html)
    info = {
        "host": urlsplit(url).hostname,
        "http": status,
        "bytes": len(html),
        "eval": "eval(function(p,a,c,k,e" in html,
        "m3u8": len(re.findall(r"[^\"'\s]+\.m3u8[^\"'\s]*", html)),
        "iframe": re.findall(r"<iframe[^>]+src=\"([^\"]+)\"", html)[:2],
        "mp4": len(re.findall(r"[^\"'\s]+\.mp4[^\"'\s]*", html)),
    }
    if status == 200 and not html.startswith(("{", "<")):
        info["head"] = html[:80]
    # Vimeos sirve una antesala «Loading video» con un formulario que se autoenvía por POST.
    form = re.search(r'<form[^>]+id="playback"[^>]*action="([^"]*)"[^>]*>(.*?)</form>', html, re.S)
    if form:
        action_url = urljoin(url, form.group(1))
        fields = dict(re.findall(r'name="([^"]+)"\s+value="([^"]*)"', form.group(2)))
        try:
            status2, html2 = post(action_url, fields, referer=url)
        except Exception as error:  # noqa: BLE001
            info["post"] = {"error": str(error)}
        else:
            (out_dir / f"{host}__{stem}__post.html").write_text(html2)
            info["post"] = {
                "url": action_url,
                "fields": sorted(fields),
                "http": status2,
                "bytes": len(html2),
                "eval": "eval(function(p,a,c,k,e" in html2,
                "guard": "XVSPlaybackGuard" in html2,
                "m3u8": len(re.findall(r"[^\"'\s]+\.m3u8[^\"'\s]*", html2)),
                "tracks": len(re.findall(r"file:\s*[\"']([^\"']+\.(?:vtt|srt))", html2)),
            }
    return info


def main() -> int:
    targets = TARGETS
    if len(sys.argv) > 1:
        targets = [("movies", slug) for slug in sys.argv[1:]]
    for post_type, slug in targets:
        print(f"\n===== {post_type}/{slug}")
        pid = post_id(post_type, slug)
        print("id:", pid)
        if not pid:
            continue
        embeds, raw = player_embeds(int(pid))
        print("player por variante:", json.dumps(raw, ensure_ascii=False))
        print("embeds:", json.dumps(embeds, ensure_ascii=False))
        page = f"{ROOT}/{'peliculas' if post_type == 'movies' else 'series' if post_type == 'tvshows' else 'animes'}/{slug}/"
        print("servidores en el HTML:", page_servers(page))
        for embed in embeds:
            print("  embed:", json.dumps(embed_status(embed), ensure_ascii=False)[:600])
    print("\n===== voe en el catálogo reciente")
    try:
        status, body = fetch(f"{API}/listing?page=1&post_type=movies&posts_per_page=12")
        listing = json.loads(body).get("data") or {}
        posts = listing.get("posts") if isinstance(listing, dict) else listing
        voe_urls: list[str] = []
        for post in (posts or [])[:12]:
            pid = post.get("_id") or post.get("id")
            if not pid:
                continue
            for embed in player_embeds(int(pid))[0]:
                if "voe." in embed.get("url", ""):
                    voe_urls.append(embed["url"])
        print("voe encontrados:", len(voe_urls))
        for url in voe_urls[:6]:
            try:
                code, page = fetch(url)
                print(f"  {url}: http={code} bytes={len(page)} json_script={'application/json' in page}")
            except Exception as error:  # noqa: BLE001
                print(f"  {url}: error={error}")
    except Exception as error:  # noqa: BLE001
        print("escaneo fallido:", error)
    print("\n===== salud de voe.sx")
    for probe_url in ("https://voe.sx/", "https://voe.sx/e/h9kazyyrnncp"):
        try:
            status, html = fetch(probe_url)
            print(
                f"  {probe_url}: http={status} bytes={len(html)} title="
                + json.dumps(re.findall(r"<title>([^<]{0,80})</title>", html)[:1], ensure_ascii=False),
            )
        except Exception as error:  # noqa: BLE001
            print(f"  {probe_url}: error={error}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
