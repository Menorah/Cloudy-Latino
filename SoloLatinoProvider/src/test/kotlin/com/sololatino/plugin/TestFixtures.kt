package com.sololatino.plugin

import java.nio.charset.StandardCharsets

/** Carga de fixtures (HTML real guardado de sololatino.net y sus players). */
object TestFixtures {
    fun read(name: String): String {
        val stream = TestFixtures::class.java.classLoader?.getResourceAsStream("fixtures/$name")
            ?: throw IllegalStateException("Fixture no encontrada: $name")
        return stream.readAllBytes().toString(StandardCharsets.UTF_8)
    }
}
