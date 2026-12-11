version = 1

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    testImplementation("junit:junit:4.13.2")
    testImplementation(kotlin("test"))
    // org.json viene de serie en Android; en la JVM hay que añadirlo.
    testImplementation("org.json:json:20240303")
}

cloudstream {
    // La extensión no necesita recursos propios: todo el contenido se obtiene de la red.
    requiresResources = false
    description = "SoloLatino (reimplementación): películas, series, animes y doramas en latino. " +
        "Resuelve el escudo X-SL-Render, el proxy firmado de PelisSeriesHoy y el AES + Anubis de Embed69."
    authors = listOf("Menorah")
    status = 1
    tvTypes = listOf("Movie", "TvSeries", "Anime", "AsianDrama")
    language = "mx"
    iconUrl = "https://www.google.com/s2/favicons?domain=sololatino.net&sz=256"
}

android {
    namespace = "com.sololatino.plugin"
}
