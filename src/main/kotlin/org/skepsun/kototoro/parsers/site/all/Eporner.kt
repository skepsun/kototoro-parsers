package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Headers
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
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
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.EnumSet
import java.util.LinkedHashSet

/**
 * Eporner 视频解析器。
 *
 * 最后验证: 2026-12-17（经代理；站点与媒体 CDN 直连均超时，需要代理）。
 *
 * 站点协议:
 * - 列表与搜索走官方 REST JSON API v2 `/api/v2/video/search/`（20 条/页）。`query=all` 即全站列表；
 *   垃圾词返回 `{"total_count":0,"videos":[]}`，越界页码返回空 `videos`，不需要额外过滤。
 *   `order` 实测有效值：latest、top-rated、most-popular、top-weekly、top-monthly（另有 longest、
 *   shortest，没有对应的 [SortOrder] 因此不暴露）；未知 `order` 会被静默当作 latest，所以只发送白名单值。
 * - 分类与标签没有 API 入口，只能解析 HTML：`/cat/{slug}/`（可带 `SORT-{x}/`）与 `/tag/{slug}/`，
 *   翻页为末尾追加 `{n}/`，越界页码或不存在的标签返回 HTTP 404 且正文是推荐卡片，必须当作空页/未找到。
 *   不存在的分类会 301 到首页（200 + 推荐卡片），因此通过最终 URL 路径校验，不匹配即抛 [NotFoundException]。
 *   `/tag/` 页面没有排序参数（带 `SORT-` 会 301 回去），排序仅对分类生效。
 * - 详情 `/api/v2/video/id/` 是扁平元数据，不含 hash；未知 ID 返回空数组 `[]`。分类、标签、演员取自详情页
 *   `#video-info-tags`。播放需要详情页脚本里的 32 位 `EP.video.player.hash`：按 8 位十六进制分四段，
 *   各自转 36 进制后拼接，再请求 `/xhr/video/{id}?hash=…`，得到多档 MP4 直链。直链含时间戳与 IP 的
 *   短时令牌，所以 [getPages] 每次现取，不缓存。
 *
 * 登录: 公开内容全部匿名可见，账号只影响订阅/收藏等个人功能，因此不实现登录，也不绕过任何限制。
 * 域名: 实测只有 `www.eporner.com` 可用（`eporner.com` 301 到 www，`eporner.pro` 404），所有请求使用 [domain]。
 */
@ContentSourceParser("EPORNER", "Eporner", "", type = ContentType.HENTAI_VIDEO)
internal class Eporner(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.EPORNER, pageSize = PAGE_SIZE, searchPageSize = PAGE_SIZE) {

