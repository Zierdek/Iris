package dev.daniil.iris

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dev.daniil.iris.core.NasClient
import dev.daniil.iris.core.NasRefusedException
import dev.daniil.iris.core.Upload
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.IOException
import java.util.concurrent.TimeUnit

data class UploadState(
    val waiting: Int = 0,
    val current: String? = null,
    val done: Long = 0,
    val total: Long = 0,
    val problem: String? = null,
)

/**
 * Sends everything Iris has saved and the NAS does not have yet.
 *
 * WorkManager runs this for us, also when the app is closed or the phone has restarted. If the
 * NAS cannot be reached it tries again later, waiting a bit longer each time. Android may stop
 * a worker after ten minutes, which is fine: the next run carries on in the middle of the file.
 */
class UploadWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {

    override suspend fun doWork(): Result {
        val settings = NasSettings(applicationContext)
        if (!settings.isSet) return Result.success()
        val nas = NasClient(settings.address, settings.token)
        val refused = mutableMapOf<String, String>()

        try {
            while (true) {
                // Look again after every file, so photos you save meanwhile come along.
                val waiting = waiting(applicationContext, settings).filter { it.key !in refused }
                val file = waiting.firstOrNull() ?: break
                _state.value = UploadState(waiting.size, file.name, total = file.size)
                try {
                    nas.upload(Upload(file.camera, file.name, file.size) { file.open(applicationContext) }) { done ->
                        _state.update { it.copy(done = done) }
                    }
                    settings.markUploaded(file.key)
                } catch (e: NasRefusedException) {
                    if (e.code == 401) throw e // wrong token: the other files would fail as well
                    refused[file.key] = "${file.name}: ${e.message}"
                }
            }
            _state.value = UploadState(waiting = refused.size, problem = refused.values.firstOrNull())
            return Result.success()
        } catch (e: CancellationException) {
            _state.update { it.copy(current = null) }
            throw e
        } catch (e: NasRefusedException) {
            _state.value = UploadState(waiting(applicationContext, settings).size, problem = e.message)
            return Result.failure()
        } catch (e: IOException) {
            _state.value = UploadState(
                waiting(applicationContext, settings).size,
                problem = "The NAS is out of reach, trying again later. Is Tailscale on? (${e.message})",
            )
            return Result.retry()
        }
    }

    companion object {
        private val _state = MutableStateFlow(UploadState())
        val state: StateFlow<UploadState> = _state.asStateFlow()

        suspend fun waiting(context: Context, settings: NasSettings): List<SavedFile> {
            val uploaded = settings.uploaded
            return PhotoStore.everything(context).filter { it.key !in uploaded }
        }

        suspend fun refresh(context: Context) {
            val count = waiting(context, NasSettings(context)).size
            _state.update { if (it.current == null) it.copy(waiting = count) else it }
        }

        /** Safe to call often. A running upload is left alone, it finds new files by itself. */
        fun start(context: Context) {
            val settings = NasSettings(context)
            if (!settings.isSet || _state.value.current != null) return
            val network = if (settings.useMobileData) NetworkType.CONNECTED else NetworkType.UNMETERED
            val request = OneTimeWorkRequestBuilder<UploadWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(network).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            // REPLACE: a waiting retry is thrown away, so this one starts right now.
            WorkManager.getInstance(context).enqueueUniqueWork("nas-upload", ExistingWorkPolicy.REPLACE, request)
        }
    }
}
