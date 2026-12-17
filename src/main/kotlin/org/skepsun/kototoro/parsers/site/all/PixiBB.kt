package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.jsoup.HttpStatusException
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentSourceParser
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.core.PagedContentParser
import org.skepsun.kototoro.parsers.exception.AuthRequiredException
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
import org.skepsun.kototoro.parsers.model.ContentSource
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentTagGroup
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.model.YEAR_UNKNOWN
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.attrOrNull
import org.skepsun.kototoro.parsers.util.await
import org.skepsun.kototoro.parsers.util.generateUid
import org.skepsun.kototoro.parsers.util.json.getStringOrNull
import org.skepsun.kototoro.parsers.util.parseRaw
import org.skepsun.kototoro.parsers.util.toAbsoluteUrl
import org.skepsun.kototoro.parsers.util.urlDecode
import java.util.EnumSet
import java.util.Locale

/**
 * PixiBB（pixibb.com）—— 成人向 Cosplay / 写真图集站，后端为 WordPress。
 *
 * 站点能力（2026-12 实测）：
 * - 域名与 UA：`pixibb.com` 会 301 到 `www.pixibb.com`，`www` / `sexy` / `cosplay` / `hub`
 *   四个入口共享同一套 WordPress 数据；`post.link` 会给出 `cosplay` 或 `sexy` 子域的真实详情地址，
 *   详情 HTML 也可能最终跳到 `cosplay` 子域。预设这些入口，默认 `pixibb.com`，所有请求只用配置的
 *   `domain`。`publicUrl` 按 `post.link` 的 path/query 重写到当前 `domain`，自定义镜像域名也能正确
 *   构造公开链接；封面和图集图片来自 `wpmedia001.pixibb.com`、`imgx007.pixibb.com` 等第三方 CDN，
 *   原样保留 host，仅在 URL 为相对路径时解析到当前 `domain`。内容/章节/页面 ID 仅基于内部 id
 *   或相对 URL，与域名无关。站点使用桌面 Chrome UA，并在 API 与图片请求附带
 *   `Referer: https://<domain>/`、JSON Accept 等浏览器请求头。
 * - REST 入口：站点的 `/wp-json/wp/v2/...` 路径会被 Cloudflare 返回 403，而根路径的
 *   `?rest_route=/wp/v2/...` 查询形式返回 200，因此列表、详情与筛选词表都通过 `rest_route`
 *   查询参数访问，不依赖 `/wp-json` 路径。
 * - 列表与分页：`/wp/v2/posts?per_page=20&page={page}&_embed=wp:featuredmedia,wp:term`，返回 JSON
 *   数组；`_embed` 必须与 `_links` 配合（不传 `_fields` 以免 WordPress 省略 `_embedded`）。
 *   越界页返回 HTTP 400 `rest_post_invalid_page_number`，解析器只把该明确错误转为空列表；
 *   其他 400/401/403/404/5xx、网络异常与取消继续抛出。
 * - 排序：默认 `NEWEST`（`date desc`）。站点真实可用的 REST `orderby` 为
 *   `date`（NEWEST / NEWEST_ASC）、`modified`（UPDATED / UPDATED_ASC）、`title`
 *   （ALPHABETICAL / ALPHABETICAL_DESC）、`id`（ADDED / ADDED_ASC）与 `relevance`
 *   （RELEVANCE，仅带 `search` 时有效；无搜索词时使用它返回 400，因此明确回退为 `date desc`）。
 *   `rand` / `comment_count` / `menu_order` 返回 400，故不声明 POPULARITY 等热度排序。
 * - 标签与筛选：[getFilterOptions] 并发安全地带 TTL 和域名缓存三组词表：全部分类 `categories`、
 *   按文章数倒序的前 100 个热门标签 `tags`、按文章数倒序的前 100 个热门模特 `model`（自定义
 *   taxonomy 的真实 REST base 是单数 `model`）。分类保留站点原样（含 `Uncategorized`，它是真实
 *   可筛选分类）；面板只展示热门 100 个标签/模特，但任意有效的 `tag:<id>` / `category:<id>` /
 *   `model:<id>` 都会映射到 REST 参数 `tags` / `categories` / `model`，全未知的标签筛选直接返回空
 *   且不发请求。多值按数值升序排序后用逗号连接（OR）；排除集合映射到 `tags_exclude` /
 *   `categories_exclude` / `model_exclude`。站点支持 WP `after`/`before` 年份与年份范围过滤
 *   （`filter.year` 优先于 `yearFrom`/`yearTo`，无效或倒置年份范围返回空列表且不发请求）。
 *   站点没有状态、作者、原始语言、分级或地区筛选；内容全部为成人向，类型为图集。
 * - 搜索：服务端 `search` 参数，可与筛选和排序组合；无命中时返回 200 `[]`，站点不返回推荐
 *   兜底，也不做 HTML 搜索回退。垃圾关键字返回空列表。
 * - 登录：站点没有需要登录才能访问的列表、搜索或图集，匿名即可访问全部公开内容，因此不实现
 *   登录接口。
 * - 详情与图集：详情为 `/wp/v2/posts/{id}?_embed=wp:featuredmedia,wp:term`；`_embedded` 的
 *   `wp:featuredmedia` 提供封面，`wp:term` 的 `category` / `post_tag` / `model` 生成与列表筛选
 *   完全一致的 key，点击详情标签可直接回传列表筛选。正文 `content.rendered` 一次返回整组图集
 *   （`<!--nextpage-->` 分隔不产生额外请求），解析器从图片节点提取全部原图：优先父级 `<a href>`
 *   的高清原图，其次 `data-src` / `data-original` / `data-lazy-src` 等懒加载属性、`srcset` 最大
 *   候选，最后 `src`；移除了广告/相关推荐/评论容器，排除占位/广告/追踪图片与非图片扩展名，
 *   跳过 300px 以下缩略图（父级原图链接除外），保持第三方 CDN host 与原始顺序去重。图集无图片时
 *   抛带站点与请求 URL 上下文的 [ParseException]。
 * - 章节模型：每篇帖子只有一个图集章节，章节 id 复用内容 id，`uploadDate` 为 0（WordPress 日期
 *   对画廊排序没有实际意义），章节 `title` 为 null；页面 id 基于相对详情 URL 与页序号生成，与域名
 *   无关，页面 headers 带当前 `domain` 的 Referer。
 */
