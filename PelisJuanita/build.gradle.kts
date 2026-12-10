version = 43
dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
}

cloudstream {
    description = "Películas, series y episodios recientes de PelisJuanita (pelisjuanita.com) en español latino, castellano y subtitulado. Usa el token de la app oficial (sin captcha), con verificación web opcional en Ajustes."
    authors = listOf("Menorah")
    status = 1
    tvTypes = listOf("Movie", "TvSeries")
    language = "mx"
    iconUrl = "https://raw.githubusercontent.com/Menorah/Cloudy-Latino/main/assets/icons/pelisjuanita.png"
}

android {
    defaultConfig {
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
}
