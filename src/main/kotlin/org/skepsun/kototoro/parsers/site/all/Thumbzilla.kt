package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import org.jsoup.Jsoup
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
import org.skepsun.kototoro.parsers.model.ContentTagGroup
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid
import org.skepsun.kototoro.parsers.util.parseHtml
import org.skepsun.kototoro.parsers.util.toAbsoluteUrl
import org.skepsun.kototoro.parsers.util.urlEncoded
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import java.util.EnumSet
import java.util.LinkedHashSet

/**
 * Thumbzilla 视频解析器（HTML SSR + 详情页 `mediaDefinitions` 媒体接口）。
 *
 * 站点协议:
 * - 列表页：浏览 `/most_viewed/`（默认 Popular）、`/top_rated/`（Rating）与 `/browse/time/`（Date）；
 *   分类 `/category/{slug}/`（Popular 默认，另有 `/views/`、`/rating/`、`/time/`）；
 *   标签 `/porntags/{slug}/`（Relevance 默认，另有 `/views/`、`/rating/`、`/time/`）；
 *   搜索 `/search/?query=…`（Relevance 默认，另有 `/search/views/`、`/search/rating/`、`/search/date/`）。
 *   分页统一追加 `?page=N`。站内另有 Duration 排序，但 [SortOrder] 没有对应枚举，因此未暴露。
 * - 结果容器：浏览为 `div[data-testid=videoListing]`，分类为
 *   `div[data-testid=recommendedCategoryVideoListing]`，搜索与标签为 `div[data-testid=searchResults]`，
 *   只解析容器内的 `article.video-box`，避免把页头/推荐区块当结果。
 * - 404：搜索垃圾词、越界页返回 404 空页，按空结果处理；不存在的分类/标签首页与未知视频 404 抛
 *   [NotFoundException]。标签 404 页面可能带推荐卡，因此必须在解析前拦截 404。
 * - 详情：`/watch/{id}/`。标题、封面、上传者、时长、播放量与上传时间取自页面可见文本和 JSON-LD；
 *   标签只取 `#watch-container .videoTags` 内的分类（`cat:`）与普通标签（`tag:`），不解析页头或推荐区。
 *   播放地址在 `mediaDefinitions` JSON 数组中，按顺序优先取 `format=mp4` 的 `/media/mp4/` 接口，
 *   没有 MP4 定义时才回退 `/media/hls/` 的 HLS master。接口返回的 MP4/HLS 直链含短时签名令牌，
 *   所以 [getPages] 每次现取详情页与媒体接口，不缓存。MP4 直链必须携带详情页 Referer 与 User-Agent，
 *   否则 CDN 返回 410；HLS master 不在此处拉取，交给播放器处理。
 *
 * 登录: 公开视频无需登录即可观看，账号只提供收藏、历史等个人功能；本解析器不实现登录，
 * 也不绕过会员、年龄或验证码限制。
 * 域名: 实测可用域名为 `www.thumbzilla.com`，所有请求只使用 [domain]。
 */
@ContentSourceParser("THUMBZILLA", "Thumbzilla", type = ContentType.HENTAI_VIDEO)
internal class Thumbzilla(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.THUMBZILLA, pageSize = PAGE_SIZE) {