@ContentSourceParser("PIXIBB", "PixiBB", type = ContentType.IMAGE_SET)
internal class PixiBB(context: ContentLoaderContext) : PagedContentParser(
    context,
    ContentParserSource.PIXIBB,
    pageSize = LIST_PAGE_SIZE,
    searchPageSize = LIST_PAGE_SIZE,
) {

    override val configKeyDomain = ConfigKey.Domain(
        "pixibb.com",
        "www.pixibb.com",
        "sexy.pixibb.com",
        "cosplay.pixibb.com",
        "hub.pixibb.com",
    )

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.NEWEST,
        SortOrder.NEWEST_ASC,
        SortOrder.UPDATED,
        SortOrder.UPDATED_ASC,
        SortOrder.ALPHABETICAL,
        SortOrder.ALPHABETICAL_DESC,
        SortOrder.ADDED,
        SortOrder.ADDED_ASC,
        SortOrder.RELEVANCE,
    )

    override val defaultSortOrder: SortOrder = SortOrder.NEWEST

    override val filterCapabilities: ContentListFilterCapabilities
        get() = ContentListFilterCapabilities(
            isMultipleTagsSupported = true,
            isTagsExclusionSupported = true,
            isSearchSupported = true,
            isSearchWithFiltersSupported = true,
            isYearSupported = true,
            isYearRangeSupported = true,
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
        .add("Referer", "https://$domain/")
        .add("Accept", "application/json, text/plain, */*")
        .add("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
        .build()

    override suspend fun getFilterOptions(): ContentListFilterOptions {
        val currentDomain = domain
        val cached = filterOptionsCache
        if (cached != null && isCacheValid(cached, currentDomain, System.currentTimeMillis())) {
            return cached.options
        }
        return filterOptionsMutex.withLock {
            val activeDomain = domain
            val lockedCache = filterOptionsCache
            if (lockedCache != null && isCacheValid(lockedCache, activeDomain, System.currentTimeMillis())) {
                return@withLock lockedCache.options
            }
            val options = loadFilterOptions()
            filterOptionsCache = CachedFilterOptions(
                domain = activeDomain,
                options = options,
                loadedAt = System.currentTimeMillis(),
            )
            options
        }
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        if (page < 1) {
            return emptyList()
        }
        if (hasUnresolvableTagFilter(filter)) {
            return emptyList()
        }
        if (isInvalidYearFilter(filter)) {
            return emptyList()
        }
        val url = listUrl(page, order, filter)
        val body = fetchListBody(url) ?: return emptyList()
        return parseListJson(body, url)
    }

    override suspend fun getDetails(manga: Content): Content {
        val response = fetchDetail(manga.url)
        return parseDetailJson(response.json, response.url, manga)
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val response = fetchDetail(chapter.url)
        val html = response.json.optJSONObject("content")?.getStringOrNull("rendered")
        if (html.isNullOrBlank()) {
            throw ParseException(NO_IMAGES_MESSAGE, response.url)
        }
        val imageUrls = extractGalleryImageUrls(html, response.url)
        if (imageUrls.isEmpty()) {
            throw ParseException(NO_IMAGES_MESSAGE, response.url)
        }
        val referer = "https://$domain/"
        return imageUrls.mapIndexed { index, imageUrl ->
            ContentPage(
                id = generateUid("${chapter.url}#page=${index + 1}"),
                url = imageUrl,
                preview = imageUrl,
                headers = mapOf("Referer" to referer),
                source = source,
            )
        }
    }

    internal fun listUrl(page: Int, order: SortOrder, filter: ContentListFilter): String {
        val requestedPage = page.coerceAtLeast(1)
        val builder = HttpUrl.Builder()
            .scheme("https")
            .host(domain)
            .addQueryParameter("rest_route", CORE_POSTS_ROUTE)
            .addQueryParameter("per_page", LIST_PAGE_SIZE.toString())
            .addQueryParameter("page", requestedPage.toString())
            .addQueryParameter("_embed", EMBED_PARAM)

        val query = filter.query?.trim().orEmpty()
        val (orderBy, direction) = resolveOrder(order, query.isNotEmpty())
        builder.addQueryParameter("orderby", orderBy)
            .addQueryParameter("order", direction)
        if (query.isNotEmpty()) {
            builder.addQueryParameter("search", query)
        }

        val selectedTags = parseTagSelection(filter.tags)
        if (selectedTags.categoryIds.isNotEmpty()) {
            builder.addQueryParameter("categories", selectedTags.categoryIds.joinToString(","))
        }
        if (selectedTags.tagIds.isNotEmpty()) {
            builder.addQueryParameter("tags", selectedTags.tagIds.joinToString(","))
        }
        if (selectedTags.modelIds.isNotEmpty()) {
            builder.addQueryParameter("model", selectedTags.modelIds.joinToString(","))
        }
        val excludedTags = parseTagSelection(filter.tagsExclude)
        if (excludedTags.categoryIds.isNotEmpty()) {
            builder.addQueryParameter("categories_exclude", excludedTags.categoryIds.joinToString(","))
        }
        if (excludedTags.tagIds.isNotEmpty()) {
            builder.addQueryParameter("tags_exclude", excludedTags.tagIds.joinToString(","))
        }
        if (excludedTags.modelIds.isNotEmpty()) {
            builder.addQueryParameter("model_exclude", excludedTags.modelIds.joinToString(","))
        }

        val year = filter.year.takeIf(::isValidYear)
        val yearFrom = year ?: filter.yearFrom.takeIf(::isValidYear)
        val yearTo = year ?: filter.yearTo.takeIf(::isValidYear)
        if (yearFrom != null) {
            builder.addQueryParameter("after", "$yearFrom-01-01T00:00:00")
        }
        if (yearTo != null) {
            builder.addQueryParameter("before", "$yearTo-12-31T23:59:59")
        }
        return builder.build().toString()
    }

    internal fun detailUrl(postId: Long): String = HttpUrl.Builder()
        .scheme("https")
        .host(domain)
        .addQueryParameter("rest_route", postApiPath(postId))
        .addQueryParameter("_embed", EMBED_PARAM)
        .build()
        .toString()

    internal fun detailBySlugUrl(slug: String): String = HttpUrl.Builder()
        .scheme("https")
        .host(domain)
        .addQueryParameter("rest_route", CORE_POSTS_ROUTE)
        .addQueryParameter("slug", slug)
        .addQueryParameter("_embed", EMBED_PARAM)
        .build()
        .toString()

    internal fun termsUrl(endpoint: String, page: Int): String = HttpUrl.Builder()
        .scheme("https")
        .host(domain)
        .addQueryParameter("rest_route", "/wp/v2/$endpoint")
        .addQueryParameter("per_page", TERMS_PAGE_SIZE.toString())
        .addQueryParameter("page", page.coerceAtLeast(1).toString())
        .addQueryParameter("hide_empty", "true")
        .addQueryParameter("orderby", "count")
        .addQueryParameter("order", "desc")
        .addQueryParameter("_fields", "id,name,slug,count")
        .build()
        .toString()

    internal fun parseListJson(body: String, url: String): List<Content> {
        val array = parseJsonArray(body, url, "列表响应")
        val result = ArrayList<Content>(array.length())
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i)
                ?: throw ParseException("PixiBB：列表第 ${i + 1} 项不是有效 JSON 对象", url)
            result += parseListItem(item, url)
        }
        return result
    }

    internal fun parseDetailJson(body: String, url: String, base: Content): Content {
        val json = try {
            JSONObject(body)
        } catch (e: JSONException) {
            throw ParseException("PixiBB：详情响应不是有效 JSON 对象", url, e)
        }
        return parseDetailJson(json, url, base)
    }

    internal fun extractGalleryImageUrls(
        html: String,
        @Suppress("UNUSED_PARAMETER") pageUrl: String,
    ): List<String> {
        if (html.isBlank()) {
            return emptyList()
        }
        val document = Jsoup.parse(html, "https://$domain/")
        val root: Element = document.selectFirst(".entry-content")
            ?: document.selectFirst(".post-content")
            ?: document.selectFirst("article")
            ?: document.body()
            ?: document
        root.select(NOISE_SELECTOR).remove()
        val result = LinkedHashSet<String>()
        for (image in root.select("img")) {
            val candidate = pickImageCandidate(image) ?: continue
            if (!candidate.fromLink && isSmallThumbnail(image)) {
                continue
            }
            result += candidate.url
        }
        return result.toList()
    }

    private fun parseListItem(item: JSONObject, url: String): Content {
        val postId = item.optLong("id", 0L)
        if (postId <= 0L) {
            throw ParseException("PixiBB：列表条目缺少有效 id", url)
        }
        val title = parseTitle(item)
            ?: throw ParseException("PixiBB：列表条目 $postId 缺少标题", url)
        val coverUrl = extractFeaturedUrl(item)
        val tags = parseEmbeddedTags(item)
        return Content(
            id = generateUid(postApiPath(postId)),
            title = title,
            altTitles = emptySet(),
            url = postApiPath(postId),
            publicUrl = postPublicUrl(item) ?: "https://$domain/?p=$postId",
            rating = RATING_UNKNOWN,
            contentRating = ContentRating.ADULT,
            coverUrl = coverUrl,
            tags = tags,
            state = ContentState.FINISHED,
            authors = emptySet(),
            largeCoverUrl = coverUrl,
            source = source,
        )
    }

    private fun parseDetailJson(json: JSONObject, url: String, base: Content): Content {
        val postId = json.optLong("id", 0L)
        val title = parseTitle(json)
            ?: throw ParseException("PixiBB：详情缺少标题", url)
        val contentHtml = json.optJSONObject("content")?.getStringOrNull("rendered").orEmpty()
        val coverUrl = extractFeaturedUrl(json)
            ?: extractGalleryImageUrls(contentHtml, url).firstOrNull()
            ?: base.coverUrl
        val fallbackPublicUrl = base.publicUrl.ifBlank {
            if (postId > 0L) "https://$domain/?p=$postId" else "https://$domain/"
        }
        val chapter = ContentChapter(
            id = base.id,
            title = null,
            number = 1f,
            volume = 0,
            url = base.url,
            scanlator = null,
            uploadDate = 0L,
            branch = null,
            source = source,
        )
        return base.copy(
            title = title,
            publicUrl = postPublicUrl(json) ?: fallbackPublicUrl,
            rating = RATING_UNKNOWN,
            contentRating = ContentRating.ADULT,
            coverUrl = coverUrl,
            tags = parseEmbeddedTags(json).ifEmpty { base.tags },
            state = ContentState.FINISHED,
            authors = emptySet(),
            largeCoverUrl = coverUrl,
            description = parseDescription(json) ?: base.description,
            chapters = listOf(chapter),
        )
    }

    private suspend fun fetchDetail(rawUrl: String): DetailResponse {
        val reference = parsePostReference(rawUrl)
        val url = when (reference) {
            is PostReference.ById -> detailUrl(reference.id)
            is PostReference.BySlug -> detailBySlugUrl(reference.slug)
        }
        val body = webClient.httpGet(url, getRequestHeaders()).parseRaw()
        val json = try {
            if (body.trimStart().startsWith("[")) {
                val array = JSONArray(body)
                if (array.length() == 0) {
                    val label = when (reference) {
                        is PostReference.ById -> reference.id.toString()
                        is PostReference.BySlug -> reference.slug
                    }
                    throw NotFoundException("PixiBB：未找到图集 $label", url)
                }
                array.optJSONObject(0)
                    ?: throw ParseException("PixiBB：详情响应不是有效 JSON 对象", url)
            } else {
                JSONObject(body)
            }
        } catch (e: JSONException) {
            throw ParseException("PixiBB：详情响应不是有效 JSON 对象", url, e)
        }
        return DetailResponse(json, url)
    }

    private suspend fun fetchListBody(url: String): String? {
        val request = Request.Builder()
            .get()
            .url(url)
            .tag(ContentSource::class.java, source)
            .headers(getRequestHeaders())
            .build()
        val response = context.httpClient.newCall(request).await()
        return response.use { resp ->
            val code = resp.code
            val body = resp.body?.string().orEmpty()
            when {
                code == HTTP_BAD_REQUEST && body.contains(OUT_OF_RANGE_ERROR_CODE) -> null
                code == HTTP_NOT_FOUND -> throw NotFoundException(resp.message, url)
                code == HTTP_UNAUTHORIZED -> throw AuthRequiredException(source)
                code in HTTP_BAD_REQUEST..599 -> {
                    val displayBody = body.trim().take(ERROR_BODY_PREVIEW_LENGTH)
                    val message = if (displayBody.isEmpty()) resp.message else "${resp.message}: $displayBody"
                    throw HttpStatusException(message, code, url)
                }
                else -> body
            }
        }
    }

    private fun parseJsonArray(body: String, url: String, label: String): JSONArray = try {
        JSONArray(body)
    } catch (e: JSONException) {
        throw ParseException("PixiBB：${label}不是有效 JSON 数组", url, e)
    }

    private fun parseTitle(item: JSONObject): String? {
        val rendered = item.optJSONObject("title")?.getStringOrNull("rendered") ?: return null
        return decodeHtml(rendered).takeIf { it.isNotEmpty() }
    }

    private fun parseDescription(item: JSONObject): String? {
        val rendered = item.optJSONObject("excerpt")?.getStringOrNull("rendered") ?: return null
        return decodeHtml(rendered).takeIf { it.isNotEmpty() }
    }

    private fun decodeHtml(raw: String): String = Jsoup.parse(raw).text().trim()

    private fun parseEmbeddedTags(item: JSONObject): Set<ContentTag> {
        val result = linkedSetOf<ContentTag>()
        val embedded = item.optJSONObject("_embedded") ?: return result
        val terms = embedded.optJSONArray("wp:term") ?: return result
        for (i in 0 until terms.length()) {
            val group = terms.optJSONArray(i) ?: continue
            for (j in 0 until group.length()) {
                val term = group.optJSONObject(j) ?: continue
                val prefix = when (term.optString("taxonomy")) {
                    "category" -> CATEGORY_PREFIX
                    "post_tag" -> TAG_PREFIX
                    "model" -> MODEL_PREFIX
                    else -> continue
                }
                val termId = term.optLong("id", 0L)
                if (termId <= 0L) {
                    continue
                }
                val name = decodeHtml(term.optString("name"))
                if (name.isEmpty()) {
                    continue
                }
                result += ContentTag(name, "$prefix:$termId", source)
            }
        }
        return result
    }

    private fun extractFeaturedUrl(item: JSONObject): String? {
        val embedded = item.optJSONObject("_embedded") ?: return null
        val mediaList = embedded.optJSONArray("wp:featuredmedia") ?: return null
        val media = mediaList.optJSONObject(0) ?: return null
        val sourceUrl = media.getStringOrNull("source_url") ?: return null
        return normalizeMediaUrl(sourceUrl)
    }

    private fun normalizeMediaUrl(rawUrl: String?): String? {
        val trimmed = rawUrl?.trim().orEmpty()
        if (trimmed.isEmpty()) {
            return null
        }
        val lower = trimmed.lowercase(Locale.ROOT)
        if (lower.startsWith("data:") || lower.startsWith("javascript:") || lower.startsWith("blob:")) {
            return null
        }
        val absolute = trimmed.toAbsoluteUrl(domain)
        val parsed = absolute.toHttpUrlOrNull() ?: return null
        if (parsed.scheme != "http" && parsed.scheme != "https") {
            return null
        }
        return absolute
    }

    private fun pickImageCandidate(image: Element): ImageCandidate? {
        val linkedHref = image.closest("a[href]")?.attrOrNull("href")
        if (!linkedHref.isNullOrBlank()) {
            resolveImageUrl(linkedHref)?.let { return ImageCandidate(it, fromLink = true) }
        }
        for (attribute in LAZY_IMAGE_ATTRIBUTES) {
            val value = image.attrOrNull(attribute) ?: continue
            resolveImageUrl(value)?.let { return ImageCandidate(it, fromLink = false) }
        }
        for (attribute in SRCSET_ATTRIBUTES) {
            val value = image.attrOrNull(attribute) ?: continue
            val candidate = parseSrcsetCandidates(value)
                .sortedByDescending { it.second }
                .asSequence()
                .mapNotNull { resolveImageUrl(it.first) }
                .firstOrNull()
            if (candidate != null) {
                return ImageCandidate(candidate, fromLink = false)
            }
        }
        resolveImageUrl(image.attrOrNull("src").orEmpty())?.let {
            return ImageCandidate(it, fromLink = false)
        }
        return null
    }

    private fun parseSrcsetCandidates(srcset: String): List<Pair<String, Double>> {
        val result = ArrayList<Pair<String, Double>>()
        for (part in srcset.split(',')) {
            val tokens = part.trim().split(WHITESPACE_REGEX)
            val url = tokens.firstOrNull()?.takeIf { it.isNotEmpty() } ?: continue
            val descriptor = tokens.getOrNull(1)?.lowercase(Locale.ROOT).orEmpty()
            val score = when {
                descriptor.endsWith("w") -> descriptor.dropLast(1).toDoubleOrNull() ?: 0.0
                descriptor.endsWith("x") -> (descriptor.dropLast(1).toDoubleOrNull() ?: 1.0) * 1000.0
                else -> 1.0
            }
            result += url to score
        }
        return result
    }

    private fun resolveImageUrl(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            return null
        }
        val lower = trimmed.lowercase(Locale.ROOT)
        if (lower.startsWith("data:") ||
            lower.startsWith("javascript:") ||
            lower.startsWith("blob:") ||
            lower.startsWith("mailto:") ||
            lower.startsWith("#")
        ) {
            return null
        }
        val absolute = trimmed.toAbsoluteUrl(domain)
        val parsed = absolute.toHttpUrlOrNull() ?: return null
        if (parsed.scheme != "http" && parsed.scheme != "https") {
            return null
        }
        val path = parsed.encodedPath
        if (path.isBlank() || path == "/" || !isImagePath(path)) {
            return null
        }
        if (isExcludedHost(parsed.host)) {
            return null
        }
        if (PLACEHOLDER_PATH_REGEX.containsMatchIn(path)) {
            return null
        }
        return absolute
    }

    private fun isImagePath(encodedPath: String): Boolean {
        val extension = encodedPath.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return extension in IMAGE_EXTENSIONS
    }

    private fun isExcludedHost(host: String): Boolean {
        val normalized = host.lowercase(Locale.ROOT)
        val labels = normalized.split('.')
        if (labels.any { it in AD_HOST_LABELS }) {
            return true
        }
        return AD_HOST_SUFFIXES.any { suffix ->
            normalized == suffix || normalized.endsWith(".$suffix")
        }
    }

    private fun isSmallThumbnail(image: Element): Boolean {
        if (image.hasClass("size-thumbnail") || image.hasClass("attachment-thumbnail")) {
            return true
        }
        val width = image.attrOrNull("width")?.trim()?.toIntOrNull()
        val height = image.attrOrNull("height")?.trim()?.toIntOrNull()
        if (width != null && width in 1 until MIN_IMAGE_SIDE) {
            return true
        }
        if (height != null && height in 1 until MIN_IMAGE_SIDE) {
            return true
        }
        return false
    }

    private fun parsePostReference(rawUrl: String): PostReference {
        val cleaned = rawUrl.trim()
        if (cleaned.isEmpty()) {
            throw ParseException("PixiBB：无法从地址解析帖子 id", rawUrl)
        }
        val idMatch = POST_ID_REGEX.find(cleaned) ?: QUERY_POST_ID_REGEX.find(cleaned)
        if (idMatch != null) {
            val postId = idMatch.groupValues[1].toLongOrNull()
            if (postId != null && postId > 0L) {
                return PostReference.ById(postId)
            }
            throw ParseException("PixiBB：无法从地址解析帖子 id", rawUrl)
        }
        val path = cleaned.toHttpUrlOrNull()?.encodedPath
            ?: cleaned.substringBefore('?').substringBefore('#')
        val segments = path.split('/').filter { it.isNotBlank() }
        if (segments.size == 1) {
            val slug = decodePathSegment(segments[0])
            if (slug.isNotBlank()) {
                return PostReference.BySlug(slug)
            }
        }
        throw ParseException("PixiBB：无法从地址解析帖子 id", rawUrl)
    }

    private fun decodePathSegment(segment: String): String = try {
        segment.replace("+", "%2B").urlDecode()
    } catch (_: IllegalArgumentException) {
        segment
    }

    private fun postPublicUrl(item: JSONObject): String? {
        val rawLink = item.getStringOrNull("link")?.trim().orEmpty()
        if (rawLink.startsWith("/") && !rawLink.startsWith("//")) {
            val localPath = rawLink.substringBefore('#')
            if (localPath.isNotBlank() && localPath != "/") {
                return "https://$domain$localPath"
            }
        }
        val parsed = rawLink.toHttpUrlOrNull()
        if (parsed != null) {
            val path = parsed.encodedPath
            if (path.isNotBlank() && path != "/") {
                val query = parsed.encodedQuery?.let { "?$it" }.orEmpty()
                return "https://$domain$path$query"
            }
        }
        val slug = item.getStringOrNull("slug")?.trim()?.trim('/')
        if (!slug.isNullOrEmpty()) {
            return "https://$domain/$slug/"
        }
        return null
    }

    private fun hasUnresolvableTagFilter(filter: ContentListFilter): Boolean {
        return filter.tags.isNotEmpty() && parseTagSelection(filter.tags).isEmpty
    }

    private fun parseTagSelection(tags: Set<ContentTag>): TagSelection {
        val categoryIds = sortedSetOf<Long>()
        val tagIds = sortedSetOf<Long>()
        val modelIds = sortedSetOf<Long>()
        for (tag in tags) {
            val separator = tag.key.indexOf(':')
            if (separator <= 0) {
                continue
            }
            val prefix = tag.key.substring(0, separator)
            val id = tag.key.substring(separator + 1).toLongOrNull() ?: continue
            if (id <= 0L) {
                continue
            }
            when (prefix) {
                CATEGORY_PREFIX -> categoryIds += id
                TAG_PREFIX -> tagIds += id
                MODEL_PREFIX -> modelIds += id
            }
        }
        return TagSelection(
            categoryIds = categoryIds.toList(),
            tagIds = tagIds.toList(),
            modelIds = modelIds.toList(),
        )
    }

    private fun resolveOrder(order: SortOrder, hasSearch: Boolean): Pair<String, String> = when (order) {
        SortOrder.NEWEST -> "date" to "desc"
        SortOrder.NEWEST_ASC -> "date" to "asc"
        SortOrder.UPDATED -> "modified" to "desc"
        SortOrder.UPDATED_ASC -> "modified" to "asc"
        SortOrder.ALPHABETICAL -> "title" to "asc"
        SortOrder.ALPHABETICAL_DESC -> "title" to "desc"
        SortOrder.ADDED -> "id" to "desc"
        SortOrder.ADDED_ASC -> "id" to "asc"
        SortOrder.RELEVANCE -> if (hasSearch) "relevance" to "desc" else "date" to "desc"
        else -> "date" to "desc"
    }

    private fun isValidYear(year: Int): Boolean = year in 1..MAX_YEAR

    private fun isInvalidYearFilter(filter: ContentListFilter): Boolean {
        val year = filter.year
        val yearFrom = if (year != YEAR_UNKNOWN) year else filter.yearFrom
        val yearTo = if (year != YEAR_UNKNOWN) year else filter.yearTo
        if (yearFrom != YEAR_UNKNOWN && !isValidYear(yearFrom)) {
            return true
        }
        if (yearTo != YEAR_UNKNOWN && !isValidYear(yearTo)) {
            return true
        }
        return yearFrom != YEAR_UNKNOWN && yearTo != YEAR_UNKNOWN && yearFrom > yearTo
    }

    private fun isCacheValid(cache: CachedFilterOptions, activeDomain: String, now: Long): Boolean {
        return cache.domain == activeDomain && now - cache.loadedAt <= FILTER_OPTIONS_TTL_MS
    }

    private suspend fun loadFilterOptions(): ContentListFilterOptions {
        val categories = toContentTags(fetchTerms("categories", "分类"), CATEGORY_PREFIX)
        val tags = toContentTags(fetchTerms("tags", "标签"), TAG_PREFIX)
        val models = toContentTags(fetchTerms("model", "模特"), MODEL_PREFIX)
        val availableTags = linkedSetOf<ContentTag>().apply {
            addAll(categories)
            addAll(tags)
            addAll(models)
        }
        val groups = buildList {
            if (categories.isNotEmpty()) {
                add(ContentTagGroup(title = "分类", tags = categories))
            }
            if (tags.isNotEmpty()) {
                add(ContentTagGroup(title = "标签", tags = tags))
            }
            if (models.isNotEmpty()) {
                add(ContentTagGroup(title = "模特", tags = models))
            }
        }
        return ContentListFilterOptions(
            availableTags = availableTags,
            tagGroups = groups,
            availableContentRating = EnumSet.of(ContentRating.ADULT),
            availableContentTypes = EnumSet.of(ContentType.IMAGE_SET),
        )
    }

    private fun toContentTags(terms: List<Term>, prefix: String): Set<ContentTag> {
        val result = linkedSetOf<ContentTag>()
        for (term in terms) {
            result += ContentTag(term.name, "$prefix:${term.id}", source)
        }
        return result
    }

    private suspend fun fetchTerms(endpoint: String, label: String): List<Term> {
        val url = termsUrl(endpoint, 1)
        val body = webClient.httpGet(url, getRequestHeaders()).parseRaw()
        val array = parseJsonArray(body, url, "${label}响应")
        val result = ArrayList<Term>(array.length())
        try {
            for (i in 0 until array.length()) {
                val item = array.getJSONObject(i)
                val id = item.getLong("id")
                val name = decodeHtml(item.getString("name"))
                if (id <= 0L || name.isEmpty()) {
                    throw ParseException("PixiBB：${label}条目缺少有效 id 或名称", url)
                }
                result += Term(id, name)
            }
        } catch (e: JSONException) {
            throw ParseException("PixiBB：${label}条目解析失败", url, e)
        }
        return result
    }

    private fun postApiPath(postId: Long): String = "/wp/v2/posts/$postId"

    private sealed interface PostReference {
        data class ById(val id: Long) : PostReference
        data class BySlug(val slug: String) : PostReference
    }

    private data class DetailResponse(
        val json: JSONObject,
        val url: String,
    )

    private data class ImageCandidate(
        val url: String,
        val fromLink: Boolean,
    )

    private data class Term(
        val id: Long,
        val name: String,
    )

    private data class TagSelection(
        val categoryIds: List<Long>,
        val tagIds: List<Long>,
        val modelIds: List<Long>,
    ) {
        val isEmpty: Boolean
            get() = categoryIds.isEmpty() && tagIds.isEmpty() && modelIds.isEmpty()
    }

    private data class CachedFilterOptions(
        val domain: String,
        val options: ContentListFilterOptions,
        val loadedAt: Long,
    )

    private companion object {
        private const val LIST_PAGE_SIZE = 20
        private const val TERMS_PAGE_SIZE = 100
        private const val CORE_POSTS_ROUTE = "/wp/v2/posts"
        private const val EMBED_PARAM = "wp:featuredmedia,wp:term"
        private const val CATEGORY_PREFIX = "category"
        private const val TAG_PREFIX = "tag"
        private const val MODEL_PREFIX = "model"
        private const val OUT_OF_RANGE_ERROR_CODE = "rest_post_invalid_page_number"
        private const val NO_IMAGES_MESSAGE = "PixiBB：图集页面没有图片"
        private const val HTTP_BAD_REQUEST = 400
        private const val HTTP_UNAUTHORIZED = 401
        private const val HTTP_NOT_FOUND = 404
        private const val ERROR_BODY_PREVIEW_LENGTH = 1024
        private const val MIN_IMAGE_SIDE = 300
        private const val MAX_YEAR = 9998
        private const val FILTER_OPTIONS_TTL_MS = 10 * 60 * 1000L
        private const val NOISE_SELECTOR =
            ".advertisement, .advertising, .ads, .adsbygoogle, .ad-container, .ad-wrapper, .ad-banner, " +
                ".banner, .banner-ad, .promo, .sponsored, .related, .related-posts, .related-post, " +
                ".jp-relatedposts, .yarpp-related, .crp_related, .sharedaddy, .comments, #comments, " +
                ".comment-list, .sidebar, .widget, [class*=related], [id*=related], " +
                "[class*=recommend], [id*=recommend], [class*=advert], [id*=advert], " +
                "[class*=promo], [class*=sponsor], iframe, ins, script, style"
        private val POST_ID_REGEX = Regex("""(?:/posts/)(\d+)(?:[/?#]|$)""")
        private val QUERY_POST_ID_REGEX = Regex("""[?&]p=(\d+)(?:[&#]|$)""")
        private val WHITESPACE_REGEX = Regex("""\s+""")
        private val PLACEHOLDER_PATH_REGEX = Regex(
            """(?i)(?:^|[/_.-])(?:placeholder|spacer|blank|transparent|pixel|tracking|loading|loader|""" +
                """spinner|1x1|advert|advertisement|banner|promo|sponsor|logo|avatar|favicon|emoji|""" +
                """icon|thumb|thumbnail)(?:[/_.-]|$)""",
        )
        private val IMAGE_EXTENSIONS = setOf(
            "jpg",
            "jpeg",
            "png",
            "webp",
            "gif",
            "avif",
            "bmp",
            "jfif",
            "tif",
            "tiff",
        )
        private val LAZY_IMAGE_ATTRIBUTES = listOf(
            "data-src",
            "data-original",
            "data-lazy-src",
            "data-lazy",
            "data-url",
            "data-image",
        )
        private val SRCSET_ATTRIBUTES = listOf(
            "data-lazy-srcset",
            "data-srcset",
            "srcset",
        )
        private val AD_HOST_LABELS = setOf(
            "ads",
            "adserver",
            "adservice",
            "adservices",
            "adnxs",
            "taboola",
            "outbrain",
        )
        private val AD_HOST_SUFFIXES = setOf(
            "doubleclick.net",
            "googlesyndication.com",
            "googleadservices.com",
            "google-analytics.com",
            "googletagmanager.com",
            "googletagservices.com",
            "stats.wp.com",
            "pixel.wp.com",
        )
    }
}
