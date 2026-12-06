#!/usr/bin/env bash
set -uo pipefail
# The caller runs in a disposable Actions checkout; only the temporary build is modified.
fail() {
  echo "::error::$1"
  exit 1
}
trap 'echo "::error::Fallo en la línea $LINENO del script"' ERR

cp scripts/playback_probe/AllCalidadProbe.kt AllCalidad/src/main/kotlin/com/menorah/allcalidad/PlaybackProbe.kt
python3 - <<'PY'
p = 'AllCalidad/src/main/kotlin/com/menorah/allcalidad/AllCalidadPlugin.kt'
s = open(p).read().replace(
    'registerExtractorAPI(AllCalidadVideoappExtractor())',
    'registerExtractorAPI(AllCalidadVideoappExtractor())\n        PlaybackProbe.start(context)',
)
assert 'PlaybackProbe.start(context)' in s
open(p, 'w').write(s)

p = 'AllCalidad/build.gradle.kts'
s = open(p).read().replace(
    'dependencies {',
    'dependencies {\n    compileOnly("androidx.media3:media3-exoplayer:1.9.3")\n    compileOnly("androidx.media3:media3-exoplayer-hls:1.9.3")',
    1,
)
open(p, 'w').write(s)
PY

if ! ./gradlew :AllCalidad:make --stacktrace > /tmp/make.log 2>&1; then
  tail -60 /tmp/make.log
  fail "$(grep -E '^e: |What went wrong|Could not ' /tmp/make.log | head -8 | tr '\n' ' ' | sed 's/%/%25/g')"
fi
tail -5 /tmp/make.log

curl -fL --retry 3 https://github.com/recloudstream/cloudstream/releases/download/pre-release/app-prerelease-release.apk -o /tmp/cloudstream.apk \
  || fail "No se pudo descargar el APK de CloudStream pre-release"
adb install -r /tmp/cloudstream.apk > /tmp/install.log 2>&1 || { tail -20 /tmp/install.log; fail "No se pudo instalar CloudStream"; }
package=com.lagradost.cloudstream3.prerelease
adb shell pm grant "$package" android.permission.READ_EXTERNAL_STORAGE || true
adb shell pm grant "$package" android.permission.WRITE_EXTERNAL_STORAGE || true
adb shell mkdir -p /sdcard/Cloudstream3/plugins
adb push AllCalidad/build/AllCalidad.cs3 /sdcard/Cloudstream3/plugins/AllCalidad.cs3 || fail "No se pudo copiar el .cs3"
adb logcat -c
adb shell monkey -p "$package" 1 || true
for i in $(seq 1 175); do
  sleep 5
  log=$(adb logcat -d -s CSPlaybackProbe:I PluginManager:D '*:S')
  if echo "$log" | grep -q 'PASS all'; then
    echo "$log" > /tmp/probe.log
    echo "$log"
    echo "$log" | grep -E 'home sections=|diag |vimeosweb |movie links=|extracted=|decoded=|PASS .* frame' | sed -e 's/%/%25/g' -e 's/^/::notice::/'
    echo '::notice::CloudStream reprodujo las muestras de AllCalidad con Media3'
    exit 0
  fi
  if echo "$log" | grep -q 'FAIL '; then
    echo "$log" > /tmp/probe.log
    echo "$log"
    echo "$log" | grep -E 'home sections=|diag |vimeosweb |movie links=|extracted=|decoded=|PASS .* frame' | sed -e 's/%/%25/g' -e 's/^/::notice::/'
    echo "$log" | grep -E 'E CSPlaybackProbe' | tail -20 | sed -e 's/%/%25/g' -e 's/^/::notice::/'
    fail "$(echo "$log" | grep 'FAIL ' | tail -1 | sed 's/%/%25/g')"
  fi
done
adb logcat -d -s CSPlaybackProbe:I PluginManager:D '*:S' | tail -150
fail "La prueba no terminó; comprobar si CloudStream cargó el plugin local"
