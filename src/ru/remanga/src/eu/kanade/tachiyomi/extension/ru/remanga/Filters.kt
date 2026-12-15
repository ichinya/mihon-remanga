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
private class TagGroup(name: String, val parameter: String, tags: List<Tag>) : Filter.Group<Tag>(name, tags)

internal fun HttpUrl.Builder.addCatalogFilters(filters: FilterList) {
    for (filter in filters) {
        when (filter) {
            is OptionFilter -> if (filter.selected.isNotEmpty()) addQueryParameter(filter.parameter, filter.selected)
            is TagGroup -> for (tag in filter.state) {
                val key = when (tag.state) {
                    Filter.TriState.STATE_INCLUDE -> filter.parameter
                    Filter.TriState.STATE_EXCLUDE -> "exclude_${filter.parameter}"
                    else -> continue
                }
                addQueryParameter(key, tag.id.toString())
            }
            else -> Unit
        }
    }
}

internal fun filterList(data: JsonElement?): FilterList = FilterList(
    buildList {
        add(Filter.Header("Фильтры каталога работают при пустой строке поиска"))
        add(
            OptionFilter(
                "Сортировка",
                "ordering",
                listOf(
                    "По популярности" to "-views",
                    "По рейтингу" to "-rating",
                    "По дате обновления" to "-chapter_date",
                    "По новизне" to "-id",
                ),
            ),
        )
        val options = data?.parseAs<CatalogOptions>() ?: return@buildList
        for ((key, title) in selectors) {
            val choices = options.getValue(key).map { it.name to it.id.toString() }
            add(OptionFilter(title, key, listOf("Любой" to "") + choices))
        }
        for ((key, title) in tagGroups) {
            add(TagGroup(title, key, options.getValue(key).map { Tag(it.name, it.id) }))
        }
    },
)
