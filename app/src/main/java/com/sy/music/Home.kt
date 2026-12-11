package com.sy.music

import android.content.Context
import android.util.Log
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import kotlin.random.Random

private const val STARTER_QUERY = "éxitos del momento"
private const val TOP_ARTISTS = 8
private const val SHELF_ARTISTS = 5
private const val ALBUMS_PER_ARTIST = 4
private const val PLAYLISTS_PER_ARTIST = 3
private const val MAX_MIXES = 4
private const val MIX_SIZE = 30
private const val FOR_YOU_SIZE = 40
private const val DISCOVERY_SIZE = 30
private const val NEW_ARTISTS = 6
private const val SHARED_RELATED = 2
private const val EXPLORE_EVERY = 5 // 1 de cada 5 es de un artista que no conoces: el 20% para descubrir
private const val RECENT_MS = 3 * 24 * 60 * 60 * 1000L
private const val WEEK_MS = 7 * 24 * 60 * 60 * 1000L
private const val LIFETIME_MS = 6 * 60 * 60 * 1000L

/** Un mix por estilo, como los Daily Mix: artistas parecidos juntos, con sus canciones ya elegidas. */
data class Mix(val title: String, val thumbnail: String?, val songs: List<Song>)

data class HomeFeed(
    val mixes: List<Mix> = emptyList(),
    val discovery: List<Song> = emptyList(),
    val albums: List<Album> = emptyList(),
    val playlists: List<Album> = emptyList(),
    val forYou: List<Song> = emptyList(),
    val key: String = "",
    val savedAt: Long = 0,
)

/** Los artistas que más escuchas, cada uno con la canción suya que más te gusta. */
fun LibraryData.topArtists(now: Long = System.currentTimeMillis(), count: Int = TOP_ARTISTS): List<Pair<String, Song>> {
    val affinity = affinities(now)
    return tastes.filter { it.plays > 0 }
        .groupBy { mainArtist(it.song.artist) }
        .filterKeys { it.isNotBlank() && it.lowercase() !in hiddenArtists }
        .map { (artist, list) -> Triple(artist, list.sumOf { affinity.getValue(it) }, list.maxBy { affinity.getValue(it) }.song) }
        .filter { it.second > 0 }
        .sortedByDescending { it.second }
        .take(count)
        .map { it.first to it.third }
}

private fun weekOf(now: Long) = now / WEEK_MS

/** Si cambian tus artistas o tus favoritas, o empieza otra semana, el Inicio se vuelve a pedir. */
fun LibraryData.homeKey(now: Long = System.currentTimeMillis()) =
    (topArtists(now).map { it.first }.sorted() + forYouSeeds(now).map { it.url }.sorted() + "${weekOf(now)}")
        .joinToString("|")

/**
 * Agrupa a tus artistas por estilo usando lo que YouTube Music considera parecido: si uno está en
 * los "parecidos" del otro, o comparten varios parecidos, van al mismo mix.
 */
fun styleGroups(artists: List<String>, related: Map<String, Set<String>>): List<List<String>> {
    val group = artists.indices.toMutableList()
    fun root(i: Int): Int = if (group[i] == i) i else root(group[i]).also { group[i] = it }
    for (i in artists.indices) for (j in i + 1 until artists.size) {
        val a = related[artists[i]].orEmpty()
        val b = related[artists[j]].orEmpty()
        val alike = artists[j].lowercase() in a || artists[i].lowercase() in b || (a intersect b).size >= SHARED_RELATED
        if (alike) group[root(j)] = root(i)
    }
    return artists.indices.groupBy(::root).values.map { members -> members.map { artists[it] } }
}

/**
 * Etapa 2, como YouTube: ordena las candidatas con un puntaje tuyo. Suma cuánto te gusta el
 * artista, si varias fuentes la sugieren y si es nueva para ti; resta lo escuchado hace poco.
 * 1 de cada 5 es de un artista que no conoces, para descubrir.
 */
