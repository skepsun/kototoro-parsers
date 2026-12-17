package org.skepsun.kototoro.parsers.site.all

import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentSourceParser
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.core.PagedContentParser
import org.skepsun.kototoro.parsers.exception.NotFoundException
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
import org.skepsun.kototoro.parsers.util.parseHtml
import org.skepsun.kototoro.parsers.util.toAbsoluteUrl
import org.skepsun.kototoro.parsers.util.urlDecode
import org.skepsun.kototoro.parsers.util.urlEncoded
import java.util.EnumSet
import java.util.Locale

/**
 * Gelbooru（gelbooru.com）图集站点。
 *
 * 站点能力：
 * - 列表/搜索：使用 HTML 列表页 `index.php?page=post&s=list&tags=...&pid=...`，每页 42 条。
 *   多个普通 tag、`-tag` 排除、`rating:*` / `-rating:*`、`sort:*` 可组合；搜索词按空白拆分为 tag。
 *   匿名 DAPI JSON 返回 401，因此完全走公开 HTML 页面，不绕过登录或反爬验证。
 * - 排序：默认按 ID 倒序（NEWEST）；支持 NEWEST_ASC（`sort:id:asc`）、UPDATED / UPDATED_ASC
 *   （`sort:updated` / `sort:updated:asc`）、RATING / RATING_ASC（`sort:score` / `sort:score:asc`）。
 *   无筛选时列表使用 `tags=all`，但 `all` 不能与其他条件或排序同时出现。
 * - 分级：`general` / `sensitive` 映射为 SAFE，`questionable` 为 SUGGESTIVE，`explicit` 为 ADULT。
 *   站点不支持正向多选 `rating:g,s`，因此多选时使用已验证有效的 `-rating:*` 排除写法。
 * - 标签：详情页解析 `#tag-list` 的分类链接，`key` 为 URL 解码后的 slug，`title` 为显示名；
 *   筛选项从热门标签页动态获取并过滤 deprecated 标签，按解析器实例缓存。
 * - 视频帖：列表通过缩略图 `img.webm` 过滤纯视频帖；详情/阅读页遇到视频或非图片帖会抛带上下文的
 *   [ParseException]，不存在或重定向回列表页的帖子抛 [NotFoundException]。
 * - 防盗链：图片 CDN 必须带 `Referer: https://gelbooru.com/`，否则 302 到 hotlink.php。
 *   页面 headers 与 [intercept] 统一补齐 Referer。
 * - 登录：站点有账号体系但匿名即可浏览列表、搜索、详情与图片；本解析器不实现登录。
 */
@ContentSourceParser("GELBOORU", "Gelbooru", type = ContentType.IMAGE_SET)
internal class Gelbooru(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.GELBOORU, PAGE_SIZE) {

    override val configKeyDomain = ConfigKey.Domain(DOMAIN)

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.NEWEST,
        SortOrder.NEWEST_ASC,
        SortOrder.UPDATED,
        SortOrder.UPDATED_ASC,
        SortOrder.RATING,
        SortOrder.RATING_ASC,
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

    @Volatile
    private var cachedPopularTags: Set<ContentTag>? = null

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override suspend fun getFilterOptions(): ContentListFilterOptions {
        return ContentListFilterOptions(
            availableTags = loadPopularTags(),
            availableContentRating = EnumSet.of(
                ContentRating.SAFE,
                ContentRating.SUGGESTIVE,
                ContentRating.ADULT,
            ),
            availableContentTypes = EnumSet.of(ContentType.IMAGE_SET),
        )
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        if (page < 1 || page > MAX_PAGE) {
            return emptyList()
        }
        val url = listUrl(page, order, filter)
        val document = fetchHtml(url)
        return parseList(document, url)
    }

