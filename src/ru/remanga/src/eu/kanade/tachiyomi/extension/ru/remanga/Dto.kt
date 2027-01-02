package eu.kanade.tachiyomi.extension.ru.remanga

import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import keiyoushi.utils.tryParseDateTime
import keiyoushi.utils.tryParseZonedDateTime
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import org.jsoup.Jsoup
import java.io.IOException
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

// v2 API pagination: `next` is a URL string in search/catalog, a page number in chapter lists,
// and null on the last page — all three arrive as JsonPrimitive (or JsonNull).
@Serializable
class CatalogDto(
    val next: JsonPrimitive? = null,
    val results: List<CatalogItemDto> = emptyList(),
) {
    fun hasNextPage(): Boolean = hasNext(next)
}

// The text-search endpoint /api/v2/search/ has no `next` — pagination lives in meta.
@Serializable
class SearchDto(
    val meta: SearchMetaDto? = null,
    val results: List<CatalogItemDto> = emptyList(),
) {
    fun hasNextPage(): Boolean = (meta?.page ?: 0) in 1 until (meta?.totalPages ?: 0)
}

@Serializable
class SearchMetaDto(
    val page: Int = 1,
    @SerialName("total_pages") val totalPages: Int = 0,
)

internal fun hasNext(next: JsonPrimitive?): Boolean {
    next ?: return false
    next.booleanOrNull?.let { return it }
    next.longOrNull?.let { return it > 0 }
    val s = next.contentOrNull ?: return false
    return s.isNotBlank() && s != "null"
}

internal fun preferredTitle(mainName: String?, secondaryName: String?, preferEnglish: Boolean): String? {
    val main = mainName?.trim()?.takeIf { it.isNotEmpty() }
    val secondary = secondaryName?.trim()?.takeIf { it.isNotEmpty() }
    return if (preferEnglish) secondary ?: main else main ?: secondary
}

@Serializable
class CatalogItemDto(
    val dir: String,
    val id: Long? = null,
    @SerialName("main_name") private val mainName: String? = null,
    @SerialName("secondary_name") private val secondaryName: String? = null,
    private val cover: CoverDto? = null,
) {
    fun toSManga(baseUrl: HttpUrl, preferEnglish: Boolean): SManga = SManga.create().apply {
        url = dir
        title = preferredTitle(mainName, secondaryName, preferEnglish) ?: dir
        thumbnail_url = cover?.url(baseUrl)?.toString()
    }
}

@Serializable
class CoverDto(
    val high: String? = null,
) {
    fun url(baseUrl: HttpUrl): HttpUrl? = high?.takeIf { it.isNotBlank() }?.let { baseUrl.resolve(it) }
}

// v2 title details are a flat object resolved by DIR (numeric ids are not accepted).
@Serializable
class TitleContentDto(
    val id: Long = 0L,
    @SerialName("main_name") private val mainName: String? = null,
    @SerialName("secondary_name") private val secondaryName: String? = null,
    @SerialName("another_name") private val anotherName: String? = null,
    private val description: String? = null,
    @SerialName("avg_rating") private val avgRating: JsonPrimitive? = null,
    @SerialName("count_rating") private val countRating: JsonPrimitive? = null,
    private val status: StatusDto? = null,
    private val cover: CoverDto? = null,
    private val img: CoverDto? = null,
    private val genres: List<NameDto> = emptyList(),
    private val categories: List<NameDto> = emptyList(),
    // v2 sends a flat array of {id,name,cover}; some responses may still use the v1 role map
    // {"1":[…],"2":[…]} — accept both.
    private val creators: JsonElement? = null,
    val branches: List<BranchDto> = emptyList(),
) {
    internal fun validated(): TitleContentDto {
        if (id <= 0 || displayName == null) throw IOException("ReManga вернула неполную карточку. Повторите обновление позже.")
        return this
    }

    internal val displayName: String?
        get() = preferredTitle(mainName, secondaryName, preferEnglish = false)

    internal fun coverUrl(baseUrl: HttpUrl): HttpUrl? = cover?.url(baseUrl) ?: img?.url(baseUrl)

    internal fun ratingLabel(): String? {
        val rating = avgRating?.contentOrNull?.toDoubleOrNull()?.takeIf { it > 0 && it <= 10 } ?: return null
        return buildString {
            append("Рейтинг — ").append(rating.toString().removeSuffix(".0").replace('.', ',')).append(" ★")
            countRating?.longOrNull?.takeIf { it > 0 }?.let { append(" (голосов: $it)") }
        }
    }

    internal fun descriptionFor(title: String, baseUrl: HttpUrl, showRating: Boolean): String? {
        val text = description?.let { Jsoup.parseBodyFragment(it, baseUrl.toString()).text() }
        val names = (listOfNotNull(mainName, secondaryName) + anotherName.orEmpty().split(" / "))
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.equals(title, ignoreCase = true) }
            .distinctBy { it.lowercase() }
        val alternatives = names.takeIf { it.isNotEmpty() }?.joinToString("\n", prefix = "Альтернативные названия\n")
        val rating = if (showRating) ratingLabel() else null
        return listOfNotNull(rating, text?.takeIf { it.isNotBlank() }, alternatives)
            .joinToString("\n\n").ifEmpty { null }
    }

    fun toSManga(manga: SManga, baseUrl: HttpUrl, showRating: Boolean, preferEnglish: Boolean): SManga = manga.apply {
        title = preferredTitle(mainName, secondaryName, preferEnglish) ?: this.title
        thumbnail_url = coverUrl(baseUrl)?.toString() ?: thumbnail_url
        description = descriptionFor(title, baseUrl, showRating)
        genre = (genres.mapNotNull { it.name } + categories.mapNotNull { it.name })
            .distinct()
            .joinToString()
        val (authorNames, artistNames) = extractCreators(creators)
        author = authorNames
        artist = artistNames.ifEmpty { authorNames }
        status = parseStatus(this@TitleContentDto.status?.id)
    }
}