fun LibraryData.rank(candidates: List<Song>, now: Long, size: Int, random: Random = Random): List<Song> {
    val artistLove = affinities(now).entries
        .groupBy({ mainArtist(it.key.song.artist).lowercase() }, { it.value })
        .mapValues { it.value.sum() }
    val maxLove = artistLove.values.maxOrNull()?.takeIf { it > 0 } ?: 1.0
    val heard = tastes.associateBy { it.song.url }
    val sources = candidates.groupingBy { it.url }.eachCount()
    fun score(song: Song): Double {
        val love = (artistLove[mainArtist(song.artist).lowercase()] ?: 0.0).coerceAtLeast(0.0) / maxLove
        val taste = heard[song.url]
        val recent = taste != null && now - taste.lastPlayed < RECENT_MS
        return 2 * love + 0.5 * ((sources[song.url] ?: 1) - 1) + (if (taste == null) 0.5 else 0.0) -
            (if (recent) 2.0 else 0.0) + random.nextDouble() * 0.3
    }
    val ordered = suggestable(candidates.distinctBy { it.url }.sortedByDescending(::score))
    val unknown = ordered.filter { mainArtist(it.artist).lowercase() !in artistLove }.iterator()
    val known = ordered.filter { mainArtist(it.artist).lowercase() in artistLove }.iterator()
    return buildList {
        while (size > this.size && (known.hasNext() || unknown.hasNext())) {
            val explore = (this.size + 1) % EXPLORE_EVERY == 0
            add(if ((explore && unknown.hasNext()) || !known.hasNext()) unknown.next() else known.next())
        }
    }
}

/** Solo canciones que nunca escuchaste, de artistas nuevos para ti. Cambia cada semana. */
fun LibraryData.discovery(candidates: List<Song>, now: Long): List<Song> {
    val heardUrls = tastes.map { it.song.url }.toSet()
    val heardArtists = tastes.map { mainArtist(it.song.artist).lowercase() }.toSet()
    return suggestable(
        candidates.distinctBy { it.url }
            .filter { it.url !in heardUrls && mainArtist(it.artist).lowercase() !in heardArtists }
            .shuffled(Random(weekOf(now))),
    ).take(DISCOVERY_SIZE)
}

/** Una de cada artista por turno, para que ninguno ocupe toda la fila. */
private fun <T> interleave(lists: List<List<T>>): List<T> =
    (0 until (lists.maxOfOrNull { it.size } ?: 0)).flatMap { i -> lists.mapNotNull { it.getOrNull(i) } }

private fun Album.toJson() = JSONObject().put("id", id).put("title", title).put("year", year).put("thumbnail", thumbnail.orEmpty())

private fun albumFromJson(json: JSONObject) =
    Album(json.getString("id"), json.getString("title"), json.getString("year"), json.getString("thumbnail").ifEmpty { null })

private fun JSONArray.objects() = (0 until length()).map { getJSONObject(it) }

private fun songsJson(songs: List<Song>) = JSONArray(songs.map { it.toJson() })

private fun songsFrom(array: JSONArray) = array.objects().map(::songFromJson)

fun HomeFeed.toJson(): JSONObject = JSONObject()
    .put("mixes", JSONArray(mixes.map { JSONObject().put("title", it.title).put("thumbnail", it.thumbnail.orEmpty()).put("songs", songsJson(it.songs)) }))
    .put("discovery", songsJson(discovery))
    .put("albums", JSONArray(albums.map { it.toJson() }))
    .put("playlists", JSONArray(playlists.map { it.toJson() }))
    .put("forYou", songsJson(forYou))
    .put("key", key)
    .put("savedAt", savedAt)

fun homeFromJson(json: JSONObject) = HomeFeed(
    mixes = json.getJSONArray("mixes").objects().map {
        Mix(it.getString("title"), it.getString("thumbnail").ifEmpty { null }, songsFrom(it.getJSONArray("songs")))
    },
    discovery = songsFrom(json.getJSONArray("discovery")),
    albums = json.getJSONArray("albums").objects().map(::albumFromJson),
    playlists = json.getJSONArray("playlists").objects().map(::albumFromJson),
    forYou = songsFrom(json.getJSONArray("forYou")),
    key = json.getString("key"),
    savedAt = json.getLong("savedAt"),
)

/** Las sugerencias se piden una vez y se guardan unas horas: el Inicio abre rápido y no gasta datos. */
object Home {
    private fun file(context: Context) = File(context.filesDir, "inicio.json")

