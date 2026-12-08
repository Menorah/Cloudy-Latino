version = 3
dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    testImplementation("junit:junit:4.13.2")
}

cloudstream {
    description = "SoloLatino — Películas, series, animes y doramas en español latino desde sololatino.net, con resolución del escudo X-SL-Render de sus reproductores."
    authors = listOf("Menorah")
    status = 1
    tvTypes = listOf("Movie", "TvSeries", "Anime", "AsianDrama")
    language = "mx"
    iconUrl = "https://raw.githubusercontent.com/Menorah/Cloudy-Latino/main/assets/icons/sololatino.png"
}
