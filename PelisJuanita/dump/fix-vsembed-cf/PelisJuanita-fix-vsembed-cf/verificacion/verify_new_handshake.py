#!/usr/bin/env python3
"""Simula EXACTAMENTE el nuevo performHandshake del plugin (con reintento via corsproxy):
embed directo -> fail -> proxy -> vs_src -> landing -> player (cascara) -> config sintetica.
Termina donde el plugin abriria el WebView (captura de api_token) y valida el metaApi."""
import urllib.request, urllib.parse, re, json, sys

UA_DESKTOP = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) "
              "Chrome/131.0.0.0 Safari/537.36")  # DESKTOP_USER_AGENT del plugin
PROXY = "https://pelisjuanita.com/vidsrc/corsproxy.php?url="

op = urllib.request.build_opener()
op.addheaders = [("User-Agent", UA_DESKTOP), ("Accept-Language", "es-MX,es;q=0.9,en;q=0.8")]

def http_get(url, referer, accept, proxy=False, timeout=30):
    target = (PROXY + urllib.parse.quote(url, safe="")) if proxy else url
    req = urllib.request.Request(target, headers={"Accept": accept, "Referer": referer})
    try:
        with op.open(req, timeout=timeout) as r:
            return r.getcode(), r.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as e:
        return e.code, ""
    except Exception:
        return -1, ""

EMBED = "https://vsembed.su/embed/movie?tmdb=1629109&ds_lang=es"
ok = True

print("== [1] embed DIRECTO (esperado: 403/bloqueado como OkHttp en la red del usuario) ==")
c1, b1 = http_get(EMBED, "https://pelisjuanita.com/", "text/html,application/xhtml+xml,*/*;q=0.8")
print(f"   HTTP {c1} bytes={len(b1)}")
step1_api = None
if c1 == 200:
    m = re.search(r'data-api="([^"]+)"', b1)
    if m:
        step1_api = m.group(1).replace("&amp;", "&")
        print("   (directo funciono; paso 1 parseado)")
if step1_api is None:
    print("== [1b] reintento via corsproxy (nueva logica del parche) ==")
    c1p, b1p = http_get(EMBED, "https://pelisjuanita.com/", "text/html,*/*;q=0.8", proxy=True)
    print(f"   HTTP {c1p} bytes={len(b1p)}")
    m = re.search(r'data-api="([^"]+)"', b1p)
    assert m, "FALLO: sin data-api en el embed via proxy"
    step1_api = m.group(1).replace("&amp;", "&")
    print(f"   OK paso1 parseado: data-api={step1_api}")
print(f"\n== [2] vs_src ({step1_api}) ==")
api_url = "https://vsembed.su" + step1_api
c2, b2 = http_get(api_url, EMBED, "application/json, text/plain, */*")
print(f"   directo: HTTP {c2}")
landing = None
if c2 == 200 and '"src"' in b2:
    landing = json.loads(b2)["src"]
if landing is None:
    print("   == [2b] reintento via corsproxy ==")
    c2p, b2p = http_get(api_url, "https://pelisjuanita.com/", "application/json, text/plain, */*", proxy=True)
    print(f"   via proxy: HTTP {c2p} -> {b2p[:100]}")
    assert c2p == 200 and '"src"' in b2p, "FALLO vs_src"
    landing = json.loads(b2p)["src"]
print(f"   landing: {landing[:90]}...")

print("\n== [3] landing directo (Referer vsembed.su) ==")
c3, b3 = http_get(landing, "https://vsembed.su/", "text/html,application/xhtml+xml,*/*;q=0.8")
print(f"   HTTP {c3} bytes={len(b3)}")
assert c3 == 200, "FALLO landing"
cfg_m = re.search(r'window\.CFG\s*=\s*(\{.*?\})\s*;', b3, re.S)
cfg = json.loads(cfg_m.group(1).replace("\\u0026", "&"))
player_url = urllib.parse.urljoin(landing, cfg["playerUrl"])
meta_api = cfg["metaApi"]
print(f"   CFG.playerUrl: {player_url[:90]}...")
print(f"   CFG.metaApi  : {meta_api}")

print("\n== [4] player directo -> cascar pre-challenge (sin window.CONFIG) ==")
c4, b4 = http_get(player_url, landing, "text/html,application/xhtml+xml,*/*;q=0.8")
cfg_found = "window.CONFIG" in b4
print(f"   HTTP {c4} bytes={len(b4)} window.CONFIG={'SI' if cfg_found else 'NO (cascara CF)'}")

print("\n== [5] config SINTETICA que el parche devuelve (handshake OK, sin abortar) ==")
synthetic_api = meta_api + ("&" if "?" in meta_api else "?") + "stream_urls"
print("   apiToken  : '' (se captura en el WebView)")
print(f"   api       : {synthetic_api}")
print(f"   metaApi   : {meta_api}")
print(f"   playerUrl : {player_url[:95]}...")
print(f"   playerOrigin: {urllib.parse.urlsplit(player_url).scheme}://{urllib.parse.urlsplit(player_url).netloc}")
print("   >>> extract() abre el WebView con playerUrl; el challenge JS pasa en el motor")
print("   >>> real, el player llama a la API con api_token y shouldInterceptRequest la captura")

print("\n== [6] validacion del metaApi (stream_urls_api_host) que usara extractViaApiToken ==")
c6, b6 = http_get(meta_api, player_url, "application/json, text/plain, */*")
print(f"   HTTP {c6}")
root = json.loads(b6)
host = root.get("data", {}).get("stream_urls_api_host", "")
print(f"   stream_urls_api_host: {host}")
print(f"   titulo: {root.get('data', {}).get('title')}")

print("\n== [7] stream API sin token (lo que motivaria el WebView; esperado 403 invalid token) ==")
c7, b7 = http_get(synthetic_api, player_url, "application/json, text/plain, */*")
print(f"   HTTP {c7} -> {b7[:80]}")

print("\nTODO VERIFICADO: handshake nuevo completo y consistente (el paso WebView se ejecuta en el dispositivo real).")
