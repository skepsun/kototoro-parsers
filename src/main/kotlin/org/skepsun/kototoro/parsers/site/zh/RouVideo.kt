package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.Response
import org.json.JSONArray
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
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid
import org.skepsun.kototoro.parsers.util.parseHtml
import java.net.URLDecoder
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import java.util.EnumSet

/**
 * 肉视频 — rou.video 的成人视频站（TanStack Start SSR HTML，繁体中文界面）。
 *
 * 站点: https://rou.video（镜像 https://rouvb2.xyz；首页 `/home` 混排短剧/视频/推荐，
 * 视频列表固定使用 `/v`）。
 * 最后验证: 2026-12-17（经本机 7890 代理实机复核）
 *
 * 页面与参数（全部匿名可看，未发现登录才能解锁的内容）:
 * - 列表 `/v?order=&page=`，每页 26 条；`order` 为 `createdAt`（最新發布，默认）/
 *   `viewCount`（最多觀看）/ `likeCount`（最多喜歡）。只有这三种排序。
 * - 标签 `/t/{tag}?order=&page=`；标签名来自 `/cat` 的分类/题材/片商链接（按顺序最多取
 *   120 个），key 与显示名都是 URL 解码后的标签文本。站点只支持单个标签，不支持排除标签。
 * - 搜索 `/search?q=&t=&sort=&page=`，`t` 可与关键字叠加；`sort` 为 `createdAt:desc` /
 *   `viewCount:desc` / `likeCount:desc`（缺省 `""` 是相关度，但列表默认是 `UPDATED`，
 *   所以这里统一发送已验证的 `createdAt:desc`）。垃圾词返回 200 + 空态文案且没有推荐卡；
 *   解析时仍优先识别空态文案，无命中返回空列表。
 * - 列表/标签越界页仍是 200、没有卡片；未知标签第一页返回 404、第二页返回空态文案。
 *   卡片旁的 `/api/hop/` 广告链接不是视频，按 `/v/{id}` 路径过滤。
 * - 详情 `/v/{id}`：`h1` 标题、隐藏的简体标题、`og:image` 封面、`details` 内的简介、
 *   `a[href^=/t/]` 标签，以及 `application/ld+json` 的 VideoObject（`genre` 可兜底标签，
 *   `uploadDate` 用作章节日期）。「這部影片還沒有簡介。」视为无简介；
 *   `<meta name="description">` 是全站固定欢迎语，不能当简介。
 * - 单视频 = 单章节，章节 url 保存 `/v/{id}`；[getPages] 返回 `/api/hls/{id}`，带详情页
 *   Referer 与 UA。HLS 播放列表与分片是 PNG 包装（见 [RouVideoPngPayload]），在 [intercept]
 *   中透明还原，非 `/hls/` 的封面等请求原样透传；这里不抓取 m3u8。
 */
@ContentSourceParser("ROUVIDEO", "肉视频", "zh", type = ContentType.HENTAI_VIDEO)
internal class RouVideo(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.ROUVIDEO, pageSize = 26) {

