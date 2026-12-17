package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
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
import org.skepsun.kototoro.parsers.model.ContentTagGroup
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.model.YEAR_UNKNOWN
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid
import org.skepsun.kototoro.parsers.util.parseHtml
import org.skepsun.kototoro.parsers.util.toAbsoluteUrl
import org.skepsun.kototoro.parsers.util.urlEncoded
import java.time.OffsetDateTime
import java.util.Base64
import java.util.EnumSet

/**
 * KoreanBJ.club（koreanbj_recording）韩国主播录播解析器。
 *
 * 最后验证: 2026-12-17（本环境经本地代理访问；站点与代理偶发超时，媒体 CDN 可直连）。
 *
 * 站点协议:
 * - WordPress RetroTube 子主题。列表主容器是 `main#main > div.videos-list` 内的
 *   `article.loop-video`（搜索页无 `.videos-list` 包裹层，兼容 `#main` 下的普通 div），
 *   卡片链接 `/video/{encoded-slug}/`，封面取 `img[data-src]`（跳过
 *   `placeholder.png`），时长 `.duration`，观看量 `.views`。侧栏与 404 页面也会出现同名卡片，
 *   必须限定在主容器内。
 * - 排序：站点导航提供 Latest / Most Viewed / Longest / Random，对应查询参数
 *   `?filter=latest|most-viewed|longest|random`。只映射稳定的 `latest` 到 [SortOrder.NEWEST]、
 *   `most-viewed` 到 [SortOrder.POPULARITY]；`longest` 没有对应的 [SortOrder]，`random`
 *   分页结果不稳定，二者不暴露。分页为 `/page/{n}/`。
 * - 分类与标签：`/category/{slug}/` 与 `/tag/{slug}/`，分页 `.../page/{n}/`。筛选选项来自
 *   `/categories/`（侧栏精选分类 + 主列表分类）与 `/tags/`（标签云），合并后上限 120 个；
 *   两个分组在客户端均互斥（站点只支持单个分类或标签）。不存在的分类/标签返回 404。
 * - 搜索：服务端 `?s={query}&filter={sort}`，可与单个分类/标签组合；分页使用路径
 *   `/page/{n}/?s=...&filter=...`（实测有效，且与站点分页结构一致）。无结果时站点仍返回
 *   HTTP 200 并附带 `body.search-no-results`、`Nothing found` 与 `.notfound-videos` 推荐卡，
 *   解析器会识别空态并返回空列表，绝不把推荐卡当搜索结果。垃圾词第二页返回 404，按空页处理。
 * - 详情：`/video/{slug}/`，标题清理 `... Recording - Korean BJ` 等站点后缀；封面取
 *   `og:image`；`article:published_time` 作为上传时间；`.tags-list a` 分类链接映射为
 *   `cat:{slug}` 标签。详情 404 透传 [NotFoundException]。
 * - 媒体：先取 `<video id="player"><source src>` 的直链 MP4（路径 `/videos/{name}.mp4`），
 *   其次从 `/embed/kbj.php?url=<mp4>` iframe 的 `url` 参数提取内嵌 MP4，避免请求反调试嵌入页。
 *   若无内嵌 MP4，再按插件逻辑请求合法嵌入页：`/embed/player-6w.php?token=...`、
 *   `/embed/kbj.php?url=...` 或页面脚本中的 `io12379storege.xyz/e/{code}/`；解析 JWPlayer
 *   `file` 字段（`/self/data/{name}.mp4` 或 `.m3u8`/`.txt`）以及 io12379storege.xyz 的 VOE
 *   混淆 JSON。只返回 m3u8 地址，不抓取 m3u8 清单。MP4 直链实测匿名可访问并支持 Range。
 *
 * 登录: 公开列表、搜索、详情、封面与媒体均匿名可见，账号不提供额外可解析内容，因此不实现登录，
 * 也不绕过任何登录、付费墙或验证码。
 * 域名: 实测唯一可用入口为 `ww1.koreanbj.club`；所有站点请求通过 [domain] 拼接，支持自定义域名，
 * 媒体地址允许跨 CDN 主机。
 */
@ContentSourceParser("KOREANBJ", "KoreanBJ.club", "ko", type = ContentType.HENTAI_VIDEO)
internal class KoreanBj(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.KOREANBJ, pageSize = PAGE_SIZE, searchPageSize = PAGE_SIZE) {

