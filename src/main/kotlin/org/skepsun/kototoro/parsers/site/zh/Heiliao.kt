package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Response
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
import org.skepsun.kototoro.parsers.util.json.getStringOrNull
import org.skepsun.kototoro.parsers.util.json.getIntOrDefault
import org.skepsun.kototoro.parsers.util.json.getLongOrDefault
import org.skepsun.kototoro.parsers.util.json.toJSONObjectOrNull
import org.skepsun.kototoro.parsers.util.parseHtml
import org.skepsun.kototoro.parsers.util.parseJson
import org.skepsun.kototoro.parsers.util.toAbsoluteUrl
import org.skepsun.kototoro.parsers.util.urlEncoded
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeParseException
import java.util.EnumSet
import java.util.LinkedHashSet
import java.util.Locale

/**
 * 黑料网（heiliao.com）视频解析器。
 *
 * 最后验证: 2026-12-17。
 *
 * 站点协议:
 * - 列表页为服务端渲染，首页 `/`、分类 `/{slug}/`，翻页为 `/page/{n}/` 与 `/{slug}/page/{n}/`。
 *   卡片来自 `.video-list .video-item`，置顶卡片只有图片 `alt` 没有 `h3.title`，隐藏广告模板里的
 *   `.video-item` 没有 `/archives/{id}/` 链接，需要按归档路径过滤并去重。
 * - 标签页为 `/tag/{名称或数字 id}/`，翻页为 `/tag/{名称或数字 id}/{n}/`；数字 id 让站点 301
 *   到名称路径，OkHttp 会自动跟随。标签页每页 20 条，列表页每页最多 30 条，搜索接口每页 10 条。
 * - 越界页码返回 HTTP 404；列表/标签翻页的 404 视为空页，首页 404 仍向上抛出
 *   [NotFoundException]。网络错误、协程取消与鉴权错误都不吞掉。
 * - 搜索为 POST `/index/search_article`，表单字段 `word`、`page`、`oauth_type=web`，需要
 *   `X-Requested-With: XMLHttpRequest` 与 `Referer: https://$domain/search/`。返回
 *   `data.list` 才是真实命中；无结果时接口会返回 `recommend_list` 推荐干扰项，必须完全忽略。
 *   页码超过可翻页范围时接口会把 `cur_page` 截断到最后一页，`cur_page != 请求页码` 时返回空列表。
 * - 详情页 `h1.detail-title`、`meta[name=description]`、`div.article-tags a[href^=/tag/]`；
 *   每个 `div.dplayer` 是一个视频分段，`config` 属性的 JSON 中 `video.url` 为主线路，缺失时取
 *   `video.urls[0].url`。`urls` 是同一分段的清晰度/镜像线路，不能拆成多个章节。
 * - 播放页在 [getPages] 重新请求详情页以刷新带时效签名的播放地址，返回带 `Referer` 与
 *   `User-Agent` 的 [ContentPage]；解析器本身不下载 m3u8/mp4。
 * - 封面 CDN 返回 AES-128-CBC 密文，复用同包的 [HuangguoImageDecoder] 在响应链上按图片后缀解密。
 *
 * 排序:
 * - 实测 `?sort=hot`、`?order=hot`、`?orderBy=views`、`?sort=comments`、`?sort=new` 均被站点忽略，
 *   列表只有固定的「置顶 + 最新更新」顺序，没有服务端排序参数。因此只声明最接近的
 *   [SortOrder.UPDATED] 并显式作为默认排序；日榜/周榜/月榜是独立栏目，作为分类筛选项暴露，不伪造排序。
 *
 * 筛选:
 * - 分类取自首页 `a.category-nav__link`，标签取自 `/tags/` 标签云第一页（最多 300 个）。筛选项按
 *   `domain` 缓存 10 分钟，且分类与标签合计最多保留 120 项，避免移动端筛选栏卡顿。`/youliao/`
 *   是不可翻页的活动聚合页，没有 `.video-list`，不作为可筛选列表暴露。单标签过滤由站点路径决定，
 *   多标签/排除/年份/作者/原始语言均不支持。
 *
 * 搜索:
 * - 搜索 API 只接受关键词与页码，不接受分类、标签、排序等筛选组合，因此
 *   `isSearchWithFiltersSupported = false`；有关键词时优先走搜索并忽略其他筛选字段。
 *
 * 登录:
 * - 列表、搜索、详情、播放与标签页全部匿名可见；站点账号只影响收藏、历史、评论等个人功能，
 *   不影响公开内容可访问性，因此不实现 `ContentParserAuthProvider`，也不绕过权限或验证码。
 *
 * 域名与 UA:
 * - 实测只有 `heiliao.com` 可用；`heiliao88.com`、`www.heiliao.com` 是不同站点或跳转站，
 *   未作为预设域名。所有请求都使用配置的 [domain]，默认桌面 Chrome UA 并在 [onCreateConfig] 注册。
 */
