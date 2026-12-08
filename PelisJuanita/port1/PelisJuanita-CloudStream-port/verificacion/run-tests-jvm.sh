#!/usr/bin/env bash
# Arnés JVM reproducible: re-ejecuta los 10 tests unitarios nuevos
# (PelisJuanitaAppApiTest.kt) contra el código REAL de PelisJuanitaAppApi.kt.
#
# La lógica bajo test (token r1-r4, AES doble-Base64, defaults, idiomas) es 100% código
# del plugin; solo se stubbean las clases Android/CloudStream que los tests no ejecutan
# (Context/SharedPreferences, android.util.Base64 con su fallback real a java.util.Base64,
# y com.lagradost.cloudstream3.app, que no se llama en JVM).
#
# Requisitos: bash, java 11+, kotlinc 2.x en $KOTLINC (o /tmp/kotlinc), internet para
# bajar los jars la primera vez. Uso:
#   ./run-tests-jvm.sh [ruta-a-la-carpeta-del-plugin]   (por defecto ../plugin/PelisJuanita)
set -euo pipefail
cd "$(dirname "$0")"

PLUGIN="${1:-../plugin/PelisJuanita}"
SRC="$PLUGIN/src/main/kotlin/com/menorah/pelisjuanita/PelisJuanitaAppApi.kt"
TEST="$PLUGIN/src/test/kotlin/com/menorah/pelisjuanita/PelisJuanitaAppApiTest.kt"
[ -f "$SRC" ] || { echo "No encuentro $SRC"; exit 1; }

KOTLINC="${KOTLINC:-/tmp/kotlinc}"
if [ ! -x "$KOTLINC/bin/kotlinc" ]; then
  echo "== Descargando kotlinc 2.1.0 =="
  curl -sL --max-time 300 -o /tmp/kotlinc.zip \
    https://github.com/JetBrains/kotlin/releases/download/v2.1.0/kotlin-compiler-2.1.0.zip
  (cd /tmp && unzip -qo kotlinc.zip)
fi

mkdir -p deps
fetch() { [ -f "deps/$2" ] || curl -sL --max-time 120 -o "deps/$2" "$1"; }
fetch https://repo1.maven.org/maven2/com/fasterxml/jackson/core/jackson-databind/2.17.2/jackson-databind-2.17.2.jar jackson-databind-2.17.2.jar &
fetch https://repo1.maven.org/maven2/com/fasterxml/jackson/core/jackson-core/2.17.2/jackson-core-2.17.2.jar jackson-core-2.17.2.jar &
fetch https://repo1.maven.org/maven2/com/fasterxml/jackson/core/jackson-annotations/2.17.2/jackson-annotations-2.17.2.jar jackson-annotations-2.17.2.jar &
fetch https://repo1.maven.org/maven2/com/fasterxml/jackson/module/jackson-module-kotlin/2.17.2/jackson-module-kotlin-2.17.2.jar jackson-module-kotlin-2.17.2.jar &
fetch https://repo1.maven.org/maven2/org/jetbrains/kotlinx/kotlinx-coroutines-core-jvm/1.10.2/kotlinx-coroutines-core-jvm-1.10.2.jar kotlinx-coroutines-core-jvm-1.10.2.jar &
fetch https://repo1.maven.org/maven2/junit/junit/4.13.2/junit-4.13.2.jar junit-4.13.2.jar &
fetch https://repo1.maven.org/maven2/org/hamcrest/hamcrest-core/1.3/hamcrest-core-1.3.jar hamcrest-core-1.3.jar &
wait
CP_JARS="$(ls deps/*.jar | tr '\n' ':')"

echo "== Compilando código real + stubs =="
cat > /tmp/pj-stubs-android.kt <<'EOF'
package android.content
interface SharedPreferences {
    fun getString(key: String?, defValue: String?): String?
    fun edit(): SharedPreferences.Editor
    interface Editor {
        fun putString(key: String?, value: String?): Editor
        fun clear(): Editor
        fun apply()
    }
}
abstract class Context {
    abstract val applicationContext: Context
    fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
        throw UnsupportedOperationException("stub")
    companion object { const val MODE_PRIVATE = 0 }
}
EOF
cat > /tmp/pj-stubs-android-util.kt <<'EOF'
package android.util
object Base64 {
    const val DEFAULT = 0
    const val NO_WRAP = 2
    fun decode(str: String, flags: Int): ByteArray = throw UnsupportedOperationException("stub")
    fun encodeToString(input: ByteArray, flags: Int): String = throw UnsupportedOperationException("stub")
}
EOF
cat > /tmp/pj-stubs-cloudstream.kt <<'EOF'
package com.lagradost.cloudstream3
class NiceHttpResponse(val code: Int, val body: String) { val text: String get() = body }
object app {
    suspend fun get(url: String, headers: Map<String, String> = emptyMap(), timeout: Long = 0L): NiceHttpResponse =
        throw UnsupportedOperationException("stub: sin red en tests")
}
EOF
cat > /tmp/pj-stubs-plugin.kt <<'EOF'
package com.menorah.pelisjuanita
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule

internal enum class PelisJuanitaItemKind { Movie, Series, Episode }
internal data class PelisJuanitaStreamSource(
    val serverName: String,
    val languageLabel: String,
    val qualityLabel: String,
    val url: String,
)
internal object PelisJuanitaMarkup {
    const val MAIN_URL = "https://pelisjuanita.com"
    const val TMDB_POSTER_BASE = "https://image.tmdb.org/t/p/w500"
    const val TMDB_BACKDROP_BASE = "https://image.tmdb.org/t/p/w1280"
    val jsonMapper: ObjectMapper = ObjectMapper()
        .registerKotlinModule()
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
    fun resolvePosterUrl(raw: String?): String? = raw?.trim()?.takeIf { it.isNotEmpty() }
    fun resolveBackdropUrl(raw: String?): String? = raw?.trim()?.takeIf { it.isNotEmpty() }
}
internal object PelisJuanitaSessionHelper {
    const val DEFAULT_USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
}
internal object PelisJuanitaCrypto {
    fun decodeBase64Flexible(input: String): ByteArray {
        val normalized = input.trim().replace(Regex("""\s+"""), "").replace('-', '+').replace('_', '/')
        val pad = (4 - normalized.length % 4) % 4
        val padded = normalized + "=".repeat(pad)
        return runCatching { android.util.Base64.decode(padded, android.util.Base64.DEFAULT) }
            .getOrElse { java.util.Base64.getDecoder().decode(padded) }
    }
}
EOF

rm -rf out && mkdir out
"$KOTLINC/bin/kotlinc" -cp "$CP_JARS" -d out \
  /tmp/pj-stubs-android.kt /tmp/pj-stubs-android-util.kt /tmp/pj-stubs-cloudstream.kt /tmp/pj-stubs-plugin.kt \
  "$SRC" "$TEST" 2>&1 | grep -v "^warning:" || true

echo "== Ejecutando JUnit =="
java -cp "out:$CP_JARS$KOTLINC/lib/kotlin-stdlib.jar" \
  org.junit.runner.JUnitCore com.menorah.pelisjuanita.PelisJuanitaAppApiTest
