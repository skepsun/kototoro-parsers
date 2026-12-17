package org.skepsun.kototoro.parsers.site.all

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.jsoup.HttpStatusException
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentSourceParser
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.core.PagedContentParser
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentListFilterCapabilities
import org.skepsun.kototoro.parsers.model.ContentListFilterOptions
import org.skepsun.kototoro.parsers.model.ContentPage
import org.skepsun.kototoro.parsers.model.ContentParserSource
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid
import org.skepsun.kototoro.parsers.util.json.getBooleanOrDefault
import org.skepsun.kototoro.parsers.util.json.getLongOrDefault
import org.skepsun.kototoro.parsers.util.json.getStringOrNull
import org.skepsun.kototoro.parsers.util.json.toJSONArrayOrNull
import org.skepsun.kototoro.parsers.util.json.toJSONObjectOrNull
import org.skepsun.kototoro.parsers.util.parseRaw
import org.skepsun.kototoro.parsers.util.toAbsoluteUrl
import org.skepsun.kototoro.parsers.util.urlEncoded
import java.time.OffsetDateTime
import java.util.EnumSet
import java.util.Locale
import kotlin.coroutines.cancellation.CancellationException

/**
 * Danbooru（danbooru.donmai.us，镜像 safebooru.donmai.us）图集站点。
 *
 * 站点能力：
 * - 列表/搜索：统一使用 `GET /posts.json`，匿名请求最多 2 个普通 tag；`rating:*` 是元标签不占额度，
 *   `order:*` 会占 1 个 tag 额度。超过 2 个普通 tag 时在请求前直接报错；搜索与筛选组合时若已占满
 *   2 个 tag，则降级为站点默认排序，避免 422。
 * - 排序：默认按发布时间倒序（NEWEST）；RATING 对应 `order:score`；POPULARITY 对应 `order:favcount`。
 * - 分级：g/s 为 SAFE，q 为 SUGGESTIVE，e 为 ADULT；SAFE 映射为 `rating:g,s`。
 * - 镜像：`danbooru.donmai.us` 为完整站点；`safebooru.donmai.us` 仅收录 SAFE（g/s）分级内容。
 * - 标签列表：`GET /tags.json?search[order]=count&limit=50` 动态获取热门标签并按实例缓存。
 * - 详情：`/posts/{id}.json` 的单张图片作为一个 1 章 1 页图集，直接返回 CDN 原图地址。
 * - 登录：站点有账号体系可提升 tag 上限与隐藏内容访问，但匿名 JSON API 可完整公开浏览；
 *   本解析器不实现登录，也不绕过任何权限或反爬验证。
 */
@ContentSourceParser("DANBOORU", "Danbooru", "", type = ContentType.IMAGE_SET)
internal class Danbooru(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.DANBOORU, PAGE_SIZE) {

