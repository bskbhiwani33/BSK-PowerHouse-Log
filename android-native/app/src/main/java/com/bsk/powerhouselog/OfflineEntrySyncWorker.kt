package com.bsk.powerhouselog

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.google.firebase.auth.FirebaseAuth
import kotlinx.coroutines.tasks.await
import org.json.JSONObject
import java.io.IOException

internal class OfflineEntrySyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val uid = inputData.getString(KEY_UID) ?: return Result.failure()
        val user = FirebaseAuth.getInstance().currentUser ?: return Result.success()
        if (user.uid != uid) return Result.success()

        val rows = OfflineEntryQueue.pending(applicationContext, uid)
        if (rows.isEmpty()) return Result.success()

        var token = try {
            user.getIdToken(false).await().token ?: return Result.retry()
        } catch (_: Exception) {
            return Result.retry()
        }

        for (item in rows) {
            val action = item.optString("action")
            val payload = item.optJSONObject("payload")
            if (payload == null) {
                OfflineEntryQueue.markFailed(applicationContext, uid, item, "Saved entry data is unreadable.")
                continue
            }
            val clientId = payload.optString("clientEntryId")
            val request = JSONObject(payload.toString()).put("action", action)
            try {
                postJson(RECORDS_API, request, token)
                OfflineEntryQueue.removePending(applicationContext, uid, clientId)
            } catch (e: ApiException) {
                if (e.statusCode == 401) {
                    token = try {
                        user.getIdToken(true).await().token ?: return Result.retry()
                    } catch (_: Exception) {
                        return Result.retry()
                    }
                    try {
                        postJson(RECORDS_API, request, token)
                        OfflineEntryQueue.removePending(applicationContext, uid, clientId)
                    } catch (retryError: ApiException) {
                        if (retryError.statusCode == 401 || retryError.statusCode >= 500) return Result.retry()
                        OfflineEntryQueue.markFailed(applicationContext, uid, item,
                            retryError.message ?: "Server rejected this entry.")
                    } catch (_: IOException) {
                        return Result.retry()
                    } catch (_: Exception) {
                        return Result.retry()
                    }
                } else if (e.statusCode >= 500) {
                    return Result.retry()
                } else {
                    OfflineEntryQueue.markFailed(applicationContext, uid, item,
                        e.message ?: "Server rejected this entry.")
                }
            } catch (_: IOException) {
                return Result.retry()
            } catch (_: Exception) {
                return Result.retry()
            }
        }
        return Result.success()
    }

    companion object {
        private const val KEY_UID = "staff_uid"

        fun schedule(context: Context, uid: String) {
            if (uid.isBlank()) return
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val request = OneTimeWorkRequestBuilder<OfflineEntrySyncWorker>()
                .setConstraints(constraints)
                .setInputData(androidx.work.workDataOf(KEY_UID to uid))
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                "bsk-offline-sync-$uid",
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                request
            )
        }
    }
}
