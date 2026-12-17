package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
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
import org.skepsun.kototoro.parsers.model.ContentState
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid
import org.skepsun.kototoro.parsers.util.parseHtml
import java.net.URLDecoder
import java.util.EnumSet

/**
 * 肉视频短剧 — rou.video 的「劇集庫」，成人 AI 短剧站（HTML 服务端渲染）。
 *
 * 站点: https://rou.video（镜像 https://rouvb2.xyz，地址发布页 https://rou.pub/dizhi）
 * 最后验证: 2026-12-17（经本机 7890 代理实机复核）
 *
 * 数据模型: 一部剧 `/s/{id}` = 一个 [Content]，一集 `/v/{id}` = 一个 [ContentChapter]。
 *
 * 页面与参数（均匿名可用，未发现登录/付费/会员锁定集）:
 * - 列表 `/series?tag=&f=&s=&page=`，每页 26 部；`tag` 是分类名（繁体，如「AI短劇」「現代」），
 *   `f` 状态（`ongoing` / `completed` / `fresh`，`fresh` 是「本週更新」不映射），
 *   `s` 排序（`updated` 默认 / `hot` 最多观看 / `likes` 最多喜歡 / `most` 集数最多）。
 *   前端 `series-*.js` 里的取值表是唯一来源，未知取值会被静默忽略，因此只声明已验证的映射。
 * - 搜索 `/search?q=&tab=series&sort=&page=`，`sort` 为 `createdAt:desc` / `viewCount:desc` /
 *   `likeCount:desc`，缺省是相关度。无命中时仍返回 200，正文是「沒有找到符合的劇集」且没有推荐卡，
 *   实测两个垃圾词都是 0 条；解析时仍按空态文案兜底。搜索不能与标签/状态叠加。
 * - 超出页码范围的列表/搜索页仍是 200，只是没有卡片；未知标签同理，显示空态文案。
 * - 详情 `/s/{id}` 的「選集」区是全部分集；页面底部「你可能也喜歡」卡片不在该区内，不会混入。
 *   不存在的剧返回 404。
 * - 详情里的标签链接是 `/t/{tag}`，与列表的 `tag` 参数同名，直接复用为筛选 key。
 *
 * 播放: 章节只保存 `/v/{id}`，[getPages] 返回 `/api/hls/{id}`（302 到带签名的播放列表）。
 * 播放列表与分片都是「PNG 包装」（见 [RouVideoPngPayload]），在 [intercept] 中透明还原，
 * 分片 CDN 主机会轮换，所以不能写死域名；此处不抓取 m3u8。
 *
 * 筛选项: 列表页顶部的分类栏（带数量，仅热门分类）；详情页的其他标签同样可作为 `tag` 使用，
 * 因此点选详情标签也能正确路由。
 */