@ContentSourceParser("HEILIAO", "黑料网", "zh", type = ContentType.HENTAI_VIDEO)
internal class Heiliao(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.HEILIAO, pageSize = PAGE_SIZE, searchPageSize = SEARCH_PAGE_SIZE) {

    override val configKeyDomain = ConfigKey.Domain("heiliao.com")

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(SortOrder.UPDATED)

    override val defaultSortOrder: SortOrder = SortOrder.UPDATED

    override val filterCapabilities: ContentListFilterCapabilities = ContentListFilterCapabilities(
        isSearchSupported = true,
        isSearchWithFiltersSupported = false,
        isMultipleTagsSupported = false,
        isTagsExclusionSupported = false,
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

    override fun getRequestHeaders(): Headers = Headers.Builder()
        .add("User-Agent", config[userAgentKey])
        .add("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        .add("Accept-Language", "zh-CN,zh;q=0.9")
        .build()

    /**
     * 封面/搜索缩略图与视频共用一个图片 CDN；[HuangguoImageDecoder] 只按图片扩展名判定并先探测
     * 图片魔数，m3u8/mp4 不会被误处理，解密失败时原样透传。
     */
    override fun intercept(chain: Interceptor.Chain): Response {
        return HuangguoImageDecoder.decodeResponse(chain.proceed(chain.request()))
    }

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
            val now = System.currentTimeMillis()
            if (lockedCache != null && lockedCache.domain == currentDomain &&
                now - lockedCache.loadedAt <= FILTER_OPTIONS_TTL_MS
            ) {
                return@withLock lockedCache.options
            }
            val options = loadFilterOptions()
            filterOptionsCache = CachedFilterOptions(
                domain = currentDomain,
                options = options,
                loadedAt = System.currentTimeMillis(),
            )
            options
        }
    }

    private suspend fun loadFilterOptions(): ContentListFilterOptions {
        val homeUrl = "https://$domain/"
        val tagsUrl = "https://$domain/tags/"
        val homeDoc = webClient.httpGet(homeUrl, getRequestHeaders()).parseHtml()
        val categoryTags = parseCategoryOptions(homeDoc, homeUrl)
        val tagsDoc = webClient.httpGet(tagsUrl, getRequestHeaders()).parseHtml()
        val cloudTags = parseTagOptions(tagsDoc, tagsUrl)
        val (limitedCategories, limitedCloudTags) = limitFilterTags(categoryTags, cloudTags)
        val allTags = LinkedHashSet<ContentTag>().apply {
            addAll(limitedCategories)
            addAll(limitedCloudTags)
        }
        return ContentListFilterOptions(
            availableTags = allTags,
            tagGroups = listOf(
                ContentTagGroup(title = "分类", tags = limitedCategories, isExclusive = true),
                ContentTagGroup(title = "标签", tags = limitedCloudTags, isExclusive = true),
            ),
            availableContentRating = EnumSet.of(ContentRating.ADULT),
            availableContentTypes = EnumSet.of(ContentType.HENTAI_VIDEO),
        )
    }

