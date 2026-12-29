package eu.kanade.tachiyomi.extension.ru.remanga

private const val MAX_RECOVERY_PAGES = 5
private val SLUG_SEPARATOR = Regex("[-_]+")
private val DIR_DATE = Regex("""^<\d{2}\.\d{2}\.\d{4}>""")

// ReManga can change the date prefix and one trailing underscore independently.
private fun SearchDto.matchingDirs(key: String) = results
    .filter { it.dir.replaceFirst(DIR_DATE, "").removeSuffix("_") == key }
    .distinctBy { it.dir to it.id }

internal suspend fun recoverTitle(
    id: Long?,
    name: String,
    oldDir: String?,
    find: suspend (String) -> TitleContentDto?,
    search: suspend (Int, String) -> SearchDto,
): Pair<String, TitleContentDto>? {
    val slug = oldDir.orEmpty().replaceFirst(DIR_DATE, "")
    val key = slug.removeSuffix("_")
    if (id == null && key.isBlank()) return null

    val candidate = if (name.isBlank() && slug.isNotBlank() && oldDir != slug) find(slug) else null
    if (id != null && candidate?.id == id) return slug to candidate

    val slugQuery = slug.replace(SLUG_SEPARATOR, " ").trim()
    val queries = listOf((candidate?.displayName ?: name).trim(), slugQuery)
        .filter { it.isNotBlank() }.distinctBy { it.lowercase() }
    var pagesLeft = MAX_RECOVERY_PAGES
    var emptySearch = true
    for (query in queries) {
        var page = 1
        do {
            if (pagesLeft-- == 0) return null
            val results = search(page, query)
            if (results.results.isNotEmpty() || results.hasNextPage()) emptySearch = false
            val match = if (id != null) {
                results.results.firstOrNull { it.id == id && it.dir.isNotBlank() && it.dir != oldDir }
            } else {
                // A partial search cannot establish that the matching edition is unique.
                if (results.hasNextPage()) break
                val matches = results.matchingDirs(key)
                if (matches.size > 1) return null
                matches.singleOrNull()?.takeIf { it.dir != oldDir && (it.id ?: 0L) > 0 }
            }
            if (match != null) {
                val title = if (match.dir == slug && candidate != null) candidate else find(match.dir)
                if (title != null && title.id == match.id) return match.dir to title
                if (id == null) return null
            }
            page++
        } while (results.results.isNotEmpty() && page <= (results.meta?.totalPages ?: 0))
    }

    // Some renamed titles no longer appear under either old name. Confirm the alternate
    // address against the saved ID or a complete search for the current name.
    if (key.isBlank() || pagesLeft == 0 || (id == null && !emptySearch)) return null
    val alternate = if (slug == key) "${key}_" else key
    val title = find(alternate) ?: return null
    if (id != null) return if (title.id == id) alternate to title else null
    val currentName = title.displayName ?: return null
    if (queries.any { it.equals(currentName, ignoreCase = true) }) return null
    val results = search(1, currentName)
    if (results.hasNextPage()) return null
    val match = results.matchingDirs(key).singleOrNull() ?: return null
    return if (match.dir == alternate && match.id == title.id) alternate to title else null
}
