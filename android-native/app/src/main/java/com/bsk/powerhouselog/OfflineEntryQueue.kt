package com.bsk.powerhouselog

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

internal object OfflineEntryQueue {
    private const val PREFS = "bsk_offline_entry_queue"
    private const val MAX_PENDING = 500
    private const val MAX_FAILED = 200

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun key(uid: String) = "pending_$uid"
    private fun failedKey(uid: String) = "failed_$uid"

    @Synchronized
    fun enqueue(context: Context, uid: String, action: String, payload: JSONObject) {
        require(uid.isNotBlank()) { "Staff account missing. Entry was not queued." }
        require(action in setOf(
            "createBreakdown", "createShutdown", "createTripping",
            "createConsumption", "createSupplyPosition", "createDailyReport"
        )) { "This action cannot be saved for offline sync." }
        val clientId = payload.optString("clientEntryId")
        require(clientId.matches(Regex("[A-Za-z0-9_-]{12,80}"))) {
            "Entry reference missing. Please submit again."
        }

        val queue = pending(context, uid).toMutableList()
        if (queue.any { it.optJSONObject("payload")?.optString("clientEntryId") == clientId }) return
        check(queue.size < MAX_PENDING) {
            "Offline queue is full (maximum $MAX_PENDING entries). Connect to the internet and sync before adding more."
        }

        queue.add(JSONObject()
            .put("action", action)
            .put("payload", JSONObject(payload.toString()))
            .put("queuedAt", System.currentTimeMillis()))
        write(context, key(uid), queue)
    }

    @Synchronized
    fun pending(context: Context, uid: String): List<JSONObject> =
        read(prefs(context).getString(key(uid), "[]") ?: "[]")

    @Synchronized
    fun pendingCount(context: Context, uid: String): Int = pending(context, uid).size

    @Synchronized
    fun failedItems(context: Context, uid: String): List<JSONObject> =
        read(prefs(context).getString(failedKey(uid), "[]") ?: "[]")

    @Synchronized
    fun removePending(context: Context, uid: String, clientEntryId: String) {
        if (clientEntryId.isBlank()) return
        val remaining = pending(context, uid).filter {
            it.optJSONObject("payload")?.optString("clientEntryId") != clientEntryId
        }
        write(context, key(uid), remaining)
    }

    @Synchronized
    fun markFailed(context: Context, uid: String, item: JSONObject, message: String) {
        val failed = failedItems(context, uid).toMutableList()
        val clientId = item.optJSONObject("payload")?.optString("clientEntryId").orEmpty()
        if (failed.none { it.optJSONObject("payload")?.optString("clientEntryId") == clientId }) {
            failed.add(JSONObject(item.toString()).put("error", message))
        }
        write(context, failedKey(uid), failed.takeLast(MAX_FAILED))
        removePending(context, uid, clientId)
    }

    @Synchronized
    fun retryFailed(context: Context, uid: String) {
        val existing = pending(context, uid).toMutableList()
        val known = existing.mapNotNull { it.optJSONObject("payload")?.optString("clientEntryId") }.toMutableSet()
        failedItems(context, uid).forEach { failed ->
            val id = failed.optJSONObject("payload")?.optString("clientEntryId").orEmpty()
            if (id.isNotBlank() && known.add(id) && existing.size < MAX_PENDING) {
                existing.add(JSONObject(failed.toString()).also { it.remove("error") })
            }
        }
        write(context, key(uid), existing)
        check(prefs(context).edit().remove(failedKey(uid)).commit()) {
            "Could not update offline retry queue."
        }
    }

    private fun read(raw: String): List<JSONObject> {
        val array = JSONArray(raw)
        return (0 until array.length()).mapNotNull { array.optJSONObject(it) }
    }

    private fun write(context: Context, name: String, rows: List<JSONObject>) {
        val array = JSONArray()
        rows.forEach { array.put(it) }
        check(prefs(context).edit().putString(name, array.toString()).commit()) {
            "Could not safely save the offline entry on this phone. Please retry."
        }
    }
}