internal fun extractCreators(el: JsonElement?): Pair<String, String> {
    fun names(items: JsonElement?) = (items as? JsonArray).orEmpty().mapNotNull { item ->
        val name = (item as? JsonObject)?.get("name") as? JsonPrimitive
        name?.takeIf { it.isString }?.contentOrNull?.takeIf { it.isNotBlank() }
    }.distinct().joinToString()
    return if (el is JsonObject) names(el["1"]) to names(el["2"]) else names(el) to ""
}

@Serializable
class StatusDto(
    val id: Int,
)

@Serializable
class NameDto(
    val name: String? = null,
)

@Serializable
class PublisherDto(
    val name: String? = null,
)

@Serializable
class BranchDto(
    val id: Long,
    private val publishers: List<PublisherDto> = emptyList(),
) {
    fun publisherName(): String? = publishers.firstOrNull()?.name
}

@Serializable
class ChaptersDto(
    val next: JsonPrimitive? = null,
    val results: List<ChapterItemDto> = emptyList(),
) {
    fun hasNextPage(): Boolean = hasNext(next)
}

@Serializable
class ChapterItemDto(
    internal val id: Long,
    private val tome: Int? = null,
    private val chapter: String? = null,
    private val name: String? = null,
    private val publishers: List<PublisherDto> = emptyList(),
    @SerialName("is_paid") private val isPaid: Boolean? = null,
    @SerialName("is_bought") private val isBought: Boolean = false,
    @SerialName("upload_date") private val uploadDate: String? = null,
    @SerialName("pub_date") private val pubDate: String? = null,
) {
    val isLocked: Boolean
        get() = isPaid == true && !isBought

    internal val volumeNumber: Pair<Int, String>?
        get() = if (tome != null && !chapter.isNullOrBlank()) tome to chapter else null

    internal fun chapterUrl(titleId: Long) = "/manga/${titleId}ch$id"

    internal fun match(index: ExChapterIndex): ExChapterDto? = if (isPaid == false || isBought) null else index.match(this)

    internal fun populateChapter(
        target: SChapter,
        titleId: Long,
        showFreeDate: Boolean,
        branchPublisher: String?,
        exMatch: ExChapterDto?,
        previousByUrl: Map<String, SChapter>,
    ): SChapter = target.apply {
        url = chapterUrl(titleId)
        val previous = previousByUrl[url]
        // Mihon builds the download path from scanlator, name and URL. Keep pre-upgrade
        // ExManga filenames (including an optional date) even after ReManga unlocks the chapter.
        val legacy = previous?.takeIf { it.scanlator == LEGACY_EX_SCANLATOR }
        val showLock = isLocked && exMatch == null && (previous == null || previous.name.startsWith(NO_EX_ICON))
        name = legacy?.name ?: buildString {
            if (showLock) append(NO_EX_ICON)
            if (tome != null) {
                append("Том ").append(tome).append(". ")
            }
            append("Глава ").append(chapter ?: id.toString())
            this@ChapterItemDto.name?.takeIf { it.isNotEmpty() }?.let { append(" ").append(it) }
            if (showFreeDate && showLock) {
                formatFreeDate(pubDate)?.let { append(" (бесплатно с ").append(it).append(")") }
            }
        }
        scanlator = legacy?.scanlator ?: publishers.firstOrNull()?.name ?: branchPublisher
        chapter_number = chapter?.toFloatOrNull()?.takeIf { it.isFinite() } ?: -1f
        date_upload = parseChapterDate(uploadDate)
        // Zero explicitly selects ReManga for chapters still carrying the old label.
        if (exMatch != null || scanlator == LEGACY_EX_SCANLATOR) {
            memo = buildJsonObject { put(EX_CHAPTER_ID, exMatch?.id ?: 0L) }
        }
    }
}

