package com.waveshare.app.util

import java.text.Collator
import java.util.Locale

/**
 * Pure file-manager sorting model.
 *
 * The primary criterion ([SortKey]) and the order ([SortDirection]) are kept
 * separate so the UI can offer two independent controls — pick a criterion,
 * then flip 오름차순/내림차순 without resetting it.
 */

/** Primary sort criterion shown as-is in the sort bar: 날짜 / 크기 / 이름 / 형식. */
enum class SortKey { DATE, SIZE, NAME, TYPE }

/** Sort order: ASC = 오름차순 (↑), DESC = 내림차순 (↓). */
enum class SortDirection {
    ASC, DESC;

    val ascending: Boolean get() = this == ASC

    fun flipped(): SortDirection = if (this == ASC) DESC else ASC

    companion object {
        fun fromAscending(ascending: Boolean): SortDirection = if (ascending) ASC else DESC
    }
}

/** The pair of independently persisted sort preferences. */
data class SortSelection(
    val key: SortKey,
    val direction: SortDirection
) {
    fun withKey(newKey: SortKey): SortSelection = copy(key = newKey)

    fun flipped(): SortSelection = copy(direction = direction.flipped())

    companion object {
        /** Fresh-install default: newest first (날짜 + 내림차순). */
        val DEFAULT = SortSelection(SortKey.DATE, SortDirection.DESC)
    }
}

/**
 * Legacy combined sort enum (`files_sort` = NAME/SIZE/DATE). Still parsed so
 * existing installs migrate to the split key + direction preferences.
 */
enum class FileSort { NAME, SIZE, DATE }

fun FileSort.toSortKey(): SortKey = when (this) {
    FileSort.NAME -> SortKey.NAME
    FileSort.SIZE -> SortKey.SIZE
    FileSort.DATE -> SortKey.DATE
}

/**
 * Reads and migrates the persisted sort preference.
 *
 * New installs store `files_sort_key` (SortKey name) and `files_sort_direction`
 * (SortDirection name). Older builds stored a combined `files_sort` enum plus a
 * `files_sort_asc` boolean whose implicit defaults were NAME + ascending. Those
 * legacy values are still honoured whenever the new keys are absent.
 */
object SortPreference {
    val DEFAULT_KEY: SortKey = SortSelection.DEFAULT.key
    val DEFAULT_DIRECTION: SortDirection = SortSelection.DEFAULT.direction

    fun parseKey(raw: String?): SortKey? =
        raw?.let { value -> SortKey.values().firstOrNull { it.name == value } }

    fun parseDirection(raw: String?): SortDirection? =
        raw?.let { value -> SortDirection.values().firstOrNull { it.name == value } }

    fun legacyKey(raw: String?): SortKey? =
        raw?.let { value -> FileSort.values().firstOrNull { it.name == value }?.toSortKey() }

    /** Direction the old app implied when only the combined enum was stored. */
    fun legacyDirection(key: SortKey): SortDirection =
        if (key == SortKey.NAME) SortDirection.ASC else SortDirection.DESC

    fun resolve(
        storedKey: String?,
        storedDirection: String?,
        legacySort: String?,
        legacyAscending: Boolean?
    ): SortSelection {
        val legacy = legacyKey(legacySort)
        val key = parseKey(storedKey) ?: legacy ?: DEFAULT_KEY
        val direction = parseDirection(storedDirection)
            ?: legacyAscending?.let { SortDirection.fromAscending(it) }
            ?: legacy?.let { legacyDirection(it) }
            ?: DEFAULT_DIRECTION
        return SortSelection(key, direction)
    }
}

data class FileEntryInfo(
    val name: String,
    val isDirectory: Boolean,
    val size: Long,
    val lastModified: Long
)

/**
 * Sorts [entries] by the chosen [key] and [direction].
 *
 * - Folders always come first.
 * - NAME: natural, case-insensitive, Korean-friendly (Collator) comparison,
 *   so `파일2` sorts before `파일10` and `apple` before `Banana`.
 * - DATE: by lastModified. Entries with no valid date (<= 0) sink to the end
 *   in both directions so `날짜 정보 없음` never pollutes the top.
 * - SIZE: by byte size. Folders (typically 0) fall back to name order.
 * - TYPE: by lowercase extension (FileNames.extensionOf). Files without an
 *   extension sink to the end in both directions; folders are grouped
 *   together and ordered by name.
 * - Every key ties on name ascending for a deterministic order.
 */
