package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import org.json.JSONException
import org.json.JSONObject
import org.jsoup.HttpStatusException
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentSourceParser
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.core.PagedContentParser
import org.skepsun.kototoro.parsers.exception.CloudFlareProtectedException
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
import org.skepsun.kototoro.parsers.model.ContentSource
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentTagGroup
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.await
import org.skepsun.kototoro.parsers.util.generateUid
import org.skepsun.kototoro.parsers.util.parseHtml
import org.skepsun.kototoro.parsers.util.toAbsoluteUrl
import java.net.HttpURLConnection
import java.net.URLEncoder
import java.time.DateTimeException
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeParseException
import java.util.EnumSet
import java.util.Locale

/**
 * 每日大赛 — Typecho + Mirages 主题的视频聚合站。
 *
 * 站点: https://www.mrds66.com/（裸域 mrds66.com 会 301 到 www）
 * 最后验证: 2026-12-17（经本机 7890 代理实机复核）
 *
 * 页面结构:
 * - 首页 /page/N/、分类 /category/{slug}/、标签 /tag/{encoded}/、搜索 /search/{encoded}/
 *   均为服务端渲染文章列表，每页 30 篇真实文章，另有广告卡片混排；只解析带
 *   `schema.org/BlogPosting` 且指向 `/archives/{id}/` 的卡片。
 * - 搜索无结果时服务端 302 到 /search-empty/，页面 200 但无命中卡片。
 * - /tags.html 是全站标签云，数量 2000+ 且分页；为控制筛选项规模与打开耗时，这里只抓第 1 页，
 *   最多保留 100 个唯一标签、20 个分类，并按域名缓存结果 10 分钟。
 * - 详情页每个视频对应一个 `.dplayer[data-config]`，`data-config` 是 HTML 转义过的 JSON；
 *   多视频文章拆成多章；单个损坏或缺少地址的播放器会跳过，无有效视频的文章返回空章节。
 *
 * 播放与图片:
 * - m3u8 带临时 `auth_key`（约 10 分钟过期），章节只保存站内详情路径，
 *   [getPages] 每次重新抓详情页解析最新播放地址；流请求必须带 UA 与详情页 Referer。
 * - 封面图片 CDN 返回 AES-128-CBC 密文，使用与 [HuangguoImageDecoder] 完全相同的固定
 *   key/iv，直接复用该解码器在 [intercept] 中对响应链透明解密。
 *
 * 访问校验:
 * - 未命中 CDN 缓存的页面（详情、翻页、标签等）会先返回 403 + JS 校验页，脚本写入有效期 1 天的
 *   `mdv` Cookie 后刷新放行；首页常命中缓存，所以会出现“列表正常、详情 403”。
 *   [fetchDocument] 识别该页面并交给宿主浏览器完成校验。
 *
 * 站点没有排序参数（传 sort/order 会被静默忽略）、不支持多标签组合、没有面向读者的
 * 账号登录能力，因此排序只声明默认最新序，登录不实现。
 */
@ContentSourceParser("MEIRIDASAI", "每日大赛", "zh", type = ContentType.HENTAI_VIDEO)
internal class MeiriDasai(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.MEIRIDASAI, pageSize = 30) {

    override val configKeyDomain = ConfigKey.Domain("www.mrds66.com", "mrds66.com")

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(SortOrder.NEWEST)