    override val configKeyDomain = ConfigKey.Domain("danbooru.donmai.us", "safebooru.donmai.us")

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.KOTOTORO)

    @Volatile
    private var cachedPopularTags: Set<ContentTag>? = null

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.NEWEST,
        SortOrder.RATING,
        SortOrder.POPULARITY,
    )

    override val defaultSortOrder: SortOrder = SortOrder.NEWEST

    override val filterCapabilities: ContentListFilterCapabilities
        get() = ContentListFilterCapabilities(
            isMultipleTagsSupported = true,
            isTagsExclusionSupported = true,
            isSearchSupported = true,
            isSearchWithFiltersSupported = true,
            isYearSupported = false,
            isYearRangeSupported = false,
            isAuthorSearchSupported = false,
            isOriginalLocaleSupported = false,
        )

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override suspend fun getFilterOptions(): ContentListFilterOptions {
        val tags = loadPopularTags()
        return ContentListFilterOptions(
            availableTags = tags,
            availableContentRating = EnumSet.of(
                ContentRating.SAFE,
                ContentRating.SUGGESTIVE,
                ContentRating.ADULT,
            ),
            availableContentTypes = EnumSet.of(ContentType.IMAGE_SET),
        )
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        if (page > MAX_PAGE) {
            return emptyList()
        }
        val url = listUrl(page, order, filter)
        val body = fetchJson(url)
        val array = parseJsonArray(body, url)
        return try {
            buildList(array.length()) {
                for (i in 0 until array.length()) {
                    val post = array.getJSONObject(i)
                    parseListPost(post, url)?.let(::add)
                }
            }
        } catch (e: JSONException) {
            throw ParseException("Danbooru: invalid post entry", url, e)
        }
    }

    override suspend fun getDetails(manga: Content): Content {
        val postId = postIdFromUrl(manga.url)
        val url = postJsonUrl(postId)
        val json = parseJsonObject(fetchJson(url), url)
        val detailId = json.requirePostId(url)
        val hasValidImage = json.resolveImageUrl() != null
        val chapter = ContentChapter(
            id = manga.id,
            title = null,
            number = 1f,
            volume = 0,
            url = manga.url,
            scanlator = null,
            uploadDate = parseCreatedAt(json.getStringOrNull("created_at")),
            branch = null,
            source = source,
        )
        val tags = json.parseTags()
        val authors = json.parseArtists()
        val preview = json.coverUrl()
        val large = json.largeCoverUrl()
        return manga.copy(
            title = "Post #$detailId",
            coverUrl = preview ?: manga.coverUrl,
            largeCoverUrl = large ?: preview ?: manga.largeCoverUrl,
            tags = tags.ifEmpty { manga.tags },
            authors = authors.ifEmpty { manga.authors },
            contentRating = json.contentRating() ?: manga.contentRating,
            chapters = if (hasValidImage) listOf(chapter) else emptyList(),
        )
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val postId = postIdFromUrl(chapter.url)
        val url = postJsonUrl(postId)
        val json = parseJsonObject(fetchJson(url), url)
        json.requirePostId(url)
        val imageUrl = json.resolveImageUrl() ?: return emptyList()
        val preview = json.largeCoverUrl()
        return listOf(
            ContentPage(
                id = generateUid("post/$postId#page:1"),
                url = imageUrl,
                preview = preview,
                source = source,
            ),
        )
    }

    internal fun listUrl(page: Int, order: SortOrder, filter: ContentListFilter): String {
        val tags = buildSearchTags(page, order, filter)
        return postsUrl(page, tags)
    }

    private fun postsUrl(page: Int, tags: String): String {
        return "https://$domain/posts.json?page=$page&limit=$PAGE_SIZE&tags=${tags.urlEncoded()}"
    }

    private suspend fun loadPopularTags(): Set<ContentTag> {
        cachedPopularTags?.let { return it }
        val url = "https://$domain/tags.json?search%5Border%5D=count&limit=$POPULAR_TAGS_LIMIT"
        val array = parseJsonArray(fetchJson(url), url)
        val tags = LinkedHashSet<ContentTag>()
        for (i in 0 until array.length()) {
            val entry = array.optJSONObject(i) ?: continue
            val name = entry.getStringOrNull("name")?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            tags.add(ContentTag(name, name, source))
        }
        cachedPopularTags = tags
        return tags
    }

    /**
     * 匿名 Danbooru 限制 2 个普通 tag（`rating:*` 元标签不计入，`order:*` 计入）。
     * 排序属于附加能力，额度不够时保留用户的筛选/搜索条件并退回默认排序，避免直接触发 422。
     */
    private fun buildSearchTags(page: Int, order: SortOrder, filter: ContentListFilter): String {
        val tags = LinkedHashSet<String>()
        filter.query?.trim()?.takeIf { it.isNotEmpty() }?.let { query ->
            query.split(WHITESPACE).filterTo(tags) { it.isNotEmpty() }
        }
        filter.tags.forEach { tag ->
            tag.key.trim().takeIf { it.isNotEmpty() }?.let(tags::add)
        }
        filter.tagsExclude.forEach { tag ->
            val key = tag.key.trim()
            if (key.isNotEmpty()) {
                tags.add(if (key.startsWith("-")) key else "-$key")
            }
        }
        buildRatingTag(filter.contentRating)?.let(tags::add)
        val ordinaryCount = tags.count { !it.startsWith("rating:") }
        if (ordinaryCount > MAX_ANONYMOUS_TAGS) {
            throw ParseException(
                "Danbooru 匿名查询最多支持 $MAX_ANONYMOUS_TAGS 个标签" +
                    "（搜索词、包含与排除标签合计），当前 $ordinaryCount 个",
                postsUrl(page, tags.joinToString(" ")),
            )
        }
        val orderTag = buildOrderTag(order)
        if (orderTag != null && ordinaryCount < MAX_ANONYMOUS_TAGS) {
            tags.add(orderTag)
        }
        return tags.joinToString(" ")
    }

    private fun buildRatingTag(ratings: Set<ContentRating>): String? {
        if (ratings.isEmpty()) {
            return null
        }
        val values = LinkedHashSet<String>()
        if (ContentRating.SAFE in ratings) {
            values.add("g")
            values.add("s")
        }
        if (ContentRating.SUGGESTIVE in ratings) {
            values.add("q")
        }
        if (ContentRating.ADULT in ratings) {
            values.add("e")
        }
        if (values.isEmpty()) {
            return null
        }
        return "rating:" + values.joinToString(",")
    }

    private fun buildOrderTag(order: SortOrder): String? = when (order) {
        SortOrder.RATING -> "order:score"
        SortOrder.POPULARITY -> "order:favcount"
        else -> null
    }

    private suspend fun fetchJson(url: String): String {
        val headers = getRequestHeaders().newBuilder()
            .add("Accept", "application/json")
            .build()
        val body = try {
            webClient.httpGet(url, headers).parseRaw()
        } catch (e: CancellationException) {
            throw e
        } catch (e: HttpStatusException) {
            throw ParseException("Danbooru API error: HTTP ${e.statusCode}", url, e)
        }
        val trimmed = body.trim()
        val error = trimmed.takeIf { it.startsWith("{") }?.toJSONObjectOrNull()
        if (error != null && error.has("success") && !error.getBooleanOrDefault("success", true)) {
            val errorCode = error.getStringOrNull("error")
            val message = error.getStringOrNull("message")
            val shortMessage = buildString {
                append("Danbooru API error")
                if (errorCode != null) {
                    append(": ").append(errorCode)
                }
                if (message != null) {
                    append(" - ").append(message)
                }
            }
            throw ParseException(shortMessage, url)
        }
        return trimmed
    }

    private fun parseJsonArray(body: String, url: String): JSONArray {
        return body.toJSONArrayOrNull()
            ?: throw ParseException("Danbooru: invalid JSON list response", url)
    }

    private fun parseJsonObject(body: String, url: String): JSONObject {
        return body.toJSONObjectOrNull()
            ?: throw ParseException("Danbooru: invalid JSON response", url)
    }

    private fun parseListPost(json: JSONObject, requestUrl: String): Content? {
        val id = json.requirePostId(requestUrl)
        val imageUrl = json.resolveImageUrl() ?: return null
        val preview = json.coverUrl() ?: imageUrl
        val large = json.largeCoverUrl() ?: imageUrl
        val path = "posts/$id"
        return Content(
            id = generateUid("post/$id"),
            title = "Post #$id",
            altTitles = emptySet(),
            url = path,
            publicUrl = path.toAbsoluteUrl(domain),
            rating = RATING_UNKNOWN,
            contentRating = json.contentRating(),
            coverUrl = preview,
            tags = json.parseTags(),
            state = null,
            authors = json.parseArtists(),
            largeCoverUrl = large,
            source = source,
        )
    }

    private fun JSONObject.requirePostId(url: String): Long {
        val id = getLongOrDefault("id", 0L)
        if (id <= 0L) {
            throw ParseException("Danbooru: missing post id", url)
        }
        return id
    }

    private fun JSONObject.contentRating(): ContentRating? = when (getStringOrNull("rating")?.lowercase(Locale.ROOT)) {
        "g", "s" -> ContentRating.SAFE
        "q" -> ContentRating.SUGGESTIVE
        "e" -> ContentRating.ADULT
        else -> null
    }

    private fun JSONObject.parseTags(): Set<ContentTag> {
        val categoryFields = TAG_FIELDS.mapNotNull { getStringOrNull(it) }
        val rawTags = if (categoryFields.isNotEmpty()) {
            categoryFields.flatMap { it.split(WHITESPACE) }
        } else {
            getStringOrNull("tag_string")?.split(WHITESPACE).orEmpty()
        }
        return rawTags.asSequence()
            .filter { it.isNotEmpty() }
            .mapTo(LinkedHashSet()) { ContentTag(it, it, source) }
    }

    private fun JSONObject.parseArtists(): Set<String> {
        val raw = getStringOrNull("tag_string_artist") ?: return emptySet()
        return raw.split(WHITESPACE).filterTo(LinkedHashSet()) { it.isNotEmpty() }
    }

    private fun JSONObject.coverUrl(): String? {
        return resolveMediaUrl(getStringOrNull("preview_file_url"))
            ?: resolveMediaUrl(getStringOrNull("large_file_url"))
            ?: resolveMediaUrl(getStringOrNull("file_url"))
    }

    private fun JSONObject.largeCoverUrl(): String? {
        return resolveMediaUrl(getStringOrNull("large_file_url"))
            ?: resolveMediaUrl(getStringOrNull("file_url"))
            ?: resolveMediaUrl(getStringOrNull("preview_file_url"))
    }

    private fun JSONObject.resolveImageUrl(): String? {
        val extension = getStringOrNull("file_ext")?.lowercase(Locale.ROOT)
        if (extension in NON_IMAGE_EXTENSIONS) {
            return null
        }
        val fileUrl = getStringOrNull("file_url")
        val largeUrl = getStringOrNull("large_file_url")
        if (isNonImageUrl(fileUrl) || isNonImageUrl(largeUrl)) {
            return null
        }
        return resolveMediaUrl(fileUrl) ?: resolveMediaUrl(largeUrl)
    }

    private fun resolveMediaUrl(raw: String?): String? {
        val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return when {
            value.startsWith("https://", ignoreCase = true) -> value
            value.startsWith("http://", ignoreCase = true) -> value
            value.startsWith("//") -> "https:$value"
            value.startsWith('/') -> "https://$domain$value"
            else -> null
        }
    }

    private fun isNonImageUrl(raw: String?): Boolean {
        val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val path = value.substringBefore('#').substringBefore('?')
        val extension = path.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return extension in NON_IMAGE_EXTENSIONS
    }

    private fun postIdFromUrl(url: String): Long {
        val path = url.substringBefore('#').substringBefore('?')
        val match = POST_PATH_REGEX.find(path)
        val id = match?.groupValues?.getOrNull(1)?.toLongOrNull()
        if (id == null || id <= 0L) {
            throw ParseException("Danbooru: invalid post url", url.toAbsoluteUrl(domain))
        }
        return id
    }

    private fun postJsonUrl(postId: Long): String = "https://$domain/posts/$postId.json"

    private fun parseCreatedAt(value: String?): Long {
        if (value.isNullOrBlank()) {
            return 0L
        }
        return runCatching { OffsetDateTime.parse(value).toInstant().toEpochMilli() }.getOrDefault(0L)
    }

    private companion object {
        const val PAGE_SIZE = 20
        const val MAX_PAGE = 1000
        const val MAX_ANONYMOUS_TAGS = 2
        const val POPULAR_TAGS_LIMIT = 50

        val WHITESPACE = Regex("\\s+")
        val POST_PATH_REGEX = Regex("""(?:^|/)posts?/(\d+)(?:\.json)?/?$""")
        val TAG_FIELDS = listOf(
            "tag_string_general",
            "tag_string_character",
            "tag_string_copyright",
            "tag_string_artist",
            "tag_string_meta",
        )
        val NON_IMAGE_EXTENSIONS = setOf(
            "mp4",
            "webm",
            "zip",
            "m4v",
            "mov",
            "avi",
            "mkv",
        )
    }
}
