package com.bsk.powerhouselog

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

internal object OfflineEntryQueue {
    private const val PREFS = "bsk_offline_entry_queue"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun key(uid: String) = "pending_$uid"
    private fun failedKey(uid: String) = "failed_$uid"

    @Synchronized
    fun enqueue(context: Context, uid: String, action: String, payload: JSONObject) {
        val queue = JSONArray((prefs(context).getString(key(uid), "[]") ?: "[]"))
        val item = JSONObject()
            .put("action", action)
            .put("payload", JSONObject(payload.toString()))
            .put("queuedAt", System.currentTimeMillis())
        queue.put(item)
        prefs(context).edit().putString(key(uid), queue.toString()).apply()
    }

    @Synchronized
    fun pending(context: Context, uid: String): List<JSONObject> =
        read(prefs(context).getString(key(uid), "[]") ?: "[]")

    @Synchronized
    fun pendingCount(context: Context, uid: String): Int = pending(context, uid).size

    @Synchronized
    fun failedItems(context: Context, uid: String): List<JSONObject> =
        read((prefs(context).getString(failedKey(uid), "[]") ?: "[]"))

    @Synchronized
    fun removePending(context: Context, uid: String, clientEntryId: String) {
        val remaining = pending(context, uid).filter {
            it.optJSONObject("payload")?.optString("clientEntryId") != clientEntryId
        }
        write(context, key(uid), remaining)
    }

    @Synchronized
    fun markFailed(context: Context, uid: String, item: JSONObject, message: String) {
        val failed = failedItems(context, uid).toMutableList()
        failed.add(JSONObject(item.toString()).put("error", message))
        write(context, failedKey(uid), failed)
        val id = item.optJSONObject("payload")?.optString("clientEntryId").orEmpty()
        removePending(context, uid, id)
    }

    @Synchronized
    fun retryFailed(context: Context, uid: String) {
        val combined = pending(context, uid) + failedItems(context, uid).map {
            JSONObject(it.toString()).also { copy -> copy.remove("error") }
        }
        write(context, key(uid), combined)
        prefs(context).edit().remove(failedKey(uid)).apply()
    }

    private fun read(raw: String): List<JSONObject> {
        val array = JSONArray(raw)
        return (0 until array.length()).mapNotNull { array.optJSONObject(it) }
    }

    private fun write(context: Context, name: String, rows: List<JSONObject>) {
        val array = JSONArray()
        rows.forEach { array.put(it) }
        prefs(context).edit().putString(name, array.toString()).apply()
    }
}
