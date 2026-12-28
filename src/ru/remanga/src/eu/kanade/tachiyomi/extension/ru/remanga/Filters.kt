package eu.kanade.tachiyomi.extension.ru.remanga

import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonElement
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Response
import java.text.Collator
import java.util.Locale

private val selectors = mapOf(
    "types" to "Тип произведения",
    "age_limit" to "Возрастной рейтинг",
    "status" to "Статус произведения",
    "translate_status" to "Статус перевода",
)
private val tagGroups = mapOf("genres" to "Жанры", "categories" to "Категории")
private val fields = selectors.keys + tagGroups.keys

@Serializable
private class CatalogOption(val id: Int, val name: String)

private typealias CatalogOptions = Map<String, List<CatalogOption>>

@Serializable
private class CatalogForm(val content: CatalogOptions)

internal fun catalogFormUrl(apiUrl: String): HttpUrl = "$apiUrl/forms/titles/".toHttpUrl().newBuilder()
    .apply { fields.forEach { addQueryParameter("get", it) } }
    .build()

internal fun Response.parseCatalogForm(): JsonElement {
    val options = parseAs<CatalogForm>().content
    // Do not replace a usable cache with an empty or incomplete form.
    require(fields.all { !options[it].isNullOrEmpty() }) { "ReManga вернула неполный список фильтров" }
    return options.toJsonElement()
}

private class OptionFilter(name: String, val parameter: String, private val options: List<Pair<String, String>>) : Filter.Select<String>(name, options.map { it.first }.toTypedArray()) {
    val selected: String get() = options[state].second
}

private class Tag(name: String, val id: Int) : Filter.TriState(name)
private class TagGroup(name: String, val parameter: String, tags: List<Tag>, val applied: () -> Unit) : Filter.Group<Tag>(name, tags)

private fun MutableList<Filter<*>>.addTags(title: String, key: String, options: List<CatalogOption>) {
    val index = size
    val collator = Collator.getInstance(Locale.forLanguageTag("ru"))
    val tags = options.map { Tag(it.name, it.id) }.sortedWith(compareBy(collator) { it.name })

    // Mihon keeps the same FilterList when reopening the sheet. Refresh its immutable
    // headings on Apply, so tapping a tri-state item never moves it under the finger.
    fun group(): TagGroup {
        val included = tags.filter { it.isIncluded() }
        val excluded = tags.filter { it.isExcluded() }
        val label = buildString {
            append(title)
            if (included.isNotEmpty()) append("\nВключены: ").append(included.joinToString { it.name })
            if (excluded.isNotEmpty()) append("\nИсключены: ").append(excluded.joinToString { it.name })
        }
        val ordered = included + excluded + tags.filter { it.isIgnored() }
        return TagGroup(label, key, ordered) {
            this[index] = group()
        }
    }
    add(group())
}

internal fun HttpUrl.Builder.addCatalogFilters(filters: FilterList, refreshLabels: Boolean = true) {
    for (filter in filters) {
        when (filter) {
            is OptionFilter -> if (filter.selected.isNotEmpty()) addQueryParameter(filter.parameter, filter.selected)
            is TagGroup -> {
                for (tag in filter.state) {
                    val key = when (tag.state) {
                        Filter.TriState.STATE_INCLUDE -> filter.parameter
                        Filter.TriState.STATE_EXCLUDE -> "exclude_${filter.parameter}"
                        else -> continue
                    }
                    addQueryParameter(key, tag.id.toString())
                }
                if (refreshLabels) filter.applied()
            }
            else -> Unit
        }
    }
}

internal fun filterList(data: JsonElement?): FilterList = FilterList(
    mutableListOf<Filter<*>>().apply {
        add(Filter.Header("Для фильтрации каталога оставьте поиск пустым. В закладках можно искать по русскому названию."))
        add(
            OptionFilter(
                "Сортировка",
                "ordering",
                listOf(
                    "По популярности" to "-views",
                    "По рейтингу" to "-rating",
                    "По дате обновления" to "-chapter_date",
                    "По новизне" to "-id",
                    "Сначала больше глав" to "-count_chapters",
                    "Сначала меньше глав" to "count_chapters",
                ),
            ),
        )
        val bookmarks = BookmarkFilter()
        add(bookmarks)
        add(BookmarkFilter.hint())
        add(bookmarks.folderGroup)
        val options = data?.parseAs<CatalogOptions>() ?: return@apply
        for ((key, title) in selectors) {
            val choices = options.getValue(key).map { it.name to it.id.toString() }
            add(OptionFilter(title, key, listOf("Любой" to "") + choices))
        }
        for ((key, title) in tagGroups) {
            addTags(title, key, options.getValue(key))
        }
    },
)
