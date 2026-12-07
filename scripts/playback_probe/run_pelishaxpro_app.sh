#!/usr/bin/env bash
set -uo pipefail
# The caller runs in a disposable Actions checkout; only the temporary build is modified.
fail() {
  echo "::error::$1"
  exit 1
}

cp scripts/playback_probe/PelishaxProProbe.kt PelishaxPro/src/main/kotlin/com/menorah/pelishaxpro/PlaybackProbe.kt
python3 - <<'PY'
p = 'PelishaxPro/src/main/kotlin/com/menorah/pelishaxpro/PelishaxProPlugin.kt'
s = open(p).read()
if 'PlaybackProbe.start(context)' not in s:
    s = s.replace(
        'registerMainAPI(PelishaxProProvider())',
        'registerMainAPI(PelishaxProProvider())\n        PlaybackProbe.start(context)',
        1,
    )
assert 'PlaybackProbe.start(context)' in s, s
open(p, 'w').write(s)
p = 'PelishaxPro/build.gradle.kts'
s = open(p).read()
if 'media3-exoplayer' not in s:
    s = s.replace(
        'dependencies {',
        'dependencies {\n    compileOnly("androidx.media3:media3-exoplayer:1.9.3")\n    compileOnly("androidx.media3:media3-exoplayer-hls:1.9.3")',
        1,
    )
open(p, 'w').write(s)
PY

if ! ./gradlew :PelishaxPro:make --stacktrace > /tmp/make.log 2>&1; then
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
adb push PelishaxPro/build/PelishaxPro.cs3 /sdcard/Cloudstream3/plugins/PelishaxPro.cs3 || fail "No se pudo copiar el .cs3"
adb logcat -c
adb shell monkey -p "$package" 1 || true
for i in $(seq 1 160); do
  sleep 5
  log=$(adb logcat -d -s CSPlaybackProbe:I '*:S')
  if echo "$log" | grep -q 'PASS all'; then
    echo "$log" > /tmp/probe.log
    summary=$(echo "$log" | grep -E 'PASS all|PASS .* frame|extracted=|dns |urls=|MISS ' | sed -e 's/%/%25/g' | tr '\n' '|')
    echo "::notice::$summary"
    echo '::notice::CloudStream reprodujo las muestras de PelishaxPro con Media3'
    exit 0
  fi
  if echo "$log" | grep -q 'FAIL '; then
    echo "$log" > /tmp/probe.log
    summary=$(echo "$log" | grep -E 'extracted=|dns |urls=|PASS .* frame|MISS ' | sed -e 's/%/%25/g' | tr '\n' '|')
    echo "::notice::$summary"
    echo "::error::$(echo "$log" | grep 'FAIL ' | tail -1 | sed 's/%/%25/g')"
    exit 1
  fi
done
adb logcat -d -s CSPlaybackProbe:I PluginManager:D '*:S' | tail -150
fail "La prueba no terminó; comprobar si CloudStream cargó el plugin local"