    private fun limitFilterTags(
        categoryTags: Set<ContentTag>,
        cloudTags: Set<ContentTag>,
    ): Pair<Set<ContentTag>, Set<ContentTag>> {
        val limitedCategories = categoryTags.take(MAX_FILTER_TAG_COUNT)
            .toCollection(LinkedHashSet())
        val remaining = (MAX_FILTER_TAG_COUNT - limitedCategories.size).coerceAtLeast(0)
        val limitedCloudTags = if (remaining > 0) {
            cloudTags.take(remaining).toCollection(LinkedHashSet())
        } else {
            LinkedHashSet()
        }
        return limitedCategories to limitedCloudTags
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        val safePage = page.coerceAtLeast(1)
        val query = filter.query?.trim().orEmpty()
        if (query.isNotEmpty()) {
            return search(query, safePage)
        }
        val target = resolveListTarget(safePage, filter)
        val doc = try {
            webClient.httpGet(target.url, getRequestHeaders()).parseHtml()
        } catch (e: NotFoundException) {
            if (safePage > 1) {
                return emptyList()
            }
            throw e
        }
        return if (target.isTagPage) {
            parseTagList(doc, target.url)
        } else {
            parseVideoList(doc, target.url)
        }
    }

    override suspend fun getDetails(manga: Content): Content {
        val archiveId = archiveIdOf(manga.url) ?: archiveIdOf(manga.publicUrl)
            ?: throw ParseException("黑料网: 无法解析作品 ID", manga.url)
        val archivePath = "/archives/$archiveId/"
        val detailUrl = "https://$domain$archivePath"
        val doc = webClient.httpGet(detailUrl, getRequestHeaders()).parseHtml()
        val title = (doc.selectFirst("h1.detail-title") ?: doc.selectFirst("h1"))
            ?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: manga.title
        val description = extractDescription(doc) ?: manga.description
        val players = parsePlayers(doc, detailUrl)
        val cover = manga.coverUrl?.trim()?.takeIf { it.isNotEmpty() }
            ?: players.firstOrNull()?.previewUrl
            ?: extractBodyCover(doc)
            ?: manga.coverUrl
        val tags = parseDetailTags(doc).ifEmpty { manga.tags }
        val authors = doc.select("a.detail-author").map { it.text().trim() }
            .filter { it.isNotEmpty() }
            .toSet()
            .ifEmpty { manga.authors }
        val uploadDate = parsePublishedAt(doc)
        val chapters = players.mapIndexed { index, _ ->
            val chapterPath = "$archivePath#video-${index + 1}"
            ContentChapter(
                id = generateUid(chapterPath),
                title = "视频 ${index + 1}",
                number = (index + 1).toFloat(),
                volume = 0,
                url = chapterPath,
                scanlator = null,
                uploadDate = uploadDate,
                branch = null,
                source = source,
            )
        }
        return manga.copy(
            title = title,
            publicUrl = archivePath.toAbsoluteUrl(domain),
            contentRating = ContentRating.ADULT,
            coverUrl = cover,
            largeCoverUrl = cover ?: manga.largeCoverUrl,
            description = description,
            tags = tags,
            authors = authors,
            chapters = chapters,
        )
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val archiveId = archiveIdOf(chapter.url)
            ?: throw ParseException("黑料网: 无法解析章节所属作品", chapter.url)
        val videoIndex = parseChapterVideoIndex(chapter.url)
        val archivePath = "/archives/$archiveId/"
        val detailUrl = "https://$domain$archivePath"
        val doc = webClient.httpGet(detailUrl, getRequestHeaders()).parseHtml()
        val players = parsePlayers(doc, detailUrl)
        val player = players.getOrNull(videoIndex - 1)
            ?: throw ParseException(
                "黑料网: 章节视频序号 $videoIndex 超出播放器数量 ${players.size}",
                detailUrl,
            )
        val headers = linkedMapOf(
            "User-Agent" to config[userAgentKey],
            "Referer" to detailUrl,
        )
        return listOf(
            ContentPage(
                id = generateUid("$archivePath#video-$videoIndex"),
                url = player.streamUrl,
                preview = player.previewUrl,
                headers = headers,
                source = source,
            ),
        )
    }

