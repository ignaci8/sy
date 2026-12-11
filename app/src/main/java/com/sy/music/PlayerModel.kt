package com.sy.music

import android.app.Application
import android.content.ComponentName
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val POSITION_REFRESH_MS = 500L
private const val PREF_SHUFFLE = "aleatorio_activo"
private const val MAX_PLAYLIST_RESULTS = 10
private const val MAX_ARTIST_RESULTS = 6
private val LINK = Regex("""https?://\S+""")

class PlayerModel(app: Application) : AndroidViewModel(app) {
    var results by mutableStateOf(emptyList<Song>())
        private set
    var home by mutableStateOf(HomeFeed())
        private set
    var homeLoading by mutableStateOf(true)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var searching by mutableStateOf(false)
        private set

    var current by mutableStateOf<MediaItem?>(null)
        private set
    /** Lo que sonará después, en el orden real (también con aleatorio), con su posición en la cola. */
    var upcoming by mutableStateOf(emptyList<Pair<Int, MediaItem>>())
        private set
    private val prefs = app.getSharedPreferences("sy", android.content.Context.MODE_PRIVATE)
    var shuffle by mutableStateOf(prefs.getBoolean(PREF_SHUFFLE, false))
        private set
    /** El orden de antes de revolver, para volver a él al apagar el aleatorio. */
    private var originalOrder = emptyList<String>()
    var artistResults by mutableStateOf(emptyList<ArtistRef>())
        private set
    var playlistResults by mutableStateOf(emptyList<Album>())
        private set
    var artist by mutableStateOf<ArtistPage?>(null)
        private set
    var album by mutableStateOf<AlbumPage?>(null)
        private set
    var detailLoading by mutableStateOf(false)
        private set
    /** Las del artista abierto, de la más nueva a la más antigua. */
    var recent by mutableStateOf<List<Song>?>(null)
        private set
    /** Canciones de otros donde participa; vacía si YouTube no encontró ninguna. */
    var guests by mutableStateOf(emptyList<Song>())
        private set
    var recentLoading by mutableStateOf(false)
        private set
    private var recentFor: String? = null
    var collapseRequests by mutableIntStateOf(0)
        private set
    val detailOpen get() = artist != null || album != null || detailLoading
    var isPlaying by mutableStateOf(false)
        private set
    var buffering by mutableStateOf(false)
        private set
    var positionMs by mutableLongStateOf(0L)
        private set
    var durationMs by mutableLongStateOf(0L)
        private set

    var lyrics by mutableStateOf<List<LyricLine>?>(null)
        private set
    var lyricsMessage by mutableStateOf<String?>(null)
        private set

    var update by mutableStateOf<AppUpdate?>(null)
        private set
    var updating by mutableStateOf(false)
        private set

    private var lyricsFor: String? = null
    private val queuedByHand = mutableSetOf<String>()
    private var lastQuery = ""
    private var controller: MediaController? = null
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private val waiting = mutableListOf<(MediaController) -> Unit>()