    fun saved(context: Context): HomeFeed? = try {
        file(context).takeIf { it.exists() }?.let { homeFromJson(JSONObject(it.readText())) }
    } catch (e: Exception) {
        Log.w("SY", "Inicio guardado ilegible o de una versión anterior", e)
        null
    }

    fun isFresh(feed: HomeFeed, library: LibraryData) =
        feed.key == library.homeKey() && System.currentTimeMillis() - feed.savedAt < LIFETIME_MS

    fun save(context: Context, feed: HomeFeed) {
        file(context).writeText(feed.toJson().toString())
    }

    /**
     * Etapa 1, como YouTube: junta candidatas de varias fuentes (radios de tus favoritas, tus
     * artistas y artistas parecidos a ellos). Bloquea mientras consulta YouTube.
     */
    suspend fun build(library: LibraryData): HomeFeed = coroutineScope {
        val now = System.currentTimeMillis()
        val artists = library.topArtists(now)
        val seeds = library.forYouSeeds(now)
        if (artists.isEmpty() || seeds.isEmpty()) {
            return@coroutineScope HomeFeed(forYou = Catalog.search(STARTER_QUERY), key = library.homeKey(now), savedAt = now)
        }
        val shelves = artists.map { (name, _) ->
            async { runCatching { YouTubeMusic.artistShelves(name) }.getOrNull() }
        }.awaitAll()
        val related = artists.indices.associate { i ->
            artists[i].first to shelves[i]?.related.orEmpty().map { it.name.lowercase() }.toSet()
        }
        val groups = styleGroups(artists.map { it.first }, related).take(MAX_MIXES)
        val favoriteOf = artists.toMap()

        val radioSeeds = (seeds + groups.mapNotNull { favoriteOf[it.first()] }).distinctBy { it.url }
        val radios = radioSeeds.map { seed ->
            async { seed.url to runCatching { Catalog.radio(seed.url) }.getOrDefault(emptyList()) }
        }.awaitAll().toMap()

        // Artistas que YouTube Music considera parecidos a los tuyos y que aún no escuchas.
        val known = library.tastes.map { mainArtist(it.song.artist).lowercase() }.toSet() + library.hiddenArtists
        val newArtists = shelves.flatMap { it?.related.orEmpty() }
            .filter { it.name.lowercase() !in known }
            .groupBy { it.id }.values.sortedByDescending { it.size }
            .take(NEW_ARTISTS).map { it.first() }
        val newSongs = newArtists.map { async { runCatching { YouTubeMusic.shelvesOf(it).topSongs }.getOrDefault(emptyList()) } }
            .awaitAll().flatten()

        val everything = radios.values.flatten() + newSongs + shelves.flatMap { it?.topSongs.orEmpty() }
        val forYou = library.rank(everything, now, FOR_YOU_SIZE)
        if (forYou.isEmpty()) throw IOException("YouTube no respondió") // no guardar un Inicio vacío

        val mixes = groups.map { group ->
            val members = group.map { name -> shelves[artists.indexOfFirst { it.first == name }] }
            val first = favoriteOf.getValue(group.first())
            val pool = group.mapNotNull { favoriteOf[it] } + radios[first.url].orEmpty() + members.flatMap { it?.topSongs.orEmpty() }
            Mix(
                title = "Mix: " + group.take(3).joinToString(", ") + if (group.size > 3) " y más" else "",
                thumbnail = members.firstOrNull()?.artist?.thumbnail ?: first.thumbnail,
                songs = listOf(first) + library.rank(pool, now, MIX_SIZE).filter { it.url != first.url },
            )
        }
        val main = shelves.take(SHELF_ARTISTS)
        HomeFeed(
            mixes = mixes,
            discovery = library.discovery(newSongs + radios.values.flatten(), now),
            albums = interleave(main.map { shelf ->
                shelf?.albums.orEmpty().take(ALBUMS_PER_ARTIST).map { it.copy(year = "${shelf!!.artist.name} · ${it.year}") }
            }),
            playlists = interleave(main.map { it?.playlists.orEmpty().take(PLAYLISTS_PER_ARTIST) }).distinctBy { it.id },
            forYou = forYou,
            key = library.homeKey(now),
            savedAt = now,
        )
    }
}