    override val configKeyDomain = ConfigKey.Domain("www.eporner.com")

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.NEWEST,
        SortOrder.POPULARITY,
        SortOrder.POPULARITY_WEEK,
        SortOrder.POPULARITY_MONTH,
        SortOrder.RATING,
    )

    // API 不带 order 时按最新排序；枚举里 POPULARITY 排在 NEWEST 前，需显式指定避免基类取到 POPULARITY。
    override val defaultSortOrder: SortOrder = SortOrder.NEWEST

    // 关键字只能走 API，分类/标签只能走 HTML，两者无法组合；只允许单个分类或标签。
    override val filterCapabilities: ContentListFilterCapabilities = ContentListFilterCapabilities(
        isMultipleTagsSupported = false,
        isTagsExclusionSupported = false,
        isSearchSupported = true,
        isSearchWithFiltersSupported = false,
        isYearSupported = false,
        isYearRangeSupported = false,
        isOriginalLocaleSupported = false,
        isAuthorSearchSupported = false,
    )

    private val filterOptionsMutex = Mutex()

    @Volatile
    private var filterOptionsCache: CachedFilterOptions? = null

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override fun getRequestHeaders(): Headers = Headers.Builder()
        .add("User-Agent", config[userAgentKey])
        .add("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        .add("Accept-Language", "en-US,en;q=0.9")
        .add("Referer", "https://$domain/")
        .build()

    private fun jsonHeaders(): Headers = getRequestHeaders().newBuilder()
        .set("Accept", "application/json")
        .build()

    override suspend fun getFilterOptions(): ContentListFilterOptions {
        val currentDomain = domain
        val cached = filterOptionsCache
        if (cached != null && cached.domain == currentDomain &&
            System.currentTimeMillis() - cached.loadedAt <= FILTER_OPTIONS_TTL_MS
        ) {
            return cached.options
        }
        return filterOptionsMutex.withLock {
            val lockedCache = filterOptionsCache
            if (lockedCache != null && lockedCache.domain == currentDomain &&
                System.currentTimeMillis() - lockedCache.loadedAt <= FILTER_OPTIONS_TTL_MS
            ) {
                return@withLock lockedCache.options
            }
            val options = loadFilterOptions()
            filterOptionsCache = CachedFilterOptions(currentDomain, options, System.currentTimeMillis())
            options
        }
    }

    private suspend fun loadFilterOptions(): ContentListFilterOptions {
        val url = "https://$domain/cats/"
        val doc = webClient.httpGet(url, getRequestHeaders()).parseHtml()
        val categories = LinkedHashSet<ContentTag>()
        val seen = HashSet<String>()
        for (anchor in doc.select(".categoriesbox .ctbinner a[href]")) {
            val slug = CAT_PATH_REGEX.matchEntire(anchor.attr("href").trim())?.groupValues?.get(1) ?: continue
            if (slug == ALL_SLUG || !seen.add(slug)) {
                continue
            }
            val title = anchor.selectFirst("h2")?.text()?.trim().orEmpty()
                .ifEmpty { anchor.attr("title").trim() }
                .ifEmpty { slug.replace('-', ' ') }
            categories += ContentTag(title, "$CATEGORY_PREFIX$slug", source)
            if (categories.size >= MAX_FILTER_TAG_COUNT) {
                break
            }
        }
        if (categories.isEmpty()) {
            throw ParseException("Eporner: categories not found", url)
        }
        return ContentListFilterOptions(
            availableTags = categories,
            availableContentTypes = EnumSet.of(ContentType.HENTAI_VIDEO),
            availableContentRating = EnumSet.of(ContentRating.ADULT),
            tagGroups = listOf(ContentTagGroup(title = "分类", tags = categories)),
        )
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        if (page <= 0) {
            return emptyList()
        }
        if (filter.tagsExclude.isNotEmpty()) {
            throw ParseException("Eporner: tag exclusion is not supported", "https://$domain/")
        }
        val query = filter.query?.trim().orEmpty()
        if (query.isNotEmpty()) {
            return searchApi(query, page, order)
        }
        return when (filter.tags.size) {
            0 -> searchApi("all", page, order)
            1 -> listHtml(parseTagKey(filter.tags.first()), page, order)
            else -> throw ParseException(
                "Eporner: only one category or tag is supported: ${filter.tags.joinToString { it.key }}",
                "https://$domain/",
            )
        }
    }

    private fun apiOrder(order: SortOrder): String = when (order) {
        SortOrder.NEWEST -> "latest"
        SortOrder.POPULARITY -> "most-popular"
        SortOrder.POPULARITY_WEEK -> "top-weekly"
        SortOrder.POPULARITY_MONTH -> "top-monthly"
        SortOrder.RATING -> "top-rated"
        else -> "latest"
    }

    private fun htmlSortSegment(order: SortOrder): String? = when (order) {
        SortOrder.POPULARITY -> "SORT-most-viewed"
        SortOrder.POPULARITY_WEEK -> "SORT-top-weekly"
        SortOrder.POPULARITY_MONTH -> "SORT-top-monthly"
        SortOrder.RATING -> "SORT-top-rated"
        else -> null
    }

    private suspend fun searchApi(query: String, page: Int, order: SortOrder): List<Content> {
        val url = "https://$domain/api/v2/video/search/?query=${query.take(MAX_QUERY_LENGTH).urlEncoded()}" +
            "&per_page=$PAGE_SIZE&page=$page&order=${apiOrder(order)}&thumbsize=big&format=json"
        val json = fetchJson(url)
        val videos = (json as? JSONObject)?.optJSONArray("videos")
            ?: throw ParseException("Eporner: field videos missing in search response", url)
        val result = ArrayList<Content>(videos.length())
        for (i in 0 until videos.length()) {
            val video = videos.optJSONObject(i) ?: continue
            parseApiVideo(video)?.let(result::add)
        }
        return result
    }

    private suspend fun fetchJson(url: String): Any {
        val body = webClient.httpGet(url, jsonHeaders()).use { it.body.string() }
        return try {
            JSONTokener(body).nextValue()
        } catch (e: JSONException) {
            throw ParseException("Eporner: invalid JSON response: ${e.message}", url)
        }
    }

    private fun parseApiVideo(video: JSONObject): Content? {
        val id = video.optString("id").trim()
        val title = video.optString("title").trim()
        if (!VIDEO_ID_REGEX.matches(id) || title.isEmpty()) {
            return null
        }
        val cover = video.optJSONObject("default_thumb")?.optString("src")?.trim()
            ?.takeIf { it.startsWith("https://") }
        val duration = video.optString("length_min").trim().takeIf { it.isNotEmpty() }
        return Content(
            id = generateUid(id),
            title = title,
            altTitles = emptySet(),
            url = videoPath(id),
            publicUrl = videoPath(id).toAbsoluteUrl(domain),
            rating = parseRate(video.optString("rate")),
            contentRating = ContentRating.ADULT,
            coverUrl = cover,
            tags = emptySet(),
            state = null,
            authors = emptySet(),
            description = duration?.let { "时长: $it" },
            chapters = null,
            source = source,
        )
    }

    /** API 的 `rate` 是 0~5 的字符串，0.00 表示尚无评分。 */
    private fun parseRate(raw: String): Float {
        val value = raw.trim().toFloatOrNull() ?: return RATING_UNKNOWN
        return if (value <= 0f) RATING_UNKNOWN else (value / 5f).coerceIn(0f, 1f)
    }

    private fun videoPath(id: String) = "/video-$id/"

    private enum class ListKind(val segment: String, val keyPrefix: String) {
        CATEGORY("cat", CATEGORY_PREFIX),
        TAG("tag", TAG_PREFIX),
    }

    private data class ListTarget(val kind: ListKind, val slug: String)

    private fun parseTagKey(tag: ContentTag): ListTarget {
        val key = tag.key
        val kind = ListKind.values().firstOrNull { key.startsWith(it.keyPrefix) }
            ?: throw ParseException("Eporner: unsupported tag filter key: $key", "https://$domain/")
        val slug = key.removePrefix(kind.keyPrefix)
        if (!SLUG_REGEX.matches(slug)) {
            throw ParseException("Eporner: invalid slug in tag filter key: $key", "https://$domain/")
        }
        return ListTarget(kind, slug)
    }

    private suspend fun listHtml(target: ListTarget, page: Int, order: SortOrder): List<Content> {
        val sort = if (target.kind == ListKind.CATEGORY) htmlSortSegment(order) else null
        val path = buildString {
            append('/').append(target.kind.segment).append('/').append(target.slug).append('/')
            if (sort != null) append(sort).append('/')
            if (page > 1) append(page).append('/')
        }
        val url = "https://$domain$path"
        val doc = try {
            val response = webClient.httpGet(url, getRequestHeaders())
            // 不存在的分类会 301 到首页并返回推荐卡片；最终路径不是请求的列表路径就视为未找到。
            val finalPath = response.request.url.encodedPath
            val basePath = "/${target.kind.segment}/${target.slug}/"
            if (!finalPath.startsWith(basePath)) {
                response.close()
                throw NotFoundException("Eporner: ${target.kind.keyPrefix}${target.slug} not found", url)
            }
            response.parseHtml()
        } catch (e: NotFoundException) {
            if (page > 1) {
                return emptyList()
            }
            throw e
        }
        return parseHtmlList(doc, url)
    }

    private fun parseHtmlList(doc: Document, url: String): List<Content> {
        val container = doc.selectFirst("#vidresults")
            ?: throw ParseException("Eporner: list container not found", url)
        val seen = HashSet<String>()
        val result = ArrayList<Content>()
        for (card in container.select("div.mb")) {
            val link = card.selectFirst("p.mbtit a[href]") ?: card.selectFirst("a[href]") ?: continue
            val id = VIDEO_HREF_REGEX.find(link.attr("href").trim())?.groupValues?.get(1) ?: continue
            if (!seen.add(id)) {
                continue
            }
            val title = sequenceOf(link.text(), card.selectFirst("img")?.attr("alt"))
                .map { it?.trim().orEmpty() }
                .firstOrNull { it.isNotEmpty() }
                ?: continue
            val cover = card.selectFirst("img")?.attr("src")?.trim()?.takeIf { it.startsWith("https://") }
            val duration = card.selectFirst(".mbtim")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            val percent = card.selectFirst(".mbrate")?.text()?.trim()?.removeSuffix("%")?.toFloatOrNull()
            result += Content(
                id = generateUid(id),
                title = title,
                altTitles = emptySet(),
                url = videoPath(id),
                publicUrl = videoPath(id).toAbsoluteUrl(domain),
                rating = percent?.takeIf { it > 0f }?.let { (it / 100f).coerceIn(0f, 1f) } ?: RATING_UNKNOWN,
                contentRating = ContentRating.ADULT,
                coverUrl = cover,
                tags = emptySet(),
                state = null,
                authors = emptySet(),
                description = duration?.let { "时长: $it" },
                chapters = null,
                source = source,
            )
        }
        return result
    }

    override suspend fun getDetails(manga: Content): Content {
        val id = videoIdOf(manga.url)
        val apiUrl = "https://$domain/api/v2/video/id/?id=$id&thumbsize=big&format=json"
        val json = fetchJson(apiUrl) as? JSONObject
            ?: throw NotFoundException("Eporner: video $id not found", apiUrl)
        val title = json.optString("title").trim().ifEmpty { manga.title }
        val pageUrl = "https://$domain${videoPath(id)}"
        val doc = webClient.httpGet(pageUrl, getRequestHeaders()).parseHtml()
        val info = doc.selectFirst("#video-info-tags")
            ?: throw ParseException("Eporner: field video-info-tags missing on detail page", pageUrl)
        val tags = LinkedHashSet<ContentTag>()
        for (anchor in info.select("li.vit-category a[href], li.vit-tag a[href]")) {
            parseTagLink(anchor)?.let(tags::add)
        }
        val authors = info.select("li.vit-pornstar a[href]")
            .map { it.text().trim() }
            .filter { it.isNotEmpty() }
            .toCollection(LinkedHashSet())
        val cover = json.optJSONObject("default_thumb")?.optString("src")?.trim()
            ?.takeIf { it.startsWith("https://") }
        val duration = json.optString("length_min").trim().takeIf { it.isNotEmpty() }
        val views = json.optLong("views", -1L).takeIf { it >= 0 }
        val description = listOfNotNull(
            duration?.let { "时长: $it" },
            views?.let { "播放: $it" },
        ).joinToString("\n").ifEmpty { null }
        val chapter = ContentChapter(
            id = generateUid("$id|video"),
            title = "Watch",
            number = 1f,
            volume = 0,
            url = videoPath(id),
            scanlator = null,
            uploadDate = parseAdded(json.optString("added")),
            branch = null,
            source = source,
        )
        return manga.copy(
            title = title,
            rating = parseRate(json.optString("rate")),
            contentRating = ContentRating.ADULT,
            coverUrl = cover ?: manga.coverUrl,
            largeCoverUrl = cover ?: manga.coverUrl,
            tags = tags,
            authors = authors,
            description = description ?: manga.description,
            chapters = listOf(chapter),
        )
    }

    private fun parseTagLink(anchor: Element): ContentTag? {
        val match = TAG_HREF_REGEX.matchEntire(anchor.attr("href").trim()) ?: return null
        val kind = if (match.groupValues[1] == "cat") ListKind.CATEGORY else ListKind.TAG
        val slug = match.groupValues[2]
        if (kind == ListKind.CATEGORY && slug == ALL_SLUG) {
            return null
        }
        val title = anchor.text().trim().ifEmpty { slug.replace('-', ' ') }
        return ContentTag(title, "${kind.keyPrefix}$slug", source)
    }

    private fun parseAdded(raw: String): Long {
        val value = raw.trim()
        if (value.isEmpty()) {
            return 0L
        }
        return try {
            LocalDateTime.parse(value, DATE_FORMAT).toInstant(ZoneOffset.UTC).toEpochMilli()
        } catch (_: DateTimeParseException) {
            0L
        }
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val id = videoIdOf(chapter.url)
        val pageUrl = "https://$domain${videoPath(id)}"
        val html = webClient.httpGet(pageUrl, getRequestHeaders()).use { it.body.string() }
        val hash = HASH_REGEX.find(html)?.groupValues?.get(1)
            ?: throw ParseException("Eporner: player hash not found on detail page", pageUrl)
        val xhrUrl = "https://$domain/xhr/video/$id?hash=${transformHash(hash)}" +
            "&device=generic&domain=${domain.urlEncoded()}&fallback=false"
        val json = fetchJson(xhrUrl) as? JSONObject
            ?: throw ParseException("Eporner: unexpected xhr response", xhrUrl)
        if (json.optBoolean("available", true).not()) {
            throw NotFoundException("Eporner: video $id is not available", xhrUrl)
        }
        val mp4 = json.optJSONObject("sources")?.optJSONObject("mp4")
            ?: throw ParseException("Eporner: field sources.mp4 missing in xhr response", xhrUrl)
        val streams = ArrayList<Pair<Int, String>>()
        for (key in mp4.keys()) {
            val entry = mp4.optJSONObject(key) ?: continue
            val src = entry.optString("src").trim()
            if (!src.startsWith("https://")) {
                continue
            }
            val label = entry.optString("labelShort").ifEmpty { key }
            streams += (QUALITY_REGEX.find(label)?.groupValues?.get(1)?.toIntOrNull() ?: 0) to src
        }
        if (streams.isEmpty()) {
            throw ParseException("Eporner: no MP4 sources in xhr response", xhrUrl)
        }
        val preview = POSTER_REGEX.find(html)?.groupValues?.get(1)
        val headers = mapOf(
            "User-Agent" to config[userAgentKey],
            "Referer" to "https://$domain/",
        )
        return streams.sortedByDescending { it.first }.map { (quality, src) ->
            ContentPage(
                // 直链里的令牌/IP/CDN 主机会变，只用视频 ID 与清晰度生成稳定 ID。
                id = generateUid("$id|$quality"),
                url = src,
                preview = preview,
                headers = headers,
                source = source,
            )
        }
    }

    /** 32 位十六进制 hash → 四段 8 位十六进制，各自转 36 进制后拼接（站点播放器脚本的算法）。 */
    internal fun transformHash(hash: String): String = buildString {
        for (i in 0 until 32 step 8) {
            append(hash.substring(i, i + 8).toLong(16).toString(36))
        }
    }

    private fun videoIdOf(url: String): String =
        VIDEO_HREF_REGEX.find(url)?.groupValues?.get(1)
            ?: throw ParseException("Eporner: cannot extract video id from url", url)

    private data class CachedFilterOptions(
        val domain: String,
        val options: ContentListFilterOptions,
        val loadedAt: Long,
    )

    private companion object {
        const val PAGE_SIZE = 20
        const val MAX_QUERY_LENGTH = 100
        const val MAX_FILTER_TAG_COUNT = 120
        const val FILTER_OPTIONS_TTL_MS = 10 * 60 * 1000L
        const val CATEGORY_PREFIX = "cat:"
        const val TAG_PREFIX = "tag:"
        const val ALL_SLUG = "all"
        val VIDEO_ID_REGEX = Regex("""[A-Za-z0-9]{1,32}""")
        val VIDEO_HREF_REGEX = Regex("""/video-([A-Za-z0-9]{1,32})(?:/|$)""")
        val SLUG_REGEX = Regex("""[A-Za-z0-9][A-Za-z0-9_-]{0,99}""")
        val CAT_PATH_REGEX = Regex("""/cat/([A-Za-z0-9][A-Za-z0-9_-]{0,99})/""")
        val TAG_HREF_REGEX = Regex("""/(cat|tag)/([A-Za-z0-9][A-Za-z0-9_-]{0,99})/""")
        val HASH_REGEX = Regex("""EP\.video\.player\.hash\s*=\s*['"]([a-f0-9]{32})['"]""", RegexOption.IGNORE_CASE)
        val POSTER_REGEX = Regex("""EP\.video\.player\.poster\s*=\s*['"](https://[^'"\s]+)['"]""")
        val QUALITY_REGEX = Regex("""(\d{3,4})p""")
        val DATE_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    }
}