    init {
        connect()
        loadHome()
        viewModelScope.launch {
            update = try {
                withContext(Dispatchers.IO) { Updater.check() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null // sin internet o sin GitHub: se revisa al abrir de nuevo
            }
        }
    }

    /**
     * La pantalla habla con el reproductor de fondo. Si Android lo cerró tras una pausa larga,
     * la conexión se pierde: se vuelve a armar con la siguiente orden, sin cerrar la app.
     */
    private fun connect() {
        if (controllerFuture != null) return
        val app = getApplication<Application>()
        val future = MediaController.Builder(app, SessionToken(app, ComponentName(app, PlaybackService::class.java)))
            .setListener(object : MediaController.Listener {
                override fun onDisconnected(controller: MediaController) {
                    if (this@PlayerModel.controller === controller) this@PlayerModel.controller = null
                    controllerFuture = null
                }
            })
            .buildAsync()
        controllerFuture = future
        future.addListener(
            {
                val connected = try {
                    future.get()
                } catch (e: Exception) {
                    controllerFuture = null
                    waiting.clear()
                    toast("No se pudo conectar con el reproductor")
                    return@addListener
                }
                controller = connected.apply {
                    addListener(object : Player.Listener {
                        override fun onEvents(player: Player, events: Player.Events) = sync(player)

                        override fun onPlayerError(e: PlaybackException) {
                            error = "No se pudo reproducir (${e.errorCodeName})"
                        }
                    })
                    sync(this)
                }
                waiting.toList().forEach { it(connected) }
                waiting.clear()
            },
            ContextCompat.getMainExecutor(app),
        )
    }

    /** Toda orden al reproductor pasa por aquí, para reconectar si hace falta. */
    private fun withPlayer(action: (MediaController) -> Unit) {
        val current = controller
        if (current != null && current.isConnected) {
            action(current)
        } else {
            waiting += action
            connect()
        }
    }

    fun installUpdate() {
        val available = update ?: return
        updating = true
        viewModelScope.launch {
            try {
                val apk = withContext(Dispatchers.IO) { Updater.download(getApplication(), available) }
                Updater.install(getApplication(), apk)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast("No se pudo descargar la actualización")
            } finally {
                updating = false
            }
        }
    }

    /** Solo corre mientras la pantalla de la app está visible. */
    suspend fun trackPosition() {
        while (true) {
            if (controller == null) connect() // al volver a la app, que muestre lo que de verdad suena
            controller?.let {
                positionMs = it.currentPosition
                durationMs = it.duration.coerceAtLeast(0)
            }
            delay(POSITION_REFRESH_MS)
        }
    }

    private fun sync(player: Player) {
        current = player.currentMediaItem
        // La fila ya está en el orden en que sonará, también con aleatorio.
        upcoming = (player.currentMediaItemIndex + 1 until player.mediaItemCount).map { it to player.getMediaItemAt(it) }
        isPlaying = player.isPlaying
        buffering = player.playbackState == Player.STATE_BUFFERING
    }

    /** Muestra al tiro lo guardado y solo vuelve a preguntar a YouTube si ya está viejo. */
    fun loadHome() {
        homeLoading = true
        viewModelScope.launch {
            val library = Library.data.value
            val saved = withContext(Dispatchers.IO) { Home.saved(getApplication()) }
            if (saved != null) home = saved
            if (saved == null || !Home.isFresh(saved, library)) {
                try {
                    home = withContext(Dispatchers.IO) {
                        Home.build(library).also { Home.save(getApplication(), it) }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Sin conexión: lo guardado de antes, o al menos tus descargas.
                    if (saved == null) home = HomeFeed(forYou = Storage.readySongs)
                }
            }
            homeLoading = false
        }
    }

    fun openPlaylist(playlist: Playlist) = loadDetail {
        album = AlbumPage(
            playlist.name,
            "${playlist.songs.size} canciones",
            playlist.songs.firstNotNullOfOrNull { it.thumbnail },
            playlist.songs,
            saveable = false,
        )
    }

    /** Copia la playlist o álbum abierto a tu biblioteca, donde puedes agregarle y quitarle canciones. */
    fun saveOpenedAsPlaylist() {
        val opened = album ?: return
        if (Library.data.value.playlists.any { it.name == opened.title && it.songs.size == opened.songs.size }) {
            return toast("Ya está en tu biblioteca")
        }
        Library.createPlaylist(opened.title, opened.songs)
        toast("Guardada en tu biblioteca: ${opened.title}")
    }

    fun search(query: String) {
        if (query.isBlank()) return
        lastQuery = query
        searching = true
        error = null
        viewModelScope.launch {
            try {
                val found = withContext(Dispatchers.IO) { Catalog.search(query) }
                if (query == lastQuery) results = found
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = "Error de YouTube o sin conexión: ${e.message}"
            } finally {
                if (query == lastQuery) searching = false
            }
        }
        viewModelScope.launch {
            val found = try {
                withContext(Dispatchers.IO) { YouTubeMusic.searchArtists(query).take(MAX_ARTIST_RESULTS) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                emptyList()
            }
            if (query == lastQuery) artistResults = found
        }
        viewModelScope.launch {
            val found = withContext(Dispatchers.IO) {
                runCatching { YouTubeMusic.searchPlaylists(query).take(MAX_PLAYLIST_RESULTS) }.getOrDefault(emptyList())
            }
            if (query == lastQuery) playlistResults = found
        }
    }

    private fun loadDetail(block: suspend () -> Unit) {
        collapseRequests++
        detailLoading = true
        viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast("No se pudo abrir")
            } finally {
                detailLoading = false
            }
        }
    }

    fun openArtist(id: String) = loadDetail {
        album = null
        artist = withContext(Dispatchers.IO) { YouTubeMusic.artist(id) }
        loadGuests()
    }

    fun openArtistByName(name: String) = loadDetail {
        album = null
        artist = withContext(Dispatchers.IO) { YouTubeMusic.artistFromName(name) }
        if (artist == null) toast("No encontré ese artista") else loadGuests()
    }

    /** Se busca al abrir el artista para saber si mostrar "Como invitado". */
    private fun loadGuests() {
        val page = artist ?: return
        guests = emptyList()
        viewModelScope.launch {
            val found = withContext(Dispatchers.IO) {
                runCatching { YouTubeMusic.guestSongs(page) }
                    .getOrDefault(emptyList())
            }
            if (artist?.id == page.id) guests = found
        }
    }

    /** "Más recientes" pide varios álbumes: solo se carga si lo eligen. */
    fun loadRecent() {
        val page = artist ?: return
        if (recentFor == page.id) return
        recentFor = page.id
        recent = null
        recentLoading = true
        viewModelScope.launch {
            try {
                val found = withContext(Dispatchers.IO) { YouTubeMusic.recentSongs(page) }
                if (recentFor == page.id) recent = found
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                recentFor = null
                toast("No se pudieron cargar las recientes")
            } finally {
                recentLoading = false
            }
        }
    }

    fun openAlbum(id: String) = loadDetail {
        album = withContext(Dispatchers.IO) { YouTubeMusic.album(id) }
    }

    /** Del álbum vuelve al artista, y del artista a la pestaña. */
    fun closeDetail() {
        if (album != null) album = null else artist = null
    }

    fun closeDetails() {
        album = null
        artist = null
    }

    /**
     * Aleatorio de verdad: revuelve las canciones que vienen, así "A continuación" es lo que sonará
     * y la radio solo entra al terminar. Al apagarlo, vuelven a su orden original.
     */
    fun toggleShuffle() = withPlayer { player ->
        shuffle = !shuffle
        prefs.edit().putBoolean(PREF_SHUFFLE, shuffle).apply()
        val start = player.currentMediaItemIndex + 1
        if (start >= player.mediaItemCount) return@withPlayer
        val coming = (start until player.mediaItemCount).map { player.getMediaItemAt(it) }
        val reordered = if (shuffle) {
            originalOrder = coming.map { it.mediaId }
            coming.shuffled()
        } else {
            val position = originalOrder.withIndex().associate { it.value to it.index }
            coming.sortedBy { position[it.mediaId] ?: Int.MAX_VALUE } // lo nuevo queda al final
        }
        player.removeMediaItems(start, player.mediaItemCount)
        player.addMediaItems(reordered)
    }

    /** Entra justo después de lo ya puesto en la fila a mano, antes de la radio. */
    fun addToQueue(song: Song) = withPlayer { player ->
        if (player.mediaItemCount == 0) return@withPlayer play(song)
        if (player.currentMediaItem?.mediaId == song.url) return@withPlayer toast("Ya está sonando")
        val existing = (0 until player.mediaItemCount).firstOrNull { player.getMediaItemAt(it).mediaId == song.url }
        // El gesto puede avisar dos veces; una canción nunca va repetida en la cola.
        if (existing != null && existing > player.currentMediaItemIndex && song.url in queuedByHand) return@withPlayer
        existing?.let { player.removeMediaItem(it) }
        var position = player.currentMediaItemIndex + 1
        while (position < player.mediaItemCount && player.getMediaItemAt(position).mediaId in queuedByHand) position++
        player.addMediaItem(position, song.toMediaItem())
        queuedByHand += song.url
        toast("Agregada a la fila")
    }

    fun downloadAll(songs: List<Song>) {
        val known = Storage.saved.value
            .filter { it.status != DownloadStatus.FAILED }
            .map { it.song.url }
            .toSet()
        val missing = songs.filter { it.url !in known }
        missing.forEach { download(it) }
        toast(if (missing.isEmpty()) "Ya están todas descargadas" else "Descargando ${missing.size} canciones")
    }

    fun play(song: Song) {
        error = null
        queuedByHand.clear()
        withPlayer {
            it.setMediaItem(song.toMediaItem())
            it.prepare()
            it.play()
        }
    }

    fun playAll(songs: List<Song>, startIndex: Int) {
        error = null
        queuedByHand.clear()
        // Con aleatorio: parte la que tocaste y el resto revuelto, como en Spotify.
        val ordered = if (shuffle) {
            originalOrder = songs.map { it.url }
            listOf(songs[startIndex]) + (songs - songs[startIndex]).shuffled()
        } else {
            songs
        }
        val first = if (shuffle) 0 else startIndex
        withPlayer { player ->
            player.setMediaItems(ordered.map { it.toMediaItem() }, first, 0)
            player.prepare()
            player.play()
        }
    }

    /** Un enlace de canción se reproduce; uno de playlist se guarda en la biblioteca. */
    fun handleLink(text: String) {
        val link = LINK.find(text)?.value
        if (link == null) {
            toast("No encontré un enlace")
            return
        }
        viewModelScope.launch {
            try {
                if (Spotify.isLink(link)) {
                    toast("Importando desde Spotify…")
                    val (name, tracks) = withContext(Dispatchers.IO) { Spotify.tracks(link) }
                    val songs = Spotify.matchOnYouTube(tracks)
                    if (songs.isEmpty()) throw IllegalStateException("Sin coincidencias")
                    Library.createPlaylist(name, songs)
                    toast("Playlist importada: $name (${songs.size} de ${tracks.size})")
                } else if (YouTube.isPlaylistLink(link)) {
                    val (name, songs) = withContext(Dispatchers.IO) { YouTube.playlistFromLink(link) }
                    Library.createPlaylist(name, songs)
                    toast("Playlist importada: $name (${songs.size})")
                } else {
                    play(withContext(Dispatchers.IO) { YouTube.songFromLink(link) })
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast("No se pudo abrir el enlace")
            }
        }
    }

    fun loadLyrics(item: MediaItem) {
        if (lyricsFor == item.mediaId) return
        lyricsFor = item.mediaId
        lyrics = null
        lyricsMessage = "Buscando letra…"
        viewModelScope.launch {
            val (found, message) = try {
                val result = withContext(Dispatchers.IO) { Extras.lyrics(item.toSong()) }
                result to if (result.isNullOrEmpty()) "Sin letra disponible" else null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null to "No se pudo cargar la letra"
            }
            if (lyricsFor == item.mediaId) {
                lyrics = found
                lyricsMessage = message
            }
        }
    }

    private fun toast(message: String) =
        Toast.makeText(getApplication(), message, Toast.LENGTH_SHORT).show()

    fun download(song: Song) = Storage.download(getApplication(), song)

    fun removeDownload(song: Song) = Storage.remove(getApplication(), song)

    fun toggleFavorite(song: Song) = Library.toggleFavorite(getApplication(), song)

    fun hideSong(song: Song) {
        Library.hideSong(song)
        toast("No volverá a sugerirse")
    }

    fun hideArtist(name: String) {
        Library.hideArtist(name)
        toast("No se recomendará más a ${mainArtist(name)}")
    }

    fun togglePlay() = withPlayer {
        if (it.isPlaying) {
            it.pause()
        } else {
            // Tras un error el reproductor queda detenido: hay que prepararlo de nuevo para que suene.
            if (it.playbackState == Player.STATE_IDLE) it.prepare()
            it.play()
        }
    }

    fun next() = withPlayer { it.seekToNextMediaItem() }

    fun previous() = withPlayer { it.seekToPrevious() }

    fun seekTo(ms: Long) = withPlayer { it.seekTo(ms) }

    fun jumpTo(queueIndex: Int) = withPlayer { it.seekTo(queueIndex, 0) }

    override fun onCleared() {
        controllerFuture?.let { MediaController.releaseFuture(it) }
    }
}
