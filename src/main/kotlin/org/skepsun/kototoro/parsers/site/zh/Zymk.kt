package org.skepsun.kototoro.parsers.site.zh

import okhttp3.Headers
import org.json.JSONException
import org.json.JSONObject
import org.jsoup.HttpStatusException
import org.jsoup.nodes.Document
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentSourceParser
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.core.PagedContentParser
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentListFilterCapabilities
import org.skepsun.kototoro.parsers.model.ContentListFilterOptions
import org.skepsun.kototoro.parsers.model.ContentPage
import org.skepsun.kototoro.parsers.model.ContentParserSource
import org.skepsun.kototoro.parsers.model.ContentState
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentTagGroup
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.attrOrNull
import org.skepsun.kototoro.parsers.util.generateUid
import org.skepsun.kototoro.parsers.util.parseHtml
import org.skepsun.kototoro.parsers.util.parseRaw
import org.skepsun.kototoro.parsers.util.textOrNull
import org.skepsun.kototoro.parsers.util.toAbsoluteUrl
import org.skepsun.kototoro.parsers.util.urlEncoded
import java.util.EnumSet
import java.util.concurrent.ConcurrentHashMap

// 知音漫客（m.zymk.cn）—— 移动端页面与公开 JSON 接口，无需登录即可读取公开章节。
//
// 站点协议（2026-12 实测）：
// - 列表/搜索：GET /apinew/getsortlist_new?type={分类id}&sort={click|score|date}&page={页码}&client-type=wap
//   以及搜索 GET /apinew/getsortlist_new?key={关键字}&page={页码}&client-type=wap。接口要求带
//   Referer: https://m.zymk.cn/ 和 X-Requested-With: XMLHttpRequest。JSON 的 data.page 给出
//   total_page / current_page / comic_list；comic_list 里的 score 是百分制（如 97.43）。
//   站点自己的 pageSize 请求值是 30，实际每页返回条数会少一些（实测 16~17 条）。
//   排序：/sort 页面的“人气/评分/更新”分别对应 click/score/date，三种都实测有数据。
//   分类：按需求接入 23 个类型标签（含“全部”/all）；移动站首页目前还展示了一些额外的推荐/扩展分类，
//   但接口可用的基础 type 以这里的 23 项为准。连载/完结也以 type=23/24 表达，并映射到
//   availableStates；接口不支持 type=lianzai/wanjie（实测回退全站），也不另有独立状态参数。
//   搜索只做标题匹配，无命中时接口返回空 comic_list，不会夹带推荐作品。
// - 越界：列表接口按 total_page 校验，page > total_page 返回空列表；线上对很大的页码有时直接 HTTP 500，
//   这里缓存最近一次成功的 total_page，并在 500 时用第一页的 total_page 复核，不能把真实故障静默吞掉。
// - 详情：/{comic_id}/。h1.name 书名，img.thumbnail[data-src] 封面（src 是 space.gif 占位图），
//   span.author 作者，ul.tags-box li.tags a 标签（/sort/{id}.html），div.comic-detail p.content 简介，
//   meta[property=og:novel:status] 连载状态，span.ift-xing.score 是十分制评分。
//   目录 ul.chapterlist li.item[data-uptime] > a.chapterBtn[href] 是新章在前，这里倒序后从 1 编号。
//   下架作品没有 ul.chapterlist（页面显示 .no-info 提示），按带 URL 的 ParseException 处理。
// - 阅读页：/{comic_id}/{chapter_id}.html 内联 __cr.init({...})，这不是标准 JSON（无引号 key、
//   单/双引号字符串、嵌套对象），只提取需要的标量字段。图片地址由 domain、chapter_addr_original、
//   image_suffix、comic_size、start_var..end_var 拼出：https://mhpic.{domain}/comic/{路径}{页码}{后缀}{尺寸}。
//   中文路径按 UTF-8 逐 Unicode code point 百分号编码且保留 '/'，图片直链无需 Referer，实测 image/jpeg。
//   VIP/付费章节的 is_vip / price / download_price / charge_level 会标记权限（部分免费公告也带
//   chapter_type=2，不能用 chapter_type 判锁）；遇到锁定章节直接抛带 URL 的 ParseException，不绕过。
@ContentSourceParser("ZYMK", "知音漫客", "zh", type = ContentType.MANGA)
internal class Zymk(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.ZYMK, pageSize = LIST_PAGE_SIZE) {

