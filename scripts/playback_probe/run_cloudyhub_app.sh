#!/usr/bin/env bash
set -uo pipefail
# The caller runs in a disposable Actions checkout; only the temporary build is modified.
fail() {
  echo "::error::$1"
  exit 1
}

cp scripts/playback_probe/CloudyHubProbe.kt CloudyHub/src/main/kotlin/com/menorah/cloudyhub/PlaybackProbe.kt
python3 - <<'PY'
p = 'CloudyHub/src/main/kotlin/com/menorah/cloudyhub/CloudyHubPlugin.kt'
s = open(p).read()
if 'PlaybackProbe.start(context)' not in s:
    s = s.replace(
        'CloudyHubRatingsOverlayInstaller.install(context)',
        'CloudyHubRatingsOverlayInstaller.install(context)\n        PlaybackProbe.start(context)',
        1,
    )
assert 'PlaybackProbe.start(context)' in s, s
open(p, 'w').write(s)
PY

if ! ./gradlew :CloudyHub:make :PelisJuanita:make :CinecalidadAM:make --stacktrace > /tmp/make.log 2>&1; then
  tail -40 /tmp/make.log
  fail "$(grep -E '^e: |What went wrong|Could not ' /tmp/make.log | head -6 | tr '\n' ' ' | sed 's/%/%25/g')"
fi
tail -3 /tmp/make.log

curl -fL --retry 3 https://github.com/recloudstream/cloudstream/releases/download/pre-release/app-prerelease-release.apk -o /tmp/cloudstream.apk \
  || fail "No se pudo descargar el APK de CloudStream pre-release"
adb install -r /tmp/cloudstream.apk > /tmp/install.log 2>&1 || { tail -20 /tmp/install.log; fail "No se pudo instalar CloudStream"; }
package=com.lagradost.cloudstream3.prerelease
adb shell pm grant "$package" android.permission.READ_EXTERNAL_STORAGE || true
adb shell pm grant "$package" android.permission.WRITE_EXTERNAL_STORAGE || true
adb shell mkdir -p /sdcard/Cloudstream3/plugins
adb push CloudyHub/build/CloudyHub.cs3 /sdcard/Cloudstream3/plugins/CloudyHub.cs3 || fail "No se pudo copiar CloudyHub.cs3"
adb push PelisJuanita/build/PelisJuanita.cs3 /sdcard/Cloudstream3/plugins/PelisJuanita.cs3 || fail "No se pudo copiar PelisJuanita.cs3"
# Proveedor de control: sus enlaces se resuelven sin sesión y demuestran que el agregado emite.
adb push CinecalidadAM/build/CinecalidadAM.cs3 /sdcard/Cloudstream3/plugins/CinecalidadAM.cs3 || fail "No se pudo copiar CinecalidadAM.cs3"
adb logcat -c
adb shell monkey -p "$package" 1 || true
for i in $(seq 1 175); do
  sleep 5
  log=$(adb logcat -d -s CSPlaybackProbe:I CloudyHub:W '*:S')
  if echo "$log" | grep -q 'PASS all'; then
    echo "$log" > /tmp/probe.log
    summary=$(echo "$log" | grep -E 'providers=|agg |directo |CloudyHub|PASS all' | sed -e 's/%/%25/g' | tr '\n' '|')
    echo "::notice::$summary"
    exit 0
  fi
  if echo "$log" | grep -q 'FAIL '; then
    echo "$log" > /tmp/probe.log
    summary=$(echo "$log" | grep -E 'providers=|agg |directo |CloudyHub' | sed -e 's/%/%25/g' | tr '\n' '|')
    echo "::notice::$summary"
    echo "::error::$(echo "$log" | grep 'FAIL ' | tail -1 | sed 's/%/%25/g')"
    exit 1
  fi
done
adb logcat -d -s CSPlaybackProbe:I CloudyHub:W PluginManager:D '*:S' | tail -150
fail "La prueba no terminó; comprobar si CloudStream cargó los plugins locales"
