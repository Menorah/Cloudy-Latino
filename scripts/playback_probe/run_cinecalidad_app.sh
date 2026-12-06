#!/usr/bin/env bash
set -euo pipefail
# The caller runs in a disposable Actions checkout; only the temporary build is modified.
cp scripts/playback_probe/CinecalidadAMProbe.kt CinecalidadAM/src/main/kotlin/com/menorah/cinecalidadam/PlaybackProbe.kt
python3 - <<'PY'
p='CinecalidadAM/src/main/kotlin/com/menorah/cinecalidadam/CinecalidadAMPlugin.kt'
s=open(p).read()
if 'PlaybackProbe.start(context)' not in s:
    s=s.replace('registerExtractorAPI(CinecalidadAMVoeExtractor())','registerExtractorAPI(CinecalidadAMVoeExtractor())\n        PlaybackProbe.start(context)',1)
assert 'PlaybackProbe.start(context)' in s, s
open(p,'w').write(s)
p='CinecalidadAM/build.gradle.kts'
s=open(p).read().replace('dependencies {','dependencies {\n    compileOnly("androidx.media3:media3-exoplayer:1.9.3")\n    compileOnly("androidx.media3:media3-exoplayer-hls:1.9.3")',1)
open(p,'w').write(s)
PY
./gradlew :CinecalidadAM:make --stacktrace
curl -fL --retry 3 https://github.com/recloudstream/cloudstream/releases/download/pre-release/app-prerelease-release.apk -o /tmp/cloudstream.apk
adb install -r /tmp/cloudstream.apk
package=com.lagradost.cloudstream3.prerelease
adb shell pm grant "$package" android.permission.READ_EXTERNAL_STORAGE
adb shell pm grant "$package" android.permission.WRITE_EXTERNAL_STORAGE
adb shell mkdir -p /sdcard/Cloudstream3/plugins
adb push CinecalidadAM/build/CinecalidadAM.cs3 /sdcard/Cloudstream3/plugins/CinecalidadAM.cs3
adb logcat -c
adb shell monkey -p "$package" 1
for i in $(seq 1 145); do
  sleep 5
  log=$(adb logcat -d -s CSPlaybackProbe:I '*:S')
  if echo "$log" | grep -q 'PASS all'; then echo "$log"; summary=$(echo "$log" | grep -E 'series .* episodes=|PASS .* frame|extracted=' | sed -e 's/%/%25/g' | tr '\n' '|'); echo "::notice::$summary"; echo '::notice::CloudStream comprobó las series reportadas y reprodujo los episodios de muestra con Media3'; exit 0; fi
  if echo "$log" | grep -q 'FAIL '; then echo "$log"; summary=$(echo "$log" | grep -E 'series .* episodes=|PASS .* frame|extracted=|home sections=' | sed -e 's/%/%25/g' | tr '\n' '|'); echo "::notice::$summary"; echo "::error::$(echo "$log" | grep 'FAIL ' | tail -1 | sed 's/%/%25/g')"; exit 1; fi
done
adb logcat -d -s CSPlaybackProbe:I PluginManager:D '*:S' | tail -150
echo '::error::La prueba no terminó; comprobar si CloudStream cargó el plugin local'
exit 1