    internal fun buildListUrl(page: Int, filter: ContentListFilter): String {
        return resolveListTarget(page.coerceAtLeast(1), filter).url
    }

    private suspend fun search(query: String, page: Int): List<Content> {
        val url = "https://$domain/index/search_article"
        val form = mapOf(
            "word" to query.trim().urlEncoded(),
            "page" to page.toString(),
            "oauth_type" to "web",
        )
        val headers = getRequestHeaders().newBuilder()
            .set("Accept", "application/json, text/javascript, */*; q=0.01")
            .set("X-Requested-With", "XMLHttpRequest")
            .set("Referer", "https://$domain/search/")
            .build()
        val response = webClient.httpPost(url.toHttpUrl(), form, headers)
        val json = try {
            response.parseJson()
        } catch (e: JSONException) {
            throw ParseException("黑料网: 搜索接口返回非法 JSON", url, e)
        }
        return parseSearchResponse(json, url, page)
    }

    private fun parseSearchResponse(json: JSONObject, requestUrl: String, requestedPage: Int): List<Content> {
        val code = json.getIntOrDefault("code", -1)
        if (code != 0) {
            val message = json.getStringOrNull("msg") ?: json.getStringOrNull("message") ?: "未知错误"
            throw ParseException("黑料网: 搜索接口返回错误 ($message)", requestUrl)
        }
        val data = json.optJSONObject("data")
            ?: throw ParseException("黑料网: 搜索响应缺少 data 字段", requestUrl)
        val currentPage = data.getIntOrDefault("cur_page", 0)
        val totalPage = data.getIntOrDefault("total_page", -1)
        if (requestedPage > 1) {
            val clampedPage = currentPage > 0 && currentPage != requestedPage
            val beyondTotal = totalPage >= 0 && requestedPage > totalPage
            if (clampedPage || beyondTotal) {
                return emptyList()
            }
        }
        val list = data.optJSONArray("list")
            ?: throw ParseException("黑料网: 搜索响应缺少 list 字段", requestUrl)
        val result = ArrayList<Content>(list.length())
        val seen = HashSet<Long>()
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            val content = parseSearchItem(item) ?: continue
            if (seen.add(content.id)) {
                result.add(content)
            }
        }
        return result
    }

    private fun parseSearchItem(item: JSONObject): Content? {
        val id = item.getLongOrDefault("id", 0L)
        if (id <= 0L) {
            return null
        }
        val title = item.getStringOrNull("title")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val archivePath = "/archives/$id/"
        val cover = normalizeImageUrl(item.getStringOrNull("thumb") ?: item.getStringOrNull("cover"))
        return Content(
            id = generateUid(archivePath),
            title = title,
            altTitles = emptySet(),
            url = archivePath,
            publicUrl = archivePath.toAbsoluteUrl(domain),
            rating = RATING_UNKNOWN,
            contentRating = ContentRating.ADULT,
            coverUrl = cover,
            tags = emptySet(),
            state = null,
            authors = emptySet(),
            source = source,
        )
    }

    private fun resolveListTarget(page: Int, filter: ContentListFilter): ListTarget {
        var categorySlug: String? = null
        var tagValue: String? = null
        for (tag in filter.tags) {
            val key = tag.key
            when {
                key.startsWith(CATEGORY_TAG_PREFIX) -> {
                    val slug = key.removePrefix(CATEGORY_TAG_PREFIX)
                        .trim()
                        .trim('/')
                        .lowercase(Locale.ROOT)
                    if (slug in EXCLUDED_CATEGORY_SLUGS) {
                        throw ParseException(
                            "黑料网: 分类筛选 key「$key」指向已排除的 /$slug/ 栏目",
                            "https://$domain/",
                        )
                    }
                    if (slug.isEmpty() || !CATEGORY_SLUG_REGEX.matches(slug)) {
                        throw ParseException(
                            "黑料网: 无效的分类筛选 key「$key」",
                            "https://$domain/",
                        )
                    }
                    if (categorySlug == null) {
                        categorySlug = slug
                    }
                }
                key.startsWith(TAG_PREFIX) -> {
                    val value = key.removePrefix(TAG_PREFIX).trim()
                    if (value.isEmpty()) {
                        throw ParseException(
                            "黑料网: 无效的标签筛选 key「$key」",
                            "https://$domain/",
                        )
                    }
                    if (tagValue == null) {
                        tagValue = value
                    }
                }
                else -> throw ParseException(
                    "黑料网: 无法识别的筛选标签 key「$key」，仅支持 category: 与 tag: 前缀",
                    "https://$domain/",
                )
            }
        }
        categorySlug?.let { slug ->
            val url = if (slug == HOME_SLUG) {
                homeUrl(page)
            } else if (page > 1) {
                "https://$domain/$slug/page/$page/"
            } else {
                "https://$domain/$slug/"
            }
            return ListTarget(url, isTagPage = false)
        }
        tagValue?.let { value ->
            return ListTarget(buildTagUrl(value, page), isTagPage = true)
        }
        return ListTarget(homeUrl(page), isTagPage = false)
    }

    private fun homeUrl(page: Int): String {
        return if (page > 1) {
            "https://$domain/page/$page/"
        } else {
            "https://$domain/"
        }
    }

    private fun buildTagUrl(value: String, page: Int): String {
        val builder = "https://$domain/".toHttpUrl().newBuilder()
        builder.addPathSegment("tag")
        builder.addPathSegment(value)
        if (page > 1) {
            builder.addPathSegment(page.toString())
        }
        builder.addPathSegment("")
        return builder.build().toString()
    }

    private fun parseVideoList(doc: Document, requestUrl: String): List<Content> {
        val container = doc.selectFirst("#home-main-content .video-list")
            ?: doc.selectFirst(".video-list")
            ?: throw ParseException("黑料网: 列表页未找到 .video-list 内容容器", requestUrl)
        val result = ArrayList<Content>()
        val seen = HashSet<Long>()
        for (card in container.select(".video-item")) {
            if (isHidden(card)) {
                continue
            }
            val anchor = card.select("a[href]").firstOrNull {
                archivePathOf(it.attr("href")) != null
            } ?: continue
            val content = parseCard(card, anchor) ?: continue
            if (seen.add(content.id)) {
                result.add(content)
            }
        }
        return result
    }

    private fun parseTagList(doc: Document, requestUrl: String): List<Content> {
        val container = doc.selectFirst(".tag-main-list")
            ?: throw ParseException("黑料网: 标签页未找到 .tag-main-list 内容容器", requestUrl)
        val result = ArrayList<Content>()
        val seen = HashSet<Long>()
        for (anchor in container.select("a[href]")) {
            if (isHidden(anchor)) {
                continue
            }
            val content = parseCard(anchor, anchor) ?: continue
            if (seen.add(content.id)) {
                result.add(content)
            }
        }
        return result
    }

    private fun parseCard(card: Element, anchor: Element): Content? {
        val archivePath = archivePathOf(anchor.attr("href")) ?: return null
        val title = extractTitle(anchor) ?: extractTitle(card) ?: return null
        val cover = extractCover(anchor) ?: extractCover(card)
        return Content(
            id = generateUid(archivePath),
            title = title,
            altTitles = emptySet(),
            url = archivePath,
            publicUrl = archivePath.toAbsoluteUrl(domain),
            rating = RATING_UNKNOWN,
            contentRating = ContentRating.ADULT,
            coverUrl = cover,
            tags = emptySet(),
            state = null,
            authors = emptySet(),
            source = source,
        )
    }

    private fun extractTitle(element: Element): String? {
        for (selector in TITLE_SELECTORS) {
            val title = element.selectFirst(selector)?.text()?.trim().orEmpty()
            if (title.isNotEmpty()) {
                return title
            }
        }
        return element.selectFirst("img[alt]")?.attr("alt")?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun extractCover(element: Element): String? {
        return extractImageUrl(element.selectFirst("img"))
    }

    private fun extractImageUrl(image: Element?): String? {
        if (image == null) {
            return null
        }
        for (attribute in IMAGE_URL_ATTRIBUTES) {
            val value = image.attr(attribute).trim()
            if (value.isEmpty() || value.startsWith("data:", ignoreCase = true)) {
                continue
            }
            normalizeImageUrl(value)?.let { return it }
        }
        return null
    }

    private fun normalizeImageUrl(raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty() || value.startsWith("data:", ignoreCase = true)) {
            return null
        }
        val absolute = value.toAbsoluteUrl(domain)
        return absolute.takeIf { it.isHttpUrl() }
    }

    private fun normalizeStreamUrl(raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) {
            return null
        }
        val absolute = value.toAbsoluteUrl(domain)
        return absolute.takeIf { it.isHttpUrl() }
    }

    private fun String.isHttpUrl(): Boolean {
        return startsWith("https://", ignoreCase = true) || startsWith("http://", ignoreCase = true)
    }

    private fun isHidden(element: Element): Boolean {
        if (element.hasAttr("hidden") || hasDisplayNone(element)) {
            return true
        }
        return element.parents().any { parent ->
            parent.hasAttr("hidden") || hasDisplayNone(parent)
        }
    }

    private fun hasDisplayNone(element: Element): Boolean {
        return element.attr("style").replace(" ", "").contains("display:none", ignoreCase = true)
    }

    private fun parseCategoryOptions(doc: Document, homeUrl: String): Set<ContentTag> {
        val result = LinkedHashSet<ContentTag>()
        val seenKeys = HashSet<String>()
        for (anchor in doc.select("a.category-nav__link[href]")) {
            val rawPath = pathOf(anchor.attr("href")) ?: continue
            val path = if (rawPath.endsWith('/')) rawPath else "$rawPath/"
            if (!CATEGORY_PATH_REGEX.matches(path) || path in EXCLUDED_CATEGORY_PATHS) {
                continue
            }
            val slug = if (path == "/") HOME_SLUG else path.trim('/').lowercase(Locale.ROOT)
            val key = CATEGORY_TAG_PREFIX + slug
            if (!seenKeys.add(key)) {
                continue
            }
            val title = anchor.selectFirst(".category-nav__label")?.text()?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: anchor.text().trim().takeIf { it.isNotEmpty() }
                ?: slug
            result.add(ContentTag(title, key, source))
        }
        if (result.isEmpty()) {
            throw ParseException("黑料网: 首页未找到分类导航", homeUrl)
        }
        return result
    }

    private fun parseTagOptions(doc: Document, tagsUrl: String): Set<ContentTag> {
        val container = doc.selectFirst(".tags-cloud-list")
            ?: throw ParseException("黑料网: 标签云页面未找到 .tags-cloud-list 容器", tagsUrl)
        val result = LinkedHashSet<ContentTag>()
        val seenKeys = HashSet<String>()
        for (anchor in container.select("a[href]")) {
            val segment = tagSegmentOfHref(anchor.attr("href")) ?: continue
            val key = TAG_PREFIX + segment
            if (!seenKeys.add(key)) {
                continue
            }
            val title = anchor.text().trim().takeIf { it.isNotEmpty() }
                ?: anchor.attr("title").trim().takeIf { it.isNotEmpty() }
                ?: segment
            result.add(ContentTag(title, key, source))
        }
        return result
    }

    private fun parseDetailTags(doc: Document): Set<ContentTag> {
        val result = LinkedHashSet<ContentTag>()
        val seenKeys = HashSet<String>()
        for (anchor in doc.select(".article-tags a[href]")) {
            val segment = tagSegmentOfHref(anchor.attr("href")) ?: continue
            val title = anchor.text().trim().takeIf { it.isNotEmpty() } ?: continue
            val key = TAG_PREFIX + segment
            if (seenKeys.add(key)) {
                result.add(ContentTag(title, key, source))
            }
        }
        return result
    }

    private fun extractDescription(doc: Document): String? {
        doc.selectFirst("meta[name=description]")?.attr("content")?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { return it }
        val body = doc.selectFirst(".editormd-preview")
            ?: doc.selectFirst(".article-content")
            ?: doc.selectFirst(".detail-content")
            ?: return null
        val copy = body.clone()
        copy.select("blockquote, .dplayer, script, style, .player, .play-tools").remove()
        return copy.select("p").map { it.text().trim() }
            .firstOrNull { it.isNotEmpty() && !it.contains("播放器加载中") }
    }

    private fun extractBodyCover(doc: Document): String? {
        val body = doc.selectFirst(".editormd-preview")
            ?: doc.selectFirst(".article-content")
            ?: doc.selectFirst(".detail-content")
            ?: return null
        for (image in body.select("img")) {
            extractImageUrl(image)?.let { return it }
        }
        return null
    }

    private fun parsePlayers(doc: Document, detailUrl: String): List<PlayerData> {
        val elements = doc.select(".dplayer")
        if (elements.isEmpty()) {
            throw ParseException("黑料网: 详情页未找到视频播放器", detailUrl)
        }
        return elements.mapIndexed { index, element ->
            val rawConfig = element.attr("config").trim().ifEmpty { element.attr("data-config").trim() }
            if (rawConfig.isEmpty()) {
                throw ParseException("黑料网: 详情页第 ${index + 1} 个播放器缺少 config 配置", detailUrl)
            }
            val config = rawConfig.toJSONObjectOrNull()
                ?: throw ParseException("黑料网: 详情页第 ${index + 1} 个播放器的 config 不是合法 JSON", detailUrl)
            val video = config.optJSONObject("video")
                ?: throw ParseException("黑料网: 详情页第 ${index + 1} 个播放器缺少 video 配置", detailUrl)
            val streamUrl = extractStreamUrl(video)
                ?: throw ParseException("黑料网: 详情页第 ${index + 1} 个播放器缺少播放地址", detailUrl)
            PlayerData(
                streamUrl = streamUrl,
                previewUrl = normalizeImageUrl(video.getStringOrNull("pic")),
            )
        }
    }

    private fun extractStreamUrl(video: JSONObject): String? {
        normalizeStreamUrl(video.getStringOrNull("url"))?.let { return it }
        val urls = video.optJSONArray("urls") ?: return null
        for (i in 0 until urls.length()) {
            val item = urls.optJSONObject(i) ?: continue
            normalizeStreamUrl(item.getStringOrNull("url"))?.let { return it }
        }
        return null
    }

    private fun parseChapterVideoIndex(url: String): Int {
        val fragment = url.substringAfter('#', "").trim()
        if (fragment.isEmpty()) {
            return 1
        }
        val match = VIDEO_FRAGMENT_REGEX.matchEntire(fragment)
            ?: throw ParseException("黑料网: 章节地址缺少有效的视频序号", url)
        return match.groupValues[1].toIntOrNull()?.takeIf { it >= 1 }
            ?: throw ParseException("黑料网: 章节视频序号无效", url)
    }

    private fun parsePublishedAt(doc: Document): Long {
        val candidates = sequenceOf(
            doc.selectFirst("meta[property=article:published_time]")?.attr("content"),
            doc.selectFirst("time[datetime]")?.attr("datetime"),
        ).mapNotNull { it?.trim()?.takeIf { value -> value.isNotEmpty() } }
        for (raw in candidates) {
            try {
                return OffsetDateTime.parse(raw).toInstant().toEpochMilli()
            } catch (_: DateTimeParseException) {
                // 尝试纯日期格式
            }
            try {
                return LocalDate.parse(raw.take(10))
                    .atStartOfDay(ZoneId.of("Asia/Shanghai"))
                    .toInstant()
                    .toEpochMilli()
            } catch (_: DateTimeParseException) {
                // 日期是可选元数据，无法解析时继续尝试下一个字段
            }
        }
        return 0L
    }

    private fun archivePathOf(url: String): String? {
        val path = pathOf(url) ?: return null
        val match = ARCHIVE_PATH_REGEX.matchEntire(path) ?: return null
        return "/archives/${match.groupValues[1]}/"
    }

    private fun archiveIdOf(url: String): String? {
        return archivePathOf(url)?.let { ARCHIVE_ID_REGEX.matchEntire(it)?.groupValues?.get(1) }
    }

    private fun pathOf(rawUrl: String): String? {
        val value = rawUrl.trim()
        if (value.isEmpty()) {
            return null
        }
        if (value.startsWith("http://", ignoreCase = true) ||
            value.startsWith("https://", ignoreCase = true) ||
            value.startsWith("//")
        ) {
            val absolute = if (value.startsWith("//")) "https:$value" else value
            return absolute.toHttpUrlOrNull()?.encodedPath
        }
        return value.substringBefore('#').substringBefore('?')
    }

    private fun tagSegmentOfHref(href: String): String? {
        val value = href.trim()
        if (value.isEmpty()) {
            return null
        }
        val absolute = when {
            value.startsWith("http://", ignoreCase = true) ||
                value.startsWith("https://", ignoreCase = true) -> value
            value.startsWith("//") -> "https:$value"
            else -> value.toAbsoluteUrl(domain)
        }
        val url = absolute.toHttpUrlOrNull() ?: return null
        val segments = url.pathSegments
        if (segments.size < 2 || segments[0] != "tag") {
            return null
        }
        return segments[1].trim().takeIf { it.isNotEmpty() }
    }

    private data class ListTarget(
        val url: String,
        val isTagPage: Boolean,
    )

    private data class PlayerData(
        val streamUrl: String,
        val previewUrl: String?,
    )

    private data class CachedFilterOptions(
        val domain: String,
        val options: ContentListFilterOptions,
        val loadedAt: Long,
    )

    private companion object {
        const val PAGE_SIZE = 30
        const val SEARCH_PAGE_SIZE = 10
        const val MAX_FILTER_TAG_COUNT = 120
        const val FILTER_OPTIONS_TTL_MS = 10 * 60 * 1000L
        const val HOME_SLUG = "home"
        const val CATEGORY_TAG_PREFIX = "category:"
        const val TAG_PREFIX = "tag:"

        val TITLE_SELECTORS = arrayOf(
            "h3.title",
            ".result-title",
            "h2.title",
            "h3",
            "h2",
            ".title",
        )

        val IMAGE_URL_ATTRIBUTES = arrayOf(
            "z-image-loader-url",
            "z-bg-loader-url",
            "x-bg-loader-url",
            "data-src",
            "data-original",
            "src",
        )

        val ARCHIVE_PATH_REGEX = Regex("""^/archives/(\d+)(?:\.html)?/?$""")
        val ARCHIVE_ID_REGEX = Regex("""^/archives/(\d+)/$""")
        val CATEGORY_SLUG_REGEX = Regex("""^[a-z0-9][a-z0-9_-]*$""")
        val CATEGORY_PATH_REGEX = Regex("""^/(?:[a-z0-9_-]+/)?$""")
        val VIDEO_FRAGMENT_REGEX = Regex("""^video-(\d+)$""")

        val EXCLUDED_CATEGORY_PATHS = setOf("/youliao/", "/tags/")
        val EXCLUDED_CATEGORY_SLUGS = setOf("youliao", "tags")
    }
}