    override val configKeyDomain = ConfigKey.Domain("ww1.koreanbj.club")

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.NEWEST,
        SortOrder.POPULARITY,
    )

    override val defaultSortOrder: SortOrder = SortOrder.NEWEST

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

    override fun getRequestHeaders(): Headers = requestHeaders(siteUrl("/"))

    private fun requestHeaders(referer: String): Headers = Headers.Builder()
        .add("User-Agent", config[userAgentKey])
        .add("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        .add("Accept-Language", "en-US,en;q=0.9,ko;q=0.8")
        .add("Referer", referer)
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
            val options = loadFilterOptions(currentDomain)
            filterOptionsCache = filterOptionsCache + (
                currentDomain to CachedFilterOptions(options, System.currentTimeMillis())
                )
            options
        }
    }

    private suspend fun loadFilterOptions(currentDomain: String): ContentListFilterOptions {
        val categoriesUrl = siteUrl(currentDomain, "/categories/")
        val tagsUrl = siteUrl(currentDomain, "/tags/")
        val headers = requestHeaders(siteUrl(currentDomain, "/"))
        val categoriesDoc = webClient.httpGet(categoriesUrl, headers).parseHtml()
        val categories = LinkedHashSet<ContentTag>()
        val seen = HashSet<String>()

        // 侧栏精选分类优先，确保 korean-bj 等主要入口出现在筛选项中。
        val categoryAnchors = sequence {
            yieldAll(categoriesDoc.select(".aside-filters a[href]"))
            yieldAll(categoriesDoc.select("#main .videos-list a[href]"))
        }
        for (anchor in categoryAnchors) {
            if (categories.size >= MAX_CATEGORY_TAG_COUNT) {
                break
            }
            val slug = parseSlugFromHref(anchor.attr("href"), CATEGORY_PATH_REGEX) ?: continue
            if (!seen.add("cat:$slug")) {
                continue
            }
            val title = anchor.selectFirst(".cat-title")?.text()?.trim()
                ?.ifEmpty { null }
                ?: anchor.attr("title").trim().ifEmpty { null }
                ?: anchor.text().trim()
            if (title.isEmpty()) {
                continue
            }
            categories += ContentTag(title, "cat:$slug", source)
        }
        if (categories.isEmpty()) {
            throw ParseException("KoreanBj: categories not found", categoriesUrl)
        }

        val tags = LinkedHashSet<ContentTag>()
        val tagsDoc = webClient.httpGet(tagsUrl, headers).parseHtml()
        if (categories.size < MAX_FILTER_TAG_COUNT) {
            for (anchor in tagsDoc.select("#main a.tag-cloud-link[href]")) {
                if (categories.size + tags.size >= MAX_FILTER_TAG_COUNT) {
                    break
                }
                val slug = parseSlugFromHref(anchor.attr("href"), TAG_PATH_REGEX) ?: continue
                if (!seen.add("tag:$slug")) {
                    continue
                }
                val title = anchor.text().trim()
                    .ifEmpty { anchor.attr("title").trim() }
                    .ifEmpty { anchor.attr("aria-label").trim() }
                if (title.isEmpty()) {
                    continue
                }
                tags += ContentTag(title, "tag:$slug", source)
            }
        }

        val availableTags = LinkedHashSet<ContentTag>(categories.size + tags.size)
        availableTags += categories
        availableTags += tags
        return ContentListFilterOptions(
            availableTags = availableTags,
            tagGroups = listOf(
                ContentTagGroup(
                    title = "分类",
                    tags = categories,
                    isExclusive = true,
                ),
                ContentTagGroup(
                    title = "标签",
                    tags = tags,
                    isExclusive = true,
                ),
            ),
            availableContentRating = EnumSet.of(ContentRating.ADULT),
            availableContentTypes = EnumSet.of(ContentType.HENTAI_VIDEO),
        )
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        if (page <= 0) {
            return emptyList()
        }
        val target = validatedTarget(filter)
        val url = buildListUrl(page, order, filter, target)
        return fetchList(url, page, target)
    }

    private fun validatedTarget(filter: ContentListFilter): FilterTarget? {
        validateFilter(filter)
        return filter.tags.firstOrNull()?.let(::parseListTarget)
    }

    /**
     * 构建列表/搜索 URL。先校验筛选与排序，非法输入在发请求前抛 [ParseException]。
     */
    internal fun buildListUrl(page: Int, order: SortOrder, filter: ContentListFilter): String {
        val target = validatedTarget(filter)
        return buildListUrl(page.coerceAtLeast(1), order, filter, target)
    }

    private fun buildListUrl(
        page: Int,
        order: SortOrder,
        filter: ContentListFilter,
        target: FilterTarget?,
    ): String {
        val query = filter.query?.trim().orEmpty()
        val params = ArrayList<String>(2)
        val path = when (target) {
            null -> if (page > 1) "/page/$page/" else "/"
            is FilterTarget.Category -> {
                val base = "/category/${target.slug}/"
                if (page > 1) "${base}page/$page/" else base
            }
            is FilterTarget.Tag -> {
                val base = "/tag/${target.slug}/"
                if (page > 1) "${base}page/$page/" else base
            }
        }
        if (query.isNotEmpty()) {
            params += "s=${query.urlEncoded()}"
        }
        params += "filter=${sortFilter(order)}"
        return siteUrl("$path?${params.joinToString("&")}")
    }

    private fun sortFilter(order: SortOrder): String = when (order) {
        SortOrder.NEWEST -> "latest"
        SortOrder.POPULARITY -> "most-viewed"
        else -> throw ParseException("KoreanBj: unsupported sort order: $order", siteUrl("/"))
    }

    private fun validateFilter(filter: ContentListFilter) {
        val contextUrl = siteUrl("/")
        if (filter.tagsExclude.isNotEmpty()) {
            throw ParseException("KoreanBj: tag exclusion is not supported", contextUrl)
        }
        if (filter.tags.size > 1) {
            throw ParseException(
                "KoreanBj: only one category or tag is supported: ${filter.tags.joinToString { it.key }}",
                contextUrl,
            )
        }
        if (filter.locale != null || filter.originalLocale != null) {
            throw ParseException("KoreanBj: locale filter is not supported", contextUrl)
        }
        if (filter.states.isNotEmpty()) {
            throw ParseException("KoreanBj: state filter is not supported", contextUrl)
        }
        if (filter.contentRating.any { it != ContentRating.ADULT }) {
            throw ParseException("KoreanBj: content rating filter is not supported", contextUrl)
        }
        if (filter.types.any { it != ContentType.HENTAI_VIDEO }) {
            throw ParseException("KoreanBj: content type filter is not supported", contextUrl)
        }
        if (filter.demographics.isNotEmpty()) {
            throw ParseException("KoreanBj: demographic filter is not supported", contextUrl)
        }
        if (filter.year != YEAR_UNKNOWN || filter.yearFrom != YEAR_UNKNOWN || filter.yearTo != YEAR_UNKNOWN) {
            throw ParseException("KoreanBj: year filter is not supported", contextUrl)
        }
        if (!filter.author.isNullOrBlank()) {
            throw ParseException("KoreanBj: author filter is not supported", contextUrl)
        }
        val queryLength = filter.query?.trim()?.length ?: 0
        if (queryLength > MAX_QUERY_LENGTH) {
            throw ParseException("KoreanBj: query is too long", contextUrl)
        }
    }

    private fun parseListTarget(tag: ContentTag): FilterTarget {
        val contextUrl = siteUrl("/")
        val key = tag.key
        val prefix = when {
            key.startsWith(CATEGORY_KEY_PREFIX) -> CATEGORY_KEY_PREFIX
            key.startsWith(TAG_KEY_PREFIX) -> TAG_KEY_PREFIX
            else -> throw ParseException("KoreanBj: unsupported filter tag key: $key", contextUrl)
        }
        val slug = key.removePrefix(prefix)
        if (key.length > MAX_TAG_KEY_LENGTH || !isSafeSlug(slug)) {
            throw ParseException("KoreanBj: invalid filter tag key: $key", contextUrl)
        }
        return if (prefix == CATEGORY_KEY_PREFIX) {
            FilterTarget.Category(slug)
        } else {
            FilterTarget.Tag(slug)
        }
    }

    private suspend fun fetchList(url: String, page: Int, target: FilterTarget?): List<Content> {
        val doc = try {
            webClient.httpGet(url, getRequestHeaders()).parseHtml()
        } catch (e: NotFoundException) {
            if (page > 1) {
                return emptyList()
            }
            if (target != null) {
                throw ParseException("KoreanBj: unknown category or tag '${target.key}'", url, e)
            }
            throw e
        }
        if (isErrorPage(doc)) {
            if (page > 1) {
                return emptyList()
            }
            if (target != null) {
                throw ParseException("KoreanBj: unknown category or tag '${target.key}'", url)
            }
            throw NotFoundException("KoreanBj: page not found", url)
        }
        if (isSearchEmpty(doc)) {
            return emptyList()
        }
        val container = resolveListContainer(doc)
            ?: throw ParseException("KoreanBj: list container not found", url)
        val items = ArrayList<Content>()
        val seen = HashSet<String>()
        for (card in container.select("article.loop-video")) {
            val item = parseListCard(card) ?: continue
            val slug = parseVideoSlug(item.url) ?: continue
            if (seen.add(slug)) {
                items += item
            }
        }
        if (items.isEmpty()) {
            if (page > 1) {
                return emptyList()
            }
            throw ParseException("KoreanBj: no valid videos found in list", url)
        }
        return items
    }

    private fun resolveListContainer(doc: Document): Element? {
        doc.selectFirst("#main .videos-list")?.let { return it }
        // 搜索页把结果放在 #main 下没有 class 的 div 里（或直接裸 article），
        // 普通列表页缺少 .videos-list 时仍视为结构损坏。
        val body = doc.body() ?: return null
        if (!body.hasClass("search") && !body.hasClass("search-results")) {
            return null
        }
        return doc.selectFirst("#main > div:has(article.loop-video)")
            ?: doc.selectFirst("#main")
    }

    private fun parseListCard(card: Element): Content? {
        var slug: String? = null
        var link: Element? = null
        for (anchor in card.select("a[href]")) {
            val parsed = parseVideoSlug(anchor.attr("href")) ?: continue
            slug = parsed
            link = anchor
            break
        }
        val videoSlug = slug ?: return null
        val anchor = link ?: return null
        val image = card.selectFirst(".post-thumbnail img") ?: card.selectFirst("img")
        val cover = image?.let(::extractCover) ?: return null
        val title = anchor.attr("title").trim()
            .ifEmpty { card.selectFirst(".entry-header")?.text()?.trim().orEmpty() }
            .ifEmpty { image.attr("alt").trim() }
        if (title.isEmpty()) {
            return null
        }
        val duration = card.selectFirst(".duration")?.text()?.trim()?.takeIf { it.isNotEmpty() }
        val views = card.selectFirst(".views")?.text()?.trim()?.takeIf { it.isNotEmpty() }
        val description = buildString {
            if (duration != null) {
                append("时长: ").append(duration)
            }
            if (views != null) {
                if (isNotEmpty()) {
                    append(" · ")
                }
                append("观看: ").append(views)
            }
        }.ifEmpty { null }
        val path = videoPath(videoSlug)
        return Content(
            id = generateUid(path),
            title = title,
            altTitles = emptySet(),
            url = path,
            publicUrl = siteUrl(path),
            rating = RATING_UNKNOWN,
            contentRating = ContentRating.ADULT,
            coverUrl = cover,
            tags = emptySet(),
            state = null,
            authors = emptySet(),
            largeCoverUrl = cover,
            description = description,
            chapters = null,
            source = source,
        )
    }

    private fun extractCover(image: Element): String? {
        for (attribute in COVER_ATTRIBUTES) {
            val raw = image.attr(attribute).trim()
            if (raw.isEmpty() || raw.startsWith("data:")) {
                continue
            }
            val absolute = normalizeHttpsUrl(raw) ?: continue
            val parsed = absolute.toHttpUrlOrNull() ?: continue
            if (parsed.encodedPath.endsWith("/placeholder.png", ignoreCase = true) ||
                parsed.encodedPath.equals("/placeholder.png", ignoreCase = true)
            ) {
                continue
            }
            return absolute
        }
        return null
    }

    private fun normalizeHttpsUrl(raw: String): String? {
        val value = raw.trim()
        if (value.isEmpty() || value.startsWith("data:")) {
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
        val input = manga.url.trim().ifEmpty { manga.publicUrl.trim() }
        val slug = parseVideoSlug(input)
            ?: throw ParseException("KoreanBj: invalid detail url: $input", input.ifEmpty { siteUrl("/") })
        val path = videoPath(slug)
        val detailUrl = siteUrl(path)
        val doc = fetchDetail(detailUrl)
        val title = extractTitle(doc, manga.title).ifEmpty {
            throw ParseException("KoreanBj: title not found", detailUrl)
        }
        val cover = extractDetailCover(doc, manga.coverUrl)
        val description = metaContent(doc, "meta[property=og:description]")
            ?.ifEmpty { null }
            ?: metaContent(doc, "meta[name=description]")?.ifEmpty { null }
            ?: manga.description
        val uploadDate = parseUploadDate(doc)
        val tags = parseDetailTags(doc)
        return manga.copy(
            title = title,
            url = path,
            publicUrl = detailUrl,
            rating = RATING_UNKNOWN,
            contentRating = ContentRating.ADULT,
            coverUrl = cover,
            largeCoverUrl = cover,
            tags = tags,
            authors = emptySet(),
            description = description,
            chapters = listOf(
                ContentChapter(
                    id = generateUid("$path|video"),
                    title = "Watch",
                    number = 1f,
                    volume = 0,
                    url = path,
                    uploadDate = uploadDate,
                    scanlator = null,
                    branch = null,
                    source = source,
                ),
            ),
            source = source,
        )
    }

    private suspend fun fetchDetail(detailUrl: String): Document {
        val doc = webClient.httpGet(detailUrl, getRequestHeaders()).parseHtml()
        if (isErrorPage(doc)) {
            throw NotFoundException("KoreanBj: video not found", detailUrl)
        }
        return doc
    }

    private fun extractTitle(doc: Document, fallback: String): String {
        val candidates = sequenceOf(
            doc.selectFirst("article[itemprop=video] h1.entry-title")?.text(),
            doc.selectFirst("article[itemprop=video] h2.entry-title")?.text(),
            doc.selectFirst("h1.entry-title")?.text(),
            doc.selectFirst("h2.entry-title")?.text(),
            metaContent(doc, "meta[property=og:title]"),
            doc.selectFirst("h1")?.text(),
            fallback.takeIf { it.isNotBlank() },
        )
        for (candidate in candidates) {
            val cleaned = cleanTitle(candidate) ?: continue
            if (cleaned.isNotEmpty()) {
                return cleaned
            }
        }
        return ""
    }

    private fun cleanTitle(raw: String?): String? {
        val text = raw?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
        if (text.isEmpty()) {
            return null
        }
        return text.replace(TITLE_SUFFIX_REGEX, "").trim().ifEmpty { null }
    }

    private fun extractDetailCover(doc: Document, fallback: String?): String? {
        val candidates = sequence {
            yield(metaContent(doc, "meta[property=og:image]"))
            yield(metaContent(doc, "meta[name=twitter:image]"))
            yield(jsonLd(doc)?.optString("thumbnailUrl"))
            val article = doc.selectFirst("article[itemprop=video]") ?: doc
            yield(article.selectFirst("img")?.let { image ->
                COVER_ATTRIBUTES.asSequence()
                    .map { image.attr(it).trim() }
                    .firstOrNull { it.isNotEmpty() && !it.startsWith("data:") }
            })
            yield(fallback)
        }
        for (candidate in candidates) {
            val raw = candidate?.trim().orEmpty()
            if (raw.isEmpty()) {
                continue
            }
            normalizeHttpsUrl(raw)?.let { return it }
        }
        return null
    }

    private fun parseUploadDate(doc: Document): Long {
        val candidates = sequenceOf(
            metaContent(doc, "meta[property=article:published_time]"),
            metaContent(doc, "meta[itemprop=datePublished]"),
            jsonLd(doc)?.optString("uploadDate"),
            doc.selectFirst("time[datetime]")?.attr("datetime"),
        )
        for (candidate in candidates) {
            val value = candidate?.trim().orEmpty()
            if (value.isEmpty()) {
                continue
            }
            try {
                return OffsetDateTime.parse(value).toInstant().toEpochMilli()
            } catch (_: RuntimeException) {
                continue
            }
        }
        return 0L
    }

    private fun parseDetailTags(doc: Document): Set<ContentTag> {
        val tags = LinkedHashSet<ContentTag>()
        val seen = HashSet<String>()
        val scope = doc.selectFirst("article[itemprop=video]") ?: doc
        for (anchor in scope.select(".tags-list a[href]")) {
            val slug = parseSlugFromHref(anchor.attr("href"), CATEGORY_PATH_REGEX) ?: continue
            if (!seen.add(slug)) {
                continue
            }
            val title = anchor.text().trim()
                .ifEmpty { anchor.attr("title").trim() }
                .ifEmpty { slug }
            tags += ContentTag(title, "cat:$slug", source)
        }
        return tags
    }

    private fun jsonLd(doc: Document): JSONObject? {
        for (script in doc.select("script[type=application/ld+json]")) {
            val text = script.data().trim()
            if (text.isEmpty()) {
                continue
            }
            try {
                val obj = JSONObject(text)
                if (obj.optString("@type").equals("VideoObject", ignoreCase = true)) {
                    return obj
                }
            } catch (_: JSONException) {
                continue
            }
        }
        return null
    }

    private fun metaContent(doc: Document, selector: String): String? =
        doc.selectFirst(selector)?.attr("content")?.trim()?.takeIf { it.isNotEmpty() }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val slug = parseVideoSlug(chapter.url)
            ?: throw ParseException("KoreanBj: invalid chapter url: ${chapter.url}", chapter.url)
        val path = videoPath(slug)
        val detailUrl = siteUrl(path)
        val doc = fetchDetail(detailUrl)
        val media = resolveMedia(doc, detailUrl)
        val preview = extractDetailCover(doc, null)
        val pageId = generateUid("$path|media")
        return listOf(
            ContentPage(
                id = pageId,
                url = media.url,
                preview = preview,
                headers = mapOf(
                    "User-Agent" to config[userAgentKey],
                    "Referer" to media.referer,
                ),
                source = source,
            ),
        )
    }

    private suspend fun resolveMedia(doc: Document, detailUrl: String): MediaSource {
        // 1) 详情页直接内嵌的 <video id="player"><source src="...mp4">
        for (sourceElement in doc.select("video#player source[src]")) {
            val media = parseDirectMp4(sourceElement.attr("src"), detailUrl) ?: continue
            return MediaSource(media, detailUrl)
        }

        val embeds = ArrayList<String>()
        doc.select("iframe[src]").forEach { embeds += it.attr("src") }
        doc.select("meta[itemprop=contentURL]").forEach { embeds += it.attr("content") }
        for (sourceElement in doc.select("video#player[src]")) {
            embeds += sourceElement.attr("src")
        }
        val scriptEmbed = SCRIPT_EMBED_REGEX.find(doc.html())?.groupValues?.get(1)
        if (scriptEmbed != null) {
            embeds += scriptEmbed
        }

        for (raw in embeds) {
            val candidate = resolveHttpsUrl(raw, detailUrl) ?: continue
            if (candidate.encodedPath == "/embed/kbj.php") {
                val embedded = candidate.queryParameter("url")
                    ?.let { parseDirectMp4(it, detailUrl) }
                if (embedded != null) {
                    return MediaSource(embedded, detailUrl)
                }
                if (isValidKbjEmbed(candidate)) {
                    val media = parseEmbedPage(candidate, detailUrl)
                    if (media != null) {
                        return media
                    }
                }
                continue
            }
            if (!isAllowedEmbed(candidate)) {
                continue
            }
            val media = parseEmbedPage(candidate, detailUrl)
            if (media != null) {
                return media
            }
        }
        throw ParseException("KoreanBj: no playable media source", detailUrl)
    }

    private fun isValidKbjEmbed(candidate: okhttp3.HttpUrl): Boolean {
        if (candidate.scheme != "https" || candidate.username.isNotEmpty() ||
            candidate.password.isNotEmpty() || candidate.port != 443 || candidate.fragment != null
        ) {
            return false
        }
        if (candidate.encodedPath != EMBED_KBJ_PATH) {
            return false
        }
        val media = candidate.queryParameter("url")?.trim().orEmpty()
        if (media.isEmpty()) {
            return false
        }
        val parsed = media.toHttpUrlOrNull() ?: return false
        return parsed.scheme == "https" && parsed.username.isEmpty() && parsed.password.isEmpty() &&
            parsed.port == 443 && parsed.fragment == null
    }

    private fun isAllowedEmbed(candidate: okhttp3.HttpUrl): Boolean {
        if (candidate.scheme != "https" || candidate.username.isNotEmpty() ||
            candidate.password.isNotEmpty() || candidate.port != 443 || candidate.fragment != null
        ) {
            return false
        }
        if (candidate.encodedPath == "/embed/player-6w.php") {
            val host = candidate.host
            val sameSite = host.equals(domain, ignoreCase = true) ||
                host.equals("ww1.koreanbj.club", ignoreCase = true)
            return sameSite && !candidate.queryParameter("token").isNullOrBlank()
        }
        if (candidate.encodedPath == EMBED_KBJ_PATH) {
            return isValidKbjEmbed(candidate)
        }
        if (candidate.host.equals(VOE_HOST, ignoreCase = true)) {
            return VOE_PATH_REGEX.matches(candidate.encodedPath)
        }
        return false
    }

    private suspend fun parseEmbedPage(embed: okhttp3.HttpUrl, detailUrl: String): MediaSource? {
        val embedUrl = embed.toString()
        val response = webClient.httpGet(embedUrl, requestHeaders(detailUrl))
        val doc = response.parseHtml()
        if (isErrorPage(doc)) {
            throw NotFoundException("KoreanBj: embed page not found", embedUrl)
        }
        if (embed.host.equals(VOE_HOST, ignoreCase = true)) {
            return parseVoeEmbed(doc, embedUrl)
        }
        return parseJwPlayerEmbed(doc, embedUrl, detailUrl)
    }

    private fun parseJwPlayerEmbed(doc: Document, embedUrl: String, detailUrl: String): MediaSource {
        val scripts = doc.select("script:not([src])")
            .map { it.data() }
            .filter { JWPLAYER_SETUP_REGEX.containsMatchIn(it) }
            .joinToString("\n")
        if (scripts.isEmpty()) {
            throw ParseException("KoreanBj: player script not found", embedUrl)
        }
        val match = JWPLAYER_FILE_REGEX.find(scripts)
            ?: throw ParseException("KoreanBj: media file not found", embedUrl)
        val rawUrl = match.groupValues[1].replace("\\/", "/")
        val media = resolveHttpsUrl(rawUrl, embedUrl)
            ?: throw ParseException("KoreanBj: invalid media url", embedUrl)
        val path = media.encodedPath
        if (!JWPLAYER_MP4_PATH_REGEX.matches(path) && !JWPLAYER_HLS_PATH_REGEX.containsMatchIn(path)) {
            throw ParseException("KoreanBj: unsupported media path", embedUrl)
        }
        return MediaSource(media.toString(), detailUrl)
    }

    private fun parseVoeEmbed(doc: Document, embedUrl: String): MediaSource {
        val script = doc.selectFirst("script[type=application/json]")?.data()?.trim()
        if (script.isNullOrEmpty() || script.length > MAX_VOE_PAYLOAD_LENGTH) {
            throw ParseException("KoreanBj: invalid VOE payload", embedUrl)
        }
        try {
            val envelope = JSONArray(script)
            if (envelope.length() != 1) {
                throw ParseException("KoreanBj: invalid VOE payload", embedUrl)
            }
            val encoded = rot13(envelope.getString(0))
                .replace(VOE_NOISE_REGEX, "")
            val shiftedBytes = Base64.getDecoder().decode(encoded)
            val shifted = buildString(shiftedBytes.size) {
                for (byte in shiftedBytes) {
                    append(((byte.toInt() and 0xFF) - 3).toChar())
                }
            }.reversed()
            val jsonBytes = Base64.getDecoder().decode(shifted.toByteArray(Charsets.ISO_8859_1))
            val config = JSONObject(String(jsonBytes, Charsets.UTF_8))
            val media = resolveHttpsUrl(config.optString("source"), embedUrl)
                ?: throw ParseException("KoreanBj: invalid VOE media url", embedUrl)
            if (!media.encodedPath.endsWith(".m3u8", ignoreCase = true)) {
                throw ParseException("KoreanBj: unsupported VOE media path", embedUrl)
            }
            return MediaSource(media.toString(), embedUrl)
        } catch (e: ParseException) {
            throw e
        } catch (e: RuntimeException) {
            throw ParseException("KoreanBj: invalid VOE payload", embedUrl, e)
        }
    }

    private fun rot13(value: String): String = buildString(value.length) {
        for (char in value) {
            if (char in 'a'..'z' || char in 'A'..'Z') {
                val lower = char.lowercaseChar()
                append((char.code + if (lower <= 'm') 13 else -13).toChar())
            } else {
                append(char)
            }
        }
    }

    private fun parseDirectMp4(raw: String, baseUrl: String): String? {
        val media = resolveHttpsUrl(raw, baseUrl) ?: return null
        if (!MP4_PATH_REGEX.matches(media.encodedPath)) {
            return null
        }
        return media.toString()
    }

    private fun resolveHttpsUrl(raw: String, baseUrl: String): okhttp3.HttpUrl? {
        val value = raw.trim()
        if (value.isEmpty()) {
            return null
        }
        val base = baseUrl.toHttpUrlOrNull() ?: return null
        val parsed = base.resolve(value) ?: return null
        if (parsed.scheme != "https" || parsed.host.isBlank() || parsed.username.isNotEmpty() ||
            parsed.password.isNotEmpty() || parsed.port != 443 || parsed.fragment != null
        ) {
            return null
        }
        return parsed
    }

    private fun parseSlugFromHref(rawHref: String, regex: Regex): String? {
        val href = rawHref.trim()
        if (href.isEmpty()) {
            return null
        }
        val parsed = href.toAbsoluteUrl(domain).toHttpUrlOrNull() ?: return null
        if (parsed.scheme != "https" && parsed.scheme != "http") {
            return null
        }
        val slug = regex.matchEntire(parsed.encodedPath)?.groupValues?.get(1) ?: return null
        return slug.takeIf(::isSafeSlug)
    }

    private fun parseVideoSlug(raw: String): String? = parseSlugFromHref(raw, VIDEO_PATH_REGEX)

    private fun isSafeSlug(slug: String): Boolean {
        if (slug.isEmpty() || slug.length > MAX_SLUG_LENGTH || !SLUG_REGEX.matches(slug)) {
            return false
        }
        val lower = slug.lowercase()
        if (lower == "." || lower == ".." || lower == "%2e" || lower == "%2e%2e") {
            return false
        }
        var index = 0
        while (index < slug.length) {
            if (slug[index] != '%') {
                index++
                continue
            }
            if (index + 2 >= slug.length ||
                !slug[index + 1].isHexDigit() || !slug[index + 2].isHexDigit()
            ) {
                return false
            }
            val decoded = slug.substring(index + 1, index + 3).toInt(16)
            if (decoded <= 0x20 || decoded == 0x7f ||
                decoded == '/'.code || decoded == '\\'.code
            ) {
                return false
            }
            index += 3
        }
        return true
    }

    private fun Char.isHexDigit(): Boolean = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

    private fun isErrorPage(doc: Document): Boolean {
        if (doc.selectFirst("body.error404") != null) {
            return true
        }
        val heading = doc.selectFirst("#main h1.widget-title")?.text()?.trim().orEmpty()
        return heading.contains("Page Not Found", ignoreCase = true)
    }

    private fun isSearchEmpty(doc: Document): Boolean {
        if (doc.selectFirst("body.search-no-results") != null) {
            return true
        }
        val heading = doc.selectFirst("#main h1.widget-title")?.text()?.trim().orEmpty()
        if (heading.equals("Nothing found", ignoreCase = true)) {
            return true
        }
        return doc.selectFirst("#main .notfound-videos") != null &&
            doc.selectFirst("#main .videos-list") == null
    }

    private fun videoPath(slug: String): String = "/video/$slug/"

    private fun siteUrl(path: String): String = siteUrl(domain, path)

    private fun siteUrl(currentDomain: String, path: String): String = "https://$currentDomain$path"

    private sealed interface FilterTarget {
        val key: String
        val slug: String

        data class Category(override val slug: String) : FilterTarget {
            override val key: String get() = "cat:$slug"
        }

        data class Tag(override val slug: String) : FilterTarget {
            override val key: String get() = "tag:$slug"
        }
    }

    private data class MediaSource(
        val url: String,
        val referer: String,
    )

    private data class CachedFilterOptions(
        val options: ContentListFilterOptions,
        val loadedAt: Long,
    )

    private companion object {
        const val PAGE_SIZE = 21
        const val MAX_QUERY_LENGTH = 100
        const val MAX_SLUG_LENGTH = 220
        const val MAX_TAG_KEY_LENGTH = 230
        const val MAX_FILTER_TAG_COUNT = 120
        const val MAX_CATEGORY_TAG_COUNT = 60
        const val FILTER_OPTIONS_TTL_MS = 10 * 60 * 1000L
        const val MAX_VOE_PAYLOAD_LENGTH = 128 * 1024

        const val CATEGORY_KEY_PREFIX = "cat:"
        const val TAG_KEY_PREFIX = "tag:"
        const val EMBED_KBJ_PATH = "/embed/kbj.php"
        const val VOE_HOST = "io12379storege.xyz"

        val SLUG_REGEX = Regex("^[A-Za-z0-9%._~-]{1,220}$")
        val VIDEO_PATH_REGEX = Regex("^/video/([A-Za-z0-9%._~-]{1,220})/?$")
        val CATEGORY_PATH_REGEX = Regex("^/category/([A-Za-z0-9%._~-]{1,220})/?$")
        val TAG_PATH_REGEX = Regex("^/tag/([A-Za-z0-9%._~-]{1,220})/?$")
        val MP4_PATH_REGEX = Regex("^/videos/[A-Za-z0-9._-]+\\.mp4$", RegexOption.IGNORE_CASE)
        val VOE_PATH_REGEX = Regex("^/e/[a-z0-9]+/$")
        val JWPLAYER_MP4_PATH_REGEX = Regex("^/self/data/[A-Za-z0-9_-]+\\.mp4$", RegexOption.IGNORE_CASE)
        val JWPLAYER_HLS_PATH_REGEX = Regex("\\.(?:m3u8|txt)$", RegexOption.IGNORE_CASE)
        val TITLE_SUFFIX_REGEX = Regex(
            "\\s*[|\\-–—]\\s*(?:recording\\s*[-–—]\\s*)?korean\\s*bj\\s*$",
            RegexOption.IGNORE_CASE,
        )
        val COVER_ATTRIBUTES = listOf("data-src", "data-original", "data-lazy-src", "src")
        val SCRIPT_EMBED_REGEX = Regex(
            "\\.setAttribute\\(\\s*['\"]src['\"]\\s*,\\s*['\"](https://io12379storege\\.xyz/e/[a-z0-9]+/)['\"]\\s*\\)",
        )
        val JWPLAYER_SETUP_REGEX = Regex(
            "jwplayer\\s*\\(\\s*[\"']player[\"']\\s*\\)\\s*\\.\\s*setup\\s*\\(",
        )
        val JWPLAYER_FILE_REGEX = Regex(
            "\\bfile\\s*:\\s*[\"']((?:https?:\\\\?/\\\\?/)[^\"']+)[\"']",
            RegexOption.IGNORE_CASE,
        )
        val VOE_NOISE_REGEX = Regex("@\\$|\\^\\^|~@|%\\?|\\*~|!!|#&")
    }
}
