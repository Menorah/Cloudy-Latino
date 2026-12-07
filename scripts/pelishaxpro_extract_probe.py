#!/usr/bin/env python3
"""Sonda de extracción de PelishaxPro: qué devuelve cada servidor de la ficha.

Reproduce las expresiones regulares del plugin para localizar de dónde sale una URL basura
(p. ej. el beacon de Cloudflare) y si el player exige hCaptcha.
"""

from __future__ import annotations

import json
import re
import urllib.error
import urllib.parse
import urllib.request

BASE = "https://pelishaxpro.com"
UA = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
)
PAGES = [
    "/movies/1255833",
    "/tv/213375/1/4",
]
LINKS_OBJECT = re.compile(r"(?s)\b(?:(?:var|let|const)\s+)?links\s*=\s*(\{[^}]+\})")
SOURCES_ARRAY = re.compile(r"(?s)[\"']?sources[\"']?\s*:\s*(\[[^\]]*\])")
JS_FILE_STREAM = re.compile(r"(?i)file\s*:\s*[\"']((?:https?:)?//[^\s\"'<>]+|/[A-Za-z0-9_./~%-]+\.(?:m3u8|mp4|txt)(?:\?[^\s\"'<>]*)?)[\"']")
DIRECT_MEDIA = re.compile(r"(?i)[\"']((?:https?:)?//[^\s\"'<>]+|/[A-Za-z0-9_./~%-]+\.(?:m3u8|txt|mp4)(?:\?[^\s\"'<>]*)?)[\"']")
JS_ASSET = re.compile(r"src=[\"']((?:https?://[^\"']+|/?assets/[^\"']+)\.js)[\"']")


def request(url: str, referer: str = f"{BASE}/", timeout: int = 30):
    req = urllib.request.Request(
        url,
        headers={
            "User-Agent": UA,
            "Referer": referer,
            "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Accept-Language": "es-419,es;q=0.9,en;q=0.8",
        },
    )
    try:
        with urllib.request.urlopen(req, timeout=timeout) as response:
            return response.status, response.geturl(), response.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as error:
        return error.code, url, error.read().decode("utf-8", "replace")
    except Exception as error:  # noqa: BLE001
        return 0, url, f"{type(error).__name__}: {error}"


def interesting(urls) -> list[str]:
    out = []
    for url in urls:
        if url not in out:
            out.append(url)
    return out


def probe_page(path: str) -> None:
    status, final, html = request(BASE + path)
    servers = re.findall(
        r'class="server-item"[^>]*data-link="([^"]+)"[^>]*data-lang="([^"]*)"', html,
    )
    if not servers:
        servers = [(u, "") for u in re.findall(r'data-link="([^"]+)"', html)]
    print(f"===== {path} http={status} bytes={len(html)} final={final[:70]}")
    print(f"  servidores: {len(servers)}")
    for server_url, lang in servers:
        print(f"  --- {lang or '?'}: {server_url}")
        code, server_final, body = request(server_url, referer=BASE + path)
        host = urllib.parse.urlparse(server_final).hostname or ""
        markers = {
            k: (k in body)
            for k in ("hcaptcha", "jwplayer", "main.js", "eval(function", "#EXTM3U", "keyChars", "saltChars", "api/stream")
        }
        print(f"      http={code} bytes={len(body)} host={host} markers={[k for k, v in markers.items() if v]}")
        links = interesting(m.group(1) for m in LINKS_OBJECT.finditer(body))
        sources = interesting(m.group(1)[:160] for m in SOURCES_ARRAY.finditer(body))
        files = interesting(m.group(1) for m in JS_FILE_STREAM.finditer(body))
        direct = interesting(m.group(1) for m in DIRECT_MEDIA.finditer(body))
        print(f"      links={[x[:80] for x in links[:3]]}")
        print(f"      sources={sources[:2]}")
        print(f"      file:={[x[:110] for x in files[:4]]}")
        mediaish = [x for x in direct if any(ext in x.lower() for ext in (".m3u8", ".mp4", ".txt"))]
        print(f"      direct-media={[x[:110] for x in mediaish[:4]]}")
        junk = [x for x in direct if "cloudflareinsights" in x or x.endswith(".js") or ".js/" in x]
        if junk:
            print(f"      AVISO basura={[x[:110] for x in junk[:4]]}")
        asset = JS_ASSET.search(body)
        if asset:
            asset_url = urllib.parse.urljoin(server_final, asset.group(1))
            a_code, _, a_body = request(asset_url, referer=server_final)
            print(
                f"      asset={asset_url[:90]} http={a_code} bytes={len(a_body)} "
                f"keyChars={'keyChars' in a_body} saltChars={'saltChars' in a_body} "
                f"api/stream={'api/stream' in a_body}",
            )


