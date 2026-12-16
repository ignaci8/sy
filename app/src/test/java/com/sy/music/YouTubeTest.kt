package com.sy.music

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random
import java.net.HttpURLConnection
import java.net.URL

/** Prueba real contra YouTube: falla si YouTube cambió algo que rompe la app. */
class YouTubeTest {
    private val a = Song("https://www.youtube.com/watch?v=a", "A ñ", "X", 200, null)
    private val b = Song("https://www.youtube.com/watch?v=b", "B", "Y", 100, "http://t")

    @Test
    fun backupCodeRestoresEverything() {
        val data = LibraryData(
            favorites = listOf(a),
            playlists = listOf(Playlist("1", "Mix \"é\"", listOf(a, b))),
            tastes = listOf(Taste(b, 3, 1, 99)),
            downloads = listOf(b),
        )
        assertEquals(data, libraryFromCode("  " + data.toCode() + "\n"))
    }

    @Test
    fun invalidBackupCodesAreRejected() {
        listOf("", "hola", "SY1:", "SY1:@@@", "FL1:abc").forEach { code ->
            assertTrue(runCatching { libraryFromCode(code) }.isFailure)
        }
    }

    @Test
    fun mergeKeepsBothSidesWithoutDuplicates() {
        val mine = LibraryData(favorites = listOf(a), tastes = listOf(Taste(a, 5, 0, 10)))
        val other = LibraryData(
            favorites = listOf(a, b),
            playlists = listOf(Playlist("1", "P", listOf(b))),
            tastes = listOf(Taste(a, 2, 4, 20)),
        )
        val merged = mine.mergedWith(other)
        assertEquals(listOf(a, b), merged.favorites)
        assertEquals(1, merged.playlists.size)
        assertEquals(listOf(Taste(a, 5, 4, 20)), merged.tastes)
    }

    @Test
    fun tastesDriveForYou() {
        var data = LibraryData()
        repeat(3) { data = data.recorded(a, played = true, now = 1) }
        repeat(3) { data = data.recorded(b, played = false, now = 2) }
        assertEquals(listOf(a), data.forYouSeeds())
        assertEquals(setOf(b.url), data.dislikedUrls())
        assertEquals(listOf(a), data.mixForYou(listOf(listOf(b, a), listOf(a))))
    }

    @Test
    fun smarterSuggestions() {
        // Saltar al principio cuenta doble.
        assertEquals(2, LibraryData().recorded(a, played = false, now = 1, earlySkip = true).tastes.first().skips)

        // Lo reciente y lo favorito pesan más que lo viejo.
        val day = 86_400_000L
        val old = Song("https://www.youtube.com/watch?v=o", "Vieja", "V", 200, null)
        val fav = Song("https://www.youtube.com/watch?v=f", "Fav", "F", 200, null)
        val data = LibraryData(
            favorites = listOf(fav),
            tastes = listOf(Taste(old, 5, 0, 0), Taste(a, 3, 0, 60 * day), Taste(fav, 1, 0, 60 * day)),
        )
        assertEquals(listOf(fav, a, old), data.forYouSeeds(now = 60 * day))

        // Máximo 2 por artista, sin en vivo ni videos largos.
        val same = (1..4).map { Song("https://www.youtube.com/watch?v=s$it", "Tema $it", "Mismo", 200, null) }
        val live = Song("https://www.youtube.com/watch?v=l", "Tema (En Vivo)", "Otro", 200, null)
        val long = Song("https://www.youtube.com/watch?v=g", "Mix", "Otro2", 3600, null)
        assertEquals(same.take(2), LibraryData().suggestable(same + live + long))
    }

    @Test
    fun groupsArtistsByStyle() {
        val related = mapOf(
            "a-ha" to setOf("duran duran", "tears for fears", "the police"),
            "Duran Duran" to setOf("a-ha", "spandau ballet"),
            "Tears for Fears" to setOf("simple minds", "duran duran", "the police"),
            "Bad Bunny" to setOf("ozuna", "anuel aa"),
            "Ozuna" to setOf("bad bunny"),
        )
        assertEquals(
            listOf(listOf("a-ha", "Duran Duran", "Tears for Fears"), listOf("Bad Bunny", "Ozuna")),
            styleGroups(listOf("a-ha", "Duran Duran", "Tears for Fears", "Bad Bunny", "Ozuna"), related),
        )
    }

