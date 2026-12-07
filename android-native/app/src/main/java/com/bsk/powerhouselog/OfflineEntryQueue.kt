package com.bsk.powerhouselog

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal object OfflineEntryQueue {
    private const val PREFS = "bsk_offline_entry_queue"
    private const val KEY_ALIAS = "bsk_offline_queue_aes_v1"
    private const val MAX_PENDING = 500
    private const val MAX_FAILED = 200
    private const val ENCRYPTED_PREFIX = "v1:"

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
        val queue = load(context, key(uid)).toMutableList()
        if (queue.any { it.optJSONObject("payload")?.optString("clientEntryId") == clientId }) return
        check(queue.size < MAX_PENDING) {
            "Offline queue is full (maximum $MAX_PENDING entries). Connect to the internet and sync before adding more."
        }
        queue.add(JSONObject()
            .put("action", action)
            .put("payload", JSONObject(payload.toString()))
            .put("queuedAt", System.currentTimeMillis()))
        store(context, key(uid), queue)
    }

    @Synchronized
    fun pending(context: Context, uid: String): List<JSONObject> = load(context, key(uid))

    @Synchronized
    fun pendingCount(context: Context, uid: String): Int = pending(context, uid).size

    @Synchronized
    fun failedItems(context: Context, uid: String): List<JSONObject> = load(context, failedKey(uid))

    @Synchronized
    fun removePending(context: Context, uid: String, clientEntryId: String) {
        if (clientEntryId.isBlank()) return
        val remaining = load(context, key(uid)).filter {
            it.optJSONObject("payload")?.optString("clientEntryId") != clientEntryId
        }
        store(context, key(uid), remaining)
    }

    @Synchronized
    fun markFailed(context: Context, uid: String, item: JSONObject, message: String) {
        val failed = load(context, failedKey(uid)).toMutableList()
        val clientId = item.optJSONObject("payload")?.optString("clientEntryId").orEmpty()
        if (failed.none { it.optJSONObject("payload")?.optString("clientEntryId") == clientId }) {
            failed.add(JSONObject(item.toString()).put("error", message))
        }
        store(context, failedKey(uid), failed.takeLast(MAX_FAILED))
        removePending(context, uid, clientId)
    }

    @Synchronized
    fun retryFailed(context: Context, uid: String) {
        val existing = load(context, key(uid)).toMutableList()
        val failedRows = load(context, failedKey(uid))
        val known = existing.mapNotNull { it.optJSONObject("payload")?.optString("clientEntryId") }.toMutableSet()
        val stillFailed = mutableListOf<JSONObject>()
        failedRows.forEach { failed ->
            val id = failed.optJSONObject("payload")?.optString("clientEntryId").orEmpty()
            if (id.isNotBlank() && known.contains(id)) {
                // Already queued: keep no second copy in the failed list.
            } else if (id.isNotBlank() && existing.size < MAX_PENDING) {
                existing.add(JSONObject(failed.toString()).also { it.remove("error") })
                known.add(id)
            } else {
                // Never discard failed entries just because the pending queue is full
                // or the saved record does not have a valid id.
                stillFailed.add(failed)
            }
        }
        store(context, key(uid), existing)
        store(context, failedKey(uid), stillFailed)
    }

    private fun load(context: Context, name: String): List<JSONObject> {
        val raw = prefs(context).getString(name, "[]") ?: "[]"
        val plain = if (raw.startsWith(ENCRYPTED_PREFIX)) decrypt(raw) else raw
        val rows = parse(plain)
        // Migrate any queue created by an earlier app version to encrypted storage.
        if (!raw.startsWith(ENCRYPTED_PREFIX)) store(context, name, rows)
        return rows
    }

    private fun parse(raw: String): List<JSONObject> {
        val array = JSONArray(raw)
        return (0 until array.length()).mapNotNull { array.optJSONObject(it) }
    }

    private fun store(context: Context, name: String, rows: List<JSONObject>) {
        val array = JSONArray()
        rows.forEach { array.put(it) }
        val encrypted = encrypt(array.toString())
        check(prefs(context).edit().putString(name, encrypted).commit()) {
            "Could not safely save the offline entry on this phone. Please retry."
        }
    }

    private fun secretKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .build())
        return generator.generateKey()
    }

    private fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val iv = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
        val body = Base64.encodeToString(cipher.doFinal(plain.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
        return "$ENCRYPTED_PREFIX$iv:$body"
    }

    private fun decrypt(value: String): String {
        val parts = value.removePrefix(ENCRYPTED_PREFIX).split(":", limit = 2)
        require(parts.size == 2) { "Encrypted offline data is damaged and cannot be read safely." }
        val iv = Base64.decode(parts[0], Base64.NO_WRAP)
        val body = Base64.decode(parts[1], Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, iv))
        return String(cipher.doFinal(body), Charsets.UTF_8)
    }
}