@ContentSourceParser("ROUVIDEO_DRAMA", "肉视频短剧", "zh", type = ContentType.HENTAI_VIDEO)
internal class RouVideoDrama(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.ROUVIDEO_DRAMA, pageSize = 26) {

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
        val doc = webClient.httpGet("https://$currentDomain/series", getRequestHeaders()).parseHtml()
        val tags = LinkedHashSet<ContentTag>()
        for (link in doc.select("[aria-label=篩選] a[href]")) {
            if (tags.size >= MAX_TAG_COUNT) break
            tags.add(parseFilterLink(link) ?: continue)
        }
        if (tags.isEmpty()) {
            FALLBACK_TAGS.mapTo(tags) { ContentTag(it, it, source) }
        }
        return ContentListFilterOptions(
            availableTags = tags,
            availableStates = EnumSet.of(ContentState.ONGOING, ContentState.FINISHED),
            availableContentRating = EnumSet.of(ContentRating.ADULT),
            availableContentTypes = EnumSet.of(ContentType.HENTAI_VIDEO),
        )
    }

    private fun parseFilterLink(link: Element): ContentTag? {
        val href = link.attr("href")
        if (!href.startsWith("/series?")) return null
        val query = parseRelativeUrl(href)?.queryParameter("tag")?.trim().orEmpty()
        if (query.isEmpty()) return null
        // 链接文本是「分类名 + 数量」，数量在子 span 里，ownText 只剩分类名
        val title = link.ownText().trim().ifEmpty { query }
        return ContentTag(title, query, source)
    }

    internal fun buildListUrl(page: Int, order: SortOrder, filter: ContentListFilter): String {
        val safePage = page.coerceAtLeast(1)
        val query = filter.query?.trim().orEmpty()
        if (query.isNotEmpty()) {
            val builder = "https://$domain/search".toHttpUrl().newBuilder()
                .addQueryParameter("q", query)
                .addQueryParameter("tab", "series")
            searchSortOf(order)?.let { builder.addQueryParameter("sort", it) }
            if (safePage > 1) builder.addQueryParameter("page", safePage.toString())
            return builder.build().toString()
        }
        if (filter.tags.size > 1) {
            throw ParseException("肉视频短剧: 站点不支持同时筛选多个分类标签", filter.tags.joinToString { it.key })
        }
        if (filter.tagsExclude.isNotEmpty()) {
            throw ParseException("肉视频短剧: 站点不支持排除分类标签", filter.tagsExclude.joinToString { it.key })
        }
        val builder = "https://$domain/series".toHttpUrl().newBuilder()
        filter.tags.firstOrNull()?.let { builder.addQueryParameter("tag", requireTagValue(it)) }
        when {
            ContentState.FINISHED in filter.states && ContentState.ONGOING !in filter.states ->
                builder.addQueryParameter("f", "completed")
            ContentState.ONGOING in filter.states && ContentState.FINISHED !in filter.states ->
                builder.addQueryParameter("f", "ongoing")
        }
        seriesSortOf(order)?.let { builder.addQueryParameter("s", it) }
        if (safePage > 1) builder.addQueryParameter("page", safePage.toString())
        return builder.build().toString()
    }

    /** 站点标签就是分类名本身；空值或带控制字符的 key 视为非法，不回退到首页。 */
    private fun requireTagValue(tag: ContentTag): String {
        val value = tag.key.trim()
        if (value.isEmpty() || value.length > MAX_TAG_LENGTH || value.any { it.isISOControl() }) {
            throw ParseException("肉视频短剧: 非法的分类标签 key", tag.key)
        }
        return value
    }

    private fun seriesSortOf(order: SortOrder): String? = when (order) {
        SortOrder.POPULARITY -> "hot"
        SortOrder.RATING -> "likes"
        else -> null
    }

    private fun searchSortOf(order: SortOrder): String? = when (order) {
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
            // 越界页码若被站点直接 404，应得到空页；第一页 404 仍向上抛
            if (safePage > 1) return emptyList()
            throw e
        }
        val items = parseListItems(doc)
        if (items.isNotEmpty()) return items
        if (safePage > 1 || hasEmptyState(doc)) return emptyList()
        throw ParseException("肉视频短剧: 列表页没有剧集卡片，页面结构可能已变化", url)
    }

    internal fun parseListItems(doc: Document): List<Content> {
        val scope = doc.selectFirst("main") ?: doc
        val result = LinkedHashMap<String, Content>()
        for (card in scope.select("a[href^=/s/]")) {
            val seriesId = seriesIdOf(card.attr("href")) ?: continue
            val title = card.selectFirst("h3")?.text()?.trim().orEmpty()
            if (title.isEmpty() || seriesId in result) continue
            result[seriesId] = parseCard(card, seriesId, title)
        }
        return result.values.toList()
    }

    private fun parseCard(card: Element, seriesId: String, title: String): Content {
        val path = seriesPath(seriesId)
        val cover = card.select("img").lastOrNull { it.attr("src").isNotBlank() }
            ?.let { normalizeHttpUrl(it.attr("src")) }
        return Content(
            id = generateUid(path),
            title = title,
            altTitles = emptySet(),
            url = path,
            publicUrl = "https://$domain$path",
            rating = RATING_UNKNOWN,
            contentRating = ContentRating.ADULT,
            coverUrl = cover,
            largeCoverUrl = cover,
            tags = emptySet(),
            state = parseState(card.select("span").map { it.text().trim() }),
            authors = emptySet(),
            description = null,
            chapters = null,
            source = source,
        )
    }

    override suspend fun getDetails(manga: Content): Content {
        val seriesId = seriesIdOf(manga.url.trim().ifEmpty { manga.publicUrl.trim() })
            ?: throw ParseException("肉视频短剧: 无法解析剧集地址", manga.url)
        val path = seriesPath(seriesId)
        val url = "https://$domain$path"
        val doc = webClient.httpGet(url, getRequestHeaders()).parseHtml()
        val title = doc.selectFirst("h1")?.text()?.trim().orEmpty()
            .ifEmpty { manga.title.trim() }
            .ifEmpty { throw ParseException("肉视频短剧: 详情页缺少标题", url) }
        val cover = normalizeHttpUrl(doc.selectFirst("meta[property=og:image]")?.attr("content").orEmpty())
            ?: manga.coverUrl
        val description = doc.selectFirst("meta[name=description]")?.attr("content")?.trim()
            ?.takeIf { it.isNotEmpty() } ?: manga.description
        val chapters = parseChapters(doc)
        if (chapters.isEmpty()) {
            throw ParseException("肉视频短剧: 详情页未找到「選集」分集列表", url)
        }
        val tags = parseDetailTags(doc)
        return manga.copy(
            title = title,
            url = path,
            publicUrl = url,
            contentRating = ContentRating.ADULT,
            coverUrl = cover,
            largeCoverUrl = cover ?: manga.largeCoverUrl,
            tags = tags.ifEmpty { manga.tags },
            state = parseState(doc.select("main span").map { it.text().trim() }) ?: manga.state,
            description = description,
            chapters = chapters,
            source = source,
        )
    }

    internal fun parseChapters(doc: Document): List<ContentChapter> {
        val section = doc.select("main section").firstOrNull { it.selectFirst("h2")?.text()?.trim() == EPISODES_HEADING }
            ?: return emptyList()
        val chapters = LinkedHashMap<String, ContentChapter>()
        for (link in section.select("a[href^=/v/]")) {
            val episodeId = episodeIdOf(link.attr("href")) ?: continue
            val number = EPISODE_NUMBER_REGEX.find(link.text().trim())?.groupValues?.get(1)?.toIntOrNull() ?: continue
            if (episodeId in chapters) continue
            val path = episodePath(episodeId)
            chapters[episodeId] = ContentChapter(
                id = generateUid(path),
                title = "第${number}集",
                number = number.toFloat(),
                volume = 0,
                url = path,
                scanlator = null,
                uploadDate = 0L,
                branch = null,
                source = source,
            )
        }
        return chapters.values.sortedBy { it.number }
    }

    private fun parseDetailTags(doc: Document): Set<ContentTag> {
        val tags = LinkedHashSet<ContentTag>()
        for (link in doc.select("main a[href^=/t/]")) {
            val key = decodeSegment(link.attr("href").removePrefix("/t/").substringBefore('?')) ?: continue
            val title = link.text().trim().removePrefix("#").trim().ifEmpty { key }
            if (key.isNotEmpty()) tags.add(ContentTag(title, key, source))
        }
        return tags
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val episodeId = episodeIdOf(chapter.url.trim())
            ?: throw ParseException("肉视频短剧: 无法解析分集地址", chapter.url)
        return listOf(
            ContentPage(
                id = generateUid("${episodePath(episodeId)}|stream"),
                url = "https://$domain/api/hls/$episodeId",
                preview = null,
                headers = mapOf(
                    "User-Agent" to config[userAgentKey],
                    "Referer" to "https://$domain/v/$episodeId",
                ),
                source = source,
            ),
        )
    }

    private fun hasEmptyState(doc: Document): Boolean {
        val text = doc.body().text()
        return EMPTY_MARKERS.any { text.contains(it) }
    }

    /** 按文档顺序取第一个状态文案：详情页底部「你可能也喜歡」卡片里也有状态，不能参与判断。 */
    private fun parseState(texts: List<String>): ContentState? = texts.firstNotNullOfOrNull { text ->
        when (text) {
            "已完結" -> ContentState.FINISHED
            "連載中" -> ContentState.ONGOING
            else -> null
        }
    }

    internal fun seriesIdOf(url: String): String? =
        ID_REGEX.find(url.substringBefore('?').substringBefore('#'))?.groupValues?.get(1)

    internal fun episodeIdOf(url: String): String? =
        EPISODE_ID_REGEX.find(url.substringBefore('?').substringBefore('#'))?.groupValues?.get(1)

    private fun seriesPath(id: String) = "/s/$id"

    private fun episodePath(id: String) = "/v/$id"

    private fun normalizeHttpUrl(raw: String): String? {
        val value = raw.trim()
        return value.takeIf { it.startsWith("https://") || it.startsWith("http://") }
    }

    private fun decodeSegment(raw: String): String? = try {
        URLDecoder.decode(raw, "UTF-8").trim()
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun parseRelativeUrl(relative: String): HttpUrl? =
        "https://$domain$relative".toHttpUrlOrNull()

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
        const val EPISODES_HEADING = "選集"

        /** 列表页顶部分类栏读不到时的兜底（与 2026-12-17 实测的热门分类一致）。 */
        val FALLBACK_TAGS = listOf("AI短劇", "現代", "都市", "熟女", "大男主", "後宮", "亂倫", "綠帽")

        /** 站点空态文案：列表里是「還沒有…的劇集」，搜索里是「沒有找到符合的劇集」。 */
        val EMPTY_MARKERS = listOf("還沒有", "沒有找到符合的劇集")

        val ID_REGEX = Regex("""/s/([a-z0-9]{10,40})(?:/|$)""")
        val EPISODE_ID_REGEX = Regex("""/v/([a-z0-9]{10,40})(?:/|$)""")
        val EPISODE_NUMBER_REGEX = Regex("""^第\s*(\d+)\s*集""")
    }
}