    @Test
    fun rankingPrefersYourArtistsAndLeavesRoomToDiscover() {
        val now = 100L * 86_400_000
        val loved = (1..6).map { Song("https://www.youtube.com/watch?v=l$it", "L$it", "Amado $it", 200, null) }
        val unknown = (1..6).map { Song("https://www.youtube.com/watch?v=u$it", "U$it", "Nuevo $it", 200, null) }
        val heardToday = Song("https://www.youtube.com/watch?v=h", "H", "Amado 1", 200, null)
        val data = LibraryData(tastes = loved.map { Taste(it, 5, 0, now - 30L * 86_400_000) } + Taste(heardToday, 5, 0, now))
        val ranked = data.rank(unknown + loved + heardToday, now, 10, Random(1))
        println("Orden: ${ranked.map { it.title }}")
        assertEquals(10, ranked.size)
        assertTrue(ranked.take(4).all { it in loved })
        // 1 de cada 5 para descubrir; si se acaban las conocidas, se rellena con nuevas.
        assertTrue(ranked[4] in unknown && ranked.take(8).count { it in unknown } == 1)
        // Lo que escuchaste hoy queda después de tus otras favoritas.
        assertTrue(heardToday !in ranked || ranked.indexOf(heardToday) > ranked.indexOfLast { it in loved })
    }

    @Test
    fun discoveryOnlyHasNewArtists() {
        val known = Song("https://www.youtube.com/watch?v=k", "K", "Conocido", 200, null)
        val sameArtist = Song("https://www.youtube.com/watch?v=k2", "K2", "Conocido", 200, null)
        val fresh = Song("https://www.youtube.com/watch?v=n", "N", "Nuevo", 200, null)
        val data = LibraryData(tastes = listOf(Taste(known, 1, 0, 0)))
        assertEquals(listOf(fresh), data.discovery(listOf(known, sameArtist, fresh), 0))
    }

    @Test
    fun parsesSyncedLyrics() {
        val lines = parseLrc("[00:12.50] Hola\n[01:02.00]Chao\n[01:03.00]\nsin marca")
        assertEquals(listOf(LyricLine(12_500, "Hola"), LyricLine(62_000, "Chao")), lines)
    }

    @Test
    fun recognizesTheExplicitVersion() {
        assertTrue(sameTitle("B**ch, Don't Kill My Vibe", "Bitch, Don’t Kill My Vibe"))
        assertTrue(sameTitle("Not Like Us", "NOT LIKE US"))
        assertTrue(!sameTitle("Not Like Us", "Not Like Us (Remix)"))
        val clean = SongVersion("c", "Song", "Artista", 200, explicit = false)
        val results = listOf(
            SongVersion("r", "Song (Remix)", "Artista", 200, explicit = true),
            SongVersion("o", "Song", "Otro", 200, explicit = true),
            SongVersion("l", "Song", "Artista", 260, explicit = true),
            SongVersion("c2", "Song", "Artista", 201, explicit = false),
            SongVersion("e", "Song", "Artista, Invitado", 203, explicit = true),
        )
        assertEquals("e", explicitMatch(clean, results)?.id)
    }

    @Test
    fun findsExplicitVersionOnYouTubeMusic() {
        // Versión censurada del álbum: debe encontrar la normal.
        val found = ExplicitSearch.explicitId("hS14M2QeGjk")
        println("Versión explícita: $found")
        assertEquals("hDgPW4kIdUI", found)
        // Ya explícita, o una sin otra versión: se queda igual.
        assertEquals(null, ExplicitSearch.explicitId("phLb_SoPBlA"))
        assertEquals(null, ExplicitSearch.explicitId(YouTube.search("Daft Punk Get Lucky").first().url.substringAfter("v=")))
    }

    @Test
    fun extrasAnswerForARealSong() {
        val song = YouTube.search("Daft Punk Get Lucky").first()
        val lyrics = Extras.lyrics(song)
        println("Letra: ${lyrics?.size} líneas, ej: ${lyrics?.firstOrNull()}")
        assertTrue(!lyrics.isNullOrEmpty())
        val loudness = YouTubeWeb.loudnessDb(song.url)
        println("Volumen: $loudness dB")
        assertTrue(loudness != null)
        println("Partes sin música: ${Extras.offTopicSegments(song.url)}")
    }