fun sortFileEntries(
    entries: List<FileEntryInfo>,
    key: SortKey,
    direction: SortDirection
): List<FileEntryInfo> {
    val collator = Collator.getInstance(Locale.getDefault()).apply {
        strength = Collator.PRIMARY
    }
    val byNameAsc = Comparator<FileEntryInfo> { a, b -> compareNaturalNames(a.name, b.name, collator) }
        .thenBy { it.name }
    val comparator: Comparator<FileEntryInfo> = when (key) {
        SortKey.NAME -> {
            if (direction == SortDirection.ASC) byNameAsc
            else Comparator<FileEntryInfo> { a, b -> compareNaturalNames(a.name, b.name, collator) }
                .reversed().then(byNameAsc)
        }
        SortKey.SIZE -> {
            val primary = compareBy<FileEntryInfo> { it.size }
            (if (direction == SortDirection.ASC) primary else primary.reversed()).then(byNameAsc)
        }
        SortKey.DATE -> {
            val missingLast = compareBy<FileEntryInfo> { if (it.lastModified > 0L) 0 else 1 }
            val dated = Comparator<FileEntryInfo> { a, b ->
                // Missing dates never compete on their raw value; they tie and fall to name order.
                if (a.lastModified <= 0L && b.lastModified <= 0L) 0
                else a.lastModified.compareTo(b.lastModified)
            }
            val ordered = if (direction == SortDirection.ASC) dated else dated.reversed()
            missingLast.then(ordered).then(byNameAsc)
        }
        SortKey.TYPE -> {
            val typeOf = { entry: FileEntryInfo ->
                if (entry.isDirectory) "" else FileNames.extensionOf(entry.name)
            }
            val missingLast = compareBy<FileEntryInfo> { if (typeOf(it).isEmpty()) 1 else 0 }
            val byType = compareBy<FileEntryInfo> { typeOf(it) }
            val ordered = if (direction == SortDirection.ASC) byType else byType.reversed()
            missingLast.then(ordered).then(byNameAsc)
        }
    }
    val foldersFirst = compareByDescending<FileEntryInfo> { it.isDirectory }
    return entries.sortedWith(foldersFirst.then(comparator))
}

/**
 * Legacy combined-enum overload kept for compatibility. Default direction
 * mirrors the old behaviour: NAME ascending, SIZE/DATE descending.
 */
fun sortFileEntries(
    entries: List<FileEntryInfo>,
    sort: FileSort,
    ascending: Boolean = sort == FileSort.NAME
): List<FileEntryInfo> =
    sortFileEntries(entries, sort.toSortKey(), SortDirection.fromAscending(ascending))

/**
 * Case-insensitive natural name comparison: digit runs compare numerically,
 * other runs compare with [collator] (Korean 가나다 order under ko locale).
 */
internal fun compareNaturalNames(a: String, b: String, collator: Collator): Int {
    var i = 0
    var j = 0
    while (i < a.length && j < b.length) {
        val da = a[i] in '0'..'9'
        val db = b[j] in '0'..'9'
        when {
            da && db -> {
                var ei = i
                while (ei < a.length && a[ei] in '0'..'9') ei++
                var ej = j
                while (ej < b.length && b[ej] in '0'..'9') ej++
                val na = a.substring(i, ei).trimStart('0')
                val nb = b.substring(j, ej).trimStart('0')
                if (na.length != nb.length) return na.length - nb.length
                val cmp = na.compareTo(nb)
                if (cmp != 0) return cmp
                i = ei
                j = ej
            }
            !da && !db -> {
                var ei = i
                while (ei < a.length && a[ei] !in '0'..'9') ei++
                var ej = j
                while (ej < b.length && b[ej] !in '0'..'9') ej++
                val cmp = collator.compare(a.substring(i, ei), b.substring(j, ej))
                if (cmp != 0) return cmp
                i = ei
                j = ej
            }
            else -> return if (da) -1 else 1
        }
    }
    return when {
        i < a.length -> 1
        j < b.length -> -1
        else -> 0
    }
}
