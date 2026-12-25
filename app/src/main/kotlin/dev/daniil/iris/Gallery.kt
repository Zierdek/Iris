package dev.daniil.iris

import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import dev.daniil.iris.core.CameraFiles
import dev.daniil.iris.core.CameraPhoto
import dev.daniil.iris.core.CameraRefusedException
import dev.daniil.iris.core.GeoTrack
import dev.daniil.iris.core.HttpException
import dev.daniil.iris.core.TrackPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.TimeZone

enum class Version { JPEG, RAW }

data class Transfer(
    val fileName: String,
    val number: Int,
    val count: Int,
    val done: Long = 0,
    val total: Long = 0,
    /** Null until there is enough to go by. */
    val secondsLeft: Int? = null,
) {
    /** How far this file is, from 0 to 1. */
    val fraction get() = if (total > 0) done.toFloat() / total else 0f
}

/** The steps of "Save new". */
sealed interface SaveNew {
    /** Iris does not know this camera yet, or found nothing: how far back should it look? */
    data class Ask(val total: Int, val firstTime: Boolean) : SaveNew
    data class Looking(val found: Int, val total: Int) : SaveNew
    data class Ready(val photos: List<CameraPhoto>) : SaveNew {
        val videos = photos.count { it.isVideo }
        val stills = photos.size - videos
        // Measured on a GX800: 1.8 MB/s, so 4 seconds for a JPEG and 11 for a RAW.
        fun seconds(versions: Set<Version>) = versions.fold(0) { sum, it -> sum + stills * if (it == Version.RAW) 11 else 4 }
    }
}

data class GalleryState(
    val photos: List<CameraPhoto> = emptyList(),
    /** Null until the camera has told us. */
    val total: Int? = null,
    val loading: Boolean = false,
    val selected: Set<String> = emptySet(),
    /** File names that are already on the phone. */
    val saved: Set<String> = emptySet(),
    val transfer: Transfer? = null,
    val message: String? = null,
    val saveNew: SaveNew? = null,
    /** The camera is writing GPS positions into its photos. */
    val writingLocations: Boolean = false,
) {
    val selectedPhotos get() = photos.filter { it.id in selected }
}

