version = 3
dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    testImplementation("junit:junit:4.13.2")
}

cloudstream {
    description = "Películas, series y anime en español latino, castellano y subtitulado de pelishaxpro.com."
    authors = listOf("Menorah")
    status = 1
    tvTypes = listOf("Movie", "TvSeries", "Anime", "AnimeMovie")
    language = "mx"
    iconUrl = "https://raw.githubusercontent.com/Menorah/Cloudy-Latino/main/assets/icons/pelishaxpro.png"
}
