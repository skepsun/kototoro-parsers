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
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid
import org.skepsun.kototoro.parsers.util.parseHtml
import org.skepsun.kototoro.parsers.util.toAbsoluteUrl
import org.skepsun.kototoro.parsers.util.urlEncoded
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import java.util.EnumSet
import java.util.Locale

/**
 * Fyptt（fyptt.to）短视频解析器。
 *
 * 最后验证: 2026-12-17（经代理；站点与媒体 CDN 直连不可用，需要代理）。
 *
 * 站点协议:
 * - 列表/分类/搜索都是 WordPress HTML。首页 `/` 使用 post-grid 模板（30 条/页），分类页
 *   `/<slug>/`（12 个分类，24 条/页）与搜索 `/?s=<query>`（24 条/页）均为同一 grid 模板；分页统一为
 *   `/page/<n>/`。首页越界页返回 200 空态 `.fl-post-grid-empty`，分类/搜索越界页返回 404。
 *   搜索无命中同样返回 200 空态且没有推荐卡，解析为空列表；只有页面既没有卡片也没有 grid 容器时才报错。
 * - 排序: 站点 UI 没有排序控件，但 WordPress 的 `orderby`/`order` 查询参数实测有效：
 *   `date`、`modified`、`id`、`title`、`comment_count`。首页带 `orderby` 时模板会切换为旧版
 *   `article.fl-post`（24 条/页且不渲染分页链接，但 `/page/<n>/?orderby=...` 仍可翻页），列表解析
 *   同时兼容 grid 与 legacy 两种卡片。默认排序 [SortOrder.NEWEST] 在无关键字时不带参数以保留首页
 *   30 条/页的 grid 模板；有关键字时显式带 `orderby=date&order=desc`，使搜索默认也按最新排序。
 *   [SortOrder.RELEVANCE] 不带排序参数（搜索时即 WordPress 默认相关性，无关键字时退化为最新）。
 *   [SortOrder.POPULARITY] 映射 `comment_count`（站点没有浏览量或评分字段，评论数是最接近的热度指标）。
 *   `orderby=rand` 每次请求随机且翻页不稳定，不暴露；站点没有评分、时长等可映射到其它 [SortOrder] 的排序。
 * - 标签筛选: 分类来自主导航的 12 个同域分类链接，key 为 `cat:<slug>`，title 为分类显示名。
 *   站点一次只能浏览一个分类且不支持排除标签；`isMultipleTagsSupported`/`isTagsExclusionSupported`
 *   均为 false，多标签、排除标签或不符合 `cat:<slug>` 格式的 key 在发请求前抛 [ParseException]。
 *   格式合法但不存在的分类首页返回 404，同样转为 [ParseException]；分类越界页 404 视为空页。
 *   搜索可与单个分类组合（`/<slug>/?s=...`），因此 `isSearchWithFiltersSupported = true`。
 * - 详情与播放: 详情页标题在 `h1.fl-heading`，封面/简介/发布时间在 Open Graph 与
 *   `article:published_time` meta，分类在 `.entry-category a[rel=tag]`。播放 iframe 只接受同域的
 *   `/fypttstr.php` 与 `/fypttjwstrhls.php`；embed 页的 `<video-js><source>` 提供带短时 token 的
 *   MP4/M3U8 直链。token 会过期，所以 [getPages] 每次重新请求详情页与 embed 页，不缓存结果；
 *   多个 `<source>` 去重后只返回首个有效源（单个 ContentPage）。媒体请求需要 UA 与站点 Referer；
 *   媒体 CDN 的 Range 请求支持 HTTP 206，经代理时建议使用 HTTP/1.1。
 *
 * 登录: 列表、搜索、详情与播放均可匿名访问，站点没有登录后可见的额外内容，因此不实现登录。
 * 域名: 仅 `fyptt.to` 实测可用，未发现可用镜像；所有请求使用 [domain]，不硬编码媒体 CDN 域名。
 */
