package eu.kanade.tachiyomi.extension.ru.remanga

private const val MAX_RECOVERY_PAGES = 5
private val SLUG_SEPARATOR = Regex("[-_]+")
private val DIR_DATE = Regex("""^<\d{2}\.\d{2}\.\d{4}>""")

internal fun shouldReportMissingTitle(previous: Long, now: Long): Boolean = previous <= 0L || now < previous || now - previous >= 24 * 60 * 60 * 1000L

// ReManga can change the date prefix and one trailing underscore independently.
private fun SearchDto.matchingDirs(key: String) = results
    .filter { it.dir.replaceFirst(DIR_DATE, "").removeSuffix("_") == key }
    .distinctBy { it.dir to it.id }

internal enum class TitleMiss(val note: String) {
    NO_RESULTS("Поиск не вернул результатов."),
    NO_MATCH("Нет совпадения с сохранённой карточкой."),
    AMBIGUOUS("Найдено несколько подходящих изданий."),
    INCOMPLETE("Не удалось проверить все страницы поиска."),
    STALE("Карточка из поиска недоступна."),
    ID_MISMATCH("ID карточки не совпадает с ожидаемым."),
}

internal suspend fun recoverTitle(
    id: Long?,
    name: String,
    oldDir: String?,
    find: suspend (String) -> TitleContentDto?,
    onMiss: (TitleMiss) -> Unit = {},
    rejectedDir: String? = null,
    search: suspend (Int, String) -> SearchDto,
): Pair<String, TitleContentDto>? {
    val slug = oldDir.orEmpty().replaceFirst(DIR_DATE, "")
    val key = slug.removeSuffix("_")
    if (id == null && key.isBlank()) return null

    val checked = mutableMapOf<String, TitleContentDto?>()
    if (rejectedDir != null) checked[rejectedDir] = null
    suspend fun details(dir: String): TitleContentDto? {
        if (dir !in checked) checked[dir] = find(dir)
        return checked[dir]
    }

    val alternate = if (slug == key) "${key}_" else key
    val candidate = if (slug.isNotBlank() && slug != oldDir && (id != null || name.isBlank())) details(slug) else null
    if (id != null && candidate?.id == id) return slug to candidate
    // A verified saved ID survives both a rename and a changed trailing underscore.
    if (id != null && key.isNotBlank()) {
        val moved = details(alternate)
        if (moved != null && moved.id == id) return alternate to moved
    }

    var pagesLeft = MAX_RECOVERY_PAGES
    var reason = TitleMiss.NO_RESULTS
    suspend fun searchMatch(query: String): CatalogItemDto? {
        var match: CatalogItemDto? = null
        var pages = 1
        var page = 1
        do {
            if (pagesLeft == 0) {
                reason = TitleMiss.INCOMPLETE
                return null
            }
            pagesLeft--
            val result = search(page, query)
            val total = (result.meta?.totalPages ?: 1).coerceAtLeast(1)
            if ((result.meta?.page ?: 1) != page || (page > 1 && total != pages) ||
                (total > 1 && result.results.isEmpty()) || (id == null && total - page > pagesLeft)
            ) {
                reason = TitleMiss.INCOMPLETE
                return null
            }
            pages = total
            if (result.results.isNotEmpty() && reason == TitleMiss.NO_RESULTS) reason = TitleMiss.NO_MATCH
            if (id != null) {
                result.results.firstOrNull {
                    it.id == id && it.dir.isNotBlank() && it.dir != oldDir && it.dir !in checked
                }?.let { return it }
            } else {
                // A match is unique only after the last page, even when it appeared on page one.
                for (item in result.matchingDirs(key)) {
                    if (match != null && (item.dir != match.dir || item.id != match.id)) {
                        reason = TitleMiss.AMBIGUOUS
                        return null
                    }
                    match = item
                }
            }
            page++
        } while (page <= pages)
        return match?.takeIf { it.dir != oldDir && (it.id ?: 0L) > 0 }
    }

    val slugQuery = slug.replace(SLUG_SEPARATOR, " ").trim()
    val queries = listOf(name.trim().ifEmpty { candidate?.displayName.orEmpty() }, slugQuery)
        .filter { it.isNotBlank() }.distinctBy { it.lowercase() }
    for (query in queries) {
        val match = searchMatch(query)
        if (reason == TitleMiss.AMBIGUOUS) break
        if (match == null) continue
        val title = details(match.dir)
        if (title != null && title.id == match.id) return match.dir to title
        reason = if (title == null) TitleMiss.STALE else TitleMiss.ID_MISMATCH
        if (id == null) break
    }

    // Without a saved ID an alternate address alone cannot identify the original edition.
    if (id == null && reason == TitleMiss.NO_RESULTS && pagesLeft > 0) {
        val title = details(alternate)
        val currentName = title?.displayName
        if (title != null && currentName != null && queries.none { it.equals(currentName, ignoreCase = true) }) {
            val match = searchMatch(currentName)
            if (match?.dir == alternate && match.id == title.id) return alternate to title
        }
    }
    onMiss(reason)
    return null
}
