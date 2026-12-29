package reader.androidapp

import android.content.Context
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.util.UUID

class ExportWorker(context: Context, parameters: WorkerParameters) : Worker(context, parameters) {
    override fun doWork(): Result {
        val id = inputData.getString(EXPORT_ID)?.takeIf {
            runCatching { UUID.fromString(it).toString() == it }.getOrDefault(false)
        } ?: return Result.failure()
        return try {
            LocalLibrary(applicationContext).use { it.deliverExport(id) }
            Result.success()
        } catch (_: Exception) {
            Result.failure()
        }
    }
}

internal const val EXPORT_WORK_TAG = "local-note-export"
private const val EXPORT_ID = "exportId"

internal fun WorkManager.enqueueExport(id: String) {
    val request = OneTimeWorkRequestBuilder<ExportWorker>()
        .setInputData(workDataOf(EXPORT_ID to id))
        .addTag(EXPORT_WORK_TAG)
        .build()
    enqueueUniqueWork("$EXPORT_WORK_TAG:$id", ExistingWorkPolicy.KEEP, request).result.get()
}