private const val LEGACY_EX_SCANLATOR = "exmanga"
private const val EX_CHAPTER_ID = "remanga.exChapterId"

internal fun SChapter.exMangaId(legacyId: () -> Long?): Long? {
    val stored = memo[EX_CHAPTER_ID]
    val id = when {
        stored != null -> (stored as? JsonPrimitive)?.longOrNull
        scanlator == LEGACY_EX_SCANLATOR -> legacyId()
        else -> null
    }
    return id?.takeIf { it > 0 }
}

// ExManga mirrors the paid chapters of remanga titles; it keys history by the
// remanga title's numeric id and reuses remanga chapter ids (matching falls back to volume+number).
// Some chapters require an ExManga account: POST /auth/login {email,password} -> token.
@Serializable
class ExWrapperDto<T>(
    val data: T,
)

@Serializable
class ExLoginDto(
    val email: String,
    val password: String,
)

@Serializable
class ExRegisterDto(
    val name: String,
    val email: String,
    val password: String,
)

@Serializable
class ExAuthResponseDto(
    val success: Boolean? = null,
    val data: JsonElement? = null,
)

@Serializable
class ExChapterDto(
    val id: Long,
    val tome: Int = 0,
    val chapter: String = "",
)

internal class ExChapterIndex(chapters: List<ExChapterDto>, originals: Collection<ChapterItemDto>) {
    private val byId = chapters.associateBy { it.id }
    private val byNumber = chapters.filter { it.chapter.isNotBlank() }
        .groupBy { it.tome to it.chapter }.mapValues { it.value.singleOrNull() }
    private val originalIds = originals.mapTo(mutableSetOf()) { it.id }
    private val occurrences = originals.mapNotNull { it.volumeNumber }.groupingBy { it }.eachCount()

    fun match(item: ChapterItemDto): ExChapterDto? {
        byId[item.id]?.let { return it }
        val number = item.volumeNumber ?: return null
        if (occurrences[number] != 1) return null
        // Reserve exact IDs even if the other translation comes from a later branch.
        return byNumber[number]?.takeUnless { it.id in originalIds }
    }
}

@Serializable
class ExPageDto(
    val link: String,
)

private val offsetDateFormat = DateTimeFormatter.ISO_OFFSET_DATE_TIME

// ISO_LOCAL_DATE_TIME accepts the API's fractional seconds (e.g. 2026-10-19T09:01:56.211560).
private val localDateFormat = DateTimeFormatter.ISO_LOCAL_DATE_TIME

internal fun parseChapterDate(raw: String?): Long {
    if (raw.isNullOrBlank()) return 0L
    return offsetDateFormat.tryParseZonedDateTime(raw)
        .takeIf { it != 0L }
        ?: localDateFormat.tryParseDateTime(raw)
}

@Serializable
class ChapterDetailDto(
    val server: ServerDto? = null,
    val pages: List<List<PageDto>> = emptyList(),
)

@Serializable
class ServerDto(
    val link: String? = null,
    @SerialName("fallback_link") val fallbackLink: String? = null,
)

@Serializable
class PageDto(
    val id: Int,
    val link: String,
)

private fun parseStatus(id: Int?): Int = when (id) {
    1 -> SManga.COMPLETED
    2 -> SManga.ONGOING
    3 -> SManga.ON_HIATUS
    4, 5 -> SManga.CANCELLED
    6 -> SManga.LICENSED
    else -> SManga.UNKNOWN
}

private fun formatFreeDate(raw: String?): String? {
    val millis = parseChapterDate(raw)
    if (millis == 0L) return null
    return java.time.Instant.ofEpochMilli(millis)
        .atZone(ZoneOffset.UTC)
        .toLocalDate()
        .format(displayDateFormat)
}

private val displayDateFormat = DateTimeFormatter.ofPattern("dd.MM.yyyy")

// ⏳ marks paid chapters not yet uploaded to the ExManga pool — they may appear there later.
private const val NO_EX_ICON = "\u23F3 "
