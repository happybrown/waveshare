package com.waveshare.app.storage

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class TransferRecord(
    val direction: String, // "SEND" or "RECV"
    val fileName: String,
    val bytes: Long,
    val peerName: String,
    val timestampMs: Long,
    val success: Boolean,
    /** Why a failed transfer failed (rejection, verification failure, dropped link...). */
    val detail: String? = null
)

/**
 * Pure JSON serializer/parser kept Android-free so JUnit tests run cleanly on JVM.
 */
object TransferHistoryCodec {
    const val MAX_RECORDS = 50

    fun encode(records: List<TransferRecord>): String {
        val arr = JSONArray()
        records.take(MAX_RECORDS).forEach { r ->
            arr.put(JSONObject().apply {
                put("dir", r.direction)
                put("name", r.fileName)
                put("bytes", r.bytes)
                put("peer", r.peerName)
                put("ts", r.timestampMs)
                put("ok", r.success)
                val detail = r.detail?.trim().orEmpty()
                if (detail.isNotEmpty()) put("detail", detail.take(120))
            })
        }
        return arr.toString()
    }

    fun decode(raw: String?): List<TransferRecord> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    add(
                        TransferRecord(
                            direction = o.optString("dir", "RECV"),
                            fileName = o.optString("name", "unknown"),
                            bytes = o.optLong("bytes", 0L),
                            peerName = o.optString("peer", ""),
                            timestampMs = o.optLong("ts", 0L),
                            success = o.optBoolean("ok", true),
                            detail = if (o.has("detail") && !o.isNull("detail")) {
                                o.optString("detail").takeIf { it.isNotEmpty() }
                            } else null
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun prepend(existing: List<TransferRecord>, record: TransferRecord): List<TransferRecord> =
        (listOf(record) + existing).take(MAX_RECORDS)
}

/**
 * Lightweight persistent transfer history backed by SharedPreferences (API 22~35).
 */
class TransferHistoryStore(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_HISTORY, Context.MODE_PRIVATE)

    fun load(): List<TransferRecord> =
        TransferHistoryCodec.decode(prefs.getString(KEY_RECORDS, null))

    fun add(record: TransferRecord): List<TransferRecord> = synchronized(LOCK) {
        val updated = TransferHistoryCodec.prepend(load(), record)
        prefs.edit().putString(KEY_RECORDS, TransferHistoryCodec.encode(updated)).apply()
        updated
    }

    fun clear() {
        synchronized(LOCK) { prefs.edit().remove(KEY_RECORDS).apply() }
    }

    companion object {
        // Shared across instances (Activity + Service each create their own store).
        private val LOCK = Any()
        private const val PREFS_HISTORY = "waveshare_history"
        private const val KEY_RECORDS = "records_json"
    }
}