    @Test
    fun linksOpenSongsAndPlaylists() {
        assertTrue(YouTube.isPlaylistLink("https://www.youtube.com/playlist?list=PLabc"))
        assertTrue(!YouTube.isPlaylistLink("https://youtu.be/5NV6Rdv1a3I?si=x"))
        assertTrue(!YouTube.isPlaylistLink("https://www.youtube.com/watch?v=a&list=RDa"))
        val song = YouTube.songFromLink("https://youtu.be/5NV6Rdv1a3I?si=x")
        println("Enlace: ${song.title} | ${song.url}")
        assertEquals("https://www.youtube.com/watch?v=5NV6Rdv1a3I", song.url)
        val (name, songs) = YouTube.playlistFromLink(
            "https://www.youtube.com/playlist?list=PLFgquLnL59alCl_2TQvOiD5Vgm1hCaGSI",
        )
        println("Playlist: $name, ${songs.size} canciones")
        assertTrue(songs.isNotEmpty())
    }

    @Test
    fun updatesOnlyWhenNewer() {
        val release = org.json.JSONObject(
            """{"tag_name":"v120","assets":[{"name":"x.txt","browser_download_url":"t"},
            {"name":"app-release.apk","browser_download_url":"https://a/app.apk"}]}""",
        )
        assertEquals(AppUpdate(120, "https://a/app.apk"), parseUpdate(release, 119))
        assertEquals(null, parseUpdate(release, 120))
    }

    @Test
    fun readsSpotifyEmbedData() {
        val root = org.json.JSONObject(
            """{"props":{"pageProps":{"state":{"data":{"entity":{"name":"Mix",
            "trackList":[{"title":"Loser","subtitle":"Tame Impala"}]}}}}}}""",
        )
        assertEquals("Mix" to listOf(SpotifyTrack("Loser", "Tame Impala")), parseSpotifyEmbed(root))
    }

    @Test
    fun artistPageHasTopSongsAndDiscography() {
        val page = YouTubeMusic.artistFromName("Daft Punk, Pharrell Williams")!!
        assertEquals("Daft Punk", page.name)
        assertTrue(page.topSongs.size >= 5)
        assertTrue(page.discography.isNotEmpty())
        assertTrue(YouTubeMusic.album(page.discography.first().albums.first().id).songs.isNotEmpty())
    }

    @Test
    fun artistRecentAndGuestSongs() {
        val page = YouTubeMusic.artistFromName("Bad Bunny")!!
        val recent = YouTubeMusic.recentSongs(page)
        println("Recientes: ${recent.size}, ej: ${recent.take(4).map { it.title }}")
        assertTrue(recent.size >= 5)
        val guest = YouTubeMusic.guestSongs(page)
        println("Como invitado: ${guest.size}, ej: ${guest.take(5).map { it.title + " - " + it.artist }}")

        val tangana = YouTubeMusic.artistFromName("C. Tangana")!!
        val tanganaGuest = YouTubeMusic.guestSongs(tangana)
        println("C. Tangana invitado: ${tanganaGuest.take(6).map { it.title + " - " + it.artist }}")
        // Las de otro artista en sus más escuchadas siempre entran; las suyas nunca.
        val othersInTop = tangana.topSongs.filter { !it.artist.startsWith("C. Tangana") }.map { it.url }
        assertTrue(tanganaGuest.map { it.url }.containsAll(othersInTop))
        assertTrue(tanganaGuest.none { it.artist.startsWith("C. Tangana") })
    }

    @Test
    fun wholeHomeFeedWithRealData() {
        val now = System.currentTimeMillis()
        val songs = listOf("a-ha Take On Me", "Duran Duran Hungry Like the Wolf", "Bad Bunny Tití Me Preguntó")
            .map { YouTube.search(it).first() }
        val data = LibraryData(tastes = songs.map { Taste(it, 4, 0, now, 2) })
        val feed = kotlinx.coroutines.runBlocking { Home.build(data) }
        println("Mixes: ${feed.mixes.map { it.title + " (" + it.songs.size + ")" }}")
        println("Descubrimiento: ${feed.discovery.size}, ej: ${feed.discovery.take(4).map { it.title + " - " + it.artist }}")
        println("Para ti: ${feed.forYou.size}, ej: ${feed.forYou.take(6).map { it.title + " - " + it.artist }}")
        assertTrue(feed.mixes.isNotEmpty() && feed.forYou.size >= 20)
        assertEquals(feed, homeFromJson(feed.toJson()))
    }

    @Test
    fun searchFindsPlaylistsThatOpen() {
        val found = YouTubeMusic.searchPlaylists("rock de los 80")
        println("Playlists: ${found.take(5).map { it.title + " / " + it.year }}")
        assertTrue(found.size >= 3)
        val opened = YouTubeMusic.album(found.first().id)
        println("Abierta: ${opened.title}, ${opened.songs.size} canciones")
        assertTrue(opened.songs.size >= 10)
    }

