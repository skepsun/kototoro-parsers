package org.skepsun.kototoro.parsers.site.all

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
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
import org.skepsun.kototoro.parsers.util.parseRaw
import org.skepsun.kototoro.parsers.util.toAbsoluteUrl
import org.skepsun.kototoro.parsers.util.urlEncoded
import java.util.EnumSet
import java.util.Locale

/**
 * yande.re（Moebooru）图集站点。
 *
 * 站点能力：
 * - 列表/搜索：统一使用 `GET /post.json`，`tags` 为空格分隔的查询词；支持多标签、排除标签
 *   （`-tag`）、服务端搜索及搜索与筛选/排序组合，标签数量上限由站点服务端决定。
 * - 排序：默认按发布时间倒序（NEWEST）；RATING 对应 `order:score`。Moebooru 没有收藏数排序。
 * - 分级：`s` 为 SAFE，`q` 为 SUGGESTIVE，`e` 为 ADULT。Moebooru 的 `rating:` 只取最后一个值且
 *   不支持逗号列表，因此单选映射为 `rating:x`；两两组合等价于排除未选中的那一级
 *   （例如 SAFE+SUGGESTIVE 映射为 `-rating:e`）；三级全选或未选时不加分级条件。
 * - 标签列表：`GET /tag.json?order=count&limit=50` 动态获取热门标签并按实例缓存。
 * - 详情：`GET /post.json?tags=id:{id}` 返回单元素数组，一个帖子作为 1 章 1 页图集；
 *   封面优先 `preview_url`/`sample_url`，原图按 `file_url` → `jpeg_url` → `sample_url` 回退。
 * - 登录：站点有账号体系，但匿名 JSON API 可完整公开浏览，无需登录，本解析器不实现登录，
 *   也不绕过任何权限或反爬验证。
 * - 域名：仅使用 `yande.re`，未发现可互相替代的官方镜像。
 */
@ContentSourceParser("YANDERE", "yande.re", "", type = ContentType.IMAGE_SET)
internal class Yandere(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.YANDERE, PAGE_SIZE) {

