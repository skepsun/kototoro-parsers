package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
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
import java.time.YearMonth
import java.time.ZoneOffset
import java.time.format.DateTimeParseException
import java.util.EnumSet

/**
 * XVideos (`www.xvideos.com`) 解析器。
 *
 * 站点公开视频无需登录；登录只影响订阅/收藏，且需要站点自己的会话与验证，因此不实现账号体系。
 * 播放源来自详情页内联的 `html5player.setVideoHLS/High/Low(...)`，URL 带有过期时间的签名，
 * 所以每次 [getPages] 都重新拉取详情页，解析器本身不请求 m3u8。
 */
@ContentSourceParser("XVIDEOS", "XVideos", type = ContentType.HENTAI_VIDEO)
internal class XVideos(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.XVIDEOS, pageSize = 27, searchPageSize = 24) {

    // 实测 xvideos.es / xvideos2.com / xvideos3.com 等镜像对脚本请求会 301 自循环，只有 www.xvideos.com 可用。
    override val configKeyDomain = ConfigKey.Domain("www.xvideos.com")

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override fun getRequestHeaders(): Headers = Headers.Builder()
        .add("User-Agent", config[userAgentKey])
        .add("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        .add("Accept-Language", "en-US,en;q=0.9")
        .build()

    /**
     * 站点首页即“最新”；`RATING`/`POPULARITY` 在浏览模式下都落到站点的月度最佳榜 `/best/<上月>`；
     * `RELEVANCE` 只对搜索有意义（浏览模式等同最新）。搜索支持 relevance/uploaddate/rating/views 四种。
     */
    override val defaultSortOrder: SortOrder = SortOrder.NEWEST

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.NEWEST,
        SortOrder.RATING,
        SortOrder.POPULARITY,
        SortOrder.RELEVANCE,
    )

    override val filterCapabilities: ContentListFilterCapabilities
        get() = ContentListFilterCapabilities(
            // 站点标签页只有单个 slug（/tags/<slug>），不支持多标签与排除。
            isMultipleTagsSupported = false,
            isTagsExclusionSupported = false,
            isSearchSupported = true,
            // 关键字搜索只接受 k/sort/p；标签页不接受排序参数，二者不能组合。
            isSearchWithFiltersSupported = false,
            isYearSupported = false,
            isYearRangeSupported = false,
            isOriginalLocaleSupported = false,
            isAuthorSearchSupported = false,
        )

    private val filterOptionsMutex = Mutex()

    @Volatile
    private var filterOptionsCache: CachedFilterOptions? = null

