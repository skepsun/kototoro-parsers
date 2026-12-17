package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Headers
import org.json.JSONException
import org.json.JSONObject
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

/**
 * Pornhub 解析器（HTML SSR + 详情页 `flashvars_*` 里的 HLS master）。
 *
 * 登录说明：公开视频无需登录即可观看，账号只提供收藏、订阅、历史与会员内容；本解析器不实现登录，
 * 也不绕过会员、年龄或验证码限制。
 *
 * 域名：`www.pornhub.com` 会按地区跳转到 `cn.pornhub.com` 等镜像，二者共用同一套内容库，
 * 所有请求都只使用 [domain]。
 */
@ContentSourceParser("PORNHUB", "Pornhub", "", type = ContentType.HENTAI_VIDEO)
internal class Pornhub(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.PORNHUB, pageSize = 32) {

    override val configKeyDomain = ConfigKey.Domain("www.pornhub.com", "cn.pornhub.com")

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    /**
     * 站点默认顺序（无 `o` 参数）在浏览页是 "Featured Recently"，在搜索页是相关度；
     * 与任何时间/评分枚举都不等价，最接近的是 [SortOrder.RELEVANCE]。
     */
    override val defaultSortOrder: SortOrder = SortOrder.RELEVANCE

    // o=mr 最新 / o=mv 最多观看 / o=tr 最高评分；浏览页与搜索页都实测有效。
    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.RELEVANCE,
        SortOrder.NEWEST,
        SortOrder.POPULARITY,
        SortOrder.RATING,
    )

    override val filterCapabilities: ContentListFilterCapabilities
        get() = ContentListFilterCapabilities(
            isSearchSupported = true,
            // 搜索页（/video/search）与分类页（/video?c=）是两套互斥的列表，关键词不能叠加分类。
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
        .build()

    private val filterOptionsMutex = Mutex()

    @Volatile
    private var filterOptionsCache: CachedFilterOptions? = null

    private class CachedFilterOptions(
        val domain: String,
        val options: ContentListFilterOptions,
        val loadedAt: Long,
    )

    // region list

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        val safePage = page.coerceAtLeast(1)
        val url = buildListUrl(safePage, order, filter)
        val isSearch = isSearchRequest(filter)
        val doc = try {
            webClient.httpGet(url, getRequestHeaders()).parseHtml()
        } catch (e: NotFoundException) {
            // 垃圾关键词与越界页都返回 404，但整页仍会渲染全局推荐卡，这里一律视为“无结果”。
            if (isSearch || safePage > 1) {
                return emptyList()
            }
            throw e
        }
        return parseListPage(doc, url, isSearch)
    }

    private fun isSearchRequest(filter: ContentListFilter): Boolean {
        if (!filter.query.isNullOrBlank()) {
            return true
        }
        return filter.tags.firstOrNull()?.key?.startsWith(KEY_SEARCH_PREFIX) == true
    }

    internal fun buildListUrl(page: Int, order: SortOrder, filter: ContentListFilter): String {
        val safePage = page.coerceAtLeast(1)
        if (filter.tags.size > 1) {
            throw ParseException("Pornhub: multiple tags are not supported (${filter.tags.size} given)", domain)
        }
        val query = filter.query?.trim().orEmpty()
        val tagKey = filter.tags.firstOrNull()?.key
        val base: String = when {
            query.isNotEmpty() -> "/video/search?search=${query.urlEncoded()}"
            tagKey == null -> "/video"
            tagKey.startsWith(KEY_SEARCH_PREFIX) -> {
                val keyword = tagKey.removePrefix(KEY_SEARCH_PREFIX).trim()
                if (keyword.isEmpty() || keyword.length > MAX_KEYWORD_LENGTH) {
                    throw ParseException("Pornhub: invalid search tag key '$tagKey'", domain)
                }
                "/video/search?search=${keyword.urlEncoded()}"
            }
            CATEGORY_PATH_REGEX.matches(tagKey) -> tagKey
            else -> throw ParseException("Pornhub: unsupported tag key '$tagKey'", domain)
        }
        val params = ArrayList<String>(2)
        sortParam(order)?.let { params += "o=$it" }
        if (safePage > 1) {
            params += "page=$safePage"
        }
        val separator = if ('?' in base) '&' else '?'
        val suffix = if (params.isEmpty()) "" else separator + params.joinToString("&")
        return "https://$domain$base$suffix"
    }

    private fun sortParam(order: SortOrder): String? = when (order) {
        SortOrder.NEWEST -> "mr"
        SortOrder.POPULARITY -> "mv"
        SortOrder.RATING -> "tr"
        else -> null
    }

    private fun parseListPage(doc: Document, requestUrl: String, isSearch: Boolean): List<Content> {
        // 严格限定在结果容器内：页头菜单、bottomVideos 等区块里的全局推荐卡一律不算结果。
        val container = doc.selectFirst(if (isSearch) "ul#videoSearchResult" else "ul#videoCategory")
        if (container == null) {
            if (isSearch) {
                return emptyList()
            }
            throw ParseException("Pornhub: list container #videoCategory not found", requestUrl)
        }
        val result = ArrayList<Content>(container.childrenSize())
        val seen = HashSet<String>()
        for (card in container.select("li[data-video-vkey]")) {
            val vkey = card.attr("data-video-vkey").trim()
            if (!VIEWKEY_REGEX.matches(vkey) || !seen.add(vkey)) {
                continue
            }
            val link = card.selectFirst("span.title a[href]") ?: card.selectFirst("a[href*=view_video.php]")
            val title = sequenceOf(link?.attr("title"), link?.text(), card.selectFirst("img")?.attr("alt"))
                .map { it?.trim().orEmpty() }
                .firstOrNull { it.isNotEmpty() }
                ?: continue
            val image = card.selectFirst("img")
            val cover = sequenceOf(image?.attr("data-image"), image?.attr("src"))
                .map { it?.trim().orEmpty() }
                .firstOrNull { it.startsWith("https://") || it.startsWith("//") }
                ?.toAbsoluteUrl(domain)
            val duration = card.selectFirst("var.duration")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            val views = card.selectFirst("span.views var")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            val uploader = card.selectFirst(".usernameWrap a")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            val relativeUrl = detailPath(vkey)
            result += Content(
                id = generateUid(vkey),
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
                authors = setOfNotNull(uploader),
                description = listOfNotNull(
                    duration?.let { "时长: $it" },
                    views?.let { "播放: $it" },
                ).joinToString(" · ").takeIf { it.isNotEmpty() },
                chapters = null,
                source = source,
            )
        }
        return result
    }

    // endregion

    // region details

    override suspend fun getDetails(manga: Content): Content {
        val vkey = extractViewKey(manga.url)
        val relativeUrl = detailPath(vkey)
        val detailUrl = relativeUrl.toAbsoluteUrl(domain)
        val doc = webClient.httpGet(detailUrl, getRequestHeaders()).parseHtml()
        val jsonLd = parseJsonLd(doc)

        val title = sequenceOf(
            doc.selectFirst("h1.title span")?.text(),
            doc.selectFirst("h1.title")?.text(),
            jsonLd?.optString("name"),
            doc.selectFirst("meta[property=og:title]")?.attr("content"),
            manga.title,
        ).map { it?.trim().orEmpty() }.firstOrNull { it.isNotEmpty() } ?: manga.title

        val cover = sequenceOf(
            doc.selectFirst("meta[property=og:image]")?.attr("content"),
            jsonLd?.optString("thumbnailUrl"),
            manga.coverUrl,
        ).map { it?.trim().orEmpty() }.firstOrNull { it.isNotEmpty() }

        val authors = LinkedHashSet<String>()
        doc.selectFirst(".video-detailed-info .userRow .usernameWrap a[href]")
            ?.text()?.trim()?.takeIf { it.isNotEmpty() }?.let(authors::add)
        doc.select(".pornstarsWrapper a.pstar-list-btn").forEach { link ->
            link.text().trim().takeIf { it.isNotEmpty() }?.let(authors::add)
        }
        if (authors.isEmpty()) {
            authors.addAll(manga.authors)
        }

        val tags = parseDetailTags(doc)
        val duration = parseIsoDuration(jsonLd?.optString("duration"))
        val views = doc.selectFirst(".ratingInfo .views .count")?.text()?.trim()?.takeIf { it.isNotEmpty() }
        val description = listOfNotNull(
            duration?.let { "时长: $it" },
            views?.let { "播放: $it" },
        ).joinToString(" · ").takeIf { it.isNotEmpty() } ?: manga.description

        val chapter = ContentChapter(
            id = generateUid("$vkey|video"),
            title = "Watch",
            number = 1f,
            volume = 0,
            url = relativeUrl,
            scanlator = null,
            uploadDate = parseUploadDate(jsonLd?.optString("uploadDate")),
            branch = null,
            source = source,
        )
        return manga.copy(
            title = title,
            url = relativeUrl,
            publicUrl = detailUrl,
            coverUrl = cover ?: manga.coverUrl,
            largeCoverUrl = cover ?: manga.largeCoverUrl,
            contentRating = ContentRating.ADULT,
            tags = if (tags.isNotEmpty()) tags else manga.tags,
            authors = authors,
            description = description,
            chapters = listOf(chapter),
        )
    }

    private fun parseDetailTags(doc: Document): Set<ContentTag> {
        val tags = LinkedHashSet<ContentTag>()
        for (link in doc.select(".categoriesWrapper a[href]")) {
            val key = normalizeCategoryHref(link.attr("href")) ?: continue
            val name = link.text().trim()
            if (name.isNotEmpty()) {
                tags += ContentTag(name, key, source)
            }
        }
        for (link in doc.select(".tagsWrapper a[href*=/video/search]")) {
            val keyword = searchKeyword(link.attr("href")) ?: continue
            val name = link.text().trim().ifEmpty { keyword }
            tags += ContentTag(name, KEY_SEARCH_PREFIX + keyword, source)
        }
        return tags
    }

    private fun searchKeyword(href: String): String? {
        val query = href.substringAfter('?', "")
        val raw = query.split('&')
            .firstOrNull { it.startsWith("search=") }
            ?.removePrefix("search=")
            ?: return null
        val keyword = try {
            java.net.URLDecoder.decode(raw, Charsets.UTF_8.name())
        } catch (e: IllegalArgumentException) {
            return null
        }.trim()
        return keyword.takeIf { it.isNotEmpty() && it.length <= MAX_KEYWORD_LENGTH }
    }

    private fun normalizeCategoryHref(href: String): String? {
        val path = href.trim().substringBefore('#').let {
            if (it.startsWith("http")) "/" + it.substringAfter("://").substringAfter('/') else it
        }
        return path.takeIf { CATEGORY_PATH_REGEX.matches(it) }
    }

    private fun parseJsonLd(doc: Document): JSONObject? {
        for (script in doc.select("script[type=application/ld+json]")) {
            val text = script.data().trim()
            if (text.isEmpty()) {
                continue
            }
            try {
                val obj = JSONObject(text)
                if (obj.optString("@type") == "VideoObject") {
                    return obj
                }
            } catch (e: JSONException) {
                // 页面里可能有其他结构化数据块；格式异常的块直接忽略，缺字段由调用方回退。
                continue
            }
        }
        return null
    }

    private fun parseIsoDuration(value: String?): String? {
        val match = ISO_DURATION_REGEX.matchEntire(value?.trim().orEmpty()) ?: return null
        val hours = match.groupValues[1].toIntOrNull() ?: 0
        val minutes = match.groupValues[2].toIntOrNull() ?: 0
        val seconds = match.groupValues[3].toIntOrNull() ?: 0
        if (hours == 0 && minutes == 0 && seconds == 0) {
            return null
        }
        return if (hours > 0) {
            "%d:%02d:%02d".format(hours, minutes, seconds)
        } else {
            "%d:%02d".format(minutes, seconds)
        }
    }

    private fun parseUploadDate(value: String?): Long {
        if (value.isNullOrBlank()) {
            return 0L
        }
        return try {
            OffsetDateTime.parse(value.trim()).toInstant().toEpochMilli()
        } catch (e: DateTimeParseException) {
            0L
        }
    }

    // endregion

    // region pages

    /**
     * 每个清晰度返回一个 HLS master 页面。实测 `get_media` 的 MP4 即使带 Cookie 也返回空数组，
     * 只有 `flashvars_*.mediaDefinitions` 里的 HLS master 可用；CDN 无 Referer 会返回 HTTP 412，
     * 所以 headers 必须携带详情页 Referer 与 User-Agent。这里不拉取 m3u8，交给播放器处理。
     */
    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val vkey = extractViewKey(chapter.url)
        val detailUrl = detailPath(vkey).toAbsoluteUrl(domain)
        val html = webClient.httpGet(detailUrl, getRequestHeaders()).body.string()
        val flashvars = extractFlashvars(html)
            ?: throw ParseException("Pornhub: flashvars not found on detail page", detailUrl)
        val definitions = flashvars.optJSONArray("mediaDefinitions")
            ?: throw ParseException("Pornhub: mediaDefinitions missing in flashvars", detailUrl)
        val streams = LinkedHashMap<Int, String>()
        for (i in 0 until definitions.length()) {
            val entry = definitions.optJSONObject(i) ?: continue
            if (!entry.optString("format").equals("hls", ignoreCase = true)) {
                continue
            }
            val videoUrl = entry.optString("videoUrl").trim()
            if (!videoUrl.startsWith("https://")) {
                continue
            }
            val quality = entry.opt("quality")?.toString()?.trim()?.toIntOrNull()
                ?: entry.optInt("height", 0)
            streams.putIfAbsent(quality, videoUrl)
        }
        if (streams.isEmpty()) {
            throw ParseException("Pornhub: no HLS sources found (video may be unavailable)", detailUrl)
        }
        val preview = flashvars.optString("image_url").trim().takeIf { it.startsWith("https://") }
        val headers = mapOf(
            "Referer" to detailUrl,
            "User-Agent" to config[userAgentKey],
        )
        return streams.entries
            .sortedByDescending { it.key }
            .map { (quality, url) ->
                ContentPage(
                    // 清晰度进入 ID，签名参数（h/e）每次都变，不能参与。
                    id = generateUid("$vkey|hls|$quality"),
                    url = url,
                    preview = preview,
                    headers = headers,
                    source = source,
                )
            }
    }

    /**
     * 纯迭代的平衡花括号扫描（识别字符串与转义），避免对数 MB 的页面使用带回溯的正则。
     */
    internal fun extractFlashvars(html: String): JSONObject? {
        val start = FLASHVARS_START_REGEX.find(html)?.range?.last ?: return null
        var depth = 0
        var inString = false
        var escaped = false
        var index = start
        while (index < html.length) {
            val c = html[index]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (c == '\\') {
                    escaped = true
                } else if (c == '"') {
                    inString = false
                }
            } else if (c == '"') {
                inString = true
            } else if (c == '{') {
                depth++
            } else if (c == '}') {
                depth--
                if (depth == 0) {
                    return try {
                        JSONObject(html.substring(start, index + 1))
                    } catch (e: JSONException) {
                        throw ParseException("Pornhub: invalid flashvars JSON: ${e.message}", domain, e)
                    }
                }
            }
            index++
        }
        throw ParseException("Pornhub: unterminated flashvars object", domain)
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
        val url = "https://$domain/categories"
        val doc = webClient.httpGet(url, getRequestHeaders()).parseHtml()
        val categories = parseCategories(doc)
        if (categories.isEmpty()) {
            throw ParseException("Pornhub: no categories found on /categories", url)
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
        for (item in doc.select("li.catPic")) {
            val link: Element = item.selectFirst(".categoryTitleWrapper a[href]") ?: item.selectFirst("a[href]") ?: continue
            val key = normalizeCategoryHref(link.attr("href")) ?: continue
            val title = (item.selectFirst("strong")?.text() ?: link.attr("alt")).trim()
            if (title.isEmpty() || !seen.add(key)) {
                continue
            }
            tags += ContentTag(title, key, source)
            if (tags.size >= MAX_FILTER_TAGS) {
                break
            }
        }
        return tags
    }

    // endregion

    private fun detailPath(vkey: String) = "/view_video.php?viewkey=$vkey"

    private fun extractViewKey(url: String): String {
        val key = VIEWKEY_PARAM_REGEX.find(url)?.groupValues?.get(1)
        if (key == null || !VIEWKEY_REGEX.matches(key)) {
            throw ParseException("Pornhub: cannot extract viewkey from '$url'", domain)
        }
        return key
    }

    private companion object {
        const val KEY_SEARCH_PREFIX = "q:"
        const val MAX_KEYWORD_LENGTH = 100
        const val MAX_FILTER_TAGS = 120
        const val FILTER_OPTIONS_TTL_MS = 10 * 60 * 1000L

        val VIEWKEY_REGEX = Regex("[A-Za-z0-9]{5,64}")
        val VIEWKEY_PARAM_REGEX = Regex("[?&]viewkey=([A-Za-z0-9]+)")
        val CATEGORY_PATH_REGEX = Regex("/(?:video\\?c=\\d{1,6}|categories/[a-z0-9_-]{1,64})")
        val ISO_DURATION_REGEX = Regex("PT(?:(\\d+)H)?(?:(\\d+)M)?(?:(\\d+)S)?")
        val FLASHVARS_START_REGEX = Regex("\\bvar\\s+flashvars_\\d+\\s*=\\s*\\{")
    }
}
