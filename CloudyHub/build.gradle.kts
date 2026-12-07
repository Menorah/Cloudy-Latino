version = 7

android {
    namespace = "com.menorah.cloudyhub"
}

dependencies {
    compileOnly("androidx.fragment:fragment:1.8.5")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:okhttp:4.12.0")
}

cloudstream {
    description = "Meta-catálogo TMDB + MDBList con canales por servicio de streaming (Netflix, Disney+, Max, Prime Video, Apple TV+, Paramount+, Crunchyroll), filtro de audio y enlaces desde tus complementos ya instalados."
    authors = listOf("Menorah")
    status = 1
    requiresResources = true
    tvTypes = listOf("Movie", "TvSeries", "Anime", "AnimeMovie")
    language = "mx"
    iconUrl = "https://raw.githubusercontent.com/Menorah/Cloudy-Latino/main/assets/icons/cloudyhub.png"
}