    private class CachedFilterOptions(
        val domain: String,
        val options: ContentListFilterOptions,
        val loadedAt: Long,
    )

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
            val options = loadFilterOptions(currentDomain)
            filterOptionsCache = CachedFilterOptions(currentDomain, options, System.currentTimeMillis())
            options
        }
    }

    private suspend fun loadFilterOptions(currentDomain: String): ContentListFilterOptions {
        val url = "https://$currentDomain/tags"
        val doc = webClient.httpGet(url, getRequestHeaders()).parseHtml()
        val ranked = ArrayList<Pair<Long, ContentTag>>()
        val seen = HashSet<String>()
        for (anchor in doc.select("#tags a[href^=/tags/]")) {
            val slug = anchor.attr("href").removePrefix("/tags/").trimEnd('/')
            if (!isValidTagSlug(slug) || !seen.add(slug.lowercase())) continue
            val title = anchor.selectFirst("b")?.text()?.trim().orEmpty().ifEmpty { slug }
            val count = anchor.selectFirst(".navbadge")?.text()?.replace(",", "")?.trim()?.toLongOrNull() ?: 0L
            ranked += count to ContentTag(title, slug, source)
        }
        if (ranked.isEmpty()) {
            throw ParseException("XVideos: tag index not found", url)
        }
        val tags = ranked.sortedByDescending { it.first }.take(MAX_FILTER_TAGS).mapTo(LinkedHashSet()) { it.second }
        return ContentListFilterOptions(
            availableTags = tags,
            availableContentTypes = EnumSet.of(ContentType.HENTAI_VIDEO),
            availableContentRating = EnumSet.of(ContentRating.ADULT),
            tagGroups = listOf(ContentTagGroup(title = "热门标签", tags = tags)),
        )
    }

    /** 站点标签 slug 只含字母数字、下划线与连字符（实测 /tags 索引 2000 个条目全部满足）。 */
    private fun isValidTagSlug(slug: String): Boolean {
        if (slug.isEmpty() || slug.length > MAX_SLUG_LENGTH) return false
        if (!slug[0].isAsciiAlnum()) return false
        return slug.all { it.isAsciiAlnum() || it == '_' || it == '-' }
    }

    private fun Char.isAsciiAlnum(): Boolean = this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9'

    /**
     * 构造列表/搜索 URL。页码从 1 开始，站点各路由的页索引都是 `page - 1`：
     * `/new/N`、`/tags/<slug>/N`、`/best/<yyyy-MM>/N`、`/?k=…&p=N`。
     */
    internal fun buildListUrl(page: Int, order: SortOrder, filter: ContentListFilter): String {
        val index = (page - 1).coerceAtLeast(0)
        val base = "https://$domain"
        if (filter.tagsExclude.isNotEmpty()) {
            throw ParseException("XVideos: tag exclusion is not supported", base)
        }
        if (filter.tags.size > 1) {
            throw ParseException(
                "XVideos: only one tag is supported: ${filter.tags.joinToString(", ") { it.key }}",
                base,
            )
        }
        val query = filter.query?.trim().orEmpty()
        if (query.isNotEmpty()) {
            // 搜索页不接受标签；isSearchWithFiltersSupported=false，标签在搜索时被忽略。
            val sort = when (order) {
                SortOrder.NEWEST -> "uploaddate"
                SortOrder.RATING -> "rating"
                SortOrder.POPULARITY -> "views"
                else -> "relevance"
            }
            val paging = if (index > 0) "&p=$index" else ""
            return "$base/?k=${query.urlEncoded()}&sort=$sort$paging"
        }
        val tag = filter.tags.singleOrNull()
        if (tag != null) {
            if (!isValidTagSlug(tag.key)) {
                throw ParseException("XVideos: invalid tag filter key: ${tag.key}", base)
            }
            return "$base/tags/${tag.key}" + if (index > 0) "/$index" else ""
        }
        return when (order) {
            SortOrder.RATING, SortOrder.POPULARITY -> {
                // 站点 /best 会跳转到上个月榜单；页索引需要显式月份，故直接计算同一个月份。
                val month = YearMonth.now(ZoneOffset.UTC).minusMonths(1)
                "$base/best/$month" + if (index > 0) "/$index" else ""
            }
            else -> if (index > 0) "$base/new/$index" else "$base/"
        }
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        if (page <= 0) return emptyList()
        val url = buildListUrl(page, order, filter)
        val response = try {
            webClient.httpGet(url, getRequestHeaders())
        } catch (e: NotFoundException) {
            // 首页越界/不存在应暴露给调用方；后续页 404 视为到头。
            if (page > 1) return emptyList()
            throw e
        }
        val isTagRoute = filter.query.isNullOrBlank() && filter.tags.isNotEmpty()
        if (isTagRoute && !response.request.url.encodedPath.startsWith("/tags/")) {
            // 个别热门标签（如 big-ass-milf）被站点 301 到频道/模特主页，那不是视频列表页。
            response.close()
            return emptyList()
        }
        return parseListPage(response.parseHtml(), url, page)
    }

    internal fun parseListPage(doc: Document, requestUrl: String, requestedPage: Int): List<Content> {
        // 月度榜单页（/best）没有 #content 包裹，卡片直接在页面里；其余页面卡片都在 #content 内，
        // 以此排除页面其它区域的推荐/广告。
        val content: Element = doc.selectFirst("#content") ?: doc
        // 越界页（如 p=99999）站点会回落到最后一页，页码标记小于请求页时视为空。
        if (requestedPage > activePage(doc)) return emptyList()
        val result = ArrayList<Content>()
        val seen = HashSet<String>()
        // 只取 #content 内的卡片，页面其余区域（广告/推荐）不会混入。
        for (card in content.select("div.thumb-block")) {
            val link = card.selectFirst(".title a[href]") ?: continue
            val path = videoPath(link.attr("href")) ?: continue
            val eid = videoEid(path) ?: continue
            if (!seen.add(eid)) continue
            val title = cardTitle(card, link) ?: continue
            val duration = card.selectFirst(".duration")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            val uploader = card.selectFirst("a > .name, .name")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            result += Content(
                id = generateUid("video.$eid"),
                title = title,
                altTitles = emptySet(),
                url = path,
                publicUrl = path.toAbsoluteUrl(domain),
                rating = RATING_UNKNOWN,
                contentRating = ContentRating.ADULT,
                coverUrl = cardCover(card),
                tags = emptySet(),
                state = null,
                authors = setOfNotNull(uploader),
                description = duration?.let { "时长: $it" },
                chapters = null,
                source = source,
            )
        }
        if (result.isEmpty() && content === doc) {
            throw ParseException("XVideos: list container and cards not found", requestUrl)
        }
        return result
    }

    /** 列表页标题在 `div.title[title]`，搜索/首页是 `p.title > a[title]`；都缺失时取链接文字（去掉时长）。 */
    private fun cardTitle(card: Element, link: Element): String? {
        val raw = sequenceOf(
            link.attr("title"),
            card.selectFirst("[title].title")?.attr("title").orEmpty(),
            link.clone().also { it.select(".duration").remove() }.text(),
        ).map { it.trim().replace(WHITESPACE_REGEX, " ") }.firstOrNull { it.isNotEmpty() }
        return raw
    }

    private fun cardCover(card: Element): String? {
        val img = card.selectFirst("img") ?: return null
        return sequenceOf(img.attr("data-src"), img.attr("src"))
            .map { it.trim() }
            .firstOrNull { it.startsWith("https://") && !it.contains("blank") }
    }

    /**
     * 当前页码（1 起）。三种分页标记：`li > a.active`（首页文字为 "Newest" 即第 1 页）、
     * 榜单页的 `a.current[data-page]`（0 起）、无分页器（单页）。
     */
    private fun activePage(doc: Document): Int {
        val pagination = doc.selectFirst("div.pagination") ?: return 1
        val current = pagination.selectFirst("a.current[data-page]")
        if (current != null) {
            return (current.attr("data-page").trim().toIntOrNull() ?: 0) + 1
        }
        val active = pagination.selectFirst("a.active") ?: return 1
        return active.text().trim().toIntOrNull() ?: 1
    }

    /** 接受站点内 `/video.<eid>/<slug>`（可为绝对地址），返回不含域名的相对路径。 */
    private fun videoPath(href: String): String? {
        val trimmed = href.trim()
        val path = when {
            trimmed.startsWith("/") -> trimmed
            trimmed.startsWith("http://") || trimmed.startsWith("https://") -> {
                val url = trimmed.toHttpUrlOrNull() ?: return null
                url.encodedPath
            }
            else -> return null
        }.substringBefore('?').substringBefore('#')
        return path.takeIf { VIDEO_PATH_REGEX.matches(it) }
    }

    private fun videoEid(path: String): String? = VIDEO_PATH_REGEX.matchEntire(path)?.groupValues?.get(1)

    override suspend fun getDetails(manga: Content): Content {
        val path = videoPath(manga.url)
            ?: throw ParseException("XVideos: invalid video path: ${manga.url}", manga.url)
        val eid = videoEid(path) ?: throw ParseException("XVideos: video id missing: $path", path)
        val detailUrl = path.toAbsoluteUrl(domain)
        val doc = webClient.httpGet(detailUrl, getRequestHeaders()).parseHtml()

        val title = sequenceOf(
            doc.selectFirst("meta[property=og:title]")?.attr("content"),
            doc.selectFirst("h2.page-title")?.ownText(),
            manga.title,
        ).map { it?.trim()?.replace(WHITESPACE_REGEX, " ").orEmpty() }
            .firstOrNull { it.isNotEmpty() }
            ?: throw ParseException("XVideos: field title missing on detail page", detailUrl)
        val cover = doc.selectFirst("meta[property=og:image]")?.attr("content")?.trim()
            ?.takeIf { it.startsWith("https://") }
            ?: manga.coverUrl
        val duration = doc.selectFirst("h2.page-title .duration")?.text()?.trim()?.takeIf { it.isNotEmpty() }
        val quality = doc.selectFirst("h2.page-title .video-hd-mark")?.text()?.trim()?.takeIf { it.isNotEmpty() }
        val uploader = doc.selectFirst(".video-tags-list li.main-uploader .name")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() }
        val tags = LinkedHashSet<ContentTag>()
        for (anchor in doc.select(".video-tags-list a.is-keyword[href^=/tags/]")) {
            val slug = anchor.attr("href").removePrefix("/tags/").trimEnd('/')
            val label = anchor.text().trim()
            if (isValidTagSlug(slug) && label.isNotEmpty()) tags += ContentTag(label, slug, source)
        }
        val uploadDate = parseUploadDate(doc)
        val description = listOfNotNull(
            duration?.let { "时长: $it" },
            quality?.let { "清晰度: $it" },
        ).joinToString("\n").ifEmpty { manga.description }

        return manga.copy(
            title = title,
            coverUrl = cover,
            largeCoverUrl = cover,
            tags = tags,
            authors = setOfNotNull(uploader),
            description = description,
            chapters = listOf(
                ContentChapter(
                    id = generateUid("video.$eid|watch"),
                    title = "Watch",
                    number = 1f,
                    volume = 0,
                    url = path,
                    scanlator = null,
                    uploadDate = uploadDate,
                    branch = null,
                    source = source,
                ),
            ),
        )
    }

    /** `ld+json` 的 `uploadDate`（ISO-8601）；缺失或格式异常时返回 0，上传时间不是播放必需字段。 */
    private fun parseUploadDate(doc: Document): Long {
        val raw = doc.select("script[type=application/ld+json]").firstNotNullOfOrNull { script ->
            try {
                JSONObject(script.data()).optString("uploadDate").takeIf { it.isNotBlank() }
            } catch (_: JSONException) {
                null
            }
        } ?: return 0L
        return try {
            OffsetDateTime.parse(raw).toInstant().toEpochMilli()
        } catch (_: DateTimeParseException) {
            0L
        }
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val path = videoPath(chapter.url)
            ?: throw ParseException("XVideos: invalid chapter path: ${chapter.url}", chapter.url)
        val eid = videoEid(path) ?: throw ParseException("XVideos: video id missing: $path", path)
        val detailUrl = path.toAbsoluteUrl(domain)
        // 签名 URL 含过期时间，每次都重新取详情页。
        val html = webClient.httpGet(detailUrl, getRequestHeaders()).body.string()

        val preview = extractPlayerArgument(html, "setThumbUrl169")
            ?: extractPlayerArgument(html, "setThumbUrl")
        val sources = LinkedHashMap<String, String>()
        val seenPaths = HashSet<String>()
        for ((kind, method) in PLAYER_METHODS) {
            val url = extractPlayerArgument(html, method) ?: continue
            val parsed = url.toHttpUrlOrNull()
            if (parsed == null || !parsed.isHttps || parsed.host.isBlank()) continue
            // High/Low 在低清晰度视频上可能指向同一文件，按去掉签名的路径去重。
            if (!seenPaths.add("${parsed.host}${parsed.encodedPath}")) continue
            sources[kind] = url
        }
        if (sources.isEmpty()) {
            throw ParseException("XVideos: no playable source (HLS/MP4) found on detail page", detailUrl)
        }
        val headers = linkedMapOf(
            "User-Agent" to config[userAgentKey],
            "Referer" to "https://$domain/",
        )
        return sources.map { (kind, url) ->
            ContentPage(
                id = generateUid("video.$eid|$kind"),
                url = url,
                preview = preview?.takeIf { it.startsWith("https://") },
                headers = headers,
                source = source,
            )
        }
    }

    /**
     * 提取 `html5player.<method>('<value>')` 的字符串参数。值是无转义的单引号字符串，
     * 用 indexOf 迭代扫描，不使用带分支重复的正则，避免长页面上栈溢出。
     */
    internal fun extractPlayerArgument(html: String, method: String): String? {
        val marker = "html5player.$method('"
        val start = html.indexOf(marker)
        if (start < 0) return null
        val from = start + marker.length
        val end = html.indexOf('\'', from)
        if (end < 0) return null
        val value = html.substring(from, end).trim()
        if (value.isEmpty() || value.length > MAX_URL_LENGTH) return null
        if (value.any { it == '\\' || it == '\n' || it == '\r' }) return null
        return value
    }

    private companion object {
        const val FILTER_OPTIONS_TTL_MS = 10 * 60 * 1000L
        const val MAX_FILTER_TAGS = 100
        const val MAX_SLUG_LENGTH = 128
        const val MAX_URL_LENGTH = 4096

        // 单次线性匹配，无嵌套重复。
        val VIDEO_PATH_REGEX = Regex("""/video\.([A-Za-z0-9]{3,32})/[^\s?#]*""")
        val WHITESPACE_REGEX = Regex("""\s+""")

        /** 播放源顺序：HLS（自带多码率）优先，其后是高/低清 MP4。 */
        val PLAYER_METHODS = listOf(
            "hls" to "setVideoHLS",
            "high" to "setVideoUrlHigh",
            "low" to "setVideoUrlLow",
        )
    }
}