    override val configKeyDomain = ConfigKey.Domain("yande.re")

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.KOTOTORO)

    @Volatile
    private var cachedPopularTags: Set<ContentTag>? = null

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.NEWEST,
        SortOrder.RATING,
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
        if (page < 1) {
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
            throw ParseException("Yandere: invalid post entry", url, e)
        }
    }

    override suspend fun getDetails(manga: Content): Content {
        val postId = postIdFromUrl(manga.url)
        val url = postJsonUrl(postId)
        val json = fetchDetailPost(postId, url)
        val chapter = ContentChapter(
            id = manga.id,
            title = null,
            number = 1f,
            volume = 0,
            url = manga.url,
            scanlator = null,
            uploadDate = json.parseCreatedAt(),
            branch = null,
            source = source,
        )
        val tags = json.parseTags()
        val authors = json.parseAuthors()
        val cover = json.coverUrl()
        val large = json.largeCoverUrl()
        return manga.copy(
            title = "Post #$postId",
            coverUrl = cover ?: manga.coverUrl,
            largeCoverUrl = large ?: cover ?: manga.largeCoverUrl,
            tags = tags.ifEmpty { manga.tags },
            authors = authors.ifEmpty { manga.authors },
            contentRating = json.contentRating() ?: manga.contentRating,
            chapters = listOf(chapter),
        )
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val postId = postIdFromUrl(chapter.url)
        val url = postJsonUrl(postId)
        val json = fetchDetailPost(postId, url)
        val imageUrl = json.resolveImageUrl()
            ?: throw ParseException("Yandere: post image url is missing", url)
        val preview = json.coverUrl()
        return listOf(
            ContentPage(
                id = generateUid("post/$postId#page:1"),
                url = imageUrl,
                preview = preview,
                headers = null,
                source = source,
            ),
        )
    }

    internal fun listUrl(page: Int, order: SortOrder, filter: ContentListFilter): String {
        val tags = buildSearchTags(order, filter)
        return postsUrl(page, tags)
    }

    private fun postsUrl(page: Int, tags: String): String {
        return "https://$domain/post.json?page=$page&limit=$PAGE_SIZE&tags=${tags.urlEncoded()}"
    }

    private fun postJsonUrl(postId: Long): String {
        return "https://$domain/post.json?tags=id:$postId"
    }

    private suspend fun loadPopularTags(): Set<ContentTag> {
        cachedPopularTags?.let { return it }
        val url = "https://$domain/tag.json?order=count&limit=$POPULAR_TAGS_LIMIT"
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

    private fun buildSearchTags(order: SortOrder, filter: ContentListFilter): String {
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
        buildOrderTag(order)?.let(tags::add)
        return tags.joinToString(" ")
    }

    /**
     * Moebooru 的查询解析只保留最后一个 `rating:` 的首字符，因此不能拼接 `rating:s,q`。
     * 三个分级全选等价于不过滤；两两组合用排除未选分级表达，与站点 SQL 语义一致。
     */
    private fun buildRatingTag(ratings: Set<ContentRating>): String? {
        val selected = ratings.filterTo(EnumSet.noneOf(ContentRating::class.java)) {
            it == ContentRating.SAFE || it == ContentRating.SUGGESTIVE || it == ContentRating.ADULT
        }
        return when (selected.size) {
            0, 3 -> null
            1 -> when (selected.first()) {
                ContentRating.SAFE -> "rating:s"
                ContentRating.SUGGESTIVE -> "rating:q"
                ContentRating.ADULT -> "rating:e"
                else -> null
            }
            else -> {
                val missing = when {
                    ContentRating.SAFE !in selected -> "s"
                    ContentRating.SUGGESTIVE !in selected -> "q"
                    else -> "e"
                }
                "-rating:$missing"
            }
        }
    }

    private fun buildOrderTag(order: SortOrder): String? = when (order) {
        SortOrder.RATING -> "order:score"
        else -> null
    }

    private suspend fun fetchJson(url: String): String {
        val headers = getRequestHeaders().newBuilder()
            .add("Accept", "application/json")
            .build()
        return webClient.httpGet(url, headers).parseRaw()
    }

    private fun parseJsonArray(body: String, url: String): JSONArray {
        val trimmed = body.trim()
        if (trimmed.startsWith("{")) {
            val error = try {
                JSONObject(trimmed)
            } catch (e: JSONException) {
                throw ParseException("Yandere: invalid JSON response", url, e)
            }
            val reason = error.getStringOrNull("reason")
                ?: error.getStringOrNull("message")
                ?: error.getStringOrNull("error")
            val failed = error.has("success") && !error.getBooleanOrDefault("success", true)
            if (failed || reason != null) {
                val shortMessage = if (reason != null) {
                    "Yandere API error: $reason"
                } else {
                    "Yandere API error"
                }
                throw ParseException(shortMessage, url)
            }
            throw ParseException("Yandere: unexpected JSON object response", url)
        }
        return try {
            JSONArray(trimmed)
        } catch (e: JSONException) {
            throw ParseException("Yandere: invalid JSON response", url, e)
        }
    }

    private suspend fun fetchDetailPost(postId: Long, url: String): JSONObject {
        val array = parseJsonArray(fetchJson(url), url)
        if (array.length() == 0) {
            throw ParseException("Yandere: post not found", url)
        }
        val json = try {
            array.getJSONObject(0)
        } catch (e: JSONException) {
            throw ParseException("Yandere: invalid post entry", url, e)
        }
        val detailId = json.requirePostId(url)
        if (detailId != postId) {
            throw ParseException("Yandere: post id mismatch: expected $postId, got $detailId", url)
        }
        return json
    }

    private fun parseListPost(json: JSONObject, requestUrl: String): Content? {
        val id = json.requirePostId(requestUrl)
        val cover = json.coverUrl()
        val large = json.largeCoverUrl()
        if (cover == null && large == null) {
            return null
        }
        val path = "post/show/$id"
        return Content(
            id = generateUid("post/$id"),
            title = "Post #$id",
            altTitles = emptySet(),
            url = path,
            publicUrl = path.toAbsoluteUrl(domain),
            rating = RATING_UNKNOWN,
            contentRating = json.contentRating(),
            coverUrl = cover,
            tags = json.parseTags(),
            state = null,
            authors = json.parseAuthors(),
            largeCoverUrl = large,
            source = source,
        )
    }

    private fun JSONObject.requirePostId(url: String): Long {
        val id = getLongOrDefault("id", 0L)
        if (id <= 0L) {
            throw ParseException("Yandere: missing post id", url)
        }
        return id
    }

    private fun JSONObject.contentRating(): ContentRating? {
        return when (getStringOrNull("rating")?.trim()?.lowercase(Locale.ROOT)) {
            "g", "s" -> ContentRating.SAFE
            "q" -> ContentRating.SUGGESTIVE
            "e" -> ContentRating.ADULT
            else -> null
        }
    }

    private fun JSONObject.parseTags(): Set<ContentTag> {
        val raw = getStringOrNull("tags") ?: return emptySet()
        return raw.split(WHITESPACE)
            .asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .mapTo(LinkedHashSet()) { ContentTag(it, it, source) }
    }

    private fun JSONObject.parseAuthors(): Set<String> {
        val author = getStringOrNull("author")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return emptySet()
        return setOf(author)
    }

    private fun JSONObject.parseCreatedAt(): Long {
        val seconds = getLongOrDefault("created_at", 0L)
        if (seconds <= 0L || seconds > Long.MAX_VALUE / 1000L) {
            return 0L
        }
        return seconds * 1000L
    }

    private fun JSONObject.coverUrl(): String? {
        return resolveMediaUrl(getStringOrNull("preview_url"))
            ?: resolveMediaUrl(getStringOrNull("sample_url"))
            ?: resolveMediaUrl(getStringOrNull("file_url"))
            ?: resolveMediaUrl(getStringOrNull("jpeg_url"))
    }

    private fun JSONObject.largeCoverUrl(): String? {
        return resolveMediaUrl(getStringOrNull("sample_url"))
            ?: resolveMediaUrl(getStringOrNull("file_url"))
            ?: resolveMediaUrl(getStringOrNull("preview_url"))
            ?: resolveMediaUrl(getStringOrNull("jpeg_url"))
    }

    private fun JSONObject.resolveImageUrl(): String? {
        return resolveMediaUrl(getStringOrNull("file_url"))
            ?: resolveMediaUrl(getStringOrNull("jpeg_url"))
            ?: resolveMediaUrl(getStringOrNull("sample_url"))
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

    private fun postIdFromUrl(url: String): Long {
        val absoluteUrl = url.toAbsoluteUrl(domain)
        val showMatch = POST_SHOW_REGEX.find(url)
        val id = showMatch?.groupValues?.getOrNull(1)?.toLongOrNull()
            ?: parsePostJsonId(url)
        if (id == null || id <= 0L) {
            throw ParseException("Yandere: invalid post url", absoluteUrl)
        }
        return id
    }

    private fun parsePostJsonId(url: String): Long? {
        val query = url.substringAfter("post.json?", "").substringBefore('#')
        if (query.isEmpty() || !url.contains("post.json?")) {
            return null
        }
        val tagsParam = query.split('&')
            .firstOrNull { it.startsWith("tags=") }
            ?.removePrefix("tags=")
            ?: return null
        val value = tagsParam.replace("%3A", ":", ignoreCase = true)
        return POST_JSON_ID_REGEX.find(value)?.groupValues?.getOrNull(1)?.toLongOrNull()
    }

    private companion object {
        const val PAGE_SIZE = 20
        const val POPULAR_TAGS_LIMIT = 50

        val WHITESPACE = Regex("\\s+")
        val POST_SHOW_REGEX = Regex("""(?:^|/)post/show/(\d+)(?:[/?#]|$)""", RegexOption.IGNORE_CASE)
        val POST_JSON_ID_REGEX = Regex("""(?:^|\s)id:(\d+)(?:\s|$)""", RegexOption.IGNORE_CASE)
    }
}