    override val configKeyDomain = ConfigKey.Domain("m.zymk.cn")

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_MOBILE)

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.POPULARITY,
        SortOrder.RATING,
        SortOrder.UPDATED,
    )

    override val defaultSortOrder: SortOrder = SortOrder.POPULARITY

    override val filterCapabilities: ContentListFilterCapabilities
        get() = ContentListFilterCapabilities(
            isSearchSupported = true,
            isMultipleTagsSupported = false,
            isTagsExclusionSupported = false,
            isSearchWithFiltersSupported = false,
        )

    private val totalPageCache = ConcurrentHashMap<String, Int>()

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override fun getRequestHeaders(): Headers = super.getRequestHeaders().newBuilder()
        .add("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        .add("Accept-Language", "zh-CN,zh;q=0.9")
        .add("Referer", "https://$domain/")
        .add("X-Requested-With", "XMLHttpRequest")
        .build()

    override suspend fun getFilterOptions(): ContentListFilterOptions {
        val tags = CATEGORIES.mapTo(LinkedHashSet()) { (title, id) -> ContentTag(title, id, source) }
        return ContentListFilterOptions(
            availableTags = tags,
            tagGroups = listOf(ContentTagGroup(TAG_GROUP_CATEGORY, tags)),
            availableStates = EnumSet.of(ContentState.ONGOING, ContentState.FINISHED),
        )
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        val requestedPage = page.coerceAtLeast(1)
        val baseUrl = buildApiBase(order, filter)
        val url = "$baseUrl&page=$requestedPage&client-type=wap"
        val cachedTotal = totalPageCache[baseUrl]
        if (cachedTotal != null && requestedPage > 1 && requestedPage > cachedTotal) {
            return emptyList()
        }
        val json = try {
            webClient.httpGet(url, getRequestHeaders()).parseRaw()
        } catch (e: HttpStatusException) {
            if (requestedPage > 1 && e.statusCode == HTTP_INTERNAL_ERROR) {
                // 线上过大页码可能直接 500，而不是返回 total_page；先拿第一页的 total_page 对照，
                // 只有确认越界才返回空，页内真实错误继续抛出。
                val totalPage = cachedTotal ?: fetchTotalPage(baseUrl)
                if (requestedPage > totalPage) {
                    return emptyList()
                }
            }
            throw e
        }
        val payload = parseListPayload(json, url)
        totalPageCache[baseUrl] = payload.totalPage
        if (requestedPage > payload.totalPage) {
            return emptyList()
        }
        return payload.items
    }

    internal fun buildListUrl(page: Int, order: SortOrder, filter: ContentListFilter): String {
        val normalizedPage = page.coerceAtLeast(1)
        return "${buildApiBase(order, filter)}&page=$normalizedPage&client-type=wap"
    }

    internal fun parseListJson(
        json: String,
        requestUrl: String,
        requestedPage: Int? = null,
    ): List<Content> {
        val payload = parseListPayload(json, requestUrl)
        val page = requestedPage ?: payload.currentPage
        if (page > payload.totalPage || payload.currentPage > payload.totalPage) {
            return emptyList()
        }
        return payload.items
    }

    private fun buildApiBase(order: SortOrder, filter: ContentListFilter): String {
        val base = "https://$domain$API_LIST_PATH"
        val query = filter.query?.trim()
        if (!query.isNullOrEmpty()) {
            return "$base?key=${query.urlEncoded()}"
        }
        return "$base?type=${resolveType(filter)}&sort=${sortParameter(order)}"
    }

    private fun resolveType(filter: ContentListFilter): String {
        for (tag in filter.tags) {
            val key = tag.key.trim()
            if (key.isEmpty() || key == ALL_TYPE) {
                continue
            }
            if (CATEGORIES.any { it.second == key } || NUMERIC_TAG_KEY_REGEX.matches(key)) {
                return key
            }
        }
        return when {
            ContentState.FINISHED in filter.states && ContentState.ONGOING !in filter.states -> {
                STATE_FINISHED_TYPE
            }
            ContentState.ONGOING in filter.states && ContentState.FINISHED !in filter.states -> {
                STATE_ONGOING_TYPE
            }
            else -> ALL_TYPE
        }
    }

    private fun sortParameter(order: SortOrder): String = when (order) {
        SortOrder.POPULARITY -> SORT_CLICK
        SortOrder.RATING -> SORT_SCORE
        SortOrder.UPDATED -> SORT_DATE
        else -> SORT_CLICK
    }

    private suspend fun fetchTotalPage(baseUrl: String): Int {
        val page1Url = "$baseUrl&page=1&client-type=wap"
        val json = webClient.httpGet(page1Url, getRequestHeaders()).parseRaw()
        val payload = parseListPayload(json, page1Url)
        totalPageCache[baseUrl] = payload.totalPage
        return payload.totalPage
    }

    private fun parseListPayload(json: String, requestUrl: String): ZymkListPayload {
        val root = try {
            JSONObject(json)
        } catch (e: JSONException) {
            throw ParseException("知音漫客：列表接口返回的不是合法 JSON", requestUrl, e)
        }
        val data = root.optJSONObject("data")
            ?: throw ParseException("知音漫客：列表接口响应缺少 data 字段", requestUrl)
        val page = data.optJSONObject("page")
            ?: throw ParseException("知音漫客：列表接口响应缺少 data.page 字段", requestUrl)
        val totalPage = page.optInt("total_page", -1)
        if (totalPage < 0) {
            throw ParseException("知音漫客：列表接口响应缺少有效的 total_page 字段", requestUrl)
        }
        val currentPage = page.optInt("current_page", -1)
        if (currentPage < 1) {
            throw ParseException("知音漫客：列表接口响应缺少有效的 current_page 字段", requestUrl)
        }
        val comicList = page.optJSONArray("comic_list")
            ?: throw ParseException("知音漫客：列表接口响应缺少 data.page.comic_list 字段", requestUrl)
        val items = ArrayList<Content>(comicList.length())
        for (i in 0 until comicList.length()) {
            val item = comicList.optJSONObject(i) ?: continue
            parseListItem(item)?.let(items::add)
        }
        return ZymkListPayload(totalPage = totalPage, currentPage = currentPage, items = items)
    }

    private fun parseListItem(item: JSONObject): Content? {
        val comicId = item.optLong("comic_id", 0L).takeIf { it > 0L } ?: return null
        if (item.isNull("comic_name")) {
            return null
        }
        val title = item.optString("comic_name").trim().takeIf { it.isNotEmpty() } ?: return null
        val path = "/$comicId/"
        val score = item.optDouble("score", Double.NaN)
        val rating = if (score.isFinite() && score > 0.0) {
            (score / 100.0).toFloat().coerceIn(0f, 1f)
        } else {
            RATING_UNKNOWN
        }
        val description = if (item.isNull("comic_feature")) {
            null
        } else {
            item.optString("comic_feature").trim().takeIf { it.isNotEmpty() }
        }
        return Content(
            id = generateUid(path),
            title = title,
            altTitles = emptySet(),
            url = path,
            publicUrl = path.toAbsoluteUrl(domain),
            rating = rating,
            contentRating = null,
            coverUrl = buildCoverUrl(comicId),
            tags = emptySet(),
            state = null,
            authors = emptySet(),
            description = description,
            source = source,
        )
    }

    internal fun buildCoverUrl(comicId: Long): String {
        val digits = comicId.toString().padStart(COVER_ID_DIGITS, '0')
        val path = digits.chunked(3).joinToString("/")
        return "https://chapter-cover.yyhao.com/file/cover/$path.jpg-300x400"
    }

    override suspend fun getDetails(manga: Content): Content {
        val url = manga.url.toAbsoluteUrl(domain)
        val doc = webClient.httpGet(url, getRequestHeaders()).parseHtml()
        val details = parseDetails(doc)
            ?: throw ParseException("知音漫客：详情页缺少作品信息，作品可能已下架或页面结构已变化", url)
        val comicId = extractComicId(manga.url)
            ?: extractComicId(doc.selectFirst("meta[property=og:url]")?.attrOrNull("content").orEmpty())
            ?: throw ParseException("知音漫客：无法识别详情页的作品 ID", url)
        val chapters = parseChapterList(doc, comicId)
        if (chapters.isEmpty()) {
            throw ParseException("知音漫客：详情页没有解析到章节，作品可能已下架或目录结构已变化", url)
        }
        return manga.copy(
            title = details.title,
            authors = details.author?.let(::setOf) ?: manga.authors,
            description = details.description ?: manga.description,
            coverUrl = details.coverUrl ?: manga.coverUrl,
            tags = details.tags.ifEmpty { manga.tags },
            state = details.state ?: manga.state,
            rating = if (details.rating != RATING_UNKNOWN) details.rating else manga.rating,
            chapters = chapters,
        )
    }

    // 详情页头部信息；不是作品详情页（错误页/无标题）时返回 null
    internal fun parseDetails(doc: Document): ZymkDetails? {
        val title = doc.selectFirst("h1.name")?.textOrNull()?.trim()?.takeIf { it.isNotEmpty() }
            ?: doc.selectFirst("meta[property=og:title]")?.attrOrNull("content")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null
        val author = doc.selectFirst("span.author")?.textOrNull()?.trim()?.takeIf { it.isNotEmpty() }
            ?: doc.selectFirst(".author-name span.name")?.textOrNull()?.trim()?.takeIf { it.isNotEmpty() }
            ?: doc.selectFirst("meta[property=og:novel:author]")
                ?.attrOrNull("content")
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        val cover = doc.select("div.comic-item div.thumbnail img, div.thumbnail img, img.thumbnail")
            .asSequence()
            .mapNotNull { image ->
                val raw = image.attrOrNull("data-src")
                    ?.takeIf { it.isNotBlank() && !it.contains(PLACEHOLDER_IMAGE_MARKER) }
                    ?: image.attrOrNull("src")
                        ?.takeIf { it.isNotBlank() && !it.contains(PLACEHOLDER_IMAGE_MARKER) }
                raw?.toAbsoluteUrl(domain)
            }
            .firstOrNull()
        val description = doc.selectFirst("div.comic-detail p.content")
            ?.textOrNull()?.trim()?.takeIf { it.isNotEmpty() }
            ?: doc.selectFirst("meta[property=og:description]")
                ?.attrOrNull("content")?.trim()?.takeIf { it.isNotEmpty() }
        val statusText = doc.selectFirst("meta[property=og:novel:status]")
            ?.attrOrNull("content")?.trim()?.takeIf { it.isNotEmpty() }
            ?: doc.select("ul.tags-box li.tags a").firstOrNull {
                val text = it.textOrNull()?.trim()
                text == STATE_ONGOING_TEXT || text == STATE_FINISHED_TEXT
            }?.textOrNull()?.trim()
        val state = when {
            statusText == null -> null
            statusText.contains(STATE_FINISHED_TEXT) -> ContentState.FINISHED
            statusText.contains(STATE_ONGOING_TEXT) -> ContentState.ONGOING
            else -> null
        }
        val tags = LinkedHashSet<ContentTag>()
        val seenTagKeys = HashSet<String>()
        for (a in doc.select("ul.tags-box li.tags a[href]")) {
            val href = a.attrOrNull("href") ?: continue
            val key = SORT_TAG_REGEX.find(href)?.groupValues?.get(1)?.takeIf { it.isNotEmpty() } ?: continue
            val tagTitle = a.selectFirst("span.tags-txt")?.textOrNull()?.trim()?.takeIf { it.isNotEmpty() }
                ?: a.attrOrNull("title")?.trim()?.takeIf { it.isNotEmpty() }
                ?: a.textOrNull()?.trim()?.takeIf { it.isNotEmpty() }
                ?: continue
            if (seenTagKeys.add(key)) {
                tags += ContentTag(tagTitle, key, source)
            }
        }
        val scoreText = doc.selectFirst("div.comic-item span.ift-xing.score")?.textOrNull()?.trim()
            ?: doc.selectFirst("span.ift-xing.score")?.textOrNull()?.trim()
        val score = scoreText?.let { SCORE_REGEX.find(it)?.value?.toFloatOrNull() }
        val rating = if (score != null && score > 0f) {
            (score / 10f).coerceIn(0f, 1f)
        } else {
            RATING_UNKNOWN
        }
        return ZymkDetails(
            title = title,
            author = author,
            coverUrl = cover,
            description = description,
            state = state,
            tags = tags,
            rating = rating,
        )
    }

    internal fun parseChapterList(doc: Document, comicId: String): List<ContentChapter> {
        val seenPaths = HashSet<String>()
        val chapters = ArrayList<ContentChapter>()
        for (item in doc.select("ul.chapterlist li.item")) {
            val a = item.selectFirst("a.chapterBtn") ?: item.selectFirst("a[href]") ?: continue
            val path = toChapterPath(a.attrOrNull("href") ?: continue, comicId) ?: continue
            if (!seenPaths.add(path)) {
                continue
            }
            val title = a.attrOrNull("title")?.trim()?.takeIf { it.isNotEmpty() }
                ?: a.selectFirst(".ellipsis")?.textOrNull()?.trim()?.takeIf { it.isNotEmpty() }
                ?: a.textOrNull()?.trim()?.takeIf { it.isNotEmpty() }
                ?: continue
            val uploadDate = (item.attrOrNull("data-uptime") ?: a.attrOrNull("data-uptime"))
                ?.toLongOrNull()
                ?.takeIf { it > 0L }
                ?: 0L
            chapters += ContentChapter(
                id = generateUid(path),
                title = title,
                number = 0f,
                volume = 0,
                url = path,
                scanlator = null,
                uploadDate = uploadDate,
                branch = null,
                source = source,
            )
        }
        return chapters.asReversed().mapIndexed { index, chapter ->
            chapter.copy(number = (index + 1).toFloat())
        }
    }

    private fun toChapterPath(href: String, comicId: String): String? {
        val clean = href.substringBefore('?').substringBefore('#').trim()
        val chapterId = CHAPTER_HREF_REGEX.find(clean)?.groupValues?.get(1)?.takeIf { it.isNotEmpty() }
            ?: return null
        return "/$comicId/$chapterId.html"
    }

    private fun extractComicId(rawUrl: String): String? {
        val clean = rawUrl.substringBefore('?').substringBefore('#').trim().trimEnd('/')
        return COMIC_PATH_REGEX.find(clean)?.groupValues?.get(1)?.takeIf { it.isNotEmpty() }
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val url = chapter.url.toAbsoluteUrl(domain)
        val html = webClient.httpGet(url, getRequestHeaders()).parseRaw()
        return parseChapterPages(html, url)
    }

    internal fun parseChapterPages(html: String, chapterUrl: String): List<ContentPage> {
        val block = extractCrInitBlock(html, chapterUrl)
        val isVip = requireIntField(block, FIELD_IS_VIP, chapterUrl)
        val price = requireDoubleField(block, FIELD_PRICE, chapterUrl)
        val downloadPrice = requireDoubleField(block, FIELD_DOWNLOAD_PRICE, chapterUrl)
        val chargeLevel = requireIntField(block, FIELD_CHARGE_LEVEL, chapterUrl)
        if (isVip != 0 || price > 0.0 || downloadPrice > 0.0 || chargeLevel > 0) {
            throw ParseException("知音漫客：该章节为付费/会员章节，不支持绕过权限控制", chapterUrl)
        }
        val rawAddress = requireStringField(block, FIELD_CHAPTER_ADDR_ORIGINAL, chapterUrl)
        val imageSuffix = requireStringField(block, FIELD_IMAGE_SUFFIX, chapterUrl)
        val comicSize = requireStringField(block, FIELD_COMIC_SIZE, chapterUrl)
        val host = requireStringField(block, FIELD_DOMAIN, chapterUrl)
            .trim()
            .removePrefix("https://")
            .removePrefix("http://")
            .trim('/')
        if (host.isEmpty()) {
            throw ParseException("知音漫客：章节页的图片域名无效", chapterUrl)
        }
        val startVar = extractIntField(block, FIELD_START_VAR)
            ?: throw ParseException("知音漫客：章节页缺少 start_var 字段", chapterUrl)
        val endVar = extractIntField(block, FIELD_END_VAR)
            ?: throw ParseException("知音漫客：章节页缺少 end_var 字段", chapterUrl)
        val pageCount = endVar.toLong() - startVar.toLong() + 1L
        if (startVar < 1 || pageCount <= 0L || pageCount > MAX_PAGES_PER_CHAPTER) {
            throw ParseException("知音漫客：章节页图片页码范围无效（$startVar-$endVar）", chapterUrl)
        }
        val address = rawAddress.trim().trimStart('/').trimEnd('/')
        if (address.isEmpty()) {
            throw ParseException("知音漫客：章节页缺少有效的 chapter_addr_original 字段", chapterUrl)
        }
        val normalizedAddress = "$address/"
        val baseUrl = "https://mhpic.$host/comic/${encodeUrlPath(normalizedAddress)}"
        val chapterKey = extractLongField(block, FIELD_CHAPTER_ID)?.toString()
            ?: chapterUrl.substringAfterLast('/').substringBefore('?').substringBefore('#').ifEmpty { chapterUrl }
        return (startVar..endVar).mapIndexed { index, pageNumber ->
            ContentPage(
                id = generateUid("$chapterKey#$index"),
                url = "$baseUrl$pageNumber$imageSuffix$comicSize",
                preview = null,
                source = source,
            )
        }
    }

    internal fun encodeUrlPath(path: String): String = buildString {
        var index = 0
        while (index < path.length) {
            val codePoint = path.codePointAt(index)
            val charCount = Character.charCount(codePoint)
            when {
                codePoint == '/'.code -> append('/')
                codePoint < 128 && (codePoint in 'a'.code..'z'.code ||
                    codePoint in 'A'.code..'Z'.code ||
                    codePoint in '0'.code..'9'.code ||
                    codePoint == '-'.code ||
                    codePoint == '.'.code ||
                    codePoint == '_'.code ||
                    codePoint == '~'.code) -> append(codePoint.toChar())
                else -> {
                    val bytes = String(Character.toChars(codePoint)).toByteArray(Charsets.UTF_8)
                    for (byte in bytes) {
                        val value = byte.toInt() and 0xFF
                        append('%')
                        append(HEX_DIGITS[value ushr 4])
                        append(HEX_DIGITS[value and 0x0F])
                    }
                }
            }
            index += charCount
        }
    }

    private fun extractCrInitBlock(html: String, requestUrl: String): String {
        val initIndex = html.indexOf(CR_INIT_MARKER)
        if (initIndex < 0) {
            throw ParseException("知音漫客：章节页缺少 __cr.init 配置，章节可能不存在或页面结构已变化", requestUrl)
        }
        val braceStart = html.indexOf('{', initIndex + CR_INIT_MARKER.length)
        if (braceStart < 0) {
            throw ParseException("知音漫客：章节页 __cr.init 配置缺少对象起始", requestUrl)
        }
        var depth = 0
        var quote: Char? = null
        var escaped = false
        var braceEnd = -1
        for (i in braceStart until html.length) {
            val c = html[i]
            if (quote != null) {
                if (escaped) {
                    escaped = false
                } else if (c == '\\') {
                    escaped = true
                } else if (c == quote) {
                    quote = null
                }
                continue
            }
            when (c) {
                '"', '\'' -> quote = c
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) {
                        braceEnd = i
                        break
                    }
                }
            }
        }
        if (braceEnd < 0) {
            throw ParseException("知音漫客：章节页 __cr.init 配置不完整", requestUrl)
        }
        return html.substring(braceStart, braceEnd + 1)
    }

    private fun extractStringField(block: String, name: String): String? {
        findQuotedField(block, name, '"')?.let { return unescapeJsString(it) }
        findQuotedField(block, name, '\'')?.let { return unescapeJsString(it) }
        return null
    }

    private fun extractNumberRaw(block: String, name: String): String? {
        var boundary = 0
        while (boundary < block.length) {
            if (boundary == 0 || block[boundary] == ',' || block[boundary] == '{') {
                val valueStart = matchFieldValueStart(block, name, boundary)
                if (valueStart != null && valueStart < block.length) {
                    val first = block[valueStart]
                    if (first == '"' || first == '\'') {
                        parseQuotedField(block, valueStart, first)?.let { return unescapeJsString(it) }
                    } else {
                        parseJsNumberToken(block, valueStart)?.let { return it }
                    }
                }
            }
            boundary++
        }
        return null
    }

    private fun findQuotedField(block: String, name: String, quote: Char): String? {
        var boundary = 0
        while (boundary < block.length) {
            if (boundary == 0 || block[boundary] == ',' || block[boundary] == '{') {
                val valueStart = matchFieldValueStart(block, name, boundary)
                if (valueStart != null && valueStart < block.length && block[valueStart] == quote) {
                    parseQuotedField(block, valueStart, quote)?.let { return it }
                }
            }
            boundary++
        }
        return null
    }

    // 纯字符扫描，避免 Java Pattern 的 alternation 重复在长字符串上递归爆栈。
    private fun matchFieldValueStart(block: String, name: String, boundary: Int): Int? {
        var index = boundary
        if (index < block.length && (block[index] == ',' || block[index] == '{')) {
            index++
        }
        while (index < block.length && isRegexWhitespace(block[index])) {
            index++
        }
        if (!block.startsWith(name, index)) {
            return null
        }
        index += name.length
        while (index < block.length && isRegexWhitespace(block[index])) {
            index++
        }
        if (index >= block.length || block[index] != ':') {
            return null
        }
        index++
        while (index < block.length && isRegexWhitespace(block[index])) {
            index++
        }
        return index
    }

    private fun parseQuotedField(block: String, quoteStart: Int, quote: Char): String? {
        val contentStart = quoteStart + 1
        var index = contentStart
        while (index < block.length) {
            val c = block[index]
            when {
                c == quote -> return block.substring(contentStart, index)
                c == '\\' -> {
                    if (index + 1 >= block.length || isRegexLineTerminator(block[index + 1])) {
                        return null
                    }
                    index += 2
                }
                else -> index++
            }
        }
        return null
    }

    private fun parseJsNumberToken(block: String, start: Int): String? {
        var index = start
        if (index < block.length && block[index] == '-') {
            index++
        }
        val digitsStart = index
        while (index < block.length && block[index] in '0'..'9') {
            index++
        }
        if (index == digitsStart) {
            return null
        }
        if (index + 1 < block.length && block[index] == '.' && block[index + 1] in '0'..'9') {
            index += 2
            while (index < block.length && block[index] in '0'..'9') {
                index++
            }
        }
        return block.substring(start, index)
    }

    private fun isRegexWhitespace(c: Char): Boolean =
        c == ' ' || c == '\t' || c == '\n' || c == '\u000B' || c == '\u000C' || c == '\r'

    private fun isRegexLineTerminator(c: Char): Boolean =
        c == '\n' || c == '\r' || c == '\u0085' || c == '\u2028' || c == '\u2029'

    private fun extractLongField(block: String, name: String): Long? =
        extractNumberRaw(block, name)?.toLongOrNull()

    private fun extractIntField(block: String, name: String): Int? =
        extractNumberRaw(block, name)?.toIntOrNull()

    private fun extractDoubleField(block: String, name: String): Double? =
        extractNumberRaw(block, name)?.toDoubleOrNull()

    private fun requireStringField(block: String, name: String, requestUrl: String): String =
        extractStringField(block, name)?.takeIf { it.isNotBlank() }
            ?: throw ParseException("知音漫客：章节页缺少 $name 字段", requestUrl)

    private fun requireIntField(block: String, name: String, requestUrl: String): Int =
        extractIntField(block, name)
            ?: throw ParseException("知音漫客：章节页缺少有效的 $name 计费字段，无法判断章节权限", requestUrl)

    private fun requireDoubleField(block: String, name: String, requestUrl: String): Double =
        extractDoubleField(block, name)
            ?: throw ParseException("知音漫客：章节页缺少有效的 $name 计费字段，无法判断章节权限", requestUrl)

    private fun unescapeJsString(raw: String): String {
        if (!raw.contains('\\')) {
            return raw
        }
        val result = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c != '\\' || i + 1 >= raw.length) {
                result.append(c)
                i++
                continue
            }
            val next = raw[i + 1]
            when (next) {
                'n' -> { result.append('\n'); i += 2 }
                'r' -> { result.append('\r'); i += 2 }
                't' -> { result.append('\t'); i += 2 }
                'b' -> { result.append('\b'); i += 2 }
                'f' -> { result.append('\u000C'); i += 2 }
                'u' -> {
                    val hex = if (i + 6 <= raw.length) raw.substring(i + 2, i + 6) else ""
                    if (hex.length == 4 && hex.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) {
                        result.append(hex.toInt(16).toChar())
                        i += 6
                    } else {
                        result.append(next)
                        i += 2
                    }
                }
                else -> { result.append(next); i += 2 }
            }
        }
        return result.toString()
    }

    private data class ZymkListPayload(
        val totalPage: Int,
        val currentPage: Int,
        val items: List<Content>,
    )

    internal data class ZymkDetails(
        val title: String,
        val author: String?,
        val coverUrl: String?,
        val description: String?,
        val state: ContentState?,
        val tags: Set<ContentTag>,
        val rating: Float,
    )

    companion object {
        private const val LIST_PAGE_SIZE = 30
        private const val API_LIST_PATH = "/apinew/getsortlist_new"
        private const val ALL_TYPE = "all"
        private const val STATE_ONGOING_TYPE = "23"
        private const val STATE_FINISHED_TYPE = "24"
        private const val SORT_CLICK = "click"
        private const val SORT_SCORE = "score"
        private const val SORT_DATE = "date"
        private const val TAG_GROUP_CATEGORY = "分类"
        private const val STATE_ONGOING_TEXT = "连载"
        private const val STATE_FINISHED_TEXT = "完结"
        private const val PLACEHOLDER_IMAGE_MARKER = "space.gif"
        private const val COVER_ID_DIGITS = 9
        private const val HTTP_INTERNAL_ERROR = 500
        private const val MAX_PAGES_PER_CHAPTER = 1000
        private const val CR_INIT_MARKER = "__cr.init("
        private const val FIELD_IS_VIP = "is_vip"
        private const val FIELD_PRICE = "price"
        private const val FIELD_DOWNLOAD_PRICE = "download_price"
        private const val FIELD_CHARGE_LEVEL = "charge_level"
        private const val FIELD_CHAPTER_ADDR_ORIGINAL = "chapter_addr_original"
        private const val FIELD_IMAGE_SUFFIX = "image_suffix"
        private const val FIELD_COMIC_SIZE = "comic_size"
        private const val FIELD_DOMAIN = "domain"
        private const val FIELD_START_VAR = "start_var"
        private const val FIELD_END_VAR = "end_var"
        private const val FIELD_CHAPTER_ID = "chapter_id"

        private const val HEX_DIGITS = "0123456789ABCDEF"

        private val CATEGORIES = listOf(
            "全部" to "all",
            "热血" to "5",
            "搞笑" to "6",
            "玄幻" to "7",
            "生活" to "8",
            "恋爱" to "9",
            "动作" to "10",
            "战争" to "12",
            "历史" to "16",
            "穿越" to "17",
            "后宫" to "18",
            "都市" to "20",
            "漫改" to "22",
            "连载" to "23",
            "完结" to "24",
            "少男" to "25",
            "少女" to "26",
            "青年" to "27",
            "修真" to "53",
            "霸总" to "62",
            "古风" to "63",
            "游戏" to "64",
            "武侠" to "66",
        )

        private val CHAPTER_HREF_REGEX = Regex("""(?:^|/)(\d+)\.html$""")
        private val NUMERIC_TAG_KEY_REGEX = Regex("""[1-9]\d*""")
        private val SCORE_REGEX = Regex("""\d+(?:\.\d+)?""")
        private val COMIC_PATH_REGEX = Regex("""(?:^|/)(\d+)$""")
        private val SORT_TAG_REGEX = Regex("""/sort/([^/?#]+)\.html""")
    }
}
