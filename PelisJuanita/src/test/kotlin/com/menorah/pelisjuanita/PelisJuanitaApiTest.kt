package com.menorah.pelisjuanita

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

class PelisJuanitaApiTest {

    // ------------------------------------------------------------- token

    @Test
    fun `token matches the APK algorithm for r1 and changes every minute`() {
        val config = PelisJuanitaApi.TokenConfig(
            certSha256 = "9381e4d77c1d42a3d02472331249bed8e76a8df6af7082214ea8fcfc30aa653d",
            packageName = "com.pelisjuanita.app",
            rule = "r1",
            seed = "pj_seed_ncuJEqlQ2784Z4hxGw0X",
        )
        // 2026-12-07T02:30:00Z = 1796610600 s -> minuto 29943510
        val now = 1_796_610_600L
        val minute = now / 60
        val payload = "9381e4d77c1d42a3d02472331249bed8e76a8df6af7082214ea8fcfc30aa653d:" +
            "com.pelisjuanita.app::pj_seed_ncuJEqlQ2784Z4hxGw0X:$minute"
        val expected = hex(MessageDigest.getInstance("SHA-256").digest(payload.toByteArray()))
        val token = PelisJuanitaApi.makeToken(config, nowSeconds = now)
        assertEquals("$expected.$minute", token)
        assertEquals(token, PelisJuanitaApi.makeToken(config, nowSeconds = now + 30))
        assertTrue(token != PelisJuanitaApi.makeToken(config, nowSeconds = now + 60))
    }