@ContentSourceParser("FYPTT", "Fyptt", type = ContentType.HENTAI_VIDEO)
internal class Fyptt(context: ContentLoaderContext) :
    PagedContentParser(
        context,
        ContentParserSource.FYPTT,
        pageSize = PAGE_SIZE,
        searchPageSize = SEARCH_PAGE_SIZE,
    ) {

    override val configKeyDomain = ConfigKey.Domain("fyptt.to")

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.NEWEST,
        SortOrder.NEWEST_ASC,
        SortOrder.UPDATED,
        SortOrder.UPDATED_ASC,
        SortOrder.ADDED,
        SortOrder.ADDED_ASC,
        SortOrder.ALPHABETICAL,
        SortOrder.ALPHABETICAL_DESC,
        SortOrder.POPULARITY,
        SortOrder.POPULARITY_ASC,
        SortOrder.RELEVANCE,
    )

    override val defaultSortOrder: SortOrder = SortOrder.NEWEST

    override val filterCapabilities: ContentListFilterCapabilities = ContentListFilterCapabilities(
        isMultipleTagsSupported = false,
        isTagsExclusionSupported = false,
        isSearchSupported = true,
        isSearchWithFiltersSupported = true,
        isYearSupported = false,
        isYearRangeSupported = false,
        isAuthorSearchSupported = false,
        isOriginalLocaleSupported = false,
    )

    private val filterOptionsMutex = Mutex()

    @Volatile
    private var filterOptionsCache: CachedFilterOptions? = null

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override fun getRequestHeaders(): Headers = super.getRequestHeaders().newBuilder()
        .set("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        .set("Accept-Language", "en-US,en;q=0.9")
        .set("Referer", siteUrl())
        .build()

    override suspend fun getFilterOptions(): ContentListFilterOptions {
        val currentDomain = domain
        val now = System.currentTimeMillis()
        val cached = filterOptionsCache
        if (cached != null && cached.domain == currentDomain && now - cached.loadedAt <= FILTER_OPTIONS_TTL_MS) {
            return cached.options
        }
        return filterOptionsMutex.withLock {
            val locked = filterOptionsCache
            val lockedNow = System.currentTimeMillis()
            if (locked != null && locked.domain == currentDomain &&
                lockedNow - locked.loadedAt <= FILTER_OPTIONS_TTL_MS
            ) {
                return@withLock locked.options
            }
            val options = loadFilterOptions(currentDomain)
            filterOptionsCache = CachedFilterOptions(currentDomain, options, System.currentTimeMillis())
            options
        }
    }

    private suspend fun loadFilterOptions(currentDomain: String): ContentListFilterOptions {
        val url = "https://$currentDomain/"
        val doc = webClient.httpGet(url, getRequestHeaders()).parseHtml()
        val tagsBySlug = LinkedHashMap<String, ContentTag>()
        // 优先只读主菜单，避免把页脚 nav 里的法律/联系页面当成分类。
        val menuLinks = doc.select("nav[aria-label=Menu] a[href], #menu-menu-1 a[href]")
            .ifEmpty { doc.select("nav a[href]") }
        for (anchor in menuLinks) {
            val href = anchor.attr("href").trim()
            if (href.isEmpty() || href.startsWith("#")) {
                continue
            }
            val parsed = href.toAbsoluteUrl(currentDomain).toHttpUrlOrNull() ?: continue
            if (!isSameSiteHost(parsed.host, currentDomain)) {
                continue
            }
            val slug = CATEGORY_PATH_REGEX.matchEntire(parsed.encodedPath)?.groupValues?.get(1) ?: continue
            if (tagsBySlug.containsKey(slug)) {
                continue
            }
            val title = anchor.text().trim().ifEmpty { slug.replace('-', ' ') }
            tagsBySlug[slug] = ContentTag(
                title = title,
                key = "$CATEGORY_KEY_PREFIX$slug",
                source = source,
            )
            if (tagsBySlug.size >= MAX_TAGS) {
                break
            }
        }
        if (tagsBySlug.isEmpty()) {
            throw ParseException("Fyptt: categories not found in navigation", url)
        }
        val tags = LinkedHashSet(tagsBySlug.values)
        return ContentListFilterOptions(
            availableTags = tags,
            tagGroups = listOf(
                ContentTagGroup(
                    title = "Categories",
                    tags = tags,
                    isExclusive = true,
                ),
            ),
            availableContentRating = EnumSet.of(ContentRating.ADULT),
            availableContentTypes = EnumSet.of(ContentType.HENTAI_VIDEO),
        )
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        val safePage = page.coerceAtLeast(1)
        val hasCategory = filter.tags.isNotEmpty()
        val url = buildListUrl(safePage, order, filter)
        val doc = try {
            webClient.httpGet(url, getRequestHeaders()).parseHtml()
        } catch (e: NotFoundException) {
            if (safePage > 1) {
                return emptyList()
            }
            if (hasCategory) {
                throw ParseException("Fyptt: unknown category tag '${filter.tags.first().key}'", url, e)
            }
            throw e
        }
        return parseListPage(doc, url)
    }

    /**
     * 构建列表/搜索 URL。`page` 从 1 开始；先校验标签与排序，非法输入在发请求前抛 [ParseException]。
     */
    internal fun buildListUrl(page: Int, order: SortOrder, filter: ContentListFilter): String {
        val contextUrl = siteUrl()
        if (filter.tagsExclude.isNotEmpty()) {
            throw ParseException("Fyptt: tags exclusion is not supported", contextUrl)
        }
        if (filter.tags.size > 1) {
            throw ParseException("Fyptt: only one category is supported", contextUrl)
        }
        val slug = filter.tags.firstOrNull()?.let { categorySlugOf(it, contextUrl) }
        val query = filter.query?.trim().orEmpty()
        if (query.length > MAX_QUERY_LENGTH) {
            throw ParseException("Fyptt: query is too long", contextUrl)
        }
        val sort = sortParams(order, query.isNotEmpty(), contextUrl)
        val safePage = page.coerceAtLeast(1)
        val path = when {
            slug != null && safePage > 1 -> "/$slug/page/$safePage/"
            slug != null -> "/$slug/"
            safePage > 1 -> "/page/$safePage/"
            else -> "/"
        }
        val params = ArrayList<Pair<String, String>>(3)
        if (query.isNotEmpty()) {
            params += "s" to query
        }
        if (sort != null) {
            params += "orderby" to sort.first
            params += "order" to sort.second
        }
        val base = "https://$domain$path"
        return if (params.isEmpty()) {
            base
        } else {
            base + "?" + params.joinToString("&") { (key, value) -> "$key=${value.urlEncoded()}" }
        }
    }

    private fun categorySlugOf(tag: ContentTag, contextUrl: String): String {
        val key = tag.key
        if (key.length > MAX_TAG_KEY_LENGTH || !CATEGORY_KEY_REGEX.matches(key)) {
            throw ParseException("Fyptt: unsupported tag key '${tag.key}'", contextUrl)
        }
        return key.removePrefix(CATEGORY_KEY_PREFIX)
    }

    private fun sortParams(order: SortOrder, hasQuery: Boolean, contextUrl: String): Pair<String, String>? =
        when (order) {
            SortOrder.NEWEST -> if (hasQuery) "date" to "desc" else null
            SortOrder.NEWEST_ASC -> "date" to "asc"
            SortOrder.UPDATED -> "modified" to "desc"
            SortOrder.UPDATED_ASC -> "modified" to "asc"
            SortOrder.ADDED -> "id" to "desc"
            SortOrder.ADDED_ASC -> "id" to "asc"
            SortOrder.ALPHABETICAL -> "title" to "asc"
            SortOrder.ALPHABETICAL_DESC -> "title" to "desc"
            SortOrder.POPULARITY -> "comment_count" to "desc"
            SortOrder.POPULARITY_ASC -> "comment_count" to "asc"
            SortOrder.RELEVANCE -> null
            else -> throw ParseException("Fyptt: unsupported sort order: $order", contextUrl)
        }

    private fun parseListPage(doc: Document, requestUrl: String): List<Content> {
        if (doc.selectFirst(".fl-post-grid-empty") != null) {
            return emptyList()
        }
        val cards = doc.select("div.fl-post-grid-post, article.fl-post")
        if (cards.isEmpty()) {
            if (doc.selectFirst(".fl-post-grid") != null) {
                return emptyList()
            }
            throw ParseException("Fyptt: list container not found", requestUrl)
        }
        val items = ArrayList<Content>(cards.size)
        for (card in cards) {
            parseListCard(card)?.let(items::add)
        }
        if (items.isEmpty()) {
            throw ParseException("Fyptt: no valid videos found in list", requestUrl)
        }
        return items
    }

    private fun parseListCard(card: Element): Content? {
        val link = card.selectFirst(
            ".fl-post-grid-title a[href], .fl-post-title a[href], a[rel=bookmark][href]",
        ) ?: return null
        val title = link.text().trim()
            .ifEmpty { link.attr("title").trim() }
            .ifEmpty { return null }
        val post = parsePostPath(link.attr("href")) ?: return null
        val cover = parseCardCover(card)
        return Content(
            id = generateUid("id:${post.id}"),
            title = title,
            altTitles = emptySet(),
            url = post.path,
            publicUrl = siteUrl(post.path),
            rating = RATING_UNKNOWN,
            contentRating = ContentRating.ADULT,
            coverUrl = cover,
            tags = emptySet(),
            state = null,
            authors = emptySet(),
            largeCoverUrl = cover,
            description = null,
            chapters = null,
            source = source,
        )
    }

    private fun parseCardCover(card: Element): String? {
        val image = card.selectFirst(".fl-post-grid-image img, .fl-post-thumb img") ?: return null
        return parseImageElement(image)
    }

    private fun parseImageElement(image: Element): String? {
        val raw = sequenceOf("data-src", "data-lazy-src", "src")
            .map { image.attr(it).trim() }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("data:") }
            ?: return null
        return normalizeHttpsUrl(raw)
    }

    private fun normalizeHttpsUrl(raw: String): String? {
        val value = raw.trim()
        if (value.isEmpty()) {
            return null
        }
        val absolute = value.toAbsoluteUrl(domain)
        val parsed = absolute.toHttpUrlOrNull() ?: return null
        if (parsed.scheme != "https" || parsed.host.isBlank()) {
            return null
        }
        return absolute
    }

    override suspend fun getDetails(manga: Content): Content {
        val rawUrl = manga.url.trim().ifEmpty { manga.publicUrl.trim() }
        val post = parsePostPath(rawUrl)
            ?: throw ParseException("Fyptt: invalid detail url", rawUrl.ifEmpty { siteUrl() })
        val detailPath = post.path
        val url = siteUrl(detailPath)
        val doc = webClient.httpGet(url, getRequestHeaders()).parseHtml()
        val title = parseDetailTitle(doc, manga.title, url)
        val cover = parseDetailCover(doc)
        val description = parseMetaDescription(doc) ?: manga.description
        val tags = parseDetailTags(doc).ifEmpty { manga.tags }
        val uploadDate = parsePublishedTime(doc)
        val chapter = ContentChapter(
            id = generateUid("$detailPath|video"),
            title = "Watch",
            number = 1f,
            volume = 0,
            url = detailPath,
            scanlator = null,
            uploadDate = uploadDate,
            branch = null,
            source = source,
        )
        return manga.copy(
            id = generateUid("id:${post.id}"),
            title = title,
            url = detailPath,
            publicUrl = url,
            rating = RATING_UNKNOWN,
            contentRating = ContentRating.ADULT,
            coverUrl = cover ?: manga.coverUrl,
            largeCoverUrl = cover ?: manga.largeCoverUrl,
            tags = tags,
            state = null,
            authors = emptySet(),
            description = description,
            chapters = listOf(chapter),
            source = source,
        )
    }

    private fun parseDetailTitle(doc: Document, fallback: String, contextUrl: String): String {
        val heading = doc.selectFirst(
            "h1.fl-heading .fl-heading-text, h1.fl-heading, h1.fl-post-title, h1.entry-title",
        )?.text()?.trim()?.takeIf { it.isNotEmpty() }
        if (heading != null) {
            return heading
        }
        val ogTitle = doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?.replace(OG_TITLE_SUFFIX_REGEX, "")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        if (ogTitle != null) {
            return ogTitle
        }
        if (fallback.isNotBlank()) {
            return fallback
        }
        throw ParseException("Fyptt: title not found on detail page", contextUrl)
    }

    private fun parseDetailCover(doc: Document): String? {
        val meta = doc.selectFirst("meta[property=og:image]")?.attr("content")?.trim().orEmpty()
        if (meta.isNotEmpty()) {
            normalizeHttpsUrl(meta)?.let { return it }
        }
        val image = doc.selectFirst(".fl-post-thumb img, .fl-post-grid-image img") ?: return null
        return parseImageElement(image)
    }

    private fun parseMetaDescription(doc: Document): String? =
        doc.selectFirst("meta[name=description]")?.attr("content")?.trim()?.takeIf { it.isNotEmpty() }

    private fun parsePublishedTime(doc: Document): Long {
        val raw = doc.selectFirst("meta[property=article:published_time]")?.attr("content")?.trim().orEmpty()
        if (raw.isEmpty()) {
            return 0L
        }
        return try {
            OffsetDateTime.parse(raw).toInstant().toEpochMilli()
        } catch (e: DateTimeParseException) {
            0L
        }
    }

    private fun parseDetailTags(doc: Document): Set<ContentTag> {
        val tags = LinkedHashSet<ContentTag>()
        for (link in doc.select(".entry-category a[rel=tag][href], a[rel=tag][href]")) {
            val href = link.attr("href").trim()
            if (href.isEmpty()) {
                continue
            }
            val parsed = href.toAbsoluteUrl(domain).toHttpUrlOrNull() ?: continue
            val slug = CATEGORY_PATH_REGEX.matchEntire(parsed.encodedPath)?.groupValues?.get(1) ?: continue
            val title = link.text().trim().ifEmpty { slug.replace('-', ' ') }
            tags += ContentTag(
                title = title,
                key = "$CATEGORY_KEY_PREFIX$slug",
                source = source,
            )
        }
        return tags
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val rawUrl = chapter.url.trim()
        val post = parsePostPath(rawUrl)
            ?: throw ParseException("Fyptt: invalid chapter url", rawUrl.ifEmpty { siteUrl() })
        val detailPath = post.path
        val detailUrl = siteUrl(detailPath)
        val detailDoc = webClient.httpGet(detailUrl, getRequestHeaders()).parseHtml()
        val embedUrl = findEmbedUrl(detailDoc, detailUrl)
        val embedDoc = webClient.httpGet(embedUrl, getRequestHeaders()).parseHtml()
        val mediaUrl = findMediaUrl(embedDoc, embedUrl)
        return listOf(
            ContentPage(
                id = generateUid("$detailPath|media"),
                url = mediaUrl,
                preview = null,
                headers = mapOf(
                    "User-Agent" to config[userAgentKey],
                    "Referer" to siteUrl(),
                ),
                source = source,
            ),
        )
    }

    private fun findEmbedUrl(doc: Document, detailUrl: String): String {
        for (iframe in doc.select("iframe[src], iframe[data-src], iframe[data-src-no-ap]")) {
            for (attr in IFRAME_URL_ATTRS) {
                val raw = iframe.attr(attr).trim()
                if (raw.isEmpty()) {
                    continue
                }
                val absolute = raw.toAbsoluteUrl(domain)
                val parsed = absolute.toHttpUrlOrNull() ?: continue
                if (parsed.scheme != "https" || !isSameSiteHost(parsed.host, domain)) {
                    continue
                }
                if (parsed.encodedPath !in EMBED_PATHS) {
                    continue
                }
                return absolute
            }
        }
        throw ParseException("Fyptt: player iframe not found on detail page", detailUrl)
    }

    private fun findMediaUrl(doc: Document, embedUrl: String): String {
        val candidates = LinkedHashSet<String>()
        for (sourceElement in doc.select("video source[src], video-js source[src]")) {
            val raw = sourceElement.attr("src").trim()
            if (raw.isEmpty()) {
                continue
            }
            val absolute = raw.toAbsoluteUrl(domain)
            val parsed = absolute.toHttpUrlOrNull() ?: continue
            if (parsed.scheme != "https" || parsed.host.isBlank()) {
                continue
            }
            val path = parsed.encodedPath.lowercase(Locale.ROOT)
            if (!path.endsWith(".mp4") && !path.endsWith(".m3u8")) {
                continue
            }
            candidates += absolute
        }
        return candidates.firstOrNull()
            ?: throw ParseException("Fyptt: no playable media source found", embedUrl)
    }

    private fun parsePostPath(input: String): PostPath? {
        val raw = input.trim()
        if (raw.isEmpty()) {
            return null
        }
        val absolute = raw.toAbsoluteUrl(domain)
        val parsed = absolute.toHttpUrlOrNull() ?: return null
        if (parsed.scheme != "https" && parsed.scheme != "http") {
            return null
        }
        val match = POST_PATH_REGEX.matchEntire(parsed.encodedPath) ?: return null
        val id = match.groupValues[1]
        val slug = match.groupValues[2]
        return PostPath(id = id, path = "/$id/$slug/")
    }

    private fun siteUrl(path: String = "/"): String {
        val normalized = if (path.startsWith('/')) path else "/$path"
        return "https://$domain$normalized"
    }

    private fun isSameSiteHost(host: String, currentDomain: String): Boolean =
        normalizedHost(host) == normalizedHost(currentDomain)

    private fun normalizedHost(value: String): String =
        value.trim().lowercase(Locale.ROOT).removePrefix("www.")

    private data class PostPath(
        val id: String,
        val path: String,
    )

    private data class CachedFilterOptions(
        val domain: String,
        val options: ContentListFilterOptions,
        val loadedAt: Long,
    )

    private companion object {
        const val PAGE_SIZE = 30
        const val SEARCH_PAGE_SIZE = 24
        const val MAX_QUERY_LENGTH = 100
        const val MAX_TAGS = 120
        const val MAX_TAG_KEY_LENGTH = 64
        const val FILTER_OPTIONS_TTL_MS = 10 * 60 * 1000L
        const val CATEGORY_KEY_PREFIX = "cat:"
        val POST_PATH_REGEX = Regex("^/([1-9]\\d{0,11})/([^/]+)/?$")
        val CATEGORY_PATH_REGEX = Regex("^/([a-z0-9]+(?:-[a-z0-9]+)*)/$")
        val CATEGORY_KEY_REGEX = Regex("^cat:[a-z0-9]+(?:-[a-z0-9]+)*$")
        val OG_TITLE_SUFFIX_REGEX = Regex("\\s*-\\s*FYPTT\\s*$", RegexOption.IGNORE_CASE)
        val IFRAME_URL_ATTRS = listOf("src", "data-src", "data-src-no-ap")
        val EMBED_PATHS = setOf("/fypttstr.php", "/fypttjwstrhls.php")
    }
}