    override suspend fun getDetails(manga: Content): Content {
        val postId = postIdFromUrl(manga.url)
        val url = detailUrl(postId)
        val document = fetchHtml(url)
        val detail = parseDetail(document, postId, url)
        val chapter = ContentChapter(
            id = manga.id,
            title = null,
            number = 1f,
            volume = 0,
            url = manga.url,
            scanlator = null,
            uploadDate = 0L,
            branch = null,
            source = source,
        )
        return manga.copy(
            title = "Post #${detail.postId}",
            coverUrl = detail.previewUrl ?: detail.originalUrl,
            largeCoverUrl = detail.originalUrl,
            tags = detail.tags.ifEmpty { manga.tags },
            authors = detail.authors.ifEmpty { manga.authors },
            contentRating = detail.contentRating ?: manga.contentRating,
            chapters = listOf(chapter),
        )
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val postId = postIdFromUrl(chapter.url)
        val url = detailUrl(postId)
        val document = fetchHtml(url)
        val detail = parseDetail(document, postId, url)
        return listOf(
            ContentPage(
                id = generateUid("post/$postId#page:1"),
                url = detail.originalUrl,
                preview = detail.previewUrl ?: detail.originalUrl,
                headers = imageHeaders(detail.originalUrl),
                source = source,
            ),
        )
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.header("Referer") != null) {
            return chain.proceed(request)
        }
        val referer = refererForHost(request.url.host) ?: return chain.proceed(request)
        return chain.proceed(
            request.newBuilder()
                .header("Referer", referer)
                .build(),
        )
    }

    internal fun listUrl(page: Int, order: SortOrder, filter: ContentListFilter): String {
        val tags = buildTags(order, filter)
        val pid = (page - 1) * PAGE_SIZE
        return "${baseUrl()}index.php?page=post&s=list&tags=${tags.urlEncoded()}&pid=$pid"
    }

    private fun buildTags(order: SortOrder, filter: ContentListFilter): String {
        val tags = LinkedHashSet<String>()
        filter.query?.trim()?.takeIf { it.isNotEmpty() }?.let { query ->
            query.split(WHITESPACE)
                .filterTo(tags) { it.isNotEmpty() }
        }
        filter.tags.forEach { tag ->
            val key = tag.key.trim()
            if (key.isNotEmpty()) {
                tags.add(key)
            }
        }
        filter.tagsExclude.forEach { tag ->
            val key = tag.key.trim()
            if (key.isNotEmpty()) {
                tags.add(if (key.startsWith('-')) key else "-$key")
            }
        }
        tags.addAll(buildRatingTags(filter.contentRating))
        buildOrderTag(order)?.let(tags::add)
        return if (tags.isEmpty()) {
            "all"
        } else {
            tags.joinToString(" ")
        }
    }

    private fun buildRatingTags(ratings: Set<ContentRating>): List<String> {
        if (ratings.isEmpty() || ratings.containsAll(ALL_RATINGS)) {
            return emptyList()
        }
        val safe = ContentRating.SAFE in ratings
        val suggestive = ContentRating.SUGGESTIVE in ratings
        val adult = ContentRating.ADULT in ratings
        return when {
            safe && suggestive && adult -> emptyList()
            safe && suggestive -> listOf("-rating:explicit")
            safe && adult -> listOf("-rating:questionable")
            suggestive && adult -> listOf("-rating:general", "-rating:sensitive")
            safe -> listOf("-rating:questionable", "-rating:explicit")
            suggestive -> listOf("rating:questionable")
            adult -> listOf("rating:explicit")
            else -> emptyList()
        }
    }

    private fun buildOrderTag(order: SortOrder): String? = when (order) {
        SortOrder.NEWEST_ASC -> "sort:id:asc"
        SortOrder.UPDATED -> "sort:updated"
        SortOrder.UPDATED_ASC -> "sort:updated:asc"
        SortOrder.RATING -> "sort:score"
        SortOrder.RATING_ASC -> "sort:score:asc"
        else -> null
    }

    private suspend fun loadPopularTags(): Set<ContentTag> {
        cachedPopularTags?.let { return it }
        val url = tagsUrl()
        val document = fetchHtml(url)
        val tags = parsePopularTags(document, url)
        cachedPopularTags = tags
        return tags
    }

    private fun tagsUrl(): String =
        "${baseUrl()}index.php?page=tags&s=list&sort=desc&order_by=index_count"

    private fun parsePopularTags(document: Document, requestUrl: String): Set<ContentTag> {
        val table = document.selectFirst("table.highlightable")
            ?: throw ParseException("Gelbooru: tag list table not found", requestUrl)
        val tags = LinkedHashSet<ContentTag>()
        for (anchor in table.select("tr td span a[href]")) {
            val typeSpan = anchor.parent()
                ?.takeIf { span -> span.classNames().any { it.startsWith("tag-type-") } }
                ?: continue
            if (typeSpan.hasClass("tag-type-deprecated")) {
                continue
            }
            val slug = tagSlugFromHref(anchor.attr("href")) ?: continue
            val title = anchor.text().trim().ifEmpty { slug }
            tags.add(ContentTag(title = title, key = slug, source = source))
            if (tags.size >= POPULAR_TAGS_LIMIT) {
                break
            }
        }
        return tags
    }

    private fun parseList(document: Document, requestUrl: String): List<Content> {
        val container = document.selectFirst(".thumbnail-container")
            ?: throw ParseException("Gelbooru: post list container not found", requestUrl)
        val articles = container.select("article.thumbnail-preview")
        return buildList(articles.size) {
            for (article in articles) {
                parseListArticle(article, requestUrl)?.let(::add)
            }
        }
    }

    private fun parseListArticle(article: Element, requestUrl: String): Content? {
        val anchor = article.selectFirst("a[href]")
            ?: throw ParseException("Gelbooru: post card is missing a link", requestUrl)
        val postId = postIdFromHref(anchor.attr("href"))
            ?: postIdFromAnchorId(anchor.attr("id"))
            ?: throw ParseException("Gelbooru: missing post id", requestUrl)
        val image = article.selectFirst("img")
            ?: throw ParseException("Gelbooru: post $postId thumbnail is missing", requestUrl)
        if (isNonImageThumbnail(image)) {
            return null
        }
        val thumbnailUrl = resolveMediaUrl(image.attr("src").ifEmpty { image.attr("data-src") })
            ?: throw ParseException("Gelbooru: post $postId thumbnail url is missing", requestUrl)
        val titleAttr = image.attr("title")
        val path = "post/$postId"
        return Content(
            id = generateUid(path),
            title = "Post #$postId",
            altTitles = emptySet(),
            url = path,
            publicUrl = detailUrl(postId),
            rating = RATING_UNKNOWN,
            contentRating = ratingFromString(TITLE_RATING_REGEX.find(titleAttr)?.groupValues?.getOrNull(1)),
            coverUrl = thumbnailUrl,
            tags = parseTitleTags(titleAttr),
            state = null,
            authors = emptySet(),
            largeCoverUrl = thumbnailUrl,
            source = source,
        )
    }

    private fun parseTitleTags(titleAttr: String): Set<ContentTag> {
        val tags = LinkedHashSet<ContentTag>()
        for (token in titleAttr.split(WHITESPACE)) {
            if (token.isEmpty() || META_TOKEN_REGEX.matches(token)) {
                continue
            }
            tags.add(ContentTag(title = token, key = token, source = source))
        }
        return tags
    }

    private fun isNonImageThumbnail(image: Element): Boolean {
        return image.classNames().any { className ->
            val normalized = className.lowercase(Locale.ROOT)
            normalized in NON_IMAGE_EXTENSIONS || normalized == "video"
        }
    }

    private fun parseDetail(document: Document, requestedId: Long, requestUrl: String): GelbooruPostDetail {
        val section = document.selectFirst("section.image-container")
        val originalLink = findOriginalLink(document)
        if (section == null) {
            if (isVideoPage(document, originalLink)) {
                throw ParseException("Gelbooru: post $requestedId is not an image", requestUrl)
            }
            if (document.selectFirst(".thumbnail-container, #image-list, .image-list") != null) {
                throw NotFoundException("Gelbooru: post $requestedId not found", requestUrl)
            }
            throw ParseException("Gelbooru: post $requestedId image container not found", requestUrl)
        }

        val fileExtension = section.attr("data-file-ext")
            .trim()
            .lowercase(Locale.ROOT)
            .removePrefix(".")
        if (fileExtension.isNotEmpty() && fileExtension in NON_IMAGE_EXTENSIONS) {
            throw ParseException(
                "Gelbooru: post $requestedId is not a supported image (.$fileExtension)",
                requestUrl,
            )
        }
        val imageElement = document.selectFirst("img#image")
        val primaryOriginalCandidates = sequenceOf(
            section.attr("data-file-url"),
            originalLink,
        ).mapNotNull(::resolveMediaUrl)
            .toList()
        if (primaryOriginalCandidates.any(::isNonImageUrl)) {
            throw ParseException(
                "Gelbooru: post $requestedId is not a supported image",
                requestUrl,
            )
        }
        val originalCandidates = primaryOriginalCandidates + sequenceOf(
            section.attr("data-large-file-url"),
            imageElement?.attr("src"),
        ).mapNotNull(::resolveMediaUrl)
            .toList()
        val originalUrl = originalCandidates.firstOrNull { !isNonImageUrl(it) }
        if (originalUrl == null) {
            if (originalCandidates.any(::isNonImageUrl)) {
                throw ParseException("Gelbooru: post $requestedId is not a supported image", requestUrl)
            }
            throw ParseException("Gelbooru: post $requestedId image url is missing", requestUrl)
        }

        val previewUrl = sequenceOf(
            section.attr("data-preview-file-url"),
            imageElement?.attr("src"),
            section.attr("data-large-file-url"),
            originalUrl,
        ).mapNotNull(::resolveMediaUrl)
            .firstOrNull { !isNonImageUrl(it) }

        val (tags, authors) = parseDetailTags(document, section)
        val detailId = section.attr("data-id").toLongOrNull()?.takeIf { it > 0L } ?: requestedId
        return GelbooruPostDetail(
            postId = detailId,
            originalUrl = originalUrl,
            previewUrl = previewUrl,
            contentRating = ratingFromString(section.attr("data-rating")),
            tags = tags,
            authors = authors,
        )
    }

    private fun parseDetailTags(
        document: Document,
        section: Element,
    ): Pair<Set<ContentTag>, Set<String>> {
        val tags = LinkedHashSet<ContentTag>()
        val authors = LinkedHashSet<String>()
        for (item in document.select("#tag-list li")) {
            val anchor = item.select("a[href]")
                .firstOrNull { it.attr("href").contains("tags=") }
                ?: continue
            val slug = tagSlugFromHref(anchor.attr("href")) ?: continue
            val title = anchor.text().trim().ifEmpty { slug }
            tags.add(ContentTag(title = title, key = slug, source = source))
            if (item.hasClass("tag-type-artist")) {
                authors.add(title)
            }
        }
        if (tags.isEmpty()) {
            for (slug in section.attr("data-tags").split(WHITESPACE)) {
                if (slug.isNotEmpty()) {
                    tags.add(ContentTag(title = slug, key = slug, source = source))
                }
            }
        }
        return tags to authors
    }

    private fun findOriginalLink(document: Document): String? {
        return document.select("a[href]")
            .firstOrNull { it.text().trim().equals("Original image", ignoreCase = true) }
            ?.attr("href")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    }

    private fun isVideoPage(document: Document, originalLink: String?): Boolean {
        return document.selectFirst("#gelcomVideoPlayer, video.gelcomVideoPlayer") != null ||
            isNonImageUrl(originalLink)
    }

    private fun tagSlugFromHref(href: String): String? {
        val query = href.substringAfter('?', missingDelimiterValue = "").substringBefore('#')
        if (query.isEmpty()) {
            return null
        }
        val raw = query.split('&')
            .firstOrNull { it.startsWith("tags=") }
            ?.substringAfter("tags=")
            ?: return null
        if (raw.isEmpty()) {
            return null
        }
        return raw.urlDecode().takeIf { it.isNotBlank() }
    }

    private fun postIdFromHref(href: String): Long? {
        val id = VIEW_ID_REGEX.find(href)?.groupValues?.getOrNull(1)?.toLongOrNull()
        return id?.takeIf { it > 0L }
    }

    private fun postIdFromAnchorId(anchorId: String): Long? {
        val match = ANCHOR_ID_REGEX.matchEntire(anchorId) ?: return null
        return match.groupValues[1].toLongOrNull()?.takeIf { it > 0L }
    }

    private fun postIdFromUrl(url: String): Long {
        val match = VIEW_ID_REGEX.find(url) ?: POST_PATH_REGEX.find(url)
        val postId = match?.groupValues?.getOrNull(1)?.toLongOrNull()
        if (postId == null || postId <= 0L) {
            throw ParseException("Gelbooru: invalid post url", url.toAbsoluteUrl(domain))
        }
        return postId
    }

    private fun resolveMediaUrl(raw: String?): String? {
        val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return when {
            value.startsWith("https://", ignoreCase = true) -> value
            value.startsWith("http://", ignoreCase = true) -> value
            value.startsWith("//") -> "https:$value"
            value.startsWith('/') -> "https://$domain$value"
            SCHEME_REGEX.containsMatchIn(value) -> null
            else -> "https://$domain/$value"
        }
    }

    private fun isNonImageUrl(raw: String?): Boolean {
        val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val path = value.substringBefore('#').substringBefore('?')
        val extension = path.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return extension in NON_IMAGE_EXTENSIONS
    }

    private fun ratingFromString(value: String?): ContentRating? {
        return when (value?.trim()?.lowercase(Locale.ROOT)) {
            "general", "g", "sensitive", "s" -> ContentRating.SAFE
            "questionable", "q" -> ContentRating.SUGGESTIVE
            "explicit", "e" -> ContentRating.ADULT
            else -> null
        }
    }

    private fun imageHeaders(imageUrl: String): Map<String, String> {
        val referer = imageUrl.toHttpUrlOrNull()?.host?.let(::refererForHost)
            ?: "https://$domain/"
        return mapOf("Referer" to referer)
    }

    private fun refererForHost(host: String): String? {
        val normalized = host.lowercase(Locale.ROOT)
        val configured = domain.lowercase(Locale.ROOT)
        return when {
            normalized == configured || normalized.endsWith(".$configured") -> "https://$domain/"
            normalized == CDN_DOMAIN || normalized.endsWith(".$CDN_DOMAIN") -> "https://$CDN_DOMAIN/"
            else -> null
        }
    }

    private fun detailUrl(postId: Long): String =
        "${baseUrl()}index.php?page=post&s=view&id=$postId"

    private fun baseUrl(): String = "https://$domain/"

    private suspend fun fetchHtml(url: String): Document {
        val headers = getRequestHeaders().newBuilder()
            .add("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .add("Accept-Language", "en-US,en;q=0.9")
            .build()
        return webClient.httpGet(url, headers).parseHtml()
    }

    private data class GelbooruPostDetail(
        val postId: Long,
        val originalUrl: String,
        val previewUrl: String?,
        val contentRating: ContentRating?,
        val tags: Set<ContentTag>,
        val authors: Set<String>,
    )

    private companion object {
        const val DOMAIN = "gelbooru.com"
        const val CDN_DOMAIN = "gelbooru.com"
        const val PAGE_SIZE = 42
        const val MAX_PAGE = 1000
        const val POPULAR_TAGS_LIMIT = 50

        val WHITESPACE = Regex("\\s+")
        val SCHEME_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:")
        val VIEW_ID_REGEX = Regex("""[?&]id=(\d+)""", RegexOption.IGNORE_CASE)
        val POST_PATH_REGEX = Regex("""(?:^|/)post/(\d+)(?:[/?#]|$)""")
        val ANCHOR_ID_REGEX = Regex("""p(\d+)""")
        val TITLE_RATING_REGEX = Regex("""(?:^|\s)rating:([A-Za-z]+)(?:\s|$)""")
        val META_TOKEN_REGEX = Regex("""^(?:score:-?\d+|rating:[A-Za-z]+)$""")
        val ALL_RATINGS: Set<ContentRating> = EnumSet.allOf(ContentRating::class.java)
        val NON_IMAGE_EXTENSIONS = setOf(
            "mp4",
            "webm",
            "m4v",
            "mov",
            "avi",
            "mkv",
            "mpg",
            "mpeg",
            "ogv",
            "gifv",
            "zip",
            "rar",
            "7z",
            "swf",
        )
    }
}
