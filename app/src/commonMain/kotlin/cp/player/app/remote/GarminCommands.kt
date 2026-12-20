package cp.player.app.remote

import cp.player.app.AppModel
import cp.player.core.BackendResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Local commands. The transport must check user opt-in and paired device before dispatch. */
internal class GarminCommands {
    private val lock = Mutex()
    private var owner = ""
    private var playlistIds = emptyMap<String, String>()
    private var generation = 0L

    suspend fun handle(cmd: String, page: Int = 0, key: String = ""): Map<String, Any> = lock.withLock {
        val source = AppModel.activeProviderId()
        val account = AppModel.accountGeneration.value
        val epoch = AppModel.sourceGeneration.value
        fun current() = source == AppModel.activeProviderId() && account == AppModel.accountGeneration.value && epoch == AppModel.sourceGeneration.value
        fun error(reason: String): Map<String, Any> = mapOf("error" to reason)
        val identity = "$source:$epoch:$account"
        val player = AppModel.playback
        try {
            when (cmd) {
                "toggle" -> player.togglePlayPause()
                "shuffle" -> player.toggleShuffle()
                "volumeUp" -> player.setVolume((player.currentVolume + 0.1f).coerceIn(0f, 1f))
                "volumeDown" -> player.setVolume((player.currentVolume - 0.1f).coerceIn(0f, 1f))
                "repeat" -> {
                    val modes = cp.player.core.playback.RepeatMode.entries
                    player.setRepeatMode(modes[(player.state.value.repeatMode.ordinal + 1) % modes.size])
                }
                "prev" -> player.skipPrevious()
                "next" -> player.skipNext()
                "state" -> Unit
                "lists" -> {
                    if (page !in 0..9999) return@withLock error("page")
                    val result = AppModel.musicRepository.getCurrentUserPlaylists()
                    if (result !is BackendResult.Success || !current()) return@withLock error("unavailable")
                    val lists = result.data.filter { it.resourceId.isNotBlank() }.distinctBy { it.resourceId }
                    val slice = lists.drop(page * 6).take(6)
                    val keys = slice.indices.map { "${generation + 1}:$it" }
                    generation++
                    owner = identity
                    playlistIds = keys.zip(slice.map { it.resourceId }).toMap()
                    return@withLock mapOf("keys" to keys, "names" to slice.map { it.name.take(24) }, "more" to (lists.size > page * 6 + 6))
                }
                "playList" -> {
                    if (identity != owner) return@withLock error("refresh")
                    val id = playlistIds[key] ?: return@withLock error("refresh")
                    val result = AppModel.musicRepository.getPlaylistDetail(id)
                    if (result !is BackendResult.Success || !current()) return@withLock error("unavailable")
                    val ids = result.data.tracks.filter { it.id.isNotBlank() }.map { AppModel.toMediaId(it.id, source) }
                    if (ids.isEmpty()) return@withLock error("empty")
                    player.playQueue(ids, startIndex = 0, sourceId = id)
                }
                else -> return@withLock error("unknown")
            }
            if (cmd != "state") kotlinx.coroutines.delay(550)
            val snapshot = player.state.value
            mapOf("playing" to snapshot.isPlaying, "artist" to snapshot.currentTrack?.artist.orEmpty().take(24), "title" to snapshot.currentTrack?.name.orEmpty().take(40))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            error("unavailable")
        }
    }
}