    override val configKeyDomain = ConfigKey.Domain("www.thumbzilla.com")

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    /**
     * 站点浏览页无参路径是 Popular（最多观看），对应 [SortOrder.POPULARITY]；
     * 搜索与标签页无参路径是相关度，调用方会按 [SortOrder.RELEVANCE] 映射到无参路径。
     */
    override val defaultSortOrder: SortOrder = SortOrder.POPULARITY

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.RELEVANCE,
        SortOrder.NEWEST,
        SortOrder.POPULARITY,
        SortOrder.RATING,
    )

    override val filterCapabilities: ContentListFilterCapabilities
        get() = ContentListFilterCapabilities(
            isSearchSupported = true,
            // 搜索页与分类/标签页是互斥入口，关键词不能与标签筛选叠加。
            isSearchWithFiltersSupported = false,
            isMultipleTagsSupported = false,
            isTagsExclusionSupported = false,
            isYearSupported = false,
            isYearRangeSupported = false,
            isOriginalLocaleSupported = false,
            isAuthorSearchSupported = false,
        )

    override fun getRequestHeaders(): Headers = Headers.Builder()
        .add("User-Agent", config[userAgentKey])
        .add("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8")
        .add("Accept-Language", "en-US,en;q=0.9")
        // 封面图片 CDN 有防盗链：无站点 Referer 会返回 403。
        .add("Referer", "https://$domain/")
        .build()

    private val filterOptionsMutex = Mutex()

    @Volatile
    private var filterOptionsCache: CachedFilterOptions? = null

    private class CachedFilterOptions(
        val domain: String,
        val options: ContentListFilterOptions,
        val loadedAt: Long,
    )

    private data class FilterTarget(
        val prefix: String,
        val slug: String,
    )

    private data class MediaStream(
        val quality: Int,
        val url: String,
    )

    private data class JsonLdData(
        val video: JSONObject?,
        val authors: Set<String>,
    )

    // region list

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        if (page <= 0) {
            return emptyList()
        }
        val isSearch = isSearchRequest(filter)
        val isTagListing = filter.tags.singleOrNull()?.key?.startsWith(TAG_PREFIX) == true
        val url = buildListUrl(page, order, filter)
        val doc = try {
            webClient.httpGet(url, getRequestHeaders()).parseHtml()
        } catch (e: NotFoundException) {
            // 搜索无结果、越界页和标签 404 页可能仍带推荐卡，统一视为空结果。
            if (isSearch || page > 1) {
                return emptyList()
            }
            throw e
        }
        if (isNotFoundDocument(doc)) {
            if (isSearch || page > 1) {
                return emptyList()
            }
            throw NotFoundException("Thumbzilla: page not found", url)
        }
        return parseListPage(doc, isSearchLayout = isSearch || isTagListing)
    }

    private fun isSearchRequest(filter: ContentListFilter): Boolean = !filter.query.isNullOrBlank()

    internal fun buildListUrl(page: Int, order: SortOrder, filter: ContentListFilter): String {
        validateFilter(filter)
        val safePage = page.coerceAtLeast(1)
        val query = filter.query?.trim().orEmpty()
        val tagKey = filter.tags.singleOrNull()?.key
        if (query.isNotEmpty() && tagKey != null) {
            throw ParseException("Thumbzilla: search query cannot be combined with tags", baseUrl())
        }
        val path: String
        val params = ArrayList<String>(2)
        when {
            query.isNotEmpty() -> {
                path = searchPath(order)
                params += "query=${query.urlEncoded()}"
            }
            tagKey == null -> path = browsePath(order)
            else -> path = tagPath(parseFilterTarget(tagKey), order)
        }
        if (safePage > 1) {
            params += "page=$safePage"
        }
        val suffix = if (params.isEmpty()) "" else "?" + params.joinToString("&")
        return "https://$domain$path$suffix"
    }

    private fun validateFilter(filter: ContentListFilter) {
        if (filter.tagsExclude.isNotEmpty()) {
            throw ParseException("Thumbzilla: tag exclusion is not supported", baseUrl())
        }
        if (filter.tags.size > 1) {
            throw ParseException(
                "Thumbzilla: multiple tags are not supported (${filter.tags.size} given)",
                baseUrl(),
            )
        }
        filter.tags.singleOrNull()?.key?.let(::parseFilterTarget)
        val query = filter.query?.trim().orEmpty()
        if (query.isNotEmpty() && filter.tags.isNotEmpty()) {
            throw ParseException("Thumbzilla: search query cannot be combined with tags", baseUrl())
        }
    }

    private fun parseFilterTarget(tagKey: String): FilterTarget {
        val target = when {
            tagKey.startsWith(CATEGORY_PREFIX) -> FilterTarget(CATEGORY_PREFIX, tagKey.removePrefix(CATEGORY_PREFIX))
            tagKey.startsWith(TAG_PREFIX) -> FilterTarget(TAG_PREFIX, tagKey.removePrefix(TAG_PREFIX))
            else -> throw ParseException("Thumbzilla: unsupported tag key '$tagKey'", baseUrl())
        }
        if (!SLUG_REGEX.matches(target.slug)) {
            throw ParseException("Thumbzilla: invalid tag key '$tagKey'", baseUrl())
        }
        return target
    }

    private fun browsePath(order: SortOrder): String = when (order) {
        SortOrder.RATING -> "/top_rated/"
        SortOrder.NEWEST -> "/browse/time/"
        SortOrder.POPULARITY, SortOrder.RELEVANCE -> "/most_viewed/"
        else -> "/most_viewed/"
    }

    private fun searchPath(order: SortOrder): String = when (order) {
        SortOrder.POPULARITY -> "/search/views/"
        SortOrder.RATING -> "/search/rating/"
        SortOrder.NEWEST -> "/search/date/"
        else -> "/search/"
    }

    private fun tagPath(target: FilterTarget, order: SortOrder): String {
        val base = when (target.prefix) {
            CATEGORY_PREFIX -> "/category/${target.slug}/"
            else -> "/porntags/${target.slug}/"
        }
        val sort = when (order) {
            SortOrder.POPULARITY -> "views"
            SortOrder.RATING -> "rating"
            SortOrder.NEWEST -> "time"
            else -> null
        }
        return if (sort == null) base else "$base$sort/"
    }

    private fun parseListPage(doc: Document, isSearchLayout: Boolean): List<Content> {
        val container = selectListContainer(doc, isSearchLayout)
        if (container == null) {
            // 没有标准容器时（例如最小化夹具）回退到全页卡片；若页面存在容器则严格限定其内部。
            return parseCards(doc.select("article.video-box"))
        }
        return parseCards(container.select("article.video-box"))
    }

    private fun selectListContainer(doc: Document, isSearchLayout: Boolean) = if (isSearchLayout) {
        doc.selectFirst("div[data-testid=searchResults]")
            ?: doc.selectFirst("div.searchResults")
            ?: doc.selectFirst("div[data-testid=videoListing]")
            ?: doc.selectFirst("div[data-testid=recommendedCategoryVideoListing]")
    } else {
        doc.selectFirst("div[data-testid=videoListing]")
            ?: doc.selectFirst("div[data-testid=recommendedCategoryVideoListing]")
            ?: doc.selectFirst("div.video_listing")
            ?: doc.selectFirst("div[data-testid=searchResults]")
    }

    private fun parseCards(cards: List<Element>): List<Content> {
        val result = LinkedHashMap<Long, Content>()
        for (card in cards) {
            val content = parseCard(card) ?: continue
            result.putIfAbsent(content.id, content)
        }
        return result.values.toList()
    }

    private fun parseCard(card: Element): Content? {
        val videoId = card.attr("data-video-id").trim()
            .takeIf { VIDEO_ID_REGEX.matches(it) }
            ?: card.select("a[href]").firstNotNullOfOrNull { videoIdFromUrl(it.attr("href")) }
            ?: return null
        val titleLink = card.selectFirst("a.video-title-text[href]")
            ?: card.selectFirst("a.video-title-text")
            ?: card.selectFirst("a.tm_video_title[href]")
        val title = cleanText(titleLink?.text())
            .ifEmpty { cleanText(card.attr("aria-label")) }
            .ifEmpty { cleanText(card.selectFirst("img[alt]")?.attr("alt")) }
            .ifEmpty { cleanText(card.selectFirst("a[href*=/watch/]")?.text()) }
        if (title.isEmpty()) {
            return null
        }
        val image = card.selectFirst("img")
        val cover = image?.let { img ->
            sequenceOf("data-src", "data-poster", "src")
                .mapNotNull { attr -> normalizeImageUrl(img.attr(attr)) }
                .firstOrNull()
        }
        val duration = cleanText(card.selectFirst(".video-duration")?.text()).takeIf { it.isNotEmpty() }
        val authors = LinkedHashSet<String>()
        cleanText(card.attr("data-uploader-name")).takeIf { it.isNotEmpty() }?.let(authors::add)
        card.select(".author-title-text").forEach { element ->
            cleanText(element.text()).takeIf { it.isNotEmpty() }?.let(authors::add)
        }
        card.select(".performers-list a").forEach { element ->
            cleanText(element.text()).takeIf { it.isNotEmpty() }?.let(authors::add)
        }
        val relativeUrl = watchPath(videoId)
        return Content(
            id = generateUid(videoId),
            title = title,
            altTitles = emptySet(),
            url = relativeUrl,
            publicUrl = relativeUrl.toAbsoluteUrl(domain),
            rating = RATING_UNKNOWN,
            contentRating = ContentRating.ADULT,
            coverUrl = cover,
            largeCoverUrl = cover,
            tags = emptySet(),
            state = null,
            authors = authors,
            description = duration?.let { "时长: $it" },
            chapters = null,
            source = source,
        )
    }

    private fun isNotFoundDocument(doc: Document): Boolean {
        val title = doc.title()
        return title.contains("404", ignoreCase = true) && title.contains("not found", ignoreCase = true)
    }

    // endregion

    // region details

    override suspend fun getDetails(manga: Content): Content {
        val videoId = videoIdFromUrl(manga.url) ?: videoIdFromUrl(manga.publicUrl)
            ?: throw ParseException("Thumbzilla: cannot extract video id from '${manga.url}'", baseUrl())
        val relativeUrl = watchPath(videoId)
        val detailUrl = "https://$domain$relativeUrl"
        val doc = webClient.httpGet(detailUrl, getRequestHeaders()).parseHtml()
        val jsonLd = parseJsonLd(doc)
        val title = parseTitle(doc, jsonLd.video, manga.title)
        val cover = extractCover(doc, jsonLd.video) ?: normalizeImageUrl(manga.coverUrl)
        val authors = LinkedHashSet<String>()
        val uploaderLink = doc.selectFirst(".video-uploaderInfoWrapper .submitByLink a[href]")
            ?: doc.selectFirst(".submitByLink a[href]")
        uploaderLink?.text()?.let(::cleanText)?.takeIf { it.isNotEmpty() }?.let(authors::add)
        doc.select(".video-uploaderInfoWrapper .pornstarsWrapper a").forEach { element ->
            cleanText(element.text()).takeIf { it.isNotEmpty() }?.let(authors::add)
        }
        jsonLd.authors.forEach(authors::add)
        if (authors.isEmpty()) {
            authors.addAll(manga.authors)
        }
        val tags = parseDetailTags(doc)
        val duration = parseIsoDuration(jsonString(jsonLd.video, "duration"))
            ?: cleanText(doc.selectFirst(".video-duration")?.text()).takeIf { it.isNotEmpty() }
        val views = extractViews(jsonLd.video?.opt("interactionCount"))
        val description = listOfNotNull(
            duration?.let { "时长: $it" },
            views?.let { "播放: $it" },
        ).joinToString(" · ").takeIf { it.isNotEmpty() } ?: manga.description
        val chapter = ContentChapter(
            id = generateUid("$videoId|video"),
            title = "Watch",
            number = 1f,
            volume = 0,
            url = relativeUrl,
            scanlator = null,
            uploadDate = parseUploadDate(jsonString(jsonLd.video, "uploadDate")),
            branch = null,
            source = source,
        )
        return manga.copy(
            title = title,
            url = relativeUrl,
            publicUrl = detailUrl,
            coverUrl = cover,
            largeCoverUrl = cover,
            contentRating = ContentRating.ADULT,
            tags = tags.ifEmpty { manga.tags },
            authors = authors,
            description = description,
            chapters = listOf(chapter),
        )
    }

    private fun parseTitle(doc: Document, videoJson: JSONObject?, fallback: String): String {
        val title = sequenceOf(
            cleanText(doc.selectFirst("h1.videoTitle")?.text()),
            cleanText(doc.selectFirst("h1[data-testid=video_title]")?.text()),
            cleanText(doc.selectFirst("meta[property=og:title]")?.attr("content")),
            cleanText(doc.selectFirst("meta[name=twitter:title]")?.attr("content")),
            jsonString(videoJson, "name"),
            cleanDocumentTitle(doc.title()),
        ).filterNotNull().firstOrNull { it.isNotEmpty() }
        return title ?: fallback
    }

    private fun cleanDocumentTitle(title: String): String {
        val value = cleanText(title)
        if (value.isEmpty()) {
            return ""
        }
        for (suffix in DOCUMENT_TITLE_SUFFIXES) {
            if (value.endsWith(suffix, ignoreCase = true)) {
                return cleanText(value.dropLast(suffix.length))
            }
        }
        return value
    }

    private fun extractCover(doc: Document, videoJson: JSONObject?): String? = sequenceOf(
        doc.selectFirst("meta[property=og:image]")?.attr("content"),
        doc.selectFirst("meta[name=twitter:image]")?.attr("content"),
        jsonString(videoJson, "thumbnailUrl"),
        doc.selectFirst("video[poster]")?.attr("poster"),
    ).mapNotNull(::normalizeImageUrl).firstOrNull()

    private fun parseDetailTags(doc: Document): Set<ContentTag> {
        val scope = doc.selectFirst("#watch-container .videoTags")
            ?: doc.selectFirst(".videoTags")
            ?: doc.selectFirst("#watch-container")
            ?: doc
        val tags = LinkedHashMap<String, ContentTag>()
        for (link in scope.select("a[href]")) {
            val href = link.attr("href")
            val target = parseHrefTarget(href) ?: continue
            val key = "${target.prefix}${target.slug}"
            if (tags.containsKey(key)) {
                continue
            }
            val title = cleanText(link.text()).ifEmpty { target.slug.replace('-', ' ') }
            tags[key] = ContentTag(title, key, source)
        }
        return LinkedHashSet(tags.values)
    }

    private fun parseJsonLd(doc: Document): JsonLdData {
        var video: JSONObject? = null
        val authors = LinkedHashSet<String>()
        for (script in doc.select("script[type=application/ld+json]")) {
            val text = script.data().trim()
            if (text.isEmpty()) {
                continue
            }
            val root = try {
                JSONTokener(text).nextValue()
            } catch (e: JSONException) {
                // 页面里可能有其他结构化数据块；格式异常的块直接忽略，缺字段由调用方回退。
                continue
            }
            walkJsonLd(root) { obj ->
                if (video == null && hasJsonLdType(obj.opt("@type"), "VideoObject")) {
                    video = obj
                }
                collectAuthorNames(obj.opt("author"), authors)
            }
        }
        return JsonLdData(video, authors)
    }

    private fun walkJsonLd(value: Any?, visitor: (JSONObject) -> Unit) {
        when (value) {
            is JSONObject -> {
                visitor(value)
                for (key in value.keys()) {
                    val child = value.opt(key)
                    if (child is JSONObject || child is JSONArray) {
                        walkJsonLd(child, visitor)
                    }
                }
            }
            is JSONArray -> {
                for (index in 0 until value.length()) {
                    val child = value.opt(index)
                    if (child is JSONObject || child is JSONArray) {
                        walkJsonLd(child, visitor)
                    }
                }
            }
        }
    }

    private fun hasJsonLdType(value: Any?, expected: String): Boolean = when (value) {
        is String -> value == expected
        is JSONArray -> (0 until value.length()).any { hasJsonLdType(value.opt(it), expected) }
        else -> false
    }

    private fun collectAuthorNames(value: Any?, authors: MutableSet<String>) {
        when (value) {
            is String -> cleanText(value).takeIf { it.isNotEmpty() }?.let(authors::add)
            is JSONObject -> {
                jsonString(value, "name")?.let(authors::add)
                val nested = value.opt("author")
                if (nested != null && nested !== value) {
                    collectAuthorNames(nested, authors)
                }
            }
            is JSONArray -> {
                for (index in 0 until value.length()) {
                    collectAuthorNames(value.opt(index), authors)
                }
            }
        }
    }

    private fun extractViews(raw: Any?): String? = when (raw) {
        null, JSONObject.NULL -> null
        is JSONObject -> {
            val counter = if (!raw.isNull("userInteractionCount")) {
                raw.opt("userInteractionCount")
            } else {
                raw.opt("interactionCount")
            }
            extractViews(counter)
        }
        else -> cleanText(raw.toString()).takeIf { it.isNotEmpty() }
    }

    private fun jsonString(obj: JSONObject?, key: String): String? {
        if (obj == null || !obj.has(key) || obj.isNull(key)) {
            return null
        }
        val raw = obj.opt(key) ?: return null
        if (raw == JSONObject.NULL) {
            return null
        }
        return cleanText(if (raw is String) raw else raw.toString()).takeIf { it.isNotEmpty() }
    }

    private fun parseIsoDuration(value: String?): String? {
        val match = ISO_DURATION_REGEX.matchEntire(value?.trim().orEmpty()) ?: return null
        val hours = match.groupValues[1].toIntOrNull() ?: 0
        val minutes = match.groupValues[2].toIntOrNull() ?: 0
        val seconds = match.groupValues[3].toIntOrNull() ?: 0
        val totalSeconds = hours * 3600 + minutes * 60 + seconds
        if (totalSeconds <= 0) {
            return null
        }
        val normalizedHours = totalSeconds / 3600
        val normalizedMinutes = (totalSeconds % 3600) / 60
        val normalizedSeconds = totalSeconds % 60
        return if (normalizedHours > 0) {
            "$normalizedHours:${normalizedMinutes.toString().padStart(2, '0')}:" +
                normalizedSeconds.toString().padStart(2, '0')
        } else {
            "$normalizedMinutes:${normalizedSeconds.toString().padStart(2, '0')}"
        }
    }

    private fun parseUploadDate(value: String?): Long {
        val text = value?.trim().orEmpty()
        if (text.isEmpty()) {
            return 0L
        }
        return try {
            OffsetDateTime.parse(text).toInstant().toEpochMilli()
        } catch (e: DateTimeParseException) {
            0L
        }
    }

    // endregion

    // region pages

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val videoId = videoIdFromUrl(chapter.url)
            ?: throw ParseException("Thumbzilla: cannot extract video id from chapter '${chapter.url}'", baseUrl())
        val detailUrl = "https://$domain${watchPath(videoId)}"
        val html = webClient.httpGet(detailUrl, getRequestHeaders()).use { response ->
            response.body.string()
        }
        val definitions = extractMediaDefinitions(html, detailUrl)
            ?: throw ParseException("Thumbzilla: mediaDefinitions not found", detailUrl)
        if (definitions.length() == 0) {
            throw ParseException("Thumbzilla: mediaDefinitions is empty", detailUrl)
        }
        val mp4Present = hasMediaFormat(definitions, "mp4")
        val mp4Endpoint = findMediaEndpoint(definitions, "mp4")
        val hlsEndpoint = findMediaEndpoint(definitions, "hls")
        val format: String
        val endpoint: String
        when {
            // 只要站点给出 mp4 定义就必须走 mp4；定义损坏时明确报错，不静默回退 HLS。
            mp4Present || mp4Endpoint != null -> {
                if (mp4Endpoint == null) {
                    throw ParseException("Thumbzilla: invalid mp4 media endpoint", detailUrl)
                }
                format = "mp4"
                endpoint = mp4Endpoint
            }
            hlsEndpoint != null -> {
                format = "hls"
                endpoint = hlsEndpoint
            }
            else -> throw ParseException("Thumbzilla: mediaDefinitions has no supported media endpoint", detailUrl)
        }
        val doc = Jsoup.parse(html, detailUrl)
        val preview = extractCover(doc, parseJsonLd(doc).video)
        val mediaHeaders = getRequestHeaders().newBuilder()
            .set("Accept", "application/json")
            .set("Referer", detailUrl)
            .build()
        val body = webClient.httpGet(endpoint, mediaHeaders).use { response ->
            response.body.string()
        }
        val streams = parseMediaStreams(body, format, detailUrl)
        if (streams.isEmpty()) {
            throw ParseException("Thumbzilla: no usable $format streams returned", detailUrl)
        }
        val pageHeaders = mapOf(
            "Referer" to detailUrl,
            "User-Agent" to config[userAgentKey],
        )
        return streams.map { stream ->
            ContentPage(
                id = generateUid("$videoId|$format|${stream.quality}"),
                url = stream.url,
                preview = preview,
                headers = pageHeaders,
                source = source,
            )
        }
    }

    private fun hasMediaFormat(definitions: JSONArray, format: String): Boolean {
        for (index in 0 until definitions.length()) {
            val entry = definitions.optJSONObject(index) ?: continue
            if (entry.optString("format").trim().equals(format, ignoreCase = true)) {
                return true
            }
        }
        return false
    }

    private fun findMediaEndpoint(definitions: JSONArray, format: String): String? {
        for (index in 0 until definitions.length()) {
            val entry = definitions.optJSONObject(index) ?: continue
            val entryFormat = entry.optString("format").trim()
            if (entryFormat.isNotEmpty() && !entryFormat.equals(format, ignoreCase = true)) {
                continue
            }
            val endpoint = normalizeMediaEndpoint(entry.optString("videoUrl").trim(), format) ?: continue
            return endpoint
        }
        return null
    }

    private fun normalizeMediaEndpoint(rawUrl: String, format: String): String? {
        val absolute = when {
            rawUrl.startsWith("https://") || rawUrl.startsWith("http://") -> rawUrl
            rawUrl.startsWith("//") -> "https:$rawUrl"
            rawUrl.startsWith("/") -> "https://$domain$rawUrl"
            else -> return null
        }
        val parsed = absolute.toHttpUrlOrNull() ?: return null
        val path = parsed.encodedPath
        if (path != "/media/$format/" && path != "/media/$format") {
            return null
        }
        val query = parsed.encodedQuery ?: return null
        val token = query.split('&')
            .firstOrNull { it.startsWith("s=") }
            ?.substringAfter("s=")
            .orEmpty()
        if (token.isEmpty()) {
            return null
        }
        return "https://$domain$path?$query"
    }

    private fun parseMediaStreams(body: String, expectedFormat: String, url: String): List<MediaStream> {
        val root = try {
            JSONTokener(body).nextValue()
        } catch (e: JSONException) {
            throw ParseException("Thumbzilla: invalid $expectedFormat response JSON", url, e)
        }
        val array = root as? JSONArray
            ?: throw ParseException("Thumbzilla: expected JSON array for $expectedFormat response", url)
        val streams = LinkedHashMap<Int, String>()
        for (index in 0 until array.length()) {
            val entry = array.optJSONObject(index) ?: continue
            val entryFormat = entry.optString("format").trim()
            if (entryFormat.isNotEmpty() && !entryFormat.equals(expectedFormat, ignoreCase = true)) {
                continue
            }
            val rawUrl = entry.optString("videoUrl").trim()
            val streamUrl = normalizeStreamUrl(rawUrl) ?: continue
            val quality = parseQuality(entry, rawUrl) ?: continue
            streams.putIfAbsent(quality, streamUrl)
        }
        return streams.entries
            .sortedByDescending { it.key }
            .map { MediaStream(quality = it.key, url = it.value) }
    }

    private fun normalizeStreamUrl(rawUrl: String): String? = when {
        rawUrl.startsWith("https://") -> rawUrl
        rawUrl.startsWith("//") -> "https:$rawUrl"
        else -> null
    }

    private fun parseQuality(entry: JSONObject, url: String): Int? {
        val rawQuality = entry.opt("quality")
        val quality = when (rawQuality) {
            is Number -> rawQuality.toInt()
            is String -> rawQuality.trim().toIntOrNull()
            else -> null
        }
        if (quality != null && quality in 1..MAX_QUALITY) {
            return quality
        }
        val urlQuality = QUALITY_URL_REGEX.find(url)?.groupValues?.get(1)?.toIntOrNull()
        if (urlQuality != null && urlQuality in 1..MAX_QUALITY) {
            return urlQuality
        }
        for (key in listOf("height", "width")) {
            val dimension = entry.optInt(key, 0)
            if (dimension in STANDARD_QUALITIES) {
                return dimension
            }
        }
        return null
    }

    /**
     * 提取详情页的 `mediaDefinitions` 数组（优先复数；没有时才回退单数 `mediaDefinition`）。
     * 用迭代扫描定位平衡的方括号，避免在压缩 HTML 上使用回溯正则；数组必须是合法 JSON。
     */
    internal fun extractMediaDefinitions(html: String, url: String = baseUrl()): JSONArray? {
        val plural = extractMediaDefinitionsByKey(html, "mediaDefinitions", url)
        if (plural != null) {
            return plural
        }
        return extractMediaDefinitionsByKey(html, "mediaDefinition", url)
    }

    private fun extractMediaDefinitionsByKey(html: String, key: String, url: String): JSONArray? {
        var from = 0
        var foundProperty = false
        var lastError: String? = null
        while (true) {
            val index = html.indexOf(key, from)
            if (index < 0) {
                break
            }
            from = index + key.length
            if (!isKeyTokenBoundary(html, index, key.length)) {
                continue
            }
            var position = index + key.length
            while (position < html.length && (html[position] == '"' || html[position] == '\'')) {
                position++
            }
            while (position < html.length && html[position].isWhitespace()) {
                position++
            }
            if (position >= html.length || html[position] != ':') {
                continue
            }
            foundProperty = true
            position++
            while (position < html.length && html[position].isWhitespace()) {
                position++
            }
            if (position >= html.length || html[position] != '[') {
                if (lastError == null) {
                    lastError = "$key value is not an array"
                }
                continue
            }
            val start = position
            val end = findClosingBracket(html, start)
            if (end < 0) {
                if (lastError == null) {
                    lastError = "$key array is not closed"
                }
                continue
            }
            val arrayText = html.substring(start, end + 1)
            val parsed = try {
                JSONTokener(arrayText).nextValue()
            } catch (e: JSONException) {
                if (lastError == null) {
                    lastError = "invalid $key JSON (${e.message})"
                }
                continue
            }
            if (parsed is JSONArray) {
                return parsed
            }
            if (lastError == null) {
                lastError = "$key value is not a JSON array"
            }
        }
        if (foundProperty) {
            throw ParseException("Thumbzilla: malformed $key: ${lastError ?: "no valid array"}", url)
        }
        return null
    }

    private fun isKeyTokenBoundary(html: String, start: Int, length: Int): Boolean {
        val before = html.getOrNull(start - 1)
        val after = html.getOrNull(start + length)
        val beforeOk = before == null || before == '"' || before == '\'' ||
            (!before.isLetterOrDigit() && before != '_' && before != '$')
        val afterOk = after == null || after == '"' || after == '\'' ||
            (!after.isLetterOrDigit() && after != '_' && after != '$')
        return beforeOk && afterOk
    }

    private fun findClosingBracket(html: String, start: Int): Int {
        var depth = 0
        var inString = false
        var escaped = false
        for (index in start until html.length) {
            val char = html[index]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (char == '\\') {
                    escaped = true
                } else if (char == '"') {
                    inString = false
                }
                continue
            }
            when (char) {
                '"' -> inString = true
                '[' -> depth++
                ']' -> {
                    depth--
                    if (depth == 0) {
                        return index
                    }
                }
            }
        }
        return -1
    }

    // endregion

    // region filters

    override suspend fun getFilterOptions(): ContentListFilterOptions {
        val currentDomain = domain
        val cached = filterOptionsCache
        if (cached != null && cached.domain == currentDomain &&
            System.currentTimeMillis() - cached.loadedAt <= FILTER_OPTIONS_TTL_MS
        ) {
            return cached.options
        }
        return filterOptionsMutex.withLock {
            val locked = filterOptionsCache
            if (locked != null && locked.domain == currentDomain &&
                System.currentTimeMillis() - locked.loadedAt <= FILTER_OPTIONS_TTL_MS
            ) {
                return@withLock locked.options
            }
            val options = loadFilterOptions()
            filterOptionsCache = CachedFilterOptions(currentDomain, options, System.currentTimeMillis())
            options
        }
    }

    private suspend fun loadFilterOptions(): ContentListFilterOptions {
        val url = "https://$domain/categories/"
        val doc = webClient.httpGet(url, getRequestHeaders()).parseHtml()
        val categories = parseCategories(doc)
        if (categories.isEmpty()) {
            throw ParseException("Thumbzilla: no categories found on /categories/", url)
        }
        return ContentListFilterOptions(
            availableTags = categories,
            tagGroups = listOf(ContentTagGroup(title = "Categories", tags = categories, isExclusive = true)),
            availableContentRating = EnumSet.of(ContentRating.ADULT),
            availableContentTypes = EnumSet.of(ContentType.HENTAI_VIDEO),
        )
    }

    internal fun parseCategories(doc: Document): Set<ContentTag> {
        val tags = LinkedHashSet<ContentTag>()
        val seen = HashSet<String>()
        for (link in doc.select("a[href]")) {
            val target = parseHrefTarget(link.attr("href")) ?: continue
            if (target.prefix != CATEGORY_PREFIX) {
                continue
            }
            val key = "$CATEGORY_PREFIX${target.slug}"
            if (!seen.add(key)) {
                continue
            }
            tags += ContentTag(categoryTitle(link, target.slug), key, source)
            if (tags.size >= MAX_FILTER_TAG_COUNT) {
                break
            }
        }
        return tags
    }

    private fun categoryTitle(link: Element, slug: String): String {
        val titleElement = link.selectFirst(".tm_category_title")
            ?: link.selectFirst(".categoryTitle")
        if (titleElement != null) {
            val clone = titleElement.clone()
            clone.select("span").filter { it !== clone }.forEach { it.remove() }
            val title = cleanText(clone.text())
                .replace(CATEGORY_COUNT_SUFFIX_REGEX, "")
                .trim()
            if (title.isNotEmpty()) {
                return title
            }
        }
        val alt = cleanText(link.selectFirst("img[alt]")?.attr("alt"))
        if (alt.isNotEmpty()) {
            return alt.replace(CATEGORY_COUNT_SUFFIX_REGEX, "").trim()
        }
        val text = cleanText(link.text()).replace(CATEGORY_COUNT_SUFFIX_REGEX, "").trim()
        if (text.isNotEmpty()) {
            return text
        }
        return slug.replace('-', ' ')
    }

    // endregion

    // region helpers

    private fun parseHrefTarget(href: String): FilterTarget? {
        val value = href.trim()
        if (value.isEmpty() || '?' in value || '#' in value) {
            return null
        }
        val path = when {
            value.startsWith("//") -> "https:$value".toHttpUrlOrNull()?.encodedPath ?: return null
            value.startsWith("/") -> value
            value.startsWith("https://") || value.startsWith("http://") -> {
                value.toHttpUrlOrNull()?.encodedPath ?: return null
            }
            value.contains("://") || value.contains(':') -> return null
            else -> "/$value"
        }
        val category = CATEGORY_PATH_REGEX.matchEntire(path)
        if (category != null) {
            return FilterTarget(CATEGORY_PREFIX, category.groupValues[1])
        }
        val tag = TAG_PATH_REGEX.matchEntire(path)
        if (tag != null) {
            return FilterTarget(TAG_PREFIX, tag.groupValues[1])
        }
        return null
    }

    private fun videoIdFromUrl(url: String?): String? {
        if (url.isNullOrBlank()) {
            return null
        }
        val id = WATCH_URL_REGEX.find(url)?.groupValues?.get(1) ?: return null
        return id.takeIf { VIDEO_ID_REGEX.matches(it) }
    }

    private fun normalizeImageUrl(raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty() || value.startsWith("data:", ignoreCase = true)) {
            return null
        }
        return when {
            value.startsWith("https://") -> value
            value.startsWith("//") -> "https:$value"
            value.startsWith("/") -> "https://$domain$value"
            else -> null
        }
    }

    private fun cleanText(value: String?): String = value
        ?.replace(WHITESPACE_REGEX, " ")
        ?.trim()
        .orEmpty()

    private fun watchPath(videoId: String): String = "/watch/$videoId/"

    private fun baseUrl(): String = "https://$domain/"

    private companion object {
        const val PAGE_SIZE = 28
        const val CATEGORY_PREFIX = "cat:"
        const val TAG_PREFIX = "tag:"
        const val MAX_FILTER_TAG_COUNT = 120
        const val MAX_QUALITY = 4320
        const val FILTER_OPTIONS_TTL_MS = 10 * 60 * 1000L

        val STANDARD_QUALITIES = setOf(144, 240, 360, 480, 540, 720, 1080, 1440, 2160, 4320)
        val DOCUMENT_TITLE_SUFFIXES = listOf(
            " - Free Porn Videos - Thumbzilla",
            " | Thumbzilla",
            " - Thumbzilla",
        )
        val WHITESPACE_REGEX = Regex("\\s+")
        val CATEGORY_COUNT_SUFFIX_REGEX = Regex("\\s+\\d[\\d,.]*\\s+videos?\\s*$", RegexOption.IGNORE_CASE)
        val SLUG_PATTERN = "[a-z0-9][a-z0-9_-]{0,99}"
        val SLUG_REGEX = Regex("^$SLUG_PATTERN$")
        val VIDEO_ID_REGEX = Regex("^\\d{1,15}$")
        val WATCH_URL_REGEX = Regex("/watch/(\\d{1,15})(?:[/?#]|$)")
        val CATEGORY_PATH_REGEX = Regex("^/category/($SLUG_PATTERN)/?$")
        val TAG_PATH_REGEX = Regex("^/porntags/($SLUG_PATTERN)/?$")
        val ISO_DURATION_REGEX = Regex("^PT(?:(\\d+)H)?(?:(\\d+)M)?(?:(\\d+)S)?$")
        val QUALITY_URL_REGEX = Regex("(?:^|[/_-])(\\d{3,4})[pP](?=[/_.-]|$)")
    }

    // endregion
}