    override val defaultSortOrder: SortOrder = SortOrder.NEWEST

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
        .add(
            "User-Agent",
            config[userAgentKey],
        )
        .add(
            "Accept",
            "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
        )
        .add("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
        .add("Referer", "https://$domain/")
        .build()

    /**
     * 封面 CDN 返回的也是站点前端 `zzz.js` 用 AES-128-CBC 加密的密文，key/iv 与黄果短剧一致，
     * 复用已有解码器；非图片请求、已解密图片与解密失败都会原样透传。
     */
    override fun intercept(chain: Interceptor.Chain): Response =
        HuangguoImageDecoder.decodeResponse(chain.proceed(chain.request()))

    override suspend fun getFilterOptions(): ContentListFilterOptions {
        val cached = filterOptionsCache
        if (cached != null && cached.domain == domain &&
            System.currentTimeMillis() - cached.loadedAt <= FILTER_OPTIONS_TTL_MS
        ) {
            return cached.options
        }
        return filterOptionsMutex.withLock {
            val currentDomain = domain
            val lockedCache = filterOptionsCache
            val now = System.currentTimeMillis()
            if (lockedCache != null && lockedCache.domain == currentDomain &&
                now - lockedCache.loadedAt <= FILTER_OPTIONS_TTL_MS
            ) {
                return@withLock lockedCache.options
            }
            val options = loadFilterOptions(currentDomain)
            filterOptionsCache = CachedFilterOptions(
                domain = currentDomain,
                options = options,
                loadedAt = System.currentTimeMillis(),
            )
            options
        }
    }

    private suspend fun loadFilterOptions(currentDomain: String): ContentListFilterOptions {
        val categories = linkedMapOf<String, ContentTag>()
        val tags = linkedMapOf<String, ContentTag>()

        val doc = fetchDocument("https://$currentDomain/tags.html")
        for (tag in parseCategories(doc)) {
            if (categories.size >= MAX_CATEGORY_COUNT) {
                break
            }
            categories.addIfAbsent(tag)
        }
        val links = doc.select("#archives-tags a[href]").takeIf { it.isNotEmpty() }
            ?: doc.select("a.itags[href]")
        for (link in links) {
            if (tags.size >= MAX_TAG_COUNT) {
                break
            }
            val tag = parseTagLink(link) ?: continue
            tags.addIfAbsent(tag)
        }

        if (categories.isEmpty()) {
            FALLBACK_CATEGORIES.forEach { (slug, title) ->
                categories["$CATEGORY_PREFIX$slug"] = ContentTag(title, "$CATEGORY_PREFIX$slug", source)
            }
        }

        val categoryTags = LinkedHashSet(categories.values)
        val siteTags = LinkedHashSet(tags.values)
        val allTags = LinkedHashSet<ContentTag>().apply {
            addAll(categoryTags)
            addAll(siteTags)
        }
        return ContentListFilterOptions(
            availableTags = allTags,
            tagGroups = listOf(
                ContentTagGroup("分类", categoryTags, isExclusive = true),
                ContentTagGroup("标签", siteTags, isExclusive = true),
            ),
            availableContentRating = EnumSet.of(ContentRating.ADULT),
            availableContentTypes = EnumSet.of(ContentType.HENTAI_VIDEO),
        )
    }

    internal fun buildListUrl(page: Int, order: SortOrder, filter: ContentListFilter): String {
        val safePage = page.coerceAtLeast(1)
        val base = "https://$domain"
        val query = filter.query?.trim().orEmpty()
        if (query.isNotEmpty()) {
            return "$base/search/${encodePathSegment(query)}/${pageSuffix(safePage)}"
        }
        val tag = filter.tags.firstOrNull()
        if (tag != null) {
            val key = tag.key.trim()
            if (key.startsWith(CATEGORY_PREFIX, ignoreCase = true)) {
                val slug = key.substring(CATEGORY_PREFIX.length).trim().trim('/')
                if (isUsablePathValue(slug)) {
                    return "$base/category/${encodePathSegment(slug)}/${pageSuffix(safePage)}"
                }
            } else {
                val value = if (key.startsWith(TAG_PREFIX, ignoreCase = true)) {
                    key.substring(TAG_PREFIX.length)
                } else {
                    key
                }.trim().ifEmpty { tag.title.trim() }
                if (isUsablePathValue(value)) {
                    return "$base/tag/${encodePathSegment(value)}/${pageSuffix(safePage)}"
                }
            }
        }
        return if (safePage <= 1) "$base/" else "$base/page/$safePage/"
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        val safePage = page.coerceAtLeast(1)
        val url = buildListUrl(safePage, order, filter)
        val doc = try {
            fetchDocument(url)
        } catch (e: NotFoundException) {
            // 站点超出页码范围时直接 404，列表翻到底应得到空页而不是报错；首页 404 仍向上抛
            if (safePage > 1) {
                return emptyList()
            }
            throw e
        }
        if (isNotFoundDocument(doc)) {
            if (safePage > 1) {
                return emptyList()
            }
            throw NotFoundException("每日大赛: 列表页面不存在", url)
        }
        if (!hasListMarkup(doc)) {
            throw ParseException("每日大赛: 列表页面缺少文章列表容器", url)
        }
        return parseListItems(doc)
    }

    override suspend fun getDetails(manga: Content): Content {
        val rawTarget = manga.url.trim().ifEmpty { manga.publicUrl.trim() }
        val detailPath = normalizeArchivePath(rawTarget)
            ?: throw ParseException("每日大赛: 无法解析文章详情地址", rawTarget)
        val detailUrl = detailPath.toAbsoluteUrl(domain)
        val doc = fetchDocument(detailUrl)
        if (isNotFoundDocument(doc)) {
            throw NotFoundException("每日大赛: 内容不存在", detailUrl)
        }
        val title = parseDetailTitle(doc)
            ?: manga.title.trim().takeIf { it.isNotEmpty() }
            ?: throw ParseException("每日大赛: 详情页缺少标题字段", detailUrl)
        val cover = extractDetailCover(doc) ?: manga.coverUrl
        val description = extractDetailDescription(doc) ?: manga.description
        val author = extractAuthor(doc)
        val categories = parseDetailCategories(doc)
        val tags = parseDetailTags(doc, categories, manga.tags)
        val publishedAt = parsePublishedAt(doc)
        val chapters = parseChapters(doc, detailPath, publishedAt)

        return manga.copy(
            title = title,
            url = detailPath,
            publicUrl = detailUrl,
            contentRating = ContentRating.ADULT,
            coverUrl = cover,
            largeCoverUrl = cover ?: manga.largeCoverUrl,
            tags = tags,
            authors = if (author != null) setOf(author) else manga.authors,
            description = description,
            chapters = chapters,
            source = source,
        )
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val rawUrl = chapter.url.trim()
        val detailPath = normalizeArchivePath(rawUrl.substringBefore('#'))
            ?: throw ParseException("每日大赛: 无法定位章节所属文章", rawUrl)
        val detailUrl = detailPath.toAbsoluteUrl(domain)
        val doc = fetchDocument(detailUrl)
        if (isNotFoundDocument(doc)) {
            throw NotFoundException("每日大赛: 内容不存在", detailUrl)
        }
        val streams = parsePlayers(doc)
        if (streams.isEmpty()) {
            throw ParseException(
                "每日大赛: 详情页未找到可播放视频（章节 ${chapter.number}）",
                detailUrl,
            )
        }
        val oneBased = resolveChapterNumber(chapter)
        val index = oneBased - 1
        if (index !in streams.indices) {
            throw ParseException(
                "每日大赛: 视频章节不存在（视频 $oneBased，共 ${streams.size} 个）",
                detailUrl,
            )
        }
        return listOf(
            ContentPage(
                id = generateUid("$detailPath|video:$oneBased|stream"),
                url = streams[index],
                preview = extractDetailCover(doc),
                headers = streamHeaders(detailUrl),
                source = source,
            ),
        )
    }

    private suspend fun fetchDocument(url: String): Document {
        val request = Request.Builder()
            .url(url)
            .headers(getRequestHeaders())
            .tag(ContentSource::class.java, source)
            .build()
        val response = context.httpClient.newCall(request).await()
        val code = response.code
        val doc = response.parseHtml()
        when {
            code == HttpURLConnection.HTTP_NOT_FOUND -> throw NotFoundException("每日大赛: 页面不存在", url)
            code == HttpURLConnection.HTTP_FORBIDDEN && isBrowserChallenge(doc) -> requestBrowserVerification(url)
            code >= HttpURLConnection.HTTP_BAD_REQUEST ->
                throw HttpStatusException("每日大赛: 页面请求失败", code, url)
        }
        return doc
    }

    /** 校验页只有一段内联脚本：计算后写入 `mdv` Cookie 并刷新页面。 */
    private fun isBrowserChallenge(doc: Document): Boolean =
        doc.select("script").any { CHALLENGE_COOKIE_REGEX.containsMatchIn(it.data()) }

    /**
     * Android 保留宿主的 InteractiveActionRequiredException 以弹出内置浏览器；其它宿主异常包装成
     * [CloudFlareProtectedException]，供 iOS / 桌面折叠为 CHALLENGE_REQUIRED。
     */
    private fun requestBrowserVerification(url: String): Nothing {
        try {
            context.requestBrowserAction(this, url)
        } catch (e: UnsupportedOperationException) {
            throw ParseException("每日大赛: 站点要求浏览器校验，请在应用内打开本源完成校验后重试", url, e)
        } catch (e: Exception) {
            if (e.javaClass.name.contains("InteractiveActionRequired", ignoreCase = true)) {
                throw e
            }
            throw CloudFlareProtectedException(url, e)
        }
    }

    private fun parseListItems(doc: Document): List<Content> {
        val scope = doc.selectFirst("#index, #archive, #archives") ?: doc
        val articles = scope.select("article").filter { article ->
            article.attr("itemtype").trim().endsWith("schema.org/BlogPosting")
        }
        val result = ArrayList<Content>(articles.size)
        for (article in articles) {
            if (isAdOrRecommendation(article, scope)) {
                continue
            }
            val item = parseListCard(article) ?: continue
            result.add(item)
        }
        return result
    }

    private fun parseListCard(article: Element): Content? {
        val metaUrl = article.selectFirst("meta[itemprop='url mainEntityOfPage']")?.attr("content").orEmpty()
        val href = article.selectFirst("a[href*='/archives/']")?.attr("href").orEmpty()
        val detailPath = normalizeArchivePath(metaUrl.ifBlank { href }) ?: return null
        val titleElement = article.selectFirst("h2.post-card-title, .post-card-title, h2[itemprop='headline'], h2")
        val title = titleElement?.let { element ->
            val clone = element.clone()
            clone.select(".wrap, .wraps").remove()
            normalizeSpace(clone.text())
        }?.takeIf { it.isNotEmpty() }
            ?: normalizeSpace(article.selectFirst("meta[itemprop='headline']")?.attr("content").orEmpty())
                .takeIf { it.isNotEmpty() }
            ?: return null
        val cover = extractCardCover(article)
        val author = extractAuthor(article)
        return Content(
            id = generateUid(detailPath),
            title = title,
            altTitles = emptySet(),
            url = detailPath,
            publicUrl = detailPath.toAbsoluteUrl(domain),
            rating = RATING_UNKNOWN,
            contentRating = sourceContentRating ?: ContentRating.ADULT,
            coverUrl = cover,
            largeCoverUrl = cover,
            tags = emptySet(),
            state = null,
            authors = setOfNotNull(author),
            description = null,
            chapters = null,
            source = source,
        )
    }

    private fun isAdOrRecommendation(article: Element, scope: Element): Boolean {
        if (article.hasClass("ad-item") || article.hasClass("post-card-ad")) {
            return true
        }
        var parent = article.parent()
        while (parent != null && parent != scope) {
            if (isRecommendationContainer(parent)) {
                return true
            }
            parent = parent.parent()
        }
        return false
    }

    private fun isRecommendationContainer(element: Element): Boolean {
        val id = element.id().lowercase(Locale.ROOT)
        if (id.startsWith("related") || id.startsWith("recommend") || id == "sidebar" || id.startsWith("widget")) {
            return true
        }
        for (rawClass in element.classNames()) {
            val className = rawClass.lowercase(Locale.ROOT)
            if (className.startsWith("related") ||
                className.startsWith("recommend") ||
                className.contains("you-may-like") ||
                className == "sidebar" ||
                className.startsWith("widget") ||
                className == "ad" ||
                className == "ads" ||
                className.startsWith("ad-") ||
                className.startsWith("ad_") ||
                className.startsWith("advert") ||
                className == "sponsored" ||
                className.startsWith("sponsored-") ||
                className.startsWith("sponsored_")
            ) {
                return true
            }
        }
        return false
    }

    private fun extractCardCover(article: Element): String? {
        article.selectFirst("meta[itemprop='image']")?.attr("content")?.let { raw ->
            normalizeHttpUrl(raw)?.let { return it }
        }
        val scripts = article.select("script").joinToString("\n") { it.data() }
        CARD_BANNER_REGEX.find(scripts)?.groupValues?.getOrNull(1)?.let { raw ->
            normalizeHttpUrl(raw)?.let { return it }
        }
        article.selectFirst("img[data-src], img[data-original], img[src]")?.let { img ->
            for (attribute in IMAGE_URL_ATTRIBUTES) {
                normalizeHttpUrl(img.attr(attribute))?.let { return it }
            }
        }
        article.selectFirst(".blog-background[style]")?.attr("style")?.let { style ->
            CARD_STYLE_URL_REGEX.find(style)?.groupValues?.getOrNull(1)?.let { raw ->
                normalizeHttpUrl(raw)?.let { return it }
            }
        }
        return null
    }

    private fun extractDetailCover(doc: Document): String? =
        doc.selectFirst("meta[itemprop='image']")?.attr("content")?.let { normalizeHttpUrl(it) }

    private fun extractDetailDescription(doc: Document): String? =
        doc.selectFirst("meta[name='description']")?.attr("content")?.trim()?.takeIf { it.isNotEmpty() }
            ?: doc.selectFirst("meta[property='og:description']")?.attr("content")?.trim()
                ?.takeIf { it.isNotEmpty() }

    private fun extractAuthor(root: Element): String? =
        normalizeSpace(
            root.selectFirst("[itemprop='author'] meta[itemprop='name']")?.attr("content").orEmpty(),
        ).takeIf { it.isNotEmpty() }
            ?: normalizeSpace(
                root.selectFirst(".post-meta a[href*='/author/']")?.text().orEmpty(),
            ).takeIf { it.isNotEmpty() }

    private fun parseDetailTitle(doc: Document): String? {
        val h1 = doc.selectFirst("h1.post-title, h1[itemprop='headline']")
        if (h1 != null) {
            val clone = h1.clone()
            clone.select(".wrap, .wraps").remove()
            normalizeSpace(clone.text()).takeIf { it.isNotEmpty() }?.let { return it }
        }
        return doc.selectFirst("meta[itemprop='headline']")?.attr("content")?.let { normalizeSpace(it) }
            ?.takeIf { it.isNotEmpty() }
            ?: doc.selectFirst("meta[property='og:title']")?.attr("content")?.let { normalizeSpace(it) }
                ?.takeIf { it.isNotEmpty() }
    }

    private fun parseDetailCategories(doc: Document): LinkedHashSet<ContentTag> {
        val result = linkedSetOf<ContentTag>()
        for (link in doc.select(".post-meta a[href*='/category/']")) {
            parseCategoryLink(link)?.let { result.add(it) }
        }
        if (result.isEmpty()) {
            val fallbackLinks = doc.select(
                "nav a[href*='/category/'], .breadcrumb a[href*='/category/'], " +
                    ".xqbj-breadcrumb a[href*='/category/']",
            )
            for (link in fallbackLinks) {
                parseCategoryLink(link)?.let { result.add(it) }
            }
        }
        return result
    }

    private fun parseDetailTags(
        doc: Document,
        categories: Set<ContentTag>,
        fallback: Set<ContentTag>,
    ): Set<ContentTag> {
        val result = linkedSetOf<ContentTag>()
        result.addAll(categories)
        val tagLinks = doc.select(".tags a[href*='/tag/'], [itemprop='keywords'] a[href*='/tag/']")
        val parsedTags = linkedSetOf<ContentTag>()
        for (link in tagLinks) {
            parseTagLink(link)?.let { parsedTags.add(it) }
        }
        if (parsedTags.isEmpty()) {
            for (player in doc.select(".dplayer[data-video_tag_name]")) {
                val names = player.attr("data-video_tag_name")
                for (rawName in names.split(',')) {
                    val name = normalizeSpace(rawName)
                    if (name.isNotEmpty()) {
                        parsedTags.add(ContentTag(name, "$TAG_PREFIX$name", source))
                    }
                }
            }
        }
        result.addAll(parsedTags)
        return result.ifEmpty { fallback }
    }

    private fun parseChapters(
        doc: Document,
        detailPath: String,
        uploadDate: Long,
    ): List<ContentChapter> {
        val streams = parsePlayers(doc)
        return streams.mapIndexed { index, _ ->
            val number = index + 1
            ContentChapter(
                id = generateUid("$detailPath|video:$number"),
                title = "视频 $number",
                number = number.toFloat(),
                volume = 0,
                url = detailPath,
                scanlator = null,
                uploadDate = uploadDate,
                branch = null,
                source = source,
            )
        }
    }

    private fun parsePlayers(doc: Document): List<String> {
        val players = doc.select(".dplayer[data-config]")
        if (players.isEmpty()) {
            return emptyList()
        }
        val streams = ArrayList<String>(players.size)
        for (player in players) {
            val rawConfig = player.attr("data-config").trim()
            if (rawConfig.isEmpty()) {
                continue
            }
            val config = try {
                JSONObject(rawConfig)
            } catch (_: JSONException) {
                continue
            }
            val stream = extractStreamUrl(config) ?: continue
            streams.add(stream)
        }
        return streams
    }

    private fun extractStreamUrl(config: JSONObject): String? =
        playableUrlFrom(config.optJSONObject("video"))
            ?: playableUrlFrom(config.optJSONObject("video_h265"))

    private fun playableUrlFrom(stream: JSONObject?): String? {
        if (stream == null || stream.isNull("url")) {
            return null
        }
        val raw = stream.optString("url").trim()
        if (raw.isEmpty()) {
            return null
        }
        val candidate = if (raw.startsWith("//")) "https:$raw" else raw
        val declaredType = if (stream.isNull("type")) "" else stream.optString("type").trim().lowercase(Locale.ROOT)
        return candidate.takeIf { isPlayableVideoUrl(it, declaredType) }
    }

    private fun isPlayableVideoUrl(raw: String, declaredType: String?): Boolean {
        val parsed = raw.toHttpUrlOrNull() ?: return false
        if (parsed.scheme != "http" && parsed.scheme != "https") {
            return false
        }
        if (parsed.host.isBlank()) {
            return false
        }
        val path = parsed.encodedPath.lowercase(Locale.ROOT)
        if (VIDEO_EXTENSION_REGEX.containsMatchIn(path)) {
            return true
        }
        if (ANY_FILE_EXTENSION_REGEX.containsMatchIn(path)) {
            return false
        }
        return !declaredType.isNullOrBlank() && declaredType in PLAYABLE_VIDEO_TYPES
    }

    private fun resolveChapterNumber(chapter: ContentChapter): Int {
        val fragment = chapter.url.substringAfter('#', "")
        CHAPTER_FRAGMENT_REGEX.find(fragment)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { value ->
            if (value > 0) {
                return value
            }
        }
        val number = chapter.number
        if (number.isFinite() && number >= 1f && number <= Int.MAX_VALUE &&
            number == number.toInt().toFloat()
        ) {
            return number.toInt()
        }
        val fromTitle = CHAPTER_TITLE_REGEX.find(chapter.title.orEmpty())
            ?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (fromTitle != null && fromTitle > 0) {
            return fromTitle
        }
        throw ParseException(
            "每日大赛: 无法识别章节序号（${chapter.title.orEmpty()}）",
            chapter.url,
        )
    }

    private fun streamHeaders(referer: String): Map<String, String> = mapOf(
        "User-Agent" to config[userAgentKey],
        "Referer" to referer,
    )

    private fun parseCategories(doc: Document): List<ContentTag> {
        val result = linkedMapOf<String, ContentTag>()
        for (link in doc.select("a[href*='/category/']")) {
            val tag = parseCategoryLink(link) ?: continue
            result.addIfAbsent(tag)
        }
        return result.values.toList()
    }

    private fun parseCategoryLink(link: Element): ContentTag? {
        val url = hrefToHttpUrl(link.attr("href")) ?: return null
        if (!url.encodedPath.endsWith("/")) {
            return null
        }
        val segments = url.pathSegments.dropLastWhile { it.isEmpty() }
        if (segments.size != 2 || segments[0] != "category") {
            return null
        }
        val slug = segments[1].trim()
        if (!isUsablePathValue(slug)) {
            return null
        }
        val title = normalizeSpace(link.text()).ifEmpty { slug }
        return ContentTag(title, "$CATEGORY_PREFIX$slug", source)
    }

    private fun parseTagLink(link: Element): ContentTag? {
        val url = hrefToHttpUrl(link.attr("href")) ?: return null
        if (!url.encodedPath.endsWith("/")) {
            return null
        }
        val segments = url.pathSegments.dropLastWhile { it.isEmpty() }
        if (segments.size != 2 || segments[0] != "tag") {
            return null
        }
        val tag = segments[1].trim()
        if (!isUsablePathValue(tag)) {
            return null
        }
        val title = normalizeSpace(link.text()).ifEmpty { tag }
        return ContentTag(title, "$TAG_PREFIX$tag", source)
    }

    private fun parsePublishedAt(doc: Document): Long {
        val raw = doc.selectFirst("meta[property='article:published_time']")?.attr("content")
            ?: doc.selectFirst("meta[itemprop='datePublished']")?.attr("content")
            ?: doc.selectFirst(".post-meta time[datetime]")?.attr("datetime")
            ?: doc.selectFirst("time[datetime]")?.attr("datetime")
        if (!raw.isNullOrBlank()) {
            return parseTimestamp(raw)
        }
        val text = doc.selectFirst(".post-meta time")?.text()
            ?: doc.selectFirst("time")?.text().orEmpty()
        return parseChineseDate(text)
    }

    private fun parseTimestamp(raw: String): Long = try {
        OffsetDateTime.parse(raw.trim()).toInstant().toEpochMilli()
    } catch (_: DateTimeParseException) {
        0L
    }

    private fun parseChineseDate(raw: String): Long {
        val match = CHINESE_DATE_REGEX.find(raw) ?: return 0L
        return try {
            LocalDate.of(
                match.groupValues[1].toInt(),
                match.groupValues[2].toInt(),
                match.groupValues[3].toInt(),
            ).atStartOfDay(ZoneOffset.ofHours(8)).toInstant().toEpochMilli()
        } catch (_: DateTimeException) {
            0L
        } catch (_: NumberFormatException) {
            0L
        }
    }

    private fun normalizeArchivePath(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            return null
        }
        val path = when {
            trimmed.startsWith("//") -> "https:$trimmed".toHttpUrlOrNull()?.encodedPath ?: return null
            trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true) -> {
                trimmed.toHttpUrlOrNull()?.encodedPath ?: return null
            }
            trimmed.startsWith("/") -> trimmed.substringBefore('#').substringBefore('?')
            else -> "/${trimmed.substringBefore('#').substringBefore('?')}"
        }
        val match = ARCHIVE_PATH_REGEX.matchEntire(path) ?: return null
        return "/archives/${match.groupValues[1]}/"
    }

    private fun normalizeHttpUrl(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            return null
        }
        if (SCHEME_PREFIX_REGEX.containsMatchIn(trimmed) &&
            !trimmed.startsWith("http://", ignoreCase = true) &&
            !trimmed.startsWith("https://", ignoreCase = true)
        ) {
            return null
        }
        val absolute = when {
            trimmed.startsWith("//") -> "https:$trimmed"
            else -> trimmed.toAbsoluteUrl(domain)
        }
        val parsed = absolute.toHttpUrlOrNull() ?: return null
        if (parsed.scheme != "http" && parsed.scheme != "https") {
            return null
        }
        return absolute
    }

    private fun hrefToHttpUrl(href: String): HttpUrl? {
        val trimmed = href.trim()
        if (trimmed.isEmpty()) {
            return null
        }
        val absolute = when {
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("/") -> "https://$domain$trimmed"
            else -> trimmed
        }
        return absolute.toHttpUrlOrNull()
    }

    private fun isNotFoundDocument(doc: Document): Boolean {
        if (doc.selectFirst(".error404, .error-404, #error404") != null) {
            return true
        }
        return NOT_FOUND_TITLE_REGEX.containsMatchIn(doc.title())
    }

    private fun hasListMarkup(doc: Document): Boolean =
        doc.selectFirst("#index, #archive, #archives, #archives-tags") != null ||
            doc.selectFirst(".post-card, article[itemtype='http://schema.org/BlogPosting']") != null ||
            doc.title().contains("搜索")

    private fun normalizeSpace(value: String): String = WHITESPACE_REGEX.replace(value, " ").trim()

    private fun isUsablePathValue(value: String): Boolean =
        value.isNotEmpty() && value != "." && value != ".." && value.all { !it.isISOControl() }

    private fun pageSuffix(page: Int): String = if (page <= 1) "" else "$page/"

    private fun encodePathSegment(value: String): String =
        URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20")

    private fun MutableMap<String, ContentTag>.addIfAbsent(tag: ContentTag) {
        if (!containsKey(tag.key)) {
            put(tag.key, tag)
        }
    }

    private data class CachedFilterOptions(
        val domain: String,
        val options: ContentListFilterOptions,
        val loadedAt: Long,
    )

    private companion object {
        const val CATEGORY_PREFIX = "category:"
        const val TAG_PREFIX = "tag:"
        const val MAX_CATEGORY_COUNT = 20
        const val MAX_TAG_COUNT = 100
        const val FILTER_OPTIONS_TTL_MS = 10 * 60 * 1000L

        val CHALLENGE_COOKIE_REGEX = Regex("""document\.cookie\s*=\s*["']mdv=""")
        val WHITESPACE_REGEX = Regex("""\s+""")
        val ARCHIVE_PATH_REGEX = Regex("""^/archives/(\d+)/?$""")
        val CARD_BANNER_REGEX = Regex("""loadBannerDirect\s*\(\s*['"]([^'"]+)['"]""")
        val CARD_STYLE_URL_REGEX = Regex("""url\(\s*['"]?([^'")]+)['"]?\s*\)""")
        val VIDEO_EXTENSION_REGEX = Regex("""\.(?:m3u8|mp4|flv|webm|m4v|mov)$""")
        val ANY_FILE_EXTENSION_REGEX = Regex("""\.[a-z0-9]{1,8}$""")
        val CHAPTER_FRAGMENT_REGEX = Regex("""video[-:](\d+)""")
        val CHAPTER_TITLE_REGEX = Regex("""视频\s*(\d+)""")
        val CHINESE_DATE_REGEX = Regex("""(\d{4})\s*年\s*(\d{1,2})\s*月\s*(\d{1,2})\s*日""")
        val SCHEME_PREFIX_REGEX = Regex("""^[a-zA-Z][a-zA-Z0-9+.-]*:""")
        val NOT_FOUND_TITLE_REGEX = Regex("""(?i)(^\s*404\b|\b404\s*not\s*found\b|页面不存在|内容不存在)""")
        val IMAGE_URL_ATTRIBUTES = listOf("data-src", "data-original", "src")
        val PLAYABLE_VIDEO_TYPES = setOf("hls", "mp4", "dash", "flv", "webm", "m3u8")

        val FALLBACK_CATEGORIES = listOf(
            "mrds" to "每日大赛",
            "ztds" to "主题大赛",
            "rstt" to "热搜吃瓜",
            "xazd" to "校园学生",
            "blyp" to "必撸大赛",
            "fctg" to "反差泄密",
            "mhds" to "网红黑料",
            "lqdp" to "猎奇重口",
            "jdsj" to "AV看片",
            "mxwh" to "明星大赛",
            "smdh" to "动漫之家",
            "dypd" to "影视国漫",
            "mtds" to "cos写真",
            "ysds" to "声控ASMR",
            "czds" to "寸止挑战",
            "hjds" to "混剪PMV",
            "tgds" to "原创投稿",
            "omjp" to "欧美精品",
            "qwcs" to "全网参赛",
            "aijc" to "AI剧场",
        )
    }
}
