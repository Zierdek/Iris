package dev.daniil.iris

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** A finished file that Iris put on the phone. */
class SavedFile(val camera: String, val name: String, val size: Long, private val uri: Uri) {
    val key = "$camera/$name/$size"

    fun open(context: Context): InputStream =
        context.contentResolver.openInputStream(uri) ?: throw IOException("Cannot read $name")
}

/**
 * Puts files into DCIM/Iris/<camera>, where every gallery app finds them.
 *
 * MediaStore is Android's database of photos. Going through it means we need no storage
 * permission at all, because an app may always add its own pictures.
 */
class PhotoStore(context: Context, cameraModel: String) {
    private val resolver = context.contentResolver
    // One folder per camera: both number their files P1000001 and up, so names can clash.
    private val folder = "DCIM/Iris/$cameraModel/"
    private val images: Uri = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    private val videos: Uri = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

    suspend fun savedNames(): Set<String> = withContext(Dispatchers.IO) {
        val names = mutableSetOf<String>()
        for (collection in listOf(images, videos)) {
            resolver.query(
                collection,
                arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
                "${MediaStore.MediaColumns.RELATIVE_PATH} = ?",
                arrayOf(folder),
                null,
            )?.use { rows -> while (rows.moveToNext()) names += rows.getString(0) }
        }
        names
    }

    /** Creates the file, lets [write] fill it, and removes it again if anything goes wrong. */
    suspend fun save(name: String, write: suspend (OutputStream) -> Unit) = withContext(Dispatchers.IO) {
        val (collection, type) = when (name.substringAfterLast('.')) {
            "RW2" -> images to "image/x-panasonic-rw2"
            "MP4" -> videos to "video/mp4"
            "MTS" -> videos to "video/mp2ts"
            else -> images to "image/jpeg"
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, type)
            put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
            // "Pending" hides the file from other apps, so nobody ever sees half a photo.
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val file = resolver.insert(collection, values) ?: throw IOException("Android refused to create $name")
        try {
            val out = resolver.openOutputStream(file) ?: throw IOException("Cannot write $name")
            out.use { write(it) }
            resolver.update(file, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Throwable) { // Throwable, so that Cancel cleans up as well
            resolver.delete(file, null, null)
            throw e
        }
    }

    companion object {
        /** Everything Iris saved, from every camera, oldest first. Unfinished files are left out. */
        suspend fun everything(context: Context): List<SavedFile> = withContext(Dispatchers.IO) {
            val found = mutableListOf<SavedFile>()
            val collections = listOf(
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            )
            for (collection in collections) {
                context.contentResolver.query(
                    collection,
                    arrayOf(
                        MediaStore.MediaColumns._ID,
                        MediaStore.MediaColumns.DISPLAY_NAME,
                        MediaStore.MediaColumns.RELATIVE_PATH,
                        MediaStore.MediaColumns.SIZE,
                    ),
                    "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? AND ${MediaStore.MediaColumns.IS_PENDING} = 0",
                    arrayOf("DCIM/Iris/%"),
                    MediaStore.MediaColumns._ID,
                )?.use { rows ->
                    while (rows.moveToNext()) {
                        val camera = rows.getString(2).trim('/').substringAfterLast('/')
                        val uri = ContentUris.withAppendedId(collection, rows.getLong(0))
                        found += SavedFile(camera, rows.getString(1), rows.getLong(3), uri)
                    }
                }
            }
            found
        }
    }
}