    @Test
    fun topArtistsGroupByMainArtist() {
        val queen = Song("https://www.youtube.com/watch?v=q", "Bohemian", "Queen - Topic", 300, null)
        val duet = Song("https://www.youtube.com/watch?v=d", "Under Pressure", "Queen, David Bowie", 240, null)
        val data = LibraryData(tastes = listOf(Taste(queen, 1, 0, 1), Taste(duet, 5, 0, 2), Taste(a, 2, 0, 3)))
        assertEquals(listOf("Queen" to duet, "X" to a), data.topArtists())
    }

    @Test
    fun homeFeedHasMixesAlbumsAndPlaylists() {
        val shelves = YouTubeMusic.artistShelves("a-ha")!!
        println("Inicio: ${shelves.artist.name}, ${shelves.albums.size} álbumes, playlists: ${shelves.playlists.map { it.title + " / " + it.year }}")
        assertTrue(shelves.albums.isNotEmpty())
        assertTrue(shelves.playlists.isNotEmpty())
        val playlist = YouTubeMusic.album(shelves.playlists.first().id)
        println("Playlist abierta: ${playlist.title}, ${playlist.songs.size} canciones, ej: ${playlist.songs.take(3).map { it.title + " - " + it.artist }}")
        assertTrue(playlist.songs.size >= 5)
        val feed = HomeFeed(albums = shelves.albums, playlists = shelves.playlists, forYou = listOf(a), key = "k", savedAt = 9)
        assertEquals(feed, homeFromJson(feed.toJson()))
    }

    @Test
    fun importsSpotifyPlaylist() {
        val (name, tracks) = Spotify.tracks("https://open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M?si=abc")
        val songs = kotlinx.coroutines.runBlocking { Spotify.matchOnYouTube(tracks.take(5)) }
        println("Spotify: $name, ${tracks.size}, coinciden ${songs.size} de 5: ${songs.map { it.title }}")
        assertTrue(songs.size >= 4)
    }

    @Test
    fun songSurvivesSaving() {
        val song = Song("https://www.youtube.com/watch?v=a", "Título ñ \"x\"", "Artista", 200, null)
        assertEquals(song, songFromBytes(song.toBytes()))
    }

    @Test
    fun reserveSearchesAndBuildsRadioWithoutNewPipe() {
        val song = YouTubeWeb.search("Daft Punk Get Lucky").first()
        println("Reserva: ${song.title} - ${song.artist} | ${song.seconds}s | ${song.url}")
        assertTrue(song.title.isNotBlank() && song.artist.isNotBlank() && song.seconds > 0)

        val radio = YouTubeWeb.radio(song.url)
        println("Radio reserva: ${radio.size}, ej: ${radio.drop(1).take(3).map { it.title }}")
        assertTrue(radio.size >= 5)
        assertTrue(radio.all { it.title.isNotBlank() })
    }

    @Test
    fun searchesAndStreamsBestAudio() {
        val song = YouTube.search("Daft Punk Get Lucky").first()
        val audio = YouTube.bestAudio(song.url)
        println("Canción: ${song.title} - ${song.artist} | ${audio.format} ${audio.averageBitrate} kbps")
        assertTrue(audio.averageBitrate >= 120)

        // Igual que lo pide el reproductor: misma identidad y con rango.
        val connection = URL(audio.content).openConnection() as HttpURLConnection
        connection.setRequestProperty("User-Agent", YouTube.streamUserAgent)
        connection.setRequestProperty("Range", "bytes=0-")
        assertEquals(206, connection.responseCode)
        val bytes = connection.inputStream.use { it.readNBytes(256 * 1024) }
        assertEquals(256 * 1024, bytes.size)

        val low = YouTube.lowestAudio(song.url)
        println("Calidad baja: ${low.format} ${low.averageBitrate} kbps")
        assertTrue(low.averageBitrate in 1..80)
        val lowConnection = URL(low.content).openConnection() as HttpURLConnection
        lowConnection.setRequestProperty("User-Agent", YouTube.streamUserAgent)
        lowConnection.setRequestProperty("Range", "bytes=0-")
        assertEquals(206, lowConnection.responseCode)
        assertTrue(lowConnection.inputStream.use { it.read() } >= 0)

        val radio = YouTube.radio(song.url)
        println("Radio: ${radio.size} canciones, ej: ${radio.drop(1).take(3).map { it.title }}")
        assertTrue(radio.size >= 5)
    }
}
