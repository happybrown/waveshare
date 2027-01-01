package com.waveshare.app.viewer

/**
 * Packs the [ViewerItem] a playback MediaItem came from into its mediaId, so the media
 * notification can reopen the viewer on the same item even after the process was killed
 * (when the in-memory [ViewerSession] is gone).
 *
 * Kept to plain strings so the format can be unit-tested on the JVM.
 */
object MediaOpenTarget {

    private const val SEP = "\u0001"

    data class Target(
        val uri: String,
        val name: String,
        val zipEntry: String? = null,
        val archiveUri: String? = null,
        val filePath: String? = null
    )

    fun encode(item: ViewerItem): String = encode(
        item.uri.toString(),
        item.name,
        item.zipEntry,
        item.archiveUri?.toString(),
        item.filePath
    )

    fun encode(
        uri: String,
        name: String,
        zipEntry: String? = null,
        archiveUri: String? = null,
        filePath: String? = null
    ): String = listOf(uri, name, zipEntry.orEmpty(), archiveUri.orEmpty(), filePath.orEmpty())
        .joinToString(SEP)

    fun parse(mediaId: String?): Target? {
        if (mediaId.isNullOrEmpty()) return null
        val parts = mediaId.split(SEP)
        if (parts.size < 2 || parts[0].isEmpty()) return null
        return Target(
            uri = parts[0],
            name = parts[1],
            zipEntry = parts.getOrNull(2)?.takeIf { it.isNotEmpty() },
            archiveUri = parts.getOrNull(3)?.takeIf { it.isNotEmpty() },
            filePath = parts.getOrNull(4)?.takeIf { it.isNotEmpty() }
        )
    }
}