#!/usr/bin/env python3
"""Verificación final del mecanismo completo"""
import hashlib, json, time, urllib.request

CERT = "9381e4d77c1d42a3d02472331249bed8e76a8df6af7082214ea8fcfc30aa653d"
PKG = "com.pelisjuanita.app"
UA_WEBVIEW = ("Mozilla/5.0 (Linux; Android 13; Pixel 7 Build/TQ3A.230903.002; wv) "
              "AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/131.0.0.0 Mobile Safari/537.36")
UA_CURL = "curl/8.5.0"

def http(url, headers, ua=UA_WEBVIEW):
    req = urllib.request.Request(url, headers={"User-Agent": ua, **headers})
    try:
        with urllib.request.urlopen(req, timeout=25) as r:
            return r.status, r.read()
    except urllib.error.HTTPError as e:
        return e.code, e.read()
    except Exception as e:
        return -1, str(e).encode()

def tok(seed, minute=None, cert=CERT, pkg=PKG, payload=""):
    m = minute if minute is not None else int(time.time()) // 60
    mat = f"{cert}:{pkg}:{payload}:{seed}:{m}"
    return hashlib.sha256(mat.encode()).hexdigest() + f".{m}"

# seed vigente
c, b = http("https://pelisjuanita.com/tv/app/version.php", {"Accept": "application/json"})
meta = json.loads(b)
seed, rule = meta["sec_seed"], meta.get("sec_rule", "r1")
print(f"seed={seed}  rule={rule}\n")

minute = int(time.time()) // 60
tests = [
    ("token VALIDO (r1)",            tok(seed),                       UA_WEBVIEW),
    ("token seed FALSO",             tok("pj_seed_mentira12345"),     UA_WEBVIEW),
    ("token cert FALSO",             tok(seed, cert="ab"*32),         UA_WEBVIEW),
    ("token pkg FALSO",              tok(seed, pkg="com.otra.app"),   UA_WEBVIEW),
    ("token minuto -3",              tok(seed, minute-3),              UA_WEBVIEW),
    ("token minuto -2",              tok(seed, minute-2),              UA_WEBVIEW),
    ("token minuto -1",              tok(seed, minute-1),              UA_WEBVIEW),
    ("token minuto +1",              tok(seed, minute+1),              UA_WEBVIEW),
    ("token VALIDO + UA curl",       tok(seed),                       UA_CURL),
]
print(f"{'CASO':30s} {'STATUS':>6s}  RESPUESTA")
for name, t, ua in tests:
    url = f"https://pelisjuanita.com/tv/app/home.php?app_version=9&pj_token={t}"
    c, b = http(url, {"Accept": "*/*"}, ua=ua)
    cf = "Cloudflare-challenge" if b"Just a moment" in b[:600] else b[:60].decode("utf-8","replace").replace("\n"," ")
    print(f"{name:30s} {c:>6}  {cf}")

print()
for ep, extra in [("movies.php","filtro=recientes&pagina=1"), ("series.php","pagina=1"),
                  ("canales_json.php",""), ("buscar.php","q=dragon&pagina=1")]:
    url = f"https://pelisjuanita.com/tv/app/{ep}?app_version=9&pj_token={tok(seed)}&{extra}"
    c, b = http(url, {"Accept": "*/*"})
    print(f"{ep:22s} -> {c} ({len(b)}B) {b[:70]}")
