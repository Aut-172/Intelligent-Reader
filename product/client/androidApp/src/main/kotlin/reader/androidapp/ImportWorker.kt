package reader.androidapp

import android.content.Context
import android.database.sqlite.SQLiteException
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.io.IOException
import java.util.UUID

class ImportWorker(context: Context, parameters: WorkerParameters) : Worker(context, parameters) {
    override fun doWork(): Result = synchronized(importExecutionLock) {
        if (isStopped) return Result.retry()
        val id = inputData.getString(IMPORT_ID)?.takeIf {
            runCatching { UUID.fromString(it).toString() == it }.getOrDefault(false)
        } ?: return Result.failure()
        return LocalLibrary(applicationContext).use { library ->
            try {
                library.processImport(id) { isStopped }
                if (isStopped) Result.retry() else Result.success()
            } catch (failure: UserFacingFailure) {
                fail(library, id, failure.message ?: "无法解析本地副本")
            } catch (failure: IOException) {
                importProcessingError(failure)?.let { fail(library, id, it) } ?: retryOrFail(library, id)
            } catch (_: SQLiteException) {
                retryOrFail(library, id)
            }
        }
    }

    private fun retryOrFail(library: LocalLibrary, id: String) =
        if (runAttemptCount < 2) Result.retry() else fail(library, id, RETRY_EXHAUSTED_IMPORT)

    private fun fail(library: LocalLibrary, id: String, message: String): Result {
        if (isStopped) return Result.retry()
        try {
            library.failImport(id, message)
        } catch (_: SQLiteException) {
            if (runAttemptCount < 2) return Result.retry()
        }
        return Result.failure()
    }
}

private val importExecutionLock = Any()
internal const val IMPORT_WORK_TAG = "local-text-import"
private const val IMPORT_ID = "importId"

internal fun WorkManager.enqueueImport(id: String, replace: Boolean = false) {
    val request = OneTimeWorkRequestBuilder<ImportWorker>()
        .setInputData(workDataOf(IMPORT_ID to id))
        .setConstraints(Constraints.Builder().setRequiresStorageNotLow(true).build())
        .addTag(IMPORT_WORK_TAG)
        .build()
    enqueueUniqueWork(importWorkName(id), if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP, request)
        .result.get()
}

internal fun importWorkName(id: String) = "$IMPORT_WORK_TAG:$id"