MIRRORS_SW = [
    "https://streamwish.to", "https://streamwish.fun", "https://streamwish.bj",
    "https://streamwish.li", "https://strwish.com", "https://awish.pro",
    "https://vsembed.com", "https://playerwish.com", "https://hlswish.com",
    "https://flaswish.com", "https://hglink.to", "https://streamwish.site",
    "https://medixiru.com", "https://sfastwish.com", "https://wishfast.top",
]
MIRRORS_VH = [
    "https://vidhidevip.com", "https://vidhidepro.com", "https://vidhidepre.com",
    "https://vidhide.com", "https://vidhide.to", "https://lulu.st",
    "https://callistanise.com", "https://peytonepre.com", "https://smoothpre.com",
    "https://ryderjet.com", "https://dhtpre.com", "https://mdfury.com",
    "https://earnvids.com", "https://vhide.pro", "https://vidhidevip.net",
]


def markers(body: str) -> str:
    keys = ("hcaptcha", "jwplayer", "main.js", "eval(function", "#EXTM3U", "keyChars", "saltChars", "api/stream", "sources")
    return ",".join(k for k in keys if k in body)


def probe_server(server_url: str, lang: str, referer: str) -> None:
    """Prueba el servidor y sus espejos, informando cuál devuelve un player real."""
    code = server_url.rstrip("/").split("/")[-1]
    host = urllib.parse.urlparse(server_url).hostname or ""
    path = urllib.parse.urlparse(server_url).path or f"/e/{code}"
    print(f"  --- {lang or '?'}: {server_url}")
    status, final, body = request(server_url, referer=referer)
    print(f"      directo http={status} bytes={len(body)} final={final[:70]} markers=[{markers(body)}]")
    family = "vidhide" if "vidhide" in host or "/v/" in path else "streamwish"
    mirrors = MIRRORS_VH if family == "vidhide" else MIRRORS_SW
    prefix = "/v/" if family == "vidhide" else "/e/"
    best = None
    for mirror in mirrors:
        if (urllib.parse.urlparse(mirror).hostname or "") == host:
            continue
        m_status, m_final, m_body = request(f"{mirror}{prefix}{code}", referer=referer)
        if m_status == 200 and len(m_body) > 5_000:
            print(f"      {mirror} -> http={m_status} bytes={len(m_body)} final={m_final[:60]} markers=[{markers(m_body)}]")
            if best is None and ("eval(function" in m_body or "sources" in m_body or ".m3u8" in m_body):
                best = (mirror, m_final, m_body)
        else:
            print(f"      {mirror} -> http={m_status} bytes={len(m_body)}")
    if best is not None:
        mirror, m_final, m_body = best
        media = [m.group(1) for m in DIRECT_MEDIA.finditer(m_body) if ".m3u8" in m.group(1).lower()]
        files = [m.group(1) for m in JS_FILE_STREAM.finditer(m_body)]
        print(f"      MEJOR {mirror} bytes={len(m_body)} media={[x[:100] for x in media[:3]]} file:={[x[:100] for x in files[:3]]}")


def dump_shell(path: str) -> None:
    status, final, html = request(BASE + path)
    server = re.search(r'data-link="([^"]+)"', html)
    if not server:
        return
    url = server.group(1)
    code = url.rstrip("/").split("/")[-1]
    print(f"===== shell {url}")
    status, final, body = request(url, referer=BASE + path)
    print(f"  http={status} bytes={len(body)}")
    print("  body:", json.dumps(body[:800], ensure_ascii=False))
    asset = JS_ASSET.search(body)
    if asset:
        asset_url = urllib.parse.urljoin(final, asset.group(1))
        code_a, _, a_body = request(asset_url, referer=final)
        print(f"  asset {asset_url} http={code_a} bytes={len(a_body)}")
        print("  asset head:", json.dumps(a_body[:400], ensure_ascii=False))
        for kw in ("vsembed", "location", "api/stream", "keyChars", "/e/"):
            print(f"    asset contiene {kw}: {kw in a_body}")
    print(f"  --- espejos streamwish para /e/{code}")
    for mirror in MIRRORS_SW:
        c, f, b = request(f"{mirror}/e/{code}", referer=BASE + path)
        print(f"    {mirror} -> http={c} bytes={len(b)} final={f[:60]} hcaptcha={'hcaptcha' in b} m3u8={'.m3u8' in b}")
    if "vidhide" in url:
        vh_code = url.rstrip("/").split("/")[-1]
        print(f"  --- espejos vidhide para /v/{vh_code}")
        for mirror in MIRRORS_VH:
            c, f, b = request(f"{mirror}/v/{vh_code}", referer=BASE + path)
            print(f"    {mirror} -> http={c} bytes={len(b)} final={f[:60]}")


def main() -> int:
    for path in PAGES:
        print(f"##### espejos por servidor {path}")
        try:
            _, _, html = request(BASE + path)
            servers = re.findall(r'class="server-item"[^>]*data-link="([^"]+)"[^>]*data-lang="([^"]*)"', html)
            if not servers:
                servers = [(u, "") for u in re.findall(r'data-link="([^"]+)"', html)]
            for server_url, lang in servers:
                probe_server(server_url, lang, BASE + path)
        except Exception as error:  # noqa: BLE001
            print(f"  error {path}: {type(error).__name__}: {error}")
    for path in PAGES:
        try:
            probe_page(path)
        except Exception as error:  # noqa: BLE001
            print(f"  error {path}: {type(error).__name__}: {error}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
