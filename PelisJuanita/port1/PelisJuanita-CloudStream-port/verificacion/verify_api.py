#!/usr/bin/env python3
"""Verificación en vivo de la capa API /tv/app de PelisJuanita (para documentar en el paquete)."""
import hashlib, json, time, urllib.request, urllib.parse

CERT = "9381e4d77c1d42a3d02472331249bed8e76a8df6af7082214ea8fcfc30aa653d"
PKG = "com.pelisjuanita.app"
UA = ("Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) "
      "Chrome/131.0.0.0 Mobile Safari/537.36")
BASE = "https://pelisjuanita.com/tv/app"

def http(url, headers=None):
    h = {"User-Agent": UA, "Accept": "application/json, text/plain, */*",
         "Accept-Language": "es-MX,es;q=0.9,en;q=0.8", "Referer": "https://pelisjuanita.com/"}
    h.update(headers or {})
    req = urllib.request.Request(url, headers=h)
    try:
        with urllib.request.urlopen(req, timeout=25) as r:
            return r.status, r.read()
    except urllib.error.HTTPError as e:
        return e.code, e.read()

def token_r1(seed, payload=""):
    m = int(time.time()) // 60
    mat = f"{CERT}:{PKG}:{payload}:{seed}:{m}"
    return hashlib.sha256(mat.encode()).hexdigest() + f".{m}"

print("== 1. version.php (sin token) ==")
c, b = http(f"{BASE}/version.php")
print(f"HTTP {c}")
print(json.dumps(json.loads(b), indent=2, ensure_ascii=False)[:600])
meta = json.loads(b)
seed, rule = meta["sec_seed"], meta.get("sec_rule", "r1")

print("\n== 2. movies.php firmado (r1) ==")
t = token_r1(seed)
c, b = http(f"{BASE}/movies.php?app_version=9&pj_token={t}&filtro=recientes&pagina=1")
root = json.loads(b)
datos = root.get("datos", [])
print(f"HTTP {c} | items={len(datos)} total_registros={root.get('total_registros')} "
      f"total_paginas={root.get('total_paginas')}")
if datos:
    print("ejemplo:", json.dumps(datos[0], ensure_ascii=False)[:400])

print("\n== 3. buscar.php firmado ==")
q = urllib.parse.quote("dragon")
t = token_r1(seed)
c, b = http(f"{BASE}/buscar.php?app_version=9&pj_token={t}&q={q}&pagina=1")
root = json.loads(b)
print(f"HTTP {c} | resultados={len(root.get('datos', []))}")

print("\n== 4. token invalido (control negativo) ==")
c, b = http(f"{BASE}/movies.php?app_version=9&pj_token={'ab'*32}.{int(time.time())//60}&filtro=recientes&pagina=1")
print(f"HTTP {c} | {b[:100]}")