    @Test
    fun `token honours r2 r3 r4 separators`() {
        val base = PelisJuanitaApi.TokenConfig(
            certSha256 = "cert",
            packageName = "pkg",
            rule = "r2",
            seed = "seed",
        )
        val now = 120L // minuto 2
        val r2 = PelisJuanitaApi.makeToken(base, path = "x", nowSeconds = now)
        assertEquals("${hex(sha("seed:2:cert:x:pkg"))}.2", r2)
        val r3 = PelisJuanitaApi.makeToken(base.copy(rule = "r3"), path = "x", nowSeconds = now)
        assertEquals("${hex(sha("pkg:x:2:seed:cert"))}.2", r3)
        val r4 = PelisJuanitaApi.makeToken(base.copy(rule = "r4"), path = "x", nowSeconds = now)
        assertEquals("${hex(sha("cert#seed#x#2"))}.2", r4)
        val unknown = PelisJuanitaApi.makeToken(base.copy(rule = ""), path = "x", nowSeconds = now)
        assertEquals("${hex(sha("cert:pkg:x:seed:2"))}.2", unknown)
    }

    @Test
    fun `buildUrl adds app_version and pj_token keeping existing query`() {
        val config = PelisJuanitaApi.TokenConfig()
        val url = PelisJuanitaApi.buildUrl("movies.php", mapOf("pagina" to "2", "orden" to "estrenos"), config)
        assertTrue(url.startsWith("https://pelisjuanita.com/tv/app/movies.php?"))
        assertTrue(url.contains("pagina=2"))
        assertTrue(url.contains("orden=estrenos"))
        assertTrue(url.contains("app_version=9"))
        assertTrue(url.contains("pj_token="))
    }

    // -------------------------------------------------------------- JSON

    @Test
    fun `catalog parsing reads records and pagination`() {
        val json = """
            {"status":"success","pagina_actual":1,"por_pagina":30,"total_registros":2,"total_paginas":3,
             "datos":[
               {"id":1,"TMDbId":10,"slug":"dreamquil","titulo":"DreamQuil","votos":"6.0","genero":"Terror, Misterio",
                "img_frente":"/jiTZ0Ti3p7jfI80h6ppGSdqIuBt.jpg","img_fondo":"/aRfZdEvvPYAoJNn25qJTTYmcyi2.jpg",
                "fecha_estreno":"2026-10-16","calidad":"FULLHD"},
               {"id":2,"TMDbId":11,"slug":"el-don","titulo":"El Don","tipo":"serie","temporadas":"2","votos":"0.0"}
             ]}
        """.trimIndent()
        val page = PelisJuanitaApi.parseCatalog(json)
        assertEquals(2, page.items.size)
        assertTrue(page.hasNext)
        val movie = page.items[0]
        assertEquals("DreamQuil", movie.title)
        assertEquals(PelisJuanitaItemKind.Movie, movie.kind)
        assertEquals(2026, movie.year)
        assertEquals(6.0, movie.rating ?: 0.0, 0.0001)
        assertTrue(movie.url.endsWith("/movies/pelicula/dreamquil"))
        assertEquals("https://image.tmdb.org/t/p/w500/jiTZ0Ti3p7jfI80h6ppGSdqIuBt.jpg", movie.posterUrl)
        val series = page.items[1]
        assertEquals(PelisJuanitaItemKind.Series, series.kind)
        assertEquals(2, series.seasonsCount)
        assertTrue(series.url.endsWith("/series/ver-serie/el-don"))
    }

    @Test
    fun `seed info parsing`() {
        val json = """{"versionCode":9,"versionName":"1.9","sec_rule":"r1","sec_seed":"pj_seed_abc","onlineUsers":1024}"""
        val info = PelisJuanitaApi.parseSeedInfo(json)
        assertEquals("r1", info.secRule)
        assertEquals("pj_seed_abc", info.secSeed)
        assertEquals(9, info.versionCode)
        assertTrue(info.secFound)
    }

    @Test
    fun `episode page parsing`() {
        val json = """
            {"status":"success","slug":"el-don","temporada":1,"total_episodios":2,
             "episodios":[
               {"id":1,"enum":1,"snum":1,"titulo":"Episodio 1","duracion":67,"air_date":"2026-12-05","img_frente":"/a.jpg"},
               {"id":2,"enum":2,"snum":1,"titulo":"","duracion":0}
             ]}
        """.trimIndent()
        val page = PelisJuanitaApi.parseEpisodePage(json, requestedSeason = 1)
        assertEquals(1, page.season)
        assertEquals(2, page.episodes.size)
        assertEquals("Episodio 1", page.episodes[0].title)
        assertEquals(67, page.episodes[0].runtimeMinutes)
        assertEquals("Episodio 2", page.episodes[1].title)
        assertEquals(null, page.episodes[1].runtimeMinutes)
    }

    @Test
    fun `movie detail parsing ignores escaped quotes inside the synopsis`() {
        val json = """
            {"status":"success","datos":{"id":5,"slug":"demo","titulo":"Demo","sinopsis":"Dice \"hola\"
            y termina","votos":"7.5","duracion":89,"genero":"Drama","reparto":"Ana, Beto",
            "img_frente":"/p.jpg","img_fondo":"/b.jpg","es_adulto":0}}
        """.trimIndent()
        val detail = PelisJuanitaApi.parseMovieDetail(json)
        assertNotNull(detail)
        assertEquals("Demo", detail!!.title)
        assertEquals(89, detail.runtimeMinutes)
        assertEquals(listOf("Ana", "Beto"), detail.actors)
        assertEquals(0, PelisJuanitaApi.intField(json, "es_adulto"))
    }

    @Test
    fun `server blob decrypts to the original AES-CBC payload`() {
        // Blob real capturado de series.php?slug=el-don&t=1&e=1 (servidor BYSE).
        val blob = "TGtFK2NyVjMzQmpWUXZWYVEyR1RadUhtYWhMblg5ZWgzQUR4bTNNQ1RYRTNjbmtYUFl6Q1" +
            "o5c2svY3VBOXdqUEZjbCttblFPdGpkS1Y5VTl0QkFNRXYydDdJaUNxek5jRUt3Zm4yNWFa" +
            "dEhsazZZVzRaenBKSjlWZFVLR1RuT2hkQXAxSVpQcUJTaGttbXdrU2NWNDk2T0dnWHY4Wm" +
            "tXa3dVUnRqZHMrNGxNQ0luR2gybU14azFuVVNyMmptMUZyYkJQQUhBTnJBdjNKQVhjNVg5" +
            "SkQ0Zz09"
        val servers = PelisJuanitaApi.decryptServerBlob(blob)
        assertEquals(1, servers.size)
        val entry = servers[0]
        assertEquals("BYSE", entry.serverName)
        assertEquals("LATINO", entry.audio)
        assertEquals("HD", entry.quality)
        assertEquals("https://bysesukior.com/e/umrbx1gt5a36", entry.url)
    }

    @Test
    fun `movie server payload uses idioma and calidad keys`() {
        // Generado con la misma clave/IV del APK para cubrir el formato de películas:
        // {"idioma":"SUBTITULADA","calidad":"HD","server-name":"voesx"}
        val blob = "dDQwdnZubEYwaC9HaEVwTlB0QnYzUk1YenNuZ1pONmtRaGdNaW0zZkhPQ09MbXZl" +
            "UkNyclJiVzdxMmpCYnBycmtaSDJhYjBKSnhPUzlPbnVGcnl0RzVjSnVXUWNWTzVk" +
            "ZERZVW56SVoxYTlvemRWa2dUZ2FDWlFPOWl1SFAvZ3RSY1h0S1J1S2hrcnRXdEFB" +
            "bGp1VWlTSXVIcUtTUTNnU2NiVE91SElXSGI2ejEyRUpkRTVXZUgvRDdnT0t6bFVE"
        val servers = PelisJuanitaApi.decryptServerBlob(blob)
        assertEquals(1, servers.size)
        assertEquals("VOE", servers[0].serverName)
        assertEquals("SUBTITULADA", servers[0].audio)
        assertEquals("HD", servers[0].quality)
        assertEquals("https://voe.sx/e/abc", servers[0].url)
    }

    @Test
    fun `servidores as an array of blobs decrypts every episode server`() {
        // Dos blobs reales de series.php?slug=el-don&t=1&e=1 (BYSE y VOE).
        val byse =             "TGtFK2NyVjMzQmpWUXZWYVEyR1RadUhtYWhMblg5ZWgzQUR4bTNNQ1RYRTNjbmtY" +
            "UFl6Q1o5c2svY3VBOXdqUEZjbCttblFPdGpkS1Y5VTl0QkFNRXYydDdJaUNxek5j" +
            "RUt3Zm4yNWFadEhsazZZVzRaenBKSjlWZFVLR1RuT2hkQXAxSVpQcUJTaGttbXdr" +
            "U2NWNDk2T0dnWHY4WmtXa3dVUnRqZHMrNGxNQ0luR2gybU14azFuVVNyMmptMUZy" +
            "YkJQQUhBTnJBdjNKQVhjNVg5SkQ0Zz09"
        val voe =             "ZllmczBuNC9tcXlaQlo5QW1tOUdYRzQwdXBwM0J3WFV2YzNBay9uTlVmbmYvM2Uz" +
            "SFNmTnlaRnFrb0RiTkN3ak05ZFM4M2FhbHJsNytyeVlEUnR6TVVUc2lyWlZJSVZK" +
            "ODBmVVYweW5YQTNheVdpY01tQWdMOVhGbVhONkJGMXhRUG02cEVNbm94L0dtbzhi" +
            "R3BhV3BDSC9OZ0twVTRYSVZDZWlNcjQ0YWVmZXhEcVlkSGdHdnpXd3pmY0plbDdV" +
            "V3RZbjdZQUUxZ1ZMQzR1cFV4ZTloZz09"
        val body = """{"status":"success","servidores":["$byse","$voe"]}"""
        val servers = PelisJuanitaApi.parseServers(body)
        assertEquals(2, servers.size)
        assertEquals("BYSE", servers[0].serverName)
        assertEquals("LATINO", servers[0].audio)
        assertEquals("https://bysesukior.com/e/umrbx1gt5a36", servers[0].url)
        assertEquals("VOE", servers[1].serverName)
        assertTrue(servers[1].url.contains("voe.sx"))
    }

    @Test
    fun `parseServers handles arrays of blobs and garbage`() {
        assertTrue(PelisJuanitaApi.parseServers("""{"status":"success","datos":{}}""").isEmpty())
        assertTrue(PelisJuanitaApi.parseServers("""{"servidores":""}""").isEmpty())
        assertTrue(PelisJuanitaApi.parseServers("""{"servidores":"@@no-es-base64@@"}""").isEmpty())
    }

    @Test
    fun `home sections are split by categoria`() {
        val json = """
            {"status":"success","sections":[
              {"categoria":"Canales en Vivo","data":[{"nombre":"ESPN","slug":"espn","logo":"https://x/espn.png"}]},
              {"categoria":"Estrenos","data":[{"slug":"dreamquil","titulo":"DreamQuil"}]}
            ]}
        """.trimIndent()
        assertEquals(listOf("Canales en Vivo", "Estrenos"), PelisJuanitaApi.homeSectionNames(json))
        val second = PelisJuanitaApi.parseHomeSection(json, 1)
        assertEquals(1, second.items.size)
        assertEquals("DreamQuil", second.items[0].title)
    }

    @Test
    fun `adult flag filter key reads es_adulto`() {
        assertEquals(1, PelisJuanitaApi.intField("""{"es_adulto":1}""", "es_adulto"))
        assertEquals(0, PelisJuanitaApi.intField("""{"es_adulto":0}""", "es_adulto"))
        assertEquals(null, PelisJuanitaApi.intField("""{"es_adulto":"1"}""", "es_adulto"))
    }

    private fun sha(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { String.format("%02x", it) }
}
