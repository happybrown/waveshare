package com.waveshare.app.storage

import com.waveshare.app.util.FileMetadataFormat

/**
 * One-line text for the home screen's transfer history. Pure Kotlin so the wording and the
 * share/Receive arrows, sizes and failure reasons can be unit-tested on the JVM.
 */
object TransferHistoryFormat {

    const val FALLBACK_PEER = "주변 기기"

    /**
     * e.g. `↑ film.mp4 · 2.4 GB · Galaxy Tab A6 · 01/01 01:20`
     * or on failure `↑ film.mp4 · 2.4 GB · Galaxy Tab A6 · 실패 (상대방이 거절했습니다.) · 01/01 01:20`.
     */
    fun line(record: TransferRecord, timeText: String): String {
        val icon = if (record.direction == "SEND") "↑" else "↓"
        val peer = record.peerName.trim().ifEmpty { FALLBACK_PEER }
        val status = if (record.success) {
            ""
        } else {
            val detail = record.detail?.trim().orEmpty()
            if (detail.isEmpty()) " · 실패"
            else " · 실패 (${detail.take(MAX_DETAIL_CHARS)})"
        }
        val size = FileMetadataFormat.formatSize(record.bytes)
        return "$icon ${record.fileName} · $size · $peer$status · $timeText"
    }

    const val MAX_DETAIL_CHARS = 60
}
