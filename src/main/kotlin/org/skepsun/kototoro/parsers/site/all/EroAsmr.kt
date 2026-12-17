package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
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
import org.skepsun.kototoro.parsers.model.YEAR_UNKNOWN
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.attrOrNull
import org.skepsun.kototoro.parsers.util.generateUid
import org.skepsun.kototoro.parsers.util.parseHtml
import org.skepsun.kototoro.parsers.util.toAbsoluteUrl
import org.skepsun.kototoro.parsers.util.urlEncoded
import java.util.EnumSet

/**
 * EroASMR（eroasmr.com）成人音频/视频解析器。
 *
 * 最后验证: 2026-12-17（本环境经本地代理访问；站点与媒体 CDN 直连偶发 TLS 超时，重试可恢复）。
 *
 * 站点协议:
 * - WordPress + Dawn 主题。列表卡片是 `#content` 内的 `article.viem_video`，链接 `a[href]` 形如
 *   `/video/{slug}/`，封面 `img[data-src|src]`，时长 `.video-duration`。侧边栏 `#content-sidebar`
 *   也可能出现同名卡片，必须限定在 `#content` 内避免把侧栏推荐当成列表或搜索结果。
 * - 基础列表：`/?post_type=viem_video`，分页 `/page/{n}/?post_type=viem_video`，每页 10 条。
 * - 分类页：`/video-category/{slug}/`，分页 `/video-category/{slug}/page/{n}/`；
 *   标签页：`/video-tag/{slug}/`，分页 `/video-tag/{slug}/page/{n}/`。不存在的分类/标签返回 404。
 * - 搜索：`/?s={query}`，分页追加 `&paged={n}`；支持追加 `&video_cat={slug}` 或 `&video_tag={slug}`
 *   组合单个分类/标签。垃圾词返回 HTTP 200 + `Nothing Found`（0 张主卡片），不会退回首页推荐。
 * - 排序：WP 查询参数 `orderby`/`order`。实测有效：`date`（DESC 最新 / ASC 最早）、
 *   `modified`（DESC/ASC 更新时间）、`title`（ASC/DESC 字母序）；`views`/`popularity` 被忽略，
 *   因此不暴露播放量排序。
 * - 越界分页：WordPress 返回 HTTP 404；`page > 1` 时按空页处理，首页/首页筛选 404 抛
 *   [NotFoundException]（视频详情缺失同样是 404）。
 * - 详情：`/video/{slug}/`，`og:title` 含 `| eroASMR.com` 后缀需清理；`og:image` 为封面；
 *   `.tags-list a` 为 `video-tag` 标签；`<video><source src="...mp4" type="video/mp4">` 给出唯一 MP4。
 *   媒体 CDN（`video3.eroasmr.com`）无登录限制，支持 `Range`（206 `video/mp4`）；播放页请求头附带
 *   详情页 `Referer` 与配置的 UA。
 *
 * 登录: 公开视频/封面/MP4 全部匿名可见，账号不提供额外可解析内容，因此不实现登录，也不绕过任何限制。
 * 域名: 实测只有 `eroasmr.com` 可用；所有页面与媒体请求都基于 [domain]，不硬编码镜像。
 */
@ContentSourceParser("EROASMR", "EroASMR", type = ContentType.HENTAI_VIDEO)
internal class EroAsmr(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.EROASMR, pageSize = PAGE_SIZE, searchPageSize = PAGE_SIZE) {

