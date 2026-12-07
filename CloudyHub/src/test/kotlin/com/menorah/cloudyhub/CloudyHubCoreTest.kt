package com.menorah.cloudyhub

import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.ProviderType
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSearchResponseList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudyHubCoreTest {

    @Test
    fun `settings sync discovers new providers respects autoInclude and preserves order`() {
        val store = InMemoryCloudyHubConfigStore()
        var s = store.read()
        assertEquals("mx", "mx")
        assertTrue(CloudyHubSettings.isSelfProviderName("CloudyHub"))
        assertTrue(CloudyHubSettings.isSelfProviderName("CloudyHub · Netflix"))
        assertFalse(CloudyHubSettings.isSelfProviderName("SoloLatino"))

        s = s.syncDiscoveredProviders(listOf("SoloLatino", "GnulaHD", "AnimeOnlineNinja"))
        assertTrue(s.isProviderSelected("SoloLatino"))
        assertTrue(s.isProviderSelected("GnulaHD"))
        assertEquals(listOf("SoloLatino", "GnulaHD", "AnimeOnlineNinja"), s.providerOrder)

        // User deselects GnulaHD, turns off autoIncludeNewProviders, and reorders AnimeOnlineNinja first
        val custom = s.copy(
            enabledProviders = setOf("SoloLatino", "AnimeOnlineNinja"),
            providerOrder = listOf("AnimeOnlineNinja", "SoloLatino", "GnulaHD"),
            autoIncludeNewProviders = false,
        )
        store.save(custom)

        val afterNewPlugin = store.read().syncDiscoveredProviders(
            listOf("SoloLatino", "GnulaHD", "AnimeOnlineNinja", "PelishaxPro"),
        )
        assertTrue(afterNewPlugin.isProviderSelected("AnimeOnlineNinja"))
        assertTrue(afterNewPlugin.isProviderSelected("SoloLatino"))
        assertFalse(afterNewPlugin.isProviderSelected("GnulaHD"))
        assertFalse(afterNewPlugin.isProviderSelected("PelishaxPro"))
        assertEquals(
            listOf("AnimeOnlineNinja", "SoloLatino", "GnulaHD", "PelishaxPro"),
            afterNewPlugin.providerOrder,
        )
    }

    @Test
    fun `catalog builder generates dynamic categories and per-service watch provider feeds`() {
        val settings = CloudyHubSettings(
            tmdbLanguage = "es-MX",
            tmdbRegion = "MX",
        )

        val horror = CloudyHubCatalogBuilder.feedSpecsForCategory(HomeCategory.HORROR, settings)
        assertEquals("discover/movie", horror.primaryPath)
        assertEquals("27", horror.primaryParams["with_genres"])
        assertEquals("MX", horror.primaryParams["region"])

        val action = CloudyHubCatalogBuilder.feedSpecsForCategory(HomeCategory.ACTION, settings)
        assertEquals("28", action.primaryParams["with_genres"])
        assertEquals("discover/tv", action.secondaryPath)
        assertEquals("10759", action.secondaryParams["with_genres"])

        val netflixFeeds = CloudyHubCatalogBuilder.feedSpecsForService(StreamingService.NETFLIX, settings)
        assertEquals(7, netflixFeeds.size)
        assertTrue(netflixFeeds.any { it.primaryParams["with_networks"] == "213" })
        assertTrue(netflixFeeds.any { it.primaryParams["with_watch_providers"] == "8" && it.primaryParams["watch_region"] == "MX" })

        val huluFeeds = CloudyHubCatalogBuilder.feedSpecsForService(StreamingService.HULU, settings)
        assertTrue(huluFeeds.any { it.primaryParams["watch_region"] == "US" })
    }

    @Test
    fun `tmdb catalog and detail parsers handle movies tv anime and alternative titles`() {
        val catalogJson = """
            {
              "page": 1,
              "total_pages": 5,
              "results": [
                {
                  "id": 693134,
                  "media_type": "movie",
                  "title": "Dune: Parte Dos",
                  "original_title": "Dune: Part Two",
                  "poster_path": "/czembW0Rk1Ke7lCJGahbOhdCuhV.jpg",
                  "backdrop_path": "/xOMo8BRK7PfcJv9JCnx7s5hj0PX.jpg",
                  "release_date": "2024-02-27",
                  "vote_average": 8.16,
                  "genre_ids": [878, 12],
                  "original_language": "en",
                  "adult": false
                },
                {
                  "id": 95479,
                  "media_type": "tv",
                  "name": "Jujutsu Kaisen",
                  "original_name": "呪術廻戦",
                  "poster_path": "/hFWP5HkbVEe40hrXgtCeQxoccHE.jpg",
                  "first_air_date": "2020-10-03",
                  "vote_average": 8.58,
                  "genre_ids": [16, 10759],
                  "original_language": "ja",
                  "origin_country": ["JP"]
                },
                {
                  "id": 999,
                  "media_type": "person",
                  "name": "Actor Ignorado"
                }
              ]
            }
        """.trimIndent()

        val page = CloudyHubParsers.parseTmdbCatalogPage(catalogJson)
        assertEquals(2, page.items.size)
        assertTrue(page.hasNext)

        val dune = page.items[0]
        assertEquals(693134, dune.id)
        assertEquals("movie", dune.mediaType)
        assertEquals("Dune: Parte Dos", dune.title)
        assertEquals("Dune: Part Two", dune.originalTitle)
        assertEquals(2024, dune.year)
        assertFalse(dune.isAnime)
        assertEquals("https://image.tmdb.org/t/p/w500/czembW0Rk1Ke7lCJGahbOhdCuhV.jpg", dune.posterUrl)

        val jjk = page.items[1]
        assertEquals("tv", jjk.mediaType)
        assertTrue(jjk.isAnime)
        assertEquals(2020, jjk.year)

        val movieDetailJson = """
            {
              "id": 693134,
              "title": "Dune: Parte Dos",
              "original_title": "Dune: Part Two",
              "overview": "Paul Atreides se une a Chani y los Fremen.",
              "poster_path": "/poster.jpg",
              "backdrop_path": "/backdrop.jpg",
              "release_date": "2024-02-27",
              "runtime": 166,
              "vote_average": 8.2,
              "imdb_id": "tt15239678",
              "genres": [{"id": 878, "name": "Ciencia ficción"}],
              "alternative_titles": {
                "titles": [
                  {"iso_3166_1": "ES", "title": "Dune: Parte 2"},
                  {"iso_3166_1": "US", "title": "Dune Part 2"}
                ]
              },
              "credits": {
                "cast": [{"name": "Timothée Chalamet", "character": "Paul Atreides", "profile_path": "/tc.jpg"}]
              },
              "videos": {
                "results": [{"site": "YouTube", "type": "Trailer", "key": "Way9Dexny3w"}]
              },
              "release_dates": {
                "results": [{"iso_3166_1": "MX", "release_dates": [{"certification": "B"}]}]
              }
            }
        """.trimIndent()

        val detail = CloudyHubParsers.parseTmdbDetail(movieDetailJson, "movie")
        assertNotNull(detail)
        assertEquals("tt15239678", detail!!.imdbId)
        assertEquals(166, detail.runtimeMinutes)
        assertEquals("B", detail.contentRating)
        assertEquals(listOf("https://www.youtube.com/watch?v=Way9Dexny3w"), detail.trailerUrls)
        assertTrue("Dune: Parte 2" in detail.alternativeTitles)
        assertEquals("Timothée Chalamet", detail.actors.first().name)
    }

    @Test
    fun `mdblist parser formats multi-source ratings and computes primary score`() {
        val mdbJson = """
            {
              "title": "Inception",
              "year": 2010,
              "score": 88,
              "ratings": [
                {"source": "imdb", "value": 8.8, "score": 88, "votes": 2500000},
                {"source": "metacritic", "value": 74, "score": 74},
                {"source": "tomatoes", "value": 87, "score": 87},
                {"source": "tomatoesaudience", "value": 91, "score": 91},
                {"source": "letterboxd", "value": 4.2, "score": 84},
                {"source": "trakt", "value": 85, "score": 85}
              ]
            }
        """.trimIndent()

        val summary = CloudyHubParsers.parseMdblistResponse(mdbJson)
        assertNotNull(summary)
        val tags = summary!!.toRatingTags()
        assertTrue("IMDb 8.8" in tags)
        assertTrue("RT 87%" in tags)
        assertTrue("Aud 91%" in tags)
        assertTrue("MC 74" in tags)
        assertTrue("LB 4.2" in tags)
        assertTrue("Trakt 85%" in tags)

        assertEquals(8.8, summary.resolveScoreOutOf10(PrimaryScoreSource.AUTO, 8.4)!!, 0.01)
        assertEquals(8.7, summary.resolveScoreOutOf10(PrimaryScoreSource.RT_CRITICS, 8.4)!!, 0.01)
        assertEquals(8.4, summary.resolveScoreOutOf10(PrimaryScoreSource.LETTERBOXD, 8.4)!!, 0.01)
        assertEquals(8.4, summary.resolveScoreOutOf10(PrimaryScoreSource.TMDB, 8.4)!!, 0.01)
    }

    @Test
    fun `mdblist builds ordered nuvio badges with popcorn aliases certified statuses and html fallback`() {
        val blackMirrorJson = """
            {
              "title": "Black Mirror",
              "score": 81,
              "ratings": [
                {"source": "imdb", "value": 8.7},
                {"source": "tmdb", "value": 83},
                {"source": "trakt", "value": 84},
                {"source": "tomatoes", "value": 83},
                {"source": "popcorn", "value": 80},
                {"source": "metacritic", "value": 74},
                {"source": "letterboxd", "value": 8.2, "score": 82},
                {"source": "mal", "value": 8.5}
              ],
              "keywords": [
                {"id": 19631, "name": "certified-fresh"},
                {"name": "mdblist.certified-hot"}
              ]
            }
        """.trimIndent()

        val summary = CloudyHubParsers.parseMdblistResponse(blackMirrorJson)
        assertNotNull(summary)
        assertTrue(summary!!.isCertifiedFresh)
        assertTrue(summary.isVerifiedHot)

        val badges = summary.toRatingBadges(tmdbVoteAverage = 8.3)
        assertEquals(
            listOf(
                RatingSource.IMDB,
                RatingSource.TMDB,
                RatingSource.TRAKT,
                RatingSource.ROTTEN_TOMATOES,
                RatingSource.AUDIENCE,
                RatingSource.METACRITIC,
                RatingSource.LETTERBOXD,
                RatingSource.MAL,
            ),
            badges.map { it.source },
        )
        assertEquals(
            listOf("8.7", "83", "84", "83%", "80%", "74", "4.1", "8.5"),
            badges.map { it.formattedValue },
        )
        assertEquals(RtBadgeVariant.CERTIFIED_FRESH, badges[3].variant)
        assertEquals(RtBadgeVariant.VERIFIED_HOT, badges[4].variant)

        // Retention & rotten/stale threshold boundaries
        val mixedCertJson = """
            {
              "ratings": [
                {"source": "tomatoes", "value": 69},
                {"source": "audience", "value": 55}
              ],
              "keywords": ["certified-fresh", "certified-hot"]
            }
        """.trimIndent()
        val mixed = CloudyHubParsers.parseMdblistResponse(mixedCertJson)!!
        val mixedBadges = mixed.toRatingBadges(null)
        assertEquals(RtBadgeVariant.FRESH, mixedBadges[0].variant)
        assertEquals(RtBadgeVariant.STALE, mixedBadges[1].variant)

        // Rotten below 60%
        val rottenSummary = CloudyHubParsers.parseMdblistResponse(
            """{"ratings":[{"source":"tomatoes","value":45}]}""",
        )!!
        assertEquals(RtBadgeVariant.ROTTEN, rottenSummary.toRatingBadges(null).single().variant)

        // Standalone TMDB badge & HTML fallback escaping
        val standalone = CloudyHubParsers.buildStandaloneRatingBadges(8.34)
        assertEquals(1, standalone.size)
        assertEquals("83", standalone[0].formattedValue)
        val htmlLine = CloudyHubParsers.formatHtmlFallbackLine(badges)
        assertTrue(htmlLine.contains("#F5C518"))
        assertTrue(htmlLine.contains("IMDb 8.7"))
        assertTrue(htmlLine.contains("TMDB 83"))
        assertTrue(htmlLine.contains("Popcorn 80%"))
        assertEquals("A &amp; B &lt;tag&gt;<br>line2", CloudyHubParsers.escapeHtml("A & B <tag>\nline2"))
    }

    @Test
    fun `rating registry normalizes tmdb urls and resolves title fallback`() {
        CloudyHubRatingRegistry.clear()
        val snap = CloudyHubRatingSnapshot(
            canonicalUrl = "https://www.themoviedb.org/tv/42009",
            title = "Black Mirror",
            year = 2011,
            badges = CloudyHubParsers.buildStandaloneRatingBadges(8.3),
            plainOverview = "Antología de ciencia ficción.",
        )
        CloudyHubRatingRegistry.put(snap)

        assertEquals(snap, CloudyHubRatingRegistry.find("https://www.themoviedb.org/tv/42009?language=es-MX"))
        assertEquals(snap, CloudyHubRatingRegistry.find("tv/42009"))
        assertEquals(snap, CloudyHubRatingRegistry.find(null, "Black Mirror"))
        assertNull(CloudyHubRatingRegistry.find("https://www.themoviedb.org/movie/999999", "Desconocida"))

        CloudyHubRatingRegistry.clear()
        assertNull(CloudyHubRatingRegistry.find("https://www.themoviedb.org/tv/42009"))
    }

    @Test
    fun `audio classifier separates latino castellano subtitled english and dual`() {
        assertEquals(AudioLanguage.LATINO, CloudyHubAudio.classify("SoloLatino", "VidHide [Latino]"))
        assertEquals(AudioLanguage.LATINO, CloudyHubAudio.classify("PelishaxPro", "Server MX (ES-419)"))
        assertEquals(AudioLanguage.CASTELLANO, CloudyHubAudio.classify("HDFull", "MixDrop Castellano"))
        assertEquals(AudioLanguage.CASTELLANO, CloudyHubAudio.classify("Gnula", "Español España"))
        // "Sub Español" must classify as SUBTITLED, not CASTELLANO
        assertEquals(AudioLanguage.SUBTITLED, CloudyHubAudio.classify("AnimeOnline", "StreamWish Sub Español"))
        assertEquals(AudioLanguage.SUBTITLED, CloudyHubAudio.classify("VerAni", "VOSE HD"))
        assertEquals(AudioLanguage.ENGLISH, CloudyHubAudio.classify("Source", "English Original"))
        assertEquals(AudioLanguage.UNKNOWN, CloudyHubAudio.classify("Server", "FileMoon 1080p"))
    }

    @Test
    fun `audio filter priority and deduplication orders links cleanly`() {
        val settings = CloudyHubSettings(
            allowLatino = true,
            allowCastellano = false, // Disabled Castellano
            allowSubtitled = true,
            allowEnglish = false,
            allowUntagged = true,
            preferredAudio = PreferredAudio.LATINO.id,
        )

        val raw = listOf(
            CapturedStreamMeta("GnulaHD", "MixDrop", "Sub Español 1080p", "https://cdn.example/sub.m3u8", quality = 1080),
            CapturedStreamMeta("HDFull", "StreamTape", "Castellano 1080p", "https://cdn.example/cast.mp4", quality = 1080),
            CapturedStreamMeta("SoloLatino", "VidHide", "Latino 720p", "https://cdn.example/lat.m3u8", quality = 720),
            CapturedStreamMeta("PelishaxPro", "VidHide", "Latino Duplicate", "https://cdn.example/lat.m3u8", quality = 720),
            CapturedStreamMeta("CineHDPlus", "Server", "HD", "https://cdn.example/untagged.mp4", quality = 1080),
        )

        val result = CloudyHubAudio.filterSortAndDeduplicate(
            items = raw,
            settings = settings,
            providerOrder = listOf("SoloLatino", "PelishaxPro", "GnulaHD", "CineHDPlus"),
            metaOf = { it },
        )

        // Castellano filtered out, duplicate URL removed
        assertEquals(3, result.size)
        // Latino first despite 720p because preferredAudio == LATINO
        assertEquals("https://cdn.example/lat.m3u8", result[0].url)
        assertEquals("SoloLatino", result[0].providerName)
        // Subtitled next
        assertEquals("https://cdn.example/sub.m3u8", result[1].url)
        // Untagged last
        assertEquals("https://cdn.example/untagged.mp4", result[2].url)

        assertEquals(
            "[LAT] [SoloLatino] VidHide",
            CloudyHubAudio.formatDisplayName("SoloLatino", "VidHide", AudioLanguage.LATINO),
        )
    }

    @Test
    fun `title matcher handles spanish vs original title year mismatches and episode lookup`() {
        val payload = CloudyHubPlayPayload(
            tmdbId = 155,
            imdbId = "tt0468569",
            mediaType = "movie",
            title = "Batman: El Caballero de la Noche",
            originalTitle = "The Dark Knight",
            alternativeTitles = listOf("El Caballero Oscuro"),
            year = 2008,
        )

        val candidates = listOf(
            SourceSearchCandidate("The Dark Knight Returns", "https://site.test/tdkr", year = 2012, isMovieLike = true),
            SourceSearchCandidate("The Dark Knight (2008)", "https://site.test/tdk", year = null, isMovieLike = true)
                .let { it.copy(year = CloudyHubMatcher.extractYearFromTitle(it.title)) },
            SourceSearchCandidate("Batman: El Caballero de la Noche (Serie)", "https://site.test/series", year = 2008, isMovieLike = false, isSeriesLike = true),
        )

        val best = CloudyHubMatcher.pickBestCandidate(payload, candidates)
        assertNotNull(best)
        assertEquals("https://site.test/tdk", best!!.url)

        // Wrong year rejects mismatch on movies
        val wrongYearOnly = listOf(
            SourceSearchCandidate("The Dark Knight", "https://site.test/old", year = 1995, isMovieLike = true),
        )
        assertNull(CloudyHubMatcher.pickBestCandidate(payload, wrongYearOnly))

        // Long-running series may display a later season year on third-party sites
        val seriesPayload = CloudyHubPlayPayload(
            tmdbId = 37854,
            mediaType = "tv",
            isAnime = true,
            title = "One Piece",
            year = 1999,
            season = 20,
            episode = 1000,
        )
        val seasonalSiteEntry = listOf(
            SourceSearchCandidate("One Piece (2024)", "https://site.test/op", year = 2024, isAnimeLike = true),
        )
        assertNotNull(CloudyHubMatcher.pickBestCandidate(seriesPayload, seasonalSiteEntry))

        // Episode locator handles season/episode, season-less anime, and 2x04 titles
        val eps = listOf(
            SourceEpisodeCandidate(season = 1, episode = 1, title = "Piloto", data = "ep1"),
            SourceEpisodeCandidate(season = 2, episode = 4, title = "Episodio 4", data = "ep204"),
            SourceEpisodeCandidate(season = null, episode = 5, title = "2x05 El regreso", data = "ep205"),
        )
        assertEquals("ep204", CloudyHubMatcher.findMatchingEpisode(eps, 2, 4)?.data)
        assertEquals("ep205", CloudyHubMatcher.findMatchingEpisode(eps, 2, 5)?.data)
    }

    @Test
    fun `result fragment hierarchy detects ResultTrailerPlayer subclasses as well as Phone and TV`() {
        assertTrue(
            CloudyHubRatingsOverlayInstaller.isResultClassNameHierarchy(
                sequenceOf(
                    "com.lagradost.cloudstream3.ui.result.ResultTrailerPlayer",
                    "com.lagradost.cloudstream3.ui.result.ResultFragmentPhone",
                    "com.lagradost.cloudstream3.ui.BaseFragment",
                ),
            ),
        )
        assertTrue(
            CloudyHubRatingsOverlayInstaller.isResultClassNameHierarchy(
                sequenceOf("com.lagradost.cloudstream3.ui.result.ResultTrailerPlayer"),
            ),
        )
        assertTrue(
            CloudyHubRatingsOverlayInstaller.isResultClassNameHierarchy(
                sequenceOf(
                    "com.lagradost.cloudstream3.ui.result.ResultFragmentTv",
                    "com.lagradost.cloudstream3.ui.BaseFragment",
                ),
            ),
        )
        assertFalse(
            CloudyHubRatingsOverlayInstaller.isResultClassNameHierarchy(
                sequenceOf(
                    "com.lagradost.cloudstream3.ui.home.HomeFragment",
                    "androidx.fragment.app.Fragment",
                ),
            ),
        )
    }

    @Test
    fun `tmdb logo parser prefers localized raster logos, converts svg fallback, and falls back to metahub`() {
        val localizedJson = """
            {
              "id": 42009,
              "name": "Black Mirror",
              "external_ids": { "imdb_id": "tt2085059" },
              "images": {
                "logos": [
                  { "file_path": "/neutral.png", "iso_639_1": null, "width": 800, "vote_average": 5.5 },
                  { "file_path": "/en_high.png", "iso_639_1": "en", "width": 900, "vote_average": 5.9 },
                  { "file_path": "/es_svg.svg", "iso_639_1": "es", "width": 700, "vote_average": 5.8 },
                  { "file_path": "/es_png.png", "iso_639_1": "es", "width": 650, "vote_average": 5.2 },
                  { "file_path": "/es_mx.png", "iso_639_1": "es", "iso_3166_1": "MX", "width": 600, "vote_average": 5.0 }
                ]
              }
            }
        """.trimIndent()

        // Region match (es-MX) beats generic es, which beats en, and raster beats svg
        val mxDetail = CloudyHubParsers.parseTmdbDetail(localizedJson, "tv", language = "es-MX", region = "MX")
        assertEquals("https://image.tmdb.org/t/p/w500/es_mx.png", mxDetail?.logoUrl)

        val esDetail = CloudyHubParsers.parseTmdbDetail(localizedJson, "tv", language = "es-MX", region = "AR")
        assertEquals("https://image.tmdb.org/t/p/w500/es_png.png", esDetail?.logoUrl)

        val disabledLogo = CloudyHubParsers.parseTmdbDetail(
            localizedJson,
            "tv",
            language = "es-MX",
            region = "MX",
            includeTitleLogo = false,
        )
        assertNull(disabledLogo?.logoUrl)

        // SVG-only logo rewrites .svg -> .png for TMDB raster delivery
        val svgOnlyJson = """
            {
              "id": 100,
              "title": "Test",
              "images": {
                "logos": [
                  { "file_path": "/vector_only.svg", "iso_639_1": "en", "width": 500, "vote_average": 5.0 }
                ]
              }
            }
        """.trimIndent()
        val svgDetail = CloudyHubParsers.parseTmdbDetail(svgOnlyJson, "movie", language = "es-MX", region = "MX")
        assertEquals("https://image.tmdb.org/t/p/w500/vector_only.png", svgDetail?.logoUrl)

        // Missing TMDB logos falls back to Metahub when IMDb ID is present
        val noTmdbLogosJson = """
            {
              "id": 101,
              "title": "Fallback Movie",
              "imdb_id": "tt0133093",
              "images": { "logos": [] }
            }
        """.trimIndent()
        val metahubDetail = CloudyHubParsers.parseTmdbDetail(noTmdbLogosJson, "movie")
        assertEquals("https://images.metahub.space/logo/medium/tt0133093/img", metahubDetail?.logoUrl)

        // Legacy saved settings default both showTitleLogos and showTrailers to true
        val legacySettings = CloudyHubJson.mapper.readValue(
            """{"tmdbLanguage":"es-MX","showMdblistBadges":true}""",
            CloudyHubSettings::class.java,
        )
        assertTrue(legacySettings.showTitleLogos)
        assertTrue(legacySettings.showTrailers)
    }

    @Test
    fun `all rating badge variants map to valid bundled png assets`() {
        val cases = listOf(
            CloudyHubRatingBadge(RatingSource.IMDB, "8.7", 8.7) to "cloudyhub_rating_imdb",
            CloudyHubRatingBadge(RatingSource.TMDB, "83", 83.0) to "cloudyhub_rating_tmdb",
            CloudyHubRatingBadge(RatingSource.TRAKT, "84", 84.0) to "cloudyhub_rating_trakt",
            CloudyHubRatingBadge(RatingSource.ROTTEN_TOMATOES, "83%", 83.0, RtBadgeVariant.CERTIFIED_FRESH) to "cloudyhub_rating_rt_certified_fresh",
            CloudyHubRatingBadge(RatingSource.ROTTEN_TOMATOES, "70%", 70.0, RtBadgeVariant.FRESH) to "cloudyhub_rating_rt_fresh",
            CloudyHubRatingBadge(RatingSource.ROTTEN_TOMATOES, "42%", 42.0, RtBadgeVariant.ROTTEN) to "cloudyhub_rating_rt_rotten",
            CloudyHubRatingBadge(RatingSource.AUDIENCE, "94%", 94.0, RtBadgeVariant.VERIFIED_HOT) to "cloudyhub_rating_audience_verified_hot",
            CloudyHubRatingBadge(RatingSource.AUDIENCE, "80%", 80.0, RtBadgeVariant.HOT) to "cloudyhub_rating_audience_hot",
            CloudyHubRatingBadge(RatingSource.AUDIENCE, "45%", 45.0, RtBadgeVariant.STALE) to "cloudyhub_rating_audience_stale",
            CloudyHubRatingBadge(RatingSource.METACRITIC, "74", 74.0) to "cloudyhub_rating_metacritic",
            CloudyHubRatingBadge(RatingSource.LETTERBOXD, "4.1", 4.1) to "cloudyhub_rating_letterboxd",
            CloudyHubRatingBadge(RatingSource.MAL, "8.6", 8.6) to "cloudyhub_rating_mal",
        )

        val expected = CloudyHubRatingBadges.expectedResourceNames()
        assertEquals(12, expected.size)

        val resDir = java.io.File("src/main/res/drawable-nodpi").let { direct ->
            if (direct.isDirectory) direct else java.io.File("CloudyHub/src/main/res/drawable-nodpi")
        }
        assertTrue("Missing drawable-nodpi directory: ${resDir.absolutePath}", resDir.isDirectory)

        for ((badge, resName) in cases) {
            assertEquals(resName, CloudyHubRatingBadges.resolveResourceName(badge))
            assertTrue(resName in expected)
            val pngFile = java.io.File(resDir, "$resName.png")
            assertTrue("Missing bundled PNG ${pngFile.path}", pngFile.isFile)
            val header = pngFile.inputStream().use { input ->
                ByteArray(8).also { buf -> input.read(buf) }
            }
            // Standard PNG magic signature: 89 50 4E 47 0D 0A 1A 0A
            assertEquals(0x89.toByte(), header[0])
            assertEquals(0x50.toByte(), header[1])
            assertEquals(0x4E.toByte(), header[2])
            assertEquals(0x47.toByte(), header[3])
            assertTrue("${pngFile.name} unexpectedly small", pngFile.length() > 1_000L)
        }
    }

    /**
     * Regresión: CloudyHub llamaba a `MainAPI.search(String)`, que es obsoleto y lanza
     * `NotImplementedError` en los complementos que solo implementan `search(String, Int)`
     * (PelisJuanita). Como el agregador capturaba la excepción, el proveedor quedaba sin
     * candidato y por eso no aparecía ninguna de sus fuentes. Ahora se usa la búsqueda paginada
     * con la antigua como respaldo.
     */
    @Test
    fun `aggregator finds plugins that only implement the paged search`() = runBlocking {
        val api = StubPagedSearchApi(
            pagedResults = listOf(
                newMovieSearchResponse(
                    name = "Intensamente 2",
                    url = "https://stub.test/movies/intensamente-2",
                    year = 2024,
                ),
            ),
        )
        val aggregator = CloudyHubAggregator(InMemoryCloudyHubConfigStore())
        val payload = CloudyHubPlayPayload(
            tmdbId = 1022789,
            mediaType = "movie",
            title = "Intensamente 2",
            year = 2024,
        )

        val candidate = aggregator.searchBestCandidate(api, payload)

        assertNotNull("El agregador debe encontrar el candidato paginado", candidate)
        assertEquals("https://stub.test/movies/intensamente-2", candidate!!.url)
        assertEquals(1, api.pagedCalls)
        assertEquals(0, api.legacyCalls)
    }

    @Test
    fun `aggregator still falls back to the legacy search when paged returns nothing`() = runBlocking {
        val api = StubPagedSearchApi(
            pagedResults = emptyList(),
            legacyResults = listOf(
                newMovieSearchResponse(
                    name = "Intensamente 2",
                    url = "https://stub.test/movies/legacy",
                    year = 2024,
                ),
            ),
        )
        val aggregator = CloudyHubAggregator(InMemoryCloudyHubConfigStore())
        val payload = CloudyHubPlayPayload(
            tmdbId = 1022789,
            mediaType = "movie",
            title = "Intensamente 2",
            year = 2024,
        )

        val candidate = aggregator.searchBestCandidate(api, payload)

        assertNotNull(candidate)
        assertEquals("https://stub.test/movies/legacy", candidate!!.url)
        assertEquals(1, api.legacyCalls)
    }

    /**
     * Regresión: el presupuesto por proveedor (10 s por defecto) cortaba a PelisJuanita, que declara
     * 60 s para `loadLinks`. Ahora se respeta lo declarado por el plugin, con un tope duro de 180 s.
     */
    @Test
    fun `stage timeout honours provider budgets and keeps a hard cap`() {
        assertEquals(60_000L, CloudyHubAggregator.stageTimeoutMs(10_000L, null, null, 60_000L))
        assertEquals(45_000L, CloudyHubAggregator.stageTimeoutMs(10_000L, null, 45_000L, null))
        assertEquals(30_000L, CloudyHubAggregator.stageTimeoutMs(30_000L, null, null, null))
        assertEquals(4_000L, CloudyHubAggregator.stageTimeoutMs(1_000L, null, null, null))
        assertEquals(180_000L, CloudyHubAggregator.stageTimeoutMs(10_000L, null, null, 600_000L))
    }

    private class StubPagedSearchApi(
        private val pagedResults: List<SearchResponse>,
        private val legacyResults: List<SearchResponse>? = null,
    ) : MainAPI() {
        override var mainUrl = "https://stub.test"
        override var name = "StubPaged"
        override val supportedTypes = setOf(TvType.Movie)
        override val providerType = ProviderType.DirectProvider

        var pagedCalls = 0
        var legacyCalls = 0

        override suspend fun search(query: String): List<SearchResponse>? {
            legacyCalls++
            return legacyResults
        }

        override suspend fun search(query: String, page: Int): SearchResponseList? {
            pagedCalls++
            return newSearchResponseList(pagedResults, false)
        }
    }
}