    override val configKeyDomain = ConfigKey.Domain("rou.video", "rouvb2.xyz")

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.UPDATED,
        SortOrder.POPULARITY,
        SortOrder.RATING,
    )

    override val defaultSortOrder: SortOrder = SortOrder.UPDATED

    override val filterCapabilities: ContentListFilterCapabilities = ContentListFilterCapabilities(
        isMultipleTagsSupported = false,
        isTagsExclusionSupported = false,
        isSearchSupported = true,
        isSearchWithFiltersSupported = true,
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
        .add("Accept-Language", "zh-TW,zh;q=0.9,en;q=0.8")
        .add("Referer", "https://$domain/")
        .build()

    /** HLS 播放列表与分片是 PNG 包装，在响应链上还原；非 `/hls/` 请求（封面等）原样透传。 */
    override fun intercept(chain: Interceptor.Chain): Response =
        RouVideoPngPayload.decodeResponse(chain.proceed(chain.request()))

    override suspend fun getFilterOptions(): ContentListFilterOptions {
        val cached = filterOptionsCache
        if (cached != null && cached.isFresh(domain)) {
            return cached.options
        }
        return filterOptionsMutex.withLock {
            val currentDomain = domain
            val locked = filterOptionsCache
            if (locked != null && locked.isFresh(currentDomain)) {
                return@withLock locked.options
            }
            val options = loadFilterOptions(currentDomain)
            filterOptionsCache = CachedFilterOptions(currentDomain, options, System.currentTimeMillis())
            options
        }
    }

    private suspend fun loadFilterOptions(currentDomain: String): ContentListFilterOptions {
        val url = "https://$currentDomain/cat"
        val doc = webClient.httpGet(url, getRequestHeaders()).parseHtml()
        val tags = LinkedHashSet<ContentTag>()
        val scope = doc.selectFirst("main") ?: doc
        for (link in scope.select("a[href^=/t/]")) {
            if (tags.size >= MAX_TAG_COUNT) break
            val key = parseTagKey(link.attr("href")) ?: continue
            tags.add(ContentTag(key, key, source))
        }
        if (tags.isEmpty()) {
            FALLBACK_TAGS.mapTo(tags) { ContentTag(it, it, source) }
        }
        return ContentListFilterOptions(
            availableTags = tags,
            availableContentRating = EnumSet.of(ContentRating.ADULT),
            availableContentTypes = EnumSet.of(ContentType.HENTAI_VIDEO),
        )
    }

    internal fun buildListUrl(page: Int, order: SortOrder, filter: ContentListFilter): String {
        val safePage = page.coerceAtLeast(1)
        val query = filter.query?.trim().orEmpty()
        if (filter.tags.size > 1) {
            throw ParseException("肉视频: 站点不支持同时筛选多个标签", filter.tags.joinToString { it.key })
        }
        if (filter.tagsExclude.isNotEmpty()) {
            throw ParseException("肉视频: 站点不支持排除标签", filter.tagsExclude.joinToString { it.key })
        }
        if (query.isNotEmpty()) {
            val builder = "https://$domain/search".toHttpUrl().newBuilder()
                .addQueryParameter("q", query)
            filter.tags.firstOrNull()?.let { builder.addQueryParameter("t", requireTagValue(it)) }
            builder.addQueryParameter("sort", searchSortOf(order))
            if (safePage > 1) builder.addQueryParameter("page", safePage.toString())
            return builder.build().toString()
        }
        val tag = filter.tags.firstOrNull()
        val builder = if (tag == null) {
            "https://$domain/v".toHttpUrl().newBuilder()
        } else {
            "https://$domain/t".toHttpUrl().newBuilder().addPathSegment(requireTagValue(tag))
        }
        listSortOf(order)?.let { builder.addQueryParameter("order", it) }
        if (safePage > 1) builder.addQueryParameter("page", safePage.toString())
        return builder.build().toString()
    }

    /** 站点标签就是标签名本身；空值、超长或带控制字符的 key 视为非法，不回退到首页。 */
    private fun requireTagValue(tag: ContentTag): String {
        val value = tag.key.trim()
        if (value.isEmpty() || value.length > MAX_TAG_LENGTH || value.any { it.isISOControl() }) {
            throw ParseException("肉视频: 非法的标签 key", tag.key)
        }
        return value
    }

    private fun listSortOf(order: SortOrder): String? = when (order) {
        SortOrder.POPULARITY -> "viewCount"
        SortOrder.RATING -> "likeCount"
        else -> null
    }

    private fun searchSortOf(order: SortOrder): String = when (order) {
        SortOrder.POPULARITY -> "viewCount:desc"
        SortOrder.RATING -> "likeCount:desc"
        else -> "createdAt:desc"
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        val safePage = page.coerceAtLeast(1)
        val url = buildListUrl(safePage, order, filter)
        val doc = try {
            webClient.httpGet(url, getRequestHeaders()).parseHtml()
        } catch (e: NotFoundException) {
            // 未知标签第一页会直接 404；第二页及越界页是 200 空态，这里按页码区分。
            if (safePage > 1) return emptyList()
            throw e
        }
        if (hasEmptyState(doc)) return emptyList()
        if (doc.selectFirst("main") == null) {
            throw ParseException("肉视频: 列表页缺少主内容区，页面结构可能已变化", url)
        }
        val items = parseListItems(doc)
        if (items.isNotEmpty()) return items
        if (safePage > 1) return emptyList()
        throw ParseException("肉视频: 列表页没有视频卡片，页面结构可能已变化", url)
    }

    internal fun parseListItems(doc: Document): List<Content> {
        val scope = doc.selectFirst("main") ?: doc
        val result = LinkedHashMap<String, Content>()
        for (card in scope.select("a[href^=/v/]")) {
            if (card.closest("aside") != null) continue
            val videoId = videoIdOf(card.attr("href")) ?: continue
            val title = card.selectFirst("h3")?.text()?.trim().orEmpty()
            if (title.isEmpty() || videoId in result) continue
            result[videoId] = parseCard(card, videoId, title)
        }
        return result.values.toList()
    }

    private fun parseCard(card: Element, videoId: String, title: String): Content {
        val path = videoPath(videoId)
        val cover = card.select("img").firstNotNullOfOrNull { resolveImageUrl(it.attr("src")) }
        val altTitle = card.selectFirst("div.hidden")?.text()?.trim().orEmpty()
        return Content(
            id = generateUid(path),
            title = title,
            altTitles = if (altTitle.isNotEmpty() && altTitle != title) setOf(altTitle) else emptySet(),
            url = path,
            publicUrl = "https://$domain$path",
            rating = RATING_UNKNOWN,
            contentRating = ContentRating.ADULT,
            coverUrl = cover,
            largeCoverUrl = cover,
            tags = emptySet(),
            state = null,
            authors = emptySet(),
            description = null,
            chapters = null,
            source = source,
        )
    }

    override suspend fun getDetails(manga: Content): Content {
        val videoId = videoIdOf(manga.url.trim().ifEmpty { manga.publicUrl.trim() })
            ?: throw ParseException("肉视频: 无法解析视频地址", manga.url)
        val path = videoPath(videoId)
        val url = "https://$domain$path"
        val doc = webClient.httpGet(url, getRequestHeaders()).parseHtml()
        val jsonLd = parseJsonLd(doc)
        val h1 = doc.selectFirst("main h1") ?: doc.selectFirst("h1")
        val title = h1?.text()?.trim().orEmpty()
            .ifEmpty { jsonLd?.optString("name")?.trim().orEmpty() }
            .ifEmpty { throw ParseException("肉视频: 详情页缺少标题", url) }
        val altTitle = h1?.nextElementSibling()
            ?.takeIf { it.hasClass("hidden") }
            ?.text()
            ?.trim()
            .orEmpty()
        val cover = resolveImageUrl(doc.selectFirst("meta[property=og:image]")?.attr("content"))
            ?: parseLdCover(jsonLd)
            ?: resolveImageUrl(doc.selectFirst("meta[name=twitter:image]")?.attr("content"))
            ?: manga.coverUrl
        val description = parseDescription(doc, jsonLd, title)
        val tags = parseDetailTags(doc, jsonLd)
        val chapter = ContentChapter(
            id = generateUid(path),
            title = "正片",
            number = 1f,
            volume = 0,
            url = path,
            scanlator = null,
            uploadDate = parseUploadDate(jsonLd?.optString("uploadDate")),
            branch = null,
            source = source,
        )
        return manga.copy(
            title = title,
            altTitles = if (altTitle.isNotEmpty() && altTitle != title) setOf(altTitle) else manga.altTitles,
            url = path,
            publicUrl = url,
            rating = RATING_UNKNOWN,
            contentRating = ContentRating.ADULT,
            coverUrl = cover,
            largeCoverUrl = cover ?: manga.largeCoverUrl,
            tags = tags,
            state = null,
            description = description,
            chapters = listOf(chapter),
            source = source,
        )
    }

    private fun parseDescription(doc: Document, jsonLd: JSONObject?, title: String): String? {
        val details = doc.select("main details").firstOrNull { details ->
            details.selectFirst("summary")?.text()?.contains(DESCRIPTION_HEADING) == true
        } ?: doc.selectFirst("main details") ?: doc.selectFirst("details")
        if (details != null) {
            val text = details.select("p")
                .map { it.text().trim() }
                .filter { it.isNotEmpty() }
                .joinToString("\n")
            return text.takeUnless { it.isEmpty() || it == NO_DESCRIPTION }
        }
        val ldDescription = jsonLd?.optString("description")?.trim().orEmpty()
        return ldDescription.takeUnless { it.isEmpty() || it == NO_DESCRIPTION || it == title }
    }

    private fun parseDetailTags(doc: Document, jsonLd: JSONObject?): Set<ContentTag> {
        val tags = LinkedHashSet<ContentTag>()
        val scope = doc.selectFirst("main") ?: doc
        for (link in scope.select("a[href^=/t/]")) {
            if (link.closest("aside") != null) continue
            val key = parseTagKey(link.attr("href")) ?: continue
            val title = link.text().trim().removePrefix("#").trim().ifEmpty { key }
            if (tags.none { it.key == key }) {
                tags.add(ContentTag(title, key, source))
            }
        }
        for (genre in parseLdGenres(jsonLd)) {
            if (tags.any { it.key.equals(genre, ignoreCase = true) || it.title.equals(genre, ignoreCase = true) }) {
                continue
            }
            tags.add(ContentTag(genre, genre, source))
        }
        return tags
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val videoId = videoIdOf(chapter.url.trim())
            ?: throw ParseException("肉视频: 无法解析章节地址", chapter.url)
        val path = videoPath(videoId)
        return listOf(
            ContentPage(
                id = generateUid("$path|stream"),
                url = "https://$domain/api/hls/$videoId",
                preview = null,
                headers = mapOf(
                    "User-Agent" to config[userAgentKey],
                    "Referer" to "https://$domain$path",
                ),
                source = source,
            ),
        )
    }

    private fun parseJsonLd(doc: Document): JSONObject? {
        for (script in doc.select("script[type=application/ld+json]")) {
            val text = script.data().trim()
            if (text.isEmpty()) continue
            try {
                val obj = JSONObject(text)
                val type = obj.opt("@type")
                if (type == "VideoObject") {
                    return obj
                }
            } catch (_: JSONException) {
                // 页面里可能有其它结构化数据块；格式异常的块跳过，缺字段由调用方回退。
                continue
            }
        }
        return null
    }

    private fun parseLdCover(jsonLd: JSONObject?): String? {
        val raw = jsonLd?.opt("thumbnailUrl") ?: return null
        val value = when (raw) {
            is JSONArray -> (0 until raw.length())
                .asSequence()
                .map { raw.optString(it) }
                .firstOrNull { it.isNotBlank() }
            is String -> raw
            else -> null
        }
        return resolveImageUrl(value)
    }

    private fun parseLdGenres(jsonLd: JSONObject?): List<String> {
        val raw = jsonLd?.opt("genre") ?: return emptyList()
        return when (raw) {
            is JSONArray -> (0 until raw.length())
                .mapNotNull { raw.optString(it).trim().takeIf(String::isNotEmpty) }
            is String -> listOf(raw.trim()).filter { it.isNotEmpty() }
            else -> emptyList()
        }
    }

    private fun hasEmptyState(doc: Document): Boolean {
        val text = (doc.selectFirst("main") ?: doc.body()).text()
        return EMPTY_MARKERS.any { text.contains(it) }
    }

    private fun resolveImageUrl(raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return null
        return when {
            value.startsWith("https://") || value.startsWith("http://") -> value
            value.startsWith("//") -> "https:$value"
            value.startsWith("/") -> "https://$domain$value"
            else -> null
        }
    }

    private fun parseUploadDate(value: String?): Long {
        if (value.isNullOrBlank()) return 0L
        return try {
            OffsetDateTime.parse(value.trim()).toInstant().toEpochMilli()
        } catch (_: DateTimeParseException) {
            0L
        }
    }

    private fun parseTagKey(href: String): String? {
        val path = href.trim().substringBefore('?').substringBefore('#')
        if (!path.startsWith("/t/")) return null
        val raw = path.removePrefix("/t/").trimEnd('/')
        if (raw.isEmpty()) return null
        val key = decodeSegment(raw) ?: return null
        if (key.isEmpty() || key.length > MAX_TAG_LENGTH || key.any { it.isISOControl() }) return null
        return key
    }

    private fun decodeSegment(raw: String): String? = try {
        URLDecoder.decode(raw, "UTF-8").trim()
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun videoPath(videoId: String) = "/v/$videoId"

    internal fun videoIdOf(url: String): String? =
        VIDEO_ID_REGEX.find(url.trim().substringBefore('?').substringBefore('#'))?.groupValues?.get(1)

    private class CachedFilterOptions(
        val domain: String,
        val options: ContentListFilterOptions,
        val loadedAt: Long,
    ) {
        fun isFresh(currentDomain: String): Boolean =
            domain == currentDomain && System.currentTimeMillis() - loadedAt <= FILTER_OPTIONS_TTL_MS
    }

    private companion object {
        const val FILTER_OPTIONS_TTL_MS = 10 * 60 * 1000L
        const val MAX_TAG_COUNT = 120
        const val MAX_TAG_LENGTH = 40
        const val DESCRIPTION_HEADING = "影片簡介"
        const val NO_DESCRIPTION = "這部影片還沒有簡介。"

        /** `/cat` 读不到标签时的兜底（与 2026-12-17 实测的 6 个主分类一致）。 */
        val FALLBACK_TAGS = listOf("自拍流出", "國產AV", "探花", "日本", "麻豆傳媒", "OnlyFans")

        /** 站点空态文案：搜索是「沒有找到符合的影片」，标签页是「這個標籤還沒有影片」。 */
        val EMPTY_MARKERS = listOf("這個標籤還沒有影片", "沒有找到符合的影片", "還沒有影片", "0 個結果")

        val VIDEO_ID_REGEX = Regex("""(?:^|/)v/([a-z0-9]{10,40})(?:/|$)""")
    }
}