    override val configKeyDomain = ConfigKey.Domain("eroasmr.com")

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.NEWEST,
        SortOrder.NEWEST_ASC,
        SortOrder.UPDATED,
        SortOrder.UPDATED_ASC,
        SortOrder.ALPHABETICAL,
        SortOrder.ALPHABETICAL_DESC,
    )

    // 站点默认（不带 orderby）即按发布时间倒序；枚举里 NEWEST_ASC 可能排在 NEWEST 前，显式指定。
    override val defaultSortOrder: SortOrder = SortOrder.NEWEST

    // 关键字可与单个分类/标签及排序组合；不支持多标签、排除标签、年份/作者/语言筛选。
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
    private var filterOptionsCache: Map<String, CachedFilterOptions> = emptyMap()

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

    override suspend fun getFilterOptions(): ContentListFilterOptions {
        val currentDomain = domain
        val now = System.currentTimeMillis()
        filterOptionsCache[currentDomain]?.let { cached ->
            if (now - cached.loadedAt <= FILTER_OPTIONS_TTL_MS) {
                return cached.options
            }
        }
        return filterOptionsMutex.withLock {
            val lockedNow = System.currentTimeMillis()
            filterOptionsCache[currentDomain]?.let { cached ->
                if (lockedNow - cached.loadedAt <= FILTER_OPTIONS_TTL_MS) {
                    return@withLock cached.options
                }
            }
            val options = loadFilterOptions()
            filterOptionsCache = filterOptionsCache + (
                currentDomain to CachedFilterOptions(options, System.currentTimeMillis())
                )
            options
        }
    }

    private suspend fun loadFilterOptions(): ContentListFilterOptions {
        val url = "https://$domain/"
        val doc = webClient.httpGet(url, getRequestHeaders()).parseHtml()
        val categories = LinkedHashSet<ContentTag>()
        val seen = HashSet<String>()
        for (anchor in doc.select("a[href]")) {
            val href = anchor.attr("href").trim().substringBefore('?').substringBefore('#')
            val slug = CATEGORY_PATH_REGEX.find(href)?.groupValues?.get(1) ?: continue
            if (!seen.add(slug)) {
                continue
            }
            val title = anchor.text().trim()
            if (title.isEmpty()) {
                continue
            }
            categories += ContentTag(title, "$CATEGORY_PREFIX$slug", source)
            if (categories.size >= MAX_FILTER_TAG_COUNT) {
                break
            }
        }
        if (categories.isEmpty()) {
            throw ParseException("EroAsmr: categories not found", url)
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
        validateFilter(filter)
        val target = filter.tags.firstOrNull()?.let(::parseListTarget)
        val url = buildListUrl(page, order, filter, target)
        return fetchList(url, page)
    }

    private fun validateFilter(filter: ContentListFilter) {
        val contextUrl = "https://$domain/"
        if (filter.tagsExclude.isNotEmpty()) {
            throw ParseException("EroAsmr: tag exclusion is not supported", contextUrl)
        }
        if (filter.tags.size > 1) {
            throw ParseException(
                "EroAsmr: only one category or tag is supported: ${filter.tags.joinToString { it.key }}",
                contextUrl,
            )
        }
        if (filter.locale != null || filter.originalLocale != null) {
            throw ParseException("EroAsmr: locale filter is not supported", contextUrl)
        }
        if (filter.states.isNotEmpty()) {
            throw ParseException("EroAsmr: state filter is not supported", contextUrl)
        }
        if (filter.contentRating.any { it != ContentRating.ADULT }) {
            throw ParseException("EroAsmr: content rating filter is not supported", contextUrl)
        }
        if (filter.types.any { it != ContentType.HENTAI_VIDEO }) {
            throw ParseException("EroAsmr: content type filter is not supported", contextUrl)
        }
        if (filter.demographics.isNotEmpty()) {
            throw ParseException("EroAsmr: demographic filter is not supported", contextUrl)
        }
        if (filter.year != YEAR_UNKNOWN || filter.yearFrom != YEAR_UNKNOWN || filter.yearTo != YEAR_UNKNOWN) {
            throw ParseException("EroAsmr: year filter is not supported", contextUrl)
        }
        if (!filter.author.isNullOrBlank()) {
            throw ParseException("EroAsmr: author filter is not supported", contextUrl)
        }
    }

    private fun parseListTarget(tag: ContentTag): ListTarget {
        val contextUrl = "https://$domain/"
        val kind = FilterKind.entries.firstOrNull { tag.key.startsWith(it.prefix) }
            ?: throw ParseException("EroAsmr: unsupported filter tag key: ${tag.key}", contextUrl)
        val slug = tag.key.removePrefix(kind.prefix)
        if (!SLUG_REGEX.matches(slug)) {
            throw ParseException("EroAsmr: invalid filter tag key: ${tag.key}", contextUrl)
        }
        return ListTarget(kind, slug)
    }

    private fun buildListUrl(
        page: Int,
        order: SortOrder,
        filter: ContentListFilter,
        target: ListTarget?,
    ): String {
        val query = filter.query?.trim().orEmpty().take(MAX_QUERY_LENGTH)
        val basePath: String
        val params = ArrayList<String>()
        if (query.isNotEmpty()) {
            basePath = "/"
            params += "s=${query.urlEncoded()}"
            if (page > 1) {
                params += "paged=$page"
            }
            if (target != null) {
                params += when (target.kind) {
                    FilterKind.CATEGORY -> "video_cat=${target.slug}"
                    FilterKind.TAG -> "video_tag=${target.slug}"
                }
            }
        } else {
            when (target?.kind) {
                null -> {
                    basePath = if (page > 1) "/page/$page/" else "/"
                    params += "post_type=viem_video"
                }
                FilterKind.CATEGORY -> basePath = if (page > 1) {
                    "/video-category/${target.slug}/page/$page/"
                } else {
                    "/video-category/${target.slug}/"
                }
                FilterKind.TAG -> basePath = if (page > 1) {
                    "/video-tag/${target.slug}/page/$page/"
                } else {
                    "/video-tag/${target.slug}/"
                }
            }
        }
        orderQuery(order)?.let { params += it }
        val queryString = if (params.isEmpty()) "" else "?" + params.joinToString("&")
        return "https://$domain$basePath$queryString"
    }

    private fun orderQuery(order: SortOrder): String? = when (order) {
        SortOrder.NEWEST -> null
        SortOrder.NEWEST_ASC -> "orderby=date&order=ASC"
        SortOrder.UPDATED -> "orderby=modified&order=DESC"
        SortOrder.UPDATED_ASC -> "orderby=modified&order=ASC"
        SortOrder.ALPHABETICAL -> "orderby=title&order=ASC"
        SortOrder.ALPHABETICAL_DESC -> "orderby=title&order=DESC"
        else -> null
    }

    private suspend fun fetchList(url: String, page: Int): List<Content> {
        val doc = try {
            webClient.httpGet(url, getRequestHeaders()).parseHtml()
        } catch (e: NotFoundException) {
            if (page > 1) {
                return emptyList()
            }
            throw e
        }
        return parseList(doc, url)
    }

    private fun parseList(doc: Document, url: String): List<Content> {
        val container = doc.selectFirst("#content")
            ?: throw ParseException("EroAsmr: list container not found", url)
        val result = ArrayList<Content>()
        val seen = HashSet<String>()
        for (article in container.select("article.viem_video")) {
            val link = article.selectFirst(".post-title a[href]")
                ?: article.selectFirst("a.dt-image-link[href]")
                ?: continue
            val slug = videoSlugFromHref(link.attr("href")) ?: continue
            if (!seen.add(slug)) {
                continue
            }
            val title = link.text().trim()
                .ifEmpty { article.selectFirst(".post-title")?.text()?.trim().orEmpty() }
                .ifEmpty { link.attr("title").trim() }
                .ifEmpty { article.selectFirst("img[alt]")?.attr("alt")?.trim().orEmpty() }
            if (title.isEmpty()) {
                continue
            }
            val duration = article.selectFirst(".video-duration")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            val path = videoPath(slug)
            result += Content(
                id = generateUid(slug),
                title = title,
                altTitles = emptySet(),
                url = path,
                publicUrl = path.toAbsoluteUrl(domain),
                rating = RATING_UNKNOWN,
                contentRating = ContentRating.ADULT,
                coverUrl = extractCover(article.selectFirst("img")),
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

    private fun extractCover(img: Element?): String? {
        if (img == null) {
            return null
        }
        val raw = img.attrOrNull("data-src") ?: img.attrOrNull("src") ?: return null
        return resolveHttpUrl(raw)
    }

    override suspend fun getDetails(manga: Content): Content {
        val slug = requireVideoSlug(manga.url)
        val pageUrl = "https://$domain${videoPath(slug)}"
        val doc = webClient.httpGet(pageUrl, getRequestHeaders()).parseHtml()
        val title = extractDetailTitle(doc, manga.title, pageUrl)
        val cover = resolveHttpUrl(metaContent(doc, "og:image").orEmpty())
            ?: posterImage(doc)?.let(::resolveHttpUrl)
            ?: manga.coverUrl
        val description = metaContent(doc, "og:description")?.trim()?.takeIf { it.isNotEmpty() }
            ?: manga.description
        val tags = parseDetailTags(doc)
        val chapter = ContentChapter(
            id = generateUid("$slug|watch"),
            title = "Watch",
            number = 1f,
            volume = 0,
            url = videoPath(slug),
            scanlator = null,
            uploadDate = 0L,
            branch = null,
            source = source,
        )
        return manga.copy(
            title = title,
            url = videoPath(slug),
            publicUrl = pageUrl,
            rating = RATING_UNKNOWN,
            contentRating = ContentRating.ADULT,
            coverUrl = cover,
            largeCoverUrl = cover,
            tags = tags,
            description = description,
            chapters = listOf(chapter),
            source = source,
        )
    }

    private fun extractDetailTitle(doc: Document, fallback: String, pageUrl: String): String {
        val fromMeta = metaContent(doc, "og:title")?.let(::cleanSiteSuffix).orEmpty()
        if (fromMeta.isNotEmpty()) {
            return fromMeta
        }
        val fromHeading = doc.selectFirst("h1.entry-title")?.text()?.trim().orEmpty()
            .let(::cleanSiteSuffix)
        if (fromHeading.isNotEmpty()) {
            return fromHeading
        }
        val cleanedFallback = cleanSiteSuffix(fallback)
        if (cleanedFallback.isNotEmpty()) {
            return cleanedFallback
        }
        throw ParseException("EroAsmr: title not found", pageUrl)
    }

    private fun cleanSiteSuffix(raw: String): String = raw.trim().replace(SITE_SUFFIX_REGEX, "").trim()

    private fun parseDetailTags(doc: Document): Set<ContentTag> {
        val result = LinkedHashSet<ContentTag>()
        val seen = HashSet<String>()
        for (anchor in doc.select(".tags-list a[href]")) {
            val href = anchor.attr("href").trim().substringBefore('?').substringBefore('#')
            val slug = TAG_PATH_REGEX.find(href)?.groupValues?.get(1) ?: continue
            if (!seen.add(slug)) {
                continue
            }
            val title = anchor.text().trim().ifEmpty { slug.replace('-', ' ') }
            result += ContentTag(title, "$TAG_PREFIX$slug", source)
        }
        return result
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val slug = requireVideoSlug(chapter.url)
        val pageUrl = "https://$domain${videoPath(slug)}"
        val doc = webClient.httpGet(pageUrl, getRequestHeaders()).parseHtml()
        val video = doc.selectFirst("video")
            ?: throw ParseException("EroAsmr: video element not found", pageUrl)
        val rawSource = video.selectFirst("source[src]")?.attrOrNull("src")
            ?: video.attrOrNull("src")
            ?: throw ParseException("EroAsmr: video source not found", pageUrl)
        val sourceUrl = resolveVideoUrl(rawSource, pageUrl)
        val preview = resolveHttpUrl(metaContent(doc, "og:image").orEmpty())
            ?: posterImage(doc)?.let(::resolveHttpUrl)
        val headers = mapOf(
            "User-Agent" to config[userAgentKey],
            "Referer" to pageUrl,
        )
        return listOf(
            ContentPage(
                id = generateUid("$slug|video"),
                url = sourceUrl,
                preview = preview,
                headers = headers,
                source = source,
            ),
        )
    }

    private fun resolveVideoUrl(raw: String, pageUrl: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("data:", ignoreCase = true) ||
            trimmed.startsWith("javascript:", ignoreCase = true)
        ) {
            throw ParseException("EroAsmr: invalid video source", pageUrl)
        }
        val absolute = trimmed.toAbsoluteUrl(domain)
        val url = absolute.toHttpUrlOrNull()
            ?: throw ParseException("EroAsmr: invalid video source", pageUrl)
        if (url.scheme != "https" || !url.encodedPath.lowercase().endsWith(".mp4")) {
            throw ParseException("EroAsmr: unsupported video source format", pageUrl)
        }
        return absolute
    }

    private fun resolveHttpUrl(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("data:", ignoreCase = true) ||
            trimmed.startsWith("javascript:", ignoreCase = true)
        ) {
            return null
        }
        val absolute = trimmed.toAbsoluteUrl(domain)
        val url = absolute.toHttpUrlOrNull() ?: return null
        return absolute.takeIf { url.scheme == "https" || url.scheme == "http" }
    }

    private fun metaContent(doc: Document, property: String): String? =
        doc.select("meta[property]").firstOrNull { it.attr("property").equals(property, ignoreCase = true) }
            ?.attrOrNull("content")

    private fun posterImage(doc: Document): String? =
        POSTER_REGEX.find(doc.html())?.groupValues?.get(1)

    private fun videoSlugFromHref(href: String): String? {
        val path = href.trim().substringBefore('?').substringBefore('#')
        return VIDEO_PATH_REGEX.find(path)?.groupValues?.get(1)
    }

    private fun requireVideoSlug(url: String): String {
        val path = url.substringBefore('?').substringBefore('#')
        return VIDEO_PATH_REGEX.find(path)?.groupValues?.get(1)
            ?: throw ParseException("EroAsmr: cannot extract video slug from url", url)
    }

    private fun videoPath(slug: String): String = "/video/$slug/"

    private enum class FilterKind(val prefix: String) {
        CATEGORY("cat:"),
        TAG("tag:"),
    }

    private data class ListTarget(val kind: FilterKind, val slug: String)

    private data class CachedFilterOptions(
        val options: ContentListFilterOptions,
        val loadedAt: Long,
    )

    private companion object {

        const val PAGE_SIZE = 10
        const val MAX_QUERY_LENGTH = 100
        const val MAX_FILTER_TAG_COUNT = 120
        const val FILTER_OPTIONS_TTL_MS = 10 * 60 * 1000L
        const val CATEGORY_PREFIX = "cat:"
        const val TAG_PREFIX = "tag:"

        val SLUG_REGEX = Regex("""[a-z0-9][a-z0-9-]{0,199}""")
        val VIDEO_PATH_REGEX = Regex("""/video/([a-z0-9][a-z0-9-]{0,199})/?$""")
        val CATEGORY_PATH_REGEX = Regex("""/video-category/([a-z0-9][a-z0-9-]{0,199})/?$""")
        val TAG_PATH_REGEX = Regex("""/video-tag/([a-z0-9][a-z0-9-]{0,199})/?$""")
        val SITE_SUFFIX_REGEX = Regex("""\s*[|\-–—]\s*eroasmr\.com\s*$""", RegexOption.IGNORE_CASE)
        val POSTER_REGEX = Regex("""\bposterImage\s*:\s*"([^"]{1,2048})"""")
    }
}