/** Photos of one connected camera. Lives in the session's [scope], so it ends with the connection. */
class Gallery(
    private val scope: CoroutineScope,
    private val files: CameraFiles,
    private val store: PhotoStore,
    private val seen: SeenShots,
    private val keepAlive: KeepAlive,
    /** Ends live view, because the camera cannot shoot and show photos at the same time. */
    private val stopShooting: suspend () -> Unit,
    /** Called after new files were saved. */
    private val onSaved: () -> Unit,
) {
    private val _state = MutableStateFlow(GalleryState())
    val state: StateFlow<GalleryState> = _state.asStateFlow()

    private val thumbnails = LruCache<String, ImageBitmap>(300)
    private var transferJob: Job? = null
    private var lookingJob: Job? = null
    private var onScreen = false

    /** Saving goes on after you leave the photos, and shooting has to wait for it. */
    val isBusy get() = _state.value.transfer != null || _state.value.writingLocations

    /** Call when the photos come on screen. The second time it only fetches what is new. */
    fun open() {
        onScreen = true
        val now = _state.value
        if (now.total == null) return loadMore()
        if (now.loading || now.transfer != null) return
        _state.update { it.copy(loading = true, message = null) }
        scope.launch {
            try {
                stopShooting()
                val total = files.page(0, 1).total
                if (total < now.total) {
                    // Something was deleted on the camera, so every position has shifted. Start over.
                    _state.update { GalleryState(saved = it.saved, loading = true) }
                } else {
                    // New shots are added at the end of the camera's list, which is the top of ours.
                    for (start in now.total until total step CameraFiles.MAX_PAGE) {
                        val page = files.page(start, minOf(CameraFiles.MAX_PAGE, total - start)).photos
                        _state.update { it.copy(photos = page.reversed() + it.photos, total = start + page.size) }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(message = explain(e)) }
            } finally {
                _state.update { it.copy(loading = false) }
            }
            if (_state.value.total == null && _state.value.message == null) loadMore()
        }
    }

    fun loadMore() {
        val now = _state.value
        if (now.loading || (now.total != null && now.photos.size >= now.total)) return
        _state.update { it.copy(loading = true, message = null) }
        scope.launch {
            try {
                stopShooting()
                if (now.total == null) _state.update { it.copy(saved = store.savedNames()) }
                val total = now.total ?: files.page(0, 1).total
                // The camera counts from the oldest shot. We want the newest first,
                // so we read the list from its end, one page at a time.
                val end = total - now.photos.size
                val start = maxOf(end - CameraFiles.MAX_PAGE, 0)
                val page = if (end > start) files.page(start, end - start).photos.reversed() else emptyList()
                _state.update { it.copy(total = total, photos = it.photos + page) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(message = explain(e)) }
            } finally {
                _state.update { it.copy(loading = false) }
            }
        }
    }

    fun toggle(photo: CameraPhoto) = _state.update {
        it.copy(selected = if (photo.id in it.selected) it.selected - photo.id else it.selected + photo.id)
    }

    fun clearSelection() = _state.update { it.copy(selected = emptySet()) }

    fun saveSelected(versions: Set<Version>) = save(_state.value.selectedPhotos, versions, rawOnly = true) {
        _state.update { it.copy(selected = emptySet()) }
    }

    /** Starts "Save new": looks for shots made since the last time. */
    fun lookForNew() {
        val total = _state.value.total ?: return
        val last = seen.last
        if (last == null) _state.update { it.copy(saveNew = SaveNew.Ask(total, firstTime = true)) }
        else look(after = last, limit = null)
    }

    /** [limit] null means the whole card. */
    fun lookBack(limit: Int?) = look(after = null, limit = limit)

    private fun look(after: String?, limit: Int?) {
        lookingJob?.cancel()
        lookingJob = scope.launch {
            _state.update { it.copy(saveNew = SaveNew.Looking(0, limit ?: it.total ?: 0), message = null) }
            try {
                val found = files.newest(after, limit) { count, total ->
                    _state.update { it.copy(saveNew = SaveNew.Looking(count, limit ?: total)) }
                }
                _state.update {
                    it.copy(saveNew = if (found.isEmpty()) SaveNew.Ask(it.total ?: 0, firstTime = false) else SaveNew.Ready(found))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(saveNew = null, message = explain(e)) }
            }
        }
    }

    fun closeSaveNew() {
        lookingJob?.cancel()
        _state.update { it.copy(saveNew = null) }
    }

    /** From now on, everything that is on the card counts as old. */
    fun markAllAsSeen() {
        _state.value.photos.firstOrNull()?.let { seen.last = it.id }
        closeSaveNew()
    }

    fun saveNew(versions: Set<Version>) {
        val found = (_state.value.saveNew as? SaveNew.Ready)?.photos ?: return
        _state.update { it.copy(saveNew = null) }
        save(found, versions, rawOnly = false) {
            // Only now, so after an interruption "Save new" finds the rest again.
            seen.last = found.first().id
        }
    }

    /**
     * Saves one file after the other. With [rawOnly] a photo without a RAW file is left out when
     * you ask for RAW. Otherwise its JPEG is saved, so that no shot is forgotten.
     */
    private fun save(photos: List<CameraPhoto>, versions: Set<Version>, rawOnly: Boolean, onAllSaved: () -> Unit) {
        if (transferJob?.isActive == true) return
        val saved = _state.value.saved
        val wanted = photos.flatMap { photo ->
            val raw = photo.rawUrl?.takeIf { Version.RAW in versions }
            val jpeg = photo.jpegUrl?.takeIf { Version.JPEG in versions || (raw == null && !rawOnly) }
            // There is only one version of a video, so always that one.
            listOfNotNull(photo.videoUrl, jpeg, raw).map { url -> photo.fileName(url) to url }
        }.filter { (name, _) -> name !in saved }
        if (wanted.isEmpty()) {
            onAllSaved()
            _state.update { it.copy(message = "All of these are on the phone already.") }
            return
        }

        keepAlive.begin(SAVING, Work("Saving from the camera", "${wanted.size} files", percent = 0, stop = ::cancelSaving))
        transferJob = scope.launch {
            val failed = mutableListOf<String>()
            try {
                wanted.forEachIndexed { index, (name, url) ->
                    val transfer = Transfer(name, index + 1, wanted.size)
                    _state.update { it.copy(transfer = transfer, message = null) }
                    try {
                        saveOne(name, url, transfer)
                        _state.update { it.copy(saved = it.saved + name) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        failed += "$name: ${explain(e)}"
                    }
                }
                if (failed.isEmpty()) onAllSaved()
                _state.update {
                    it.copy(message = if (failed.isEmpty()) "Saved ${wanted.size} files." else failed.joinToString("\n"))
                }
            } finally {
                onSaved()
                keepAlive.end(SAVING)
                _state.update { it.copy(transfer = null) }
                if (!onScreen) close()
            }
        }
    }

    private suspend fun saveOne(name: String, url: String, transfer: Transfer) {
        val started = System.nanoTime()
        store.save(name) { out ->
            files.download(url, out) { done, total ->
                val seconds = (System.nanoTime() - started) / 1e9
                val left = if (seconds > 2) ((total - done) / (done / seconds)).toInt() else null
                _state.update { it.copy(transfer = transfer.copy(done = done, total = total, secondsLeft = left)) }
                val part = if (total > 0) done.toFloat() / total else 0f
                keepAlive.update(
                    SAVING, "$name, ${transfer.number} of ${transfer.count}",
                    percent = (100 * (transfer.number - 1 + part) / transfer.count).toInt(),
                )
            }
        }
    }

    /** Has the camera write [points] into the photos on its card. This changes those files. */
    fun writeLocations(points: List<TrackPoint>) {
        if (isBusy || points.isEmpty()) return
        _state.update { it.copy(writingLocations = true, message = "Sending the track to the camera") }
        keepAlive.begin(LOCATIONS, Work("Writing GPS positions", "The camera is working", stop = ::cancelLocations))
        locationsJob = scope.launch {
            try {
                stopShooting()
                val clock = GeoTrack.clock(System.currentTimeMillis(), TimeZone.getDefault().rawOffset)
                files.writeLocations(GeoTrack.encode(points), clock) { percent ->
                    _state.update { it.copy(message = "The camera is writing positions" + percent?.let { p -> ", $p%" }.orEmpty()) }
                    keepAlive.update(LOCATIONS, "The camera is working", percent)
                }
                _state.update { it.copy(message = "Done. JPEGs you save from now on have their position in them.") }
            } catch (e: CancellationException) {
                _state.update { it.copy(message = "Stopped. Some photos may have their position already.") }
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(message = explain(e)) }
            } finally {
                keepAlive.end(LOCATIONS)
                _state.update { it.copy(writingLocations = false) }
                if (!onScreen) close()
            }
        }
    }

    private var locationsJob: Job? = null

    fun cancelLocations() {
        locationsJob?.cancel()
    }

    fun cancelSaving() {
        transferJob?.cancel()
    }

    suspend fun thumbnail(url: String): ImageBitmap? {
        thumbnails.get(url)?.let { return it }
        return try {
            val bytes = files.small(url)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()?.also { thumbnails.put(url, it) }
        } catch (e: CancellationException) {
            throw e // scrolled out of sight
        } catch (e: Exception) {
            null
        }
    }

    private fun explain(e: Exception): String = when {
        e is HttpException && e.code == 500 -> "The camera gave no photo list. That can mean the card is empty."
        e is CameraRefusedException -> "The camera is busy or not in playback (${e.code}). Try again."
        else -> e.message ?: e.javaClass.simpleName
    }

    /** You left the photos. Gives the camera its own screen back, unless it is still busy for us. */
    fun close() {
        onScreen = false
        if (isBusy) return
        scope.launch {
            try {
                files.closePlayback()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The camera is gone or busy. Nothing left to tidy up.
            }
        }
    }

    companion object {
        const val SAVING = "saving"
        const val LOCATIONS = "locations"
    }
}
