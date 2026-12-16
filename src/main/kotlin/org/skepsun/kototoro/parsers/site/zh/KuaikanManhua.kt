package org.skepsun.kototoro.parsers.site.zh

import okhttp3.Headers
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentSourceParser
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.core.PagedContentParser
import org.skepsun.kototoro.parsers.exception.AuthRequiredException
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
import org.skepsun.kototoro.parsers.model.ContentTagGroup
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid
import org.skepsun.kototoro.parsers.util.json.getBooleanOrDefault
import org.skepsun.kototoro.parsers.util.json.getIntOrDefault
import org.skepsun.kototoro.parsers.util.json.getLongOrDefault
import org.skepsun.kototoro.parsers.util.json.getStringOrNull
import org.skepsun.kototoro.parsers.util.parseRaw
import org.skepsun.kototoro.parsers.util.toAbsoluteUrl
import org.skepsun.kototoro.parsers.util.urlEncoded
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.EnumSet
import java.util.Locale

// 快看漫画（www.kuaikanmanhua.com）—— 国内漫画平台，网页是 Nuxt 服务端内联数据。
//
// 站点协议（2026-12 实测，只使用公开页面，不绕过任何付费/会员限制）：
// - 列表：/tag/{题材id}?region=1&pays=0&state=0|1|2&sort=2|3&page=N。
//   sort=2 是「人气」（站点默认），sort=3 是「新上架」（按最近更新排序，映射为 UPDATED）。
//   state=0 是「全部」，state=1 是「连载中」（ONGOING），state=2 是「已完结」（FINISHED）。
//   作品数据在 <script>window.__NUXT__=(function(...){...}(...))</script> 的 data[0].dataList 里。
//   dataList 为空表示翻到末尾，返回空列表。
// - 搜索：api.kkmh.com/v1/search/topic?q=...&since=<offset>&size=20（独立 API 域名，公开接口）。
//   结果只在 data.hit 里；查不到时 hit 为空，不能把其它推荐字段包装成搜索结果。
// - 详情：/web/topic/{topicId}/。data[0].topicInfo 保存作品信息，data[0].comics（或
//   res.data.topic_info.comics）是章节目录。目录里 locked / need_vip / is_pay_comic /
//   is_vip_exclusive 标记的章节需要购买或会员，这里保留在目录里并给标题加锁前缀，不读取内容。
// - 阅读页：/webs/comic-next/{comicId}。data[0].comicInfo.comicImages（或
//   res.data.comic_info.comic_images 兜底）给出图片；优先 url1280，再退回 url，图片 CDN 需要
//   Referer 为对应章节页。
// - 登录：站点有账号体系，但公开列表、搜索和免费章节无需登录；登录只影响付费/会员章节，
//   按任务要求不绕过付费墙，因此不实现登录，锁定章节统一抛 AuthRequiredException。
@ContentSourceParser("KUAIKAN", "快看漫画", "zh", type = ContentType.MANGA)
internal class KuaikanManhua(context: ContentLoaderContext) :
    PagedContentParser(
        context,
        ContentParserSource.KUAIKAN,
        pageSize = LIST_PAGE_SIZE,
        searchPageSize = SEARCH_PAGE_SIZE,
    ) {

    override val configKeyDomain = ConfigKey.Domain("www.kuaikanmanhua.com")

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

    override val availableSortOrders: Set<SortOrder> =
        EnumSet.of(SortOrder.POPULARITY, SortOrder.UPDATED)

    override val defaultSortOrder: SortOrder = SortOrder.POPULARITY

    override val filterCapabilities: ContentListFilterCapabilities
        get() = ContentListFilterCapabilities(
            isSearchSupported = true,
            isMultipleTagsSupported = false,
            isTagsExclusionSupported = false,
            isSearchWithFiltersSupported = false,
        )

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override fun getRequestHeaders(): Headers = super.getRequestHeaders().newBuilder()
        .add("Referer", "$baseUrl/")
        .add("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        .add("Accept-Language", "zh-CN,zh;q=0.9")
        .build()

    override suspend fun getFilterOptions(): ContentListFilterOptions {
        val tags = TAGS.mapTo(LinkedHashSet()) { (id, title) ->
            ContentTag(title, id, source)
        }
        return ContentListFilterOptions(
            availableTags = tags,
            tagGroups = listOf(ContentTagGroup("题材", tags)),
            availableStates = EnumSet.of(ContentState.ONGOING, ContentState.FINISHED),
        )
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        val query = filter.query?.trim().orEmpty()
        if (query.isNotEmpty()) {
            val url = buildSearchUrl(page, query)
            val raw = webClient.httpGet(url, getRequestHeaders()).parseRaw()
            return parseSearchJson(raw, url)
        }
        val url = buildListUrl(page, order, filter)
        val html = webClient.httpGet(url, getRequestHeaders()).parseRaw()
        return parseListPage(html, url)
    }

    internal fun buildListUrl(page: Int, order: SortOrder, filter: ContentListFilter): String {
        val query = filter.query?.trim().orEmpty()
        if (query.isNotEmpty()) {
            return buildSearchUrl(page, query)
        }
        val genre = resolveGenre(filter)
        val state = resolveState(filter)
        return "$baseUrl/tag/$genre?region=1&pays=0&state=$state&sort=${resolveSort(order)}&page=$page"
    }

    internal fun buildSearchUrl(page: Int, query: String): String {
        val since = (page - 1).coerceAtLeast(0) * SEARCH_PAGE_SIZE
        return "$SEARCH_API?q=${query.trim().urlEncoded()}&since=$since&size=$SEARCH_PAGE_SIZE"
    }

    internal fun parseListPage(html: String, url: String): List<Content> {
        val payload = parsePageData(html, url)
        val dataList = payload.optJSONArray("dataList")
            ?: throw ParseException(
                shortMessage = "快看漫画：列表页缺少 dataList 字段",
                url = url,
            )
        val result = ArrayList<Content>(dataList.length())
        for (i in 0 until dataList.length()) {
            val item = dataList.optJSONObject(i) ?: continue
            val content = parseListItem(item) ?: continue
            result += content
        }
        if (dataList.length() > 0 && result.isEmpty()) {
            throw ParseException(
                shortMessage = "快看漫画：列表条目缺少可识别的作品信息",
                url = url,
            )
        }
        return result
    }

    internal fun parseSearchJson(raw: String, url: String): List<Content> {
        val root = try {
            JSONObject(raw)
        } catch (e: JSONException) {
            throw ParseException(
                shortMessage = "快看漫画：搜索接口返回了无法解析的 JSON",
                url = url,
                cause = e,
            )
        }
        val code = root.getIntOrDefault("code", HTTP_OK)
        if (root.has("code") && code != HTTP_OK) {
            throw ParseException(
                shortMessage = "快看漫画：搜索接口返回状态码 $code",
                url = url,
            )
        }
        val data = root.optJSONObject("data") ?: throw ParseException(
            shortMessage = "快看漫画：搜索接口缺少 data 字段",
            url = url,
        )
        val hit = data.optJSONArray("hit") ?: throw ParseException(
            shortMessage = "快看漫画：搜索接口缺少 hit 字段",
            url = url,
        )
        val result = ArrayList<Content>(hit.length())
        for (i in 0 until hit.length()) {
            val item = hit.optJSONObject(i) ?: continue
            val content = parseSearchHit(item) ?: continue
            result += content
        }
        return result
    }

    override suspend fun getDetails(manga: Content): Content {
        val topicId = extractTopicId(manga.url) ?: throw ParseException(
            shortMessage = "快看漫画：作品地址无法识别",
            url = manga.publicUrl,
        )
        val url = "$baseUrl/web/topic/$topicId/"
        val html = webClient.httpGet(url, getRequestHeaders()).parseRaw()
        return parseDetailsPage(html, url, manga)
    }

    internal fun parseDetailsPage(html: String, url: String, manga: Content? = null): Content {
        val payload = parsePageData(html, url)
        val resData = payload.optJSONObject("res")?.optJSONObject("data")
        val topicInfo = payload.optJSONObject("topicInfo")
            ?: resData?.optJSONObject("topic_info")
            ?: throw ParseException(
                shortMessage = "快看漫画：详情页缺少作品信息（topicInfo）",
                url = url,
            )
        val topicId = topicInfo.getLongOrDefault("id", 0L).takeIf { it > 0L }
            ?: extractTopicId(url)
            ?: throw ParseException(
                shortMessage = "快看漫画：详情页缺少作品 ID",
                url = url,
            )
        val title = topicInfo.getStringOrNull("title")?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw ParseException(
                shortMessage = "快看漫画：详情页缺少作品标题",
                url = url,
            )
        val topicPath = topicPath(topicId)
        val chapterArray = payload.optJSONArray("comics")
            ?: payload.optJSONArray("comicList")
            ?: topicInfo.optJSONArray("comics")
            ?: resData?.optJSONObject("topic_info")?.optJSONArray("comics")
            ?: resData?.optJSONArray("comics")
            ?: throw ParseException(
                shortMessage = "快看漫画：详情页缺少章节列表",
                url = url,
            )
        val chapters = ArrayList<ContentChapter>(chapterArray.length())
        for (i in 0 until chapterArray.length()) {
            val item = chapterArray.optJSONObject(i) ?: continue
            val chapterId = item.getLongOrDefault("id", 0L).takeIf { it > 0L } ?: continue
            val rawTitle = item.getStringOrNull("title")?.trim().orEmpty()
            val fallbackTitle = "第${i + 1}话"
            val chapterTitle = rawTitle.ifEmpty { fallbackTitle }
            val locked = item.isLockedChapter()
            val displayTitle = if (locked && !chapterTitle.startsWith(LOCK_PREFIX)) {
                LOCK_PREFIX + chapterTitle
            } else {
                chapterTitle
            }
            val chapterPath = chapterPath(chapterId)
            chapters += ContentChapter(
                id = generateUid(chapterPath),
                title = displayTitle,
                number = (i + 1).toFloat(),
                volume = 0,
                url = chapterPath,
                scanlator = null,
                uploadDate = parseChapterDate(item.getStringOrNull("created_at")),
                branch = null,
                source = source,
            )
        }
        val verticalCover = normalizeImageUrl(topicInfo.getStringOrNull("vertical_image_url"))
        val cover = normalizeImageUrl(topicInfo.getStringOrNull("cover_image_url"))
        val fallbackCover = normalizeImageUrl(topicInfo.getStringOrNull("image_url"))
        val authors = authorsOf(topicInfo)
        val tags = parseTags(topicInfo.opt("tags"))
        val state = parseState(topicInfo.getStringOrNull("update_status"))
            ?: parseState(topicInfo.getStringOrNull("state"))
        val description = topicInfo.getStringOrNull("description")?.trim()?.takeIf { it.isNotEmpty() }
        val parsed = Content(
            id = generateUid(topicPath),
            title = title,
            altTitles = emptySet(),
            url = topicPath,
            publicUrl = topicPath.toAbsoluteUrl(domain),
            rating = RATING_UNKNOWN,
            contentRating = ContentRating.SAFE,
            coverUrl = verticalCover ?: cover ?: fallbackCover,
            tags = tags,
            state = state,
            authors = authors,
            largeCoverUrl = cover ?: verticalCover ?: fallbackCover,
            description = description,
            chapters = chapters,
            source = source,
        )
        if (manga == null) {
            return parsed
        }
        return manga.copy(
            id = parsed.id,
            title = parsed.title,
            url = parsed.url,
            publicUrl = parsed.publicUrl,
            coverUrl = parsed.coverUrl ?: manga.coverUrl ?: manga.largeCoverUrl,
            tags = parsed.tags,
            state = parsed.state ?: manga.state,
            authors = parsed.authors,
            largeCoverUrl = parsed.largeCoverUrl ?: manga.largeCoverUrl ?: manga.coverUrl,
            description = parsed.description ?: manga.description,
            chapters = parsed.chapters,
        )
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val comicId = extractComicId(chapter.url) ?: throw ParseException(
            shortMessage = "快看漫画：章节地址无法识别",
            url = chapter.url.toAbsoluteUrl(domain),
        )
        val pageUrl = "$baseUrl/webs/comic-next/$comicId"
        val html = webClient.httpGet(pageUrl, getRequestHeaders()).parseRaw()
        return parseChapterPayload(html, pageUrl, comicId)
    }

    internal fun parseChapterPayload(html: String, pageUrl: String, comicId: Long): List<ContentPage> {
        val payload = parsePageData(html, pageUrl)
        val res = payload.optJSONObject("res")
        val resData = res?.optJSONObject("data")
        val topInfo = payload.optJSONObject("comicInfo") ?: payload.optJSONObject("comic_info")
        val nestedInfo = resData?.optJSONObject("comicInfo")
            ?: resData?.optJSONObject("comic_info")
        val status = payload.getIntOrDefault("status", HTTP_OK)
        val resCode = res?.getIntOrDefault("code", HTTP_OK) ?: HTTP_OK
        if (listOfNotNull(topInfo, nestedInfo).any { it.isLockedChapter() } ||
            isLockedStatus(status) ||
            isLockedStatus(resCode)
        ) {
            throw AuthRequiredException(source)
        }
        val effectiveStatus = if (status != HTTP_OK && status != 0) status else resCode
        if (effectiveStatus != HTTP_OK && effectiveStatus != 0) {
            throw ParseException(
                shortMessage = "快看漫画：章节接口返回状态 $effectiveStatus（可能需要付费或会员权限）",
                url = pageUrl,
            )
        }
        val images = listOfNotNull(topInfo, nestedInfo)
            .mapNotNull { it.optJSONArray("comicImages") ?: it.optJSONArray("comic_images") }
            .firstOrNull { it.length() > 0 }
        if (images == null) {
            throw ParseException(
                shortMessage = "快看漫画：该章节没有可阅读的图片（可能需要付费或会员权限）",
                url = pageUrl,
            )
        }
        val pages = ArrayList<ContentPage>(images.length())
        val referer = pageUrl
        for (i in 0 until images.length()) {
            val image = images.optJSONObject(i) ?: continue
            val imageUrl = normalizeImageUrl(image.getStringOrNull("url1280"))
                ?: normalizeImageUrl(image.getStringOrNull("url"))
                ?: continue
            pages += ContentPage(
                id = generateUid("${chapterPath(comicId)}#$i"),
                url = imageUrl,
                preview = null,
                headers = mapOf("Referer" to referer),
                source = source,
            )
        }
        if (pages.isEmpty()) {
            throw ParseException(
                shortMessage = "快看漫画：该章节的图片地址为空（可能需要付费或会员权限）",
                url = pageUrl,
            )
        }
        return pages
    }

    private fun parsePageData(html: String, url: String): JSONObject = try {
        KuaikanNuxtPayload.parsePageData(html)
    } catch (e: KuaikanPayloadException) {
        throw ParseException(
            shortMessage = "快看漫画：网页数据解析失败：${e.message}",
            url = url,
            cause = e,
        )
    } catch (e: JSONException) {
        throw ParseException(
            shortMessage = "快看漫画：网页数据解析失败：${e.message}",
            url = url,
            cause = e,
        )
    }

    private fun parseListItem(item: JSONObject): Content? {
        val id = item.getLongOrDefault("id", 0L).takeIf { it > 0L } ?: return null
        val title = item.getStringOrNull("title")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val path = topicPath(id)
        val verticalCover = normalizeImageUrl(item.getStringOrNull("vertical_image_url"))
        val cover = normalizeImageUrl(item.getStringOrNull("cover_image_url"))
        val fallbackCover = normalizeImageUrl(item.getStringOrNull("image_url"))
        val tags = parseTags(item.opt("category") ?: item.opt("tags"))
        return Content(
            id = generateUid(path),
            title = title,
            altTitles = emptySet(),
            url = path,
            publicUrl = path.toAbsoluteUrl(domain),
            rating = RATING_UNKNOWN,
            contentRating = ContentRating.SAFE,
            coverUrl = verticalCover ?: cover ?: fallbackCover,
            tags = tags,
            state = parseState(item.getStringOrNull("update_status")),
            authors = authorsOf(item),
            largeCoverUrl = cover ?: verticalCover ?: fallbackCover,
            description = item.getStringOrNull("description")?.trim()?.takeIf { it.isNotEmpty() },
            chapters = null,
            source = source,
        )
    }

    private fun parseSearchHit(item: JSONObject): Content? {
        val id = item.getLongOrDefault("id", 0L).takeIf { it > 0L }
            ?: item.getLongOrDefault("topic_id", 0L).takeIf { it > 0L }
            ?: return null
        val title = item.getStringOrNull("title")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val path = topicPath(id)
        val verticalCover = normalizeImageUrl(item.getStringOrNull("vertical_image_url"))
        val cover = normalizeImageUrl(item.getStringOrNull("cover_image_url"))
        val fallbackCover = normalizeImageUrl(item.getStringOrNull("image_url"))
        val tags = parseTags(item.opt("category") ?: item.opt("tags"))
        return Content(
            id = generateUid(path),
            title = title,
            altTitles = emptySet(),
            url = path,
            publicUrl = path.toAbsoluteUrl(domain),
            rating = RATING_UNKNOWN,
            contentRating = ContentRating.SAFE,
            coverUrl = verticalCover ?: cover ?: fallbackCover,
            tags = tags,
            state = parseState(item.getStringOrNull("update_status")),
            authors = authorsOf(item),
            largeCoverUrl = cover ?: verticalCover ?: fallbackCover,
            description = item.getStringOrNull("description")?.trim()?.takeIf { it.isNotEmpty() },
            chapters = null,
            source = source,
        )
    }

    private fun resolveGenre(filter: ContentListFilter): String {
        val tag = filter.tags.firstOrNull() ?: return "0"
        val key = tag.key.trim()
        return TAGS.firstOrNull { it.first == key || it.second == key }?.first
            ?: TAGS.firstOrNull { it.second == tag.title.trim() }?.first
            ?: "0"
    }

    private fun resolveSort(order: SortOrder): String = when (order) {
        SortOrder.UPDATED -> SORT_NEW
        else -> SORT_POPULAR
    }

    private fun resolveState(filter: ContentListFilter): String {
        val states = filter.states
        val ongoing = ContentState.ONGOING in states
        val finished = ContentState.FINISHED in states
        return when {
            ongoing && !finished -> STATE_ONGOING
            finished && !ongoing -> STATE_FINISHED
            else -> STATE_ALL
        }
    }

    private fun authorsOf(item: JSONObject): Set<String> {
        val authors = LinkedHashSet<String>()
        item.getStringOrNull("author_name")?.trim()?.takeIf { it.isNotEmpty() }?.let(authors::add)
        item.optJSONObject("user")?.getStringOrNull("nickname")?.trim()
            ?.takeIf { it.isNotEmpty() }?.let(authors::add)
        return authors
    }

    private fun parseTags(value: Any?): Set<ContentTag> {
        val tags = LinkedHashSet<ContentTag>()
        fun addTitle(raw: String?) {
            val title = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return
            tags += ContentTag(title, title, source)
        }
        when (value) {
            is JSONArray -> {
                for (i in 0 until value.length()) {
                    when (val item = value.opt(i)) {
                        is String -> addTitle(item)
                        is JSONObject -> {
                            val title = item.getStringOrNull("title")
                                ?: item.getStringOrNull("name")
                                ?: item.getStringOrNull("tag_name")
                            addTitle(title)
                        }
                    }
                }
            }
            is JSONObject -> addTitle(
                value.getStringOrNull("title") ?: value.getStringOrNull("name"),
            )
            is String -> value.split(',', '，', '|').forEach(::addTitle)
        }
        return tags
    }

    private fun parseState(raw: String?): ContentState? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) {
            return null
        }
        return when {
            value.contains("完结") -> ContentState.FINISHED
            value.contains("连载") -> ContentState.ONGOING
            else -> null
        }
    }

    private fun parseChapterDate(raw: String?): Long {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) {
            return 0L
        }
        value.toLongOrNull()?.let { timestamp ->
            return when {
                timestamp <= 0L -> 0L
                timestamp < 100_000_000_000L -> timestamp * 1000L
                else -> timestamp
            }
        }
        val normalized = value.replace('/', '-')
        val patterns = listOf(
            "yyyy-MM-dd HH:mm:ss",
            "yyyy-MM-dd HH:mm",
            "yyyy-MM-dd",
            "yy-MM-dd",
        )
        for (pattern in patterns) {
            val parsed = runCatching {
                SimpleDateFormat(pattern, Locale.ENGLISH).apply { isLenient = false }
                    .parse(normalized)?.time
            }.getOrNull()
            if (parsed != null && parsed > 0L) {
                return parsed
            }
        }
        val monthDay = Regex("""^(\d{1,2})-(\d{1,2})$""").find(normalized)
        if (monthDay != null) {
            val month = monthDay.groupValues[1].toIntOrNull() ?: return 0L
            val day = monthDay.groupValues[2].toIntOrNull() ?: return 0L
            val calendar = Calendar.getInstance()
            calendar.clear()
            calendar.set(calendar.get(Calendar.YEAR), month - 1, day)
            return calendar.timeInMillis
        }
        return 0L
    }

    private fun normalizeImageUrl(raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty() || value.startsWith("javascript:", ignoreCase = true)) {
            return null
        }
        return when {
            value.startsWith("https://") || value.startsWith("http://") -> value
            value.startsWith("//") -> "https:$value"
            value.startsWith('/') -> baseUrl + value
            else -> null
        }
    }

    private fun topicPath(topicId: Long): String = "/web/topic/$topicId/"

    private fun chapterPath(chapterId: Long): String = "/webs/comic-next/$chapterId"

    private fun extractTopicId(raw: String): Long? {
        val match = TOPIC_ID_REGEX.find(raw.trim()) ?: return null
        return match.groupValues[1].toLongOrNull()
    }

    private fun extractComicId(raw: String): Long? {
        val match = CHAPTER_ID_REGEX.find(raw.trim()) ?: return null
        return match.groupValues[1].toLongOrNull()
    }

    private fun JSONObject.isLockedChapter(): Boolean {
        if (getBooleanOrDefault("locked", false) ||
            getBooleanOrDefault("need_vip", false) ||
            getBooleanOrDefault("needVip", false) ||
            getBooleanOrDefault("is_pay_comic", false) ||
            getBooleanOrDefault("isPayComic", false) ||
            getBooleanOrDefault("is_vip_exclusive", false) ||
            getBooleanOrDefault("isVipExclusive", false)
        ) {
            return true
        }
        val lockedCode = getIntOrDefault("locked_code", HTTP_OK)
        return lockedCode != 0 && lockedCode != HTTP_OK
    }

    private fun isLockedStatus(status: Int): Boolean =
        status == STATUS_PAY_LOCKED || status == STATUS_VIP_LOCKED

    private val baseUrl: String
        get() = "https://$domain"

    private companion object {
        const val LIST_PAGE_SIZE = 42
        const val SEARCH_PAGE_SIZE = 20
        const val SEARCH_API = "https://api.kkmh.com/v1/search/topic"
        const val HTTP_OK = 200
        const val STATUS_PAY_LOCKED = 10103
        const val STATUS_VIP_LOCKED = 10105
        const val SORT_POPULAR = "2"
        const val SORT_NEW = "3"
        const val STATE_ALL = "0"
        const val STATE_ONGOING = "1"
        const val STATE_FINISHED = "2"
        const val LOCK_PREFIX = "🔒 "

        val TOPIC_ID_REGEX = Regex("""(?:^|/web/topic/)(\d+)/?(?:[?#].*)?$""")
        val CHAPTER_ID_REGEX = Regex("""(?:^|/(?:webs/comic-next|web/comic)/)(\d+)/?(?:[?#].*)?$""")

        val TAGS = listOf(
            "20" to "恋爱",
            "46" to "古风",
            "74" to "校园",
            "65" to "悬疑",
            "22" to "奇幻",
            "67" to "热血",
            "23" to "剧情",
            "71" to "搞笑",
        )
    }
}

private const val NUXT_MARKER = "window.__NUXT__"
private const val MAX_JS_DEPTH = 120
private const val MAX_ARRAY_CTOR_SIZE = 10_000
private const val MAX_ARRAY_CTOR_TOTAL = 10_000

/**
 * 轻量解析 `<script>window.__NUXT__=(function(a,b,...){...}(...))</script>`。
 *
 * 站点的 Nuxt payload 不是 JSON：参数里可能有 `Array(n)`/`void 0`，函数体先给参数对象/数组的属性赋值，
 * 最后返回真正的页面对象。这里实现只覆盖该 payload 用到的 JS 子集（字面量、对象、数组、一元运算、
 * `Array(n)`、函数定义与调用、属性/下标赋值），避免为单个站点引入 JS 引擎依赖。
 */
internal object KuaikanNuxtPayload {

    fun parse(html: String): JSONObject {
        var searchFrom = 0
        var lastError: KuaikanPayloadException? = null
        while (true) {
            val markerIndex = html.indexOf(NUXT_MARKER, searchFrom)
            if (markerIndex < 0) {
                break
            }
            searchFrom = markerIndex + NUXT_MARKER.length
            if (markerIndex > 0) {
                val before = html[markerIndex - 1]
                if (isIdentifierPart(before) || before == '.') {
                    continue
                }
            }
            var exprStart = markerIndex + NUXT_MARKER.length
            while (exprStart < html.length && html[exprStart].isWhitespace()) {
                exprStart++
            }
            if (exprStart >= html.length || html[exprStart] != '=') {
                continue
            }
            if (exprStart + 1 < html.length && html[exprStart + 1] == '=') {
                continue
            }
            exprStart++
            while (exprStart < html.length && html[exprStart].isWhitespace()) {
                exprStart++
            }
            try {
                return JsPayloadParser(html, exprStart).parseRoot()
            } catch (e: KuaikanPayloadException) {
                lastError = e
            }
        }
        if (lastError != null) {
            throw lastError
        }
        throw KuaikanPayloadException("快看漫画：未找到 window.__NUXT__ 数据")
    }

    fun parsePageData(html: String): JSONObject {
        val root = parse(html)
        val dataArray = root.optJSONArray("data")
        if (dataArray != null) {
            for (i in 0 until dataArray.length()) {
                val item = dataArray.optJSONObject(i)
                if (item != null) {
                    return item
                }
            }
        }
        root.optJSONObject("data")?.let { return it }
        if (root.has("dataList") || root.has("topicInfo") || root.has("comicInfo") || root.has("res")) {
            return root
        }
        throw KuaikanPayloadException("快看漫画：window.__NUXT__ 中缺少 data 页面数据")
    }
}

internal class KuaikanPayloadException(message: String) : IllegalArgumentException(message)

private fun isIdentifierStart(c: Char): Boolean =
    c == '_' || c == '$' || Character.isLetter(c)

private fun isIdentifierPart(c: Char): Boolean =
    isIdentifierStart(c) || Character.isDigit(c)

private fun failPayload(source: String, position: Int, message: String): Nothing {
    val start = (position - 40).coerceAtLeast(0)
    val end = (position + 80).coerceAtMost(source.length)
    val snippet = source.substring(start, end)
        .replace("\n", "\\n")
        .replace("\r", "\\r")
        .replace("\t", "\\t")
    throw KuaikanPayloadException("$message（位置 $position，上下文：$snippet）")
}

private enum class JsTokenKind {
    LBRACE, RBRACE, LBRACKET, RBRACKET, LPAREN, RPAREN,
    DOT, COMMA, SEMICOLON, COLON, EQUALS, BANG, PLUS, MINUS,
    STRING, NUMBER, IDENT, EOF,
}

private data class JsToken(
    val kind: JsTokenKind,
    val text: String,
    val value: Any?,
    val position: Int,
)

private class JsLexer(
    private val source: String,
    start: Int,
) {
    private var position: Int = start

    fun nextToken(): JsToken {
        skipWhitespaceAndComments()
        if (position >= source.length) {
            return JsToken(JsTokenKind.EOF, "", null, position)
        }
        val c = source[position]
        if (c == '<' && position + 1 < source.length && source[position + 1] == '/') {
            return JsToken(JsTokenKind.EOF, "", null, position)
        }
        if (c == '"' || c == '\'') {
            return readString(c)
        }
        if (c.isDigit() || (c == '.' && position + 1 < source.length && source[position + 1].isDigit())) {
            return readNumber()
        }
        if (isIdentifierStart(c)) {
            return readIdentifier()
        }
        val startPos = position
        val kind = when (c) {
            '{' -> JsTokenKind.LBRACE
            '}' -> JsTokenKind.RBRACE
            '[' -> JsTokenKind.LBRACKET
            ']' -> JsTokenKind.RBRACKET
            '(' -> JsTokenKind.LPAREN
            ')' -> JsTokenKind.RPAREN
            '.' -> JsTokenKind.DOT
            ',' -> JsTokenKind.COMMA
            ';' -> JsTokenKind.SEMICOLON
            ':' -> JsTokenKind.COLON
            '=' -> JsTokenKind.EQUALS
            '!' -> JsTokenKind.BANG
            '+' -> JsTokenKind.PLUS
            '-' -> JsTokenKind.MINUS
            else -> failPayload(source, position, "无法识别的字符 '$c'")
        }
        position++
        return JsToken(kind, c.toString(), null, startPos)
    }

    private fun skipWhitespaceAndComments() {
        while (position < source.length) {
            val c = source[position]
            if (c.isWhitespace() || c == '\uFEFF' || Character.isSpaceChar(c)) {
                position++
                continue
            }
            if (c == '/' && position + 1 < source.length) {
                val next = source[position + 1]
                if (next == '/') {
                    position += 2
                    while (position < source.length && source[position] != '\n' && source[position] != '\r') {
                        position++
                    }
                    continue
                }
                if (next == '*') {
                    position += 2
                    val end = source.indexOf("*/", position)
                    if (end < 0) {
                        failPayload(source, position, "块注释未闭合")
                    }
                    position = end + 2
                    continue
                }
            }
            break
        }
    }

    private fun readString(quote: Char): JsToken {
        val startPos = position
        position++
        val builder = StringBuilder()
        while (position < source.length) {
            val c = source[position++]
            when {
                c == quote -> {
                    val raw = source.substring(startPos, position)
                    return JsToken(JsTokenKind.STRING, raw, builder.toString(), startPos)
                }
                c == '\\' -> {
                    if (position >= source.length) {
                        failPayload(source, startPos, "字符串转义不完整")
                    }
                    val escaped = source[position++]
                    when (escaped) {
                        'n' -> builder.append('\n')
                        'r' -> builder.append('\r')
                        't' -> builder.append('\t')
                        'b' -> builder.append('\b')
                        'f' -> builder.append('\u000C')
                        'v' -> builder.append('\u000B')
                        '0' -> builder.append('\u0000')
                        '\\' -> builder.append('\\')
                        '\'' -> builder.append('\'')
                        '"' -> builder.append('"')
                        '/' -> builder.append('/')
                        '\n' -> Unit
                        '\r' -> if (position < source.length && source[position] == '\n') {
                            position++
                        }
                        'x' -> {
                            val code = readHexDigits(2)
                            builder.append(code.toChar())
                        }
                        'u' -> {
                            if (position < source.length && source[position] == '{') {
                                position++
                                val code = readBracedHex()
                                builder.appendCodePoint(code)
                            } else {
                                val code = readHexDigits(4)
                                builder.append(code.toChar())
                            }
                        }
                        else -> builder.append(escaped)
                    }
                }
                c == '\n' || c == '\r' -> {
                    failPayload(source, position - 1, "字符串中包含未转义换行")
                }
                else -> builder.append(c)
            }
        }
        failPayload(source, startPos, "字符串未闭合")
    }

    private fun readHexDigits(count: Int): Int {
        if (position + count > source.length) {
            failPayload(source, position, "十六进制转义不完整")
        }
        var value = 0
        repeat(count) {
            val digit = Character.digit(source[position++], 16)
            if (digit < 0) {
                failPayload(source, position - 1, "十六进制转义包含非法字符")
            }
            value = value * 16 + digit
        }
        return value
    }

    private fun readBracedHex(): Int {
        val start = position
        while (position < source.length && source[position] != '}') {
            position++
        }
        if (position >= source.length) {
            failPayload(source, start, "Unicode 转义未闭合")
        }
        val hex = source.substring(start, position)
        position++
        if (hex.isEmpty() || hex.length > 6) {
            failPayload(source, start, "Unicode 转义长度不合法")
        }
        val code = hex.toIntOrNull(16)
            ?: failPayload(source, start, "Unicode 转义包含非法字符")
        if (!Character.isValidCodePoint(code)) {
            failPayload(source, start, "Unicode 码点超出范围")
        }
        return code
    }

    private fun readNumber(): JsToken {
        val startPos = position
        if (source[position] == '.') {
            position++
        }
        while (position < source.length && source[position].isDigit()) {
            position++
        }
        if (position < source.length && source[position] == '.') {
            position++
            while (position < source.length && source[position].isDigit()) {
                position++
            }
        }
        if (position < source.length && (source[position] == 'e' || source[position] == 'E')) {
            val exponentStart = position
            position++
            if (position < source.length && (source[position] == '+' || source[position] == '-')) {
                position++
            }
            val digitsStart = position
            while (position < source.length && source[position].isDigit()) {
                position++
            }
            if (position == digitsStart) {
                position = exponentStart
            }
        }
        val raw = source.substring(startPos, position)
        val isFloat = raw.contains('.') || raw.contains('e', ignoreCase = true)
        val number: Number = if (isFloat) {
            val parsed = raw.toDoubleOrNull()
                ?: failPayload(source, startPos, "无法解析数字 '$raw'")
            if (!parsed.isFinite()) {
                failPayload(source, startPos, "浮点数超出可表示范围 '$raw'")
            }
            parsed
        } else {
            raw.toLongOrNull() ?: raw.toDoubleOrNull()?.let { parsed ->
                if (!parsed.isFinite()) {
                    failPayload(source, startPos, "浮点数超出可表示范围 '$raw'")
                }
                parsed
            } ?: failPayload(source, startPos, "无法解析数字 '$raw'")
        }
        return JsToken(JsTokenKind.NUMBER, raw, number, startPos)
    }

    private fun readIdentifier(): JsToken {
        val startPos = position
        while (position < source.length && isIdentifierPart(source[position])) {
            position++
        }
        val text = source.substring(startPos, position)
        return JsToken(JsTokenKind.IDENT, text, text, startPos)
    }
}

private sealed interface JsNode {
    val position: Int
}

private data class JsLiteralNode(val value: Any, override val position: Int) : JsNode

private data class JsRefNode(val name: String, override val position: Int) : JsNode

private data class JsArrayNode(val items: List<JsNode>, override val position: Int) : JsNode

private data class JsObjectNode(
    val entries: List<Pair<String, JsNode>>,
    override val position: Int,
) : JsNode

private data class JsUnaryNode(
    val operator: String,
    val operand: JsNode,
    override val position: Int,
) : JsNode

private data class JsArrayCtorNode(val size: JsNode, override val position: Int) : JsNode

private data class JsMemberNode(
    val target: JsNode,
    val property: String?,
    val key: JsNode?,
    override val position: Int,
) : JsNode

private data class JsCallNode(
    val callee: JsNode,
    val arguments: List<JsNode>,
    override val position: Int,
) : JsNode

private data class JsFunctionNode(
    val parameters: List<String>,
    val statements: List<JsAssignment>,
    val result: JsNode,
    override val position: Int,
) : JsNode

private data class JsAssignment(
    val root: String,
    val accessors: List<JsAccessor>,
    val value: JsNode,
    val position: Int,
)

private sealed interface JsAccessor {
    data class Property(val name: String) : JsAccessor
    data class Index(val key: JsNode) : JsAccessor
}

private class JsPayloadParser(
    private val source: String,
    start: Int,
) {
    private val lexer = JsLexer(source, start)
    private var current: JsToken = lexer.nextToken()
    private var allocatedArrayElements = 0

    fun parseRoot(): JSONObject {
        val node = parseExpression(0)
        val evaluated = evaluate(node, LinkedHashMap())
        if (evaluated !is JSONObject) {
            fail(current.position, "顶层数据不是对象")
        }
        return evaluated
    }

    private fun fail(position: Int, message: String): Nothing =
        failPayload(source, position, message)

    private fun advance(): JsToken {
        val token = current
        current = lexer.nextToken()
        return token
    }

    private fun accept(kind: JsTokenKind): Boolean {
        if (current.kind != kind) {
            return false
        }
        advance()
        return true
    }

    private fun expect(kind: JsTokenKind, message: String): JsToken {
        if (current.kind != kind) {
            fail(current.position, "$message，实际是 '${describe(current)}'")
        }
        return advance()
    }

    private fun describe(token: JsToken): String =
        if (token.kind == JsTokenKind.EOF) "结束" else token.text

    private fun parseExpression(depth: Int): JsNode {
        if (depth > MAX_JS_DEPTH) {
            fail(current.position, "数据嵌套层级过深")
        }
        val unary = parseUnary(depth + 1)
        return parsePostfix(unary, depth + 1)
    }

    private fun parseUnary(depth: Int): JsNode {
        if (depth > MAX_JS_DEPTH) {
            fail(current.position, "数据嵌套层级过深")
        }
        return when (current.kind) {
            JsTokenKind.BANG, JsTokenKind.MINUS, JsTokenKind.PLUS -> {
                val token = advance()
                JsUnaryNode(token.text, parseUnary(depth + 1), token.position)
            }
            else -> parsePrimary(depth + 1)
        }
    }

    private fun parsePrimary(depth: Int): JsNode {
        if (depth > MAX_JS_DEPTH) {
            fail(current.position, "数据嵌套层级过深")
        }
        val token = current
        return when (token.kind) {
            JsTokenKind.LBRACE -> parseObject(depth + 1)
            JsTokenKind.LBRACKET -> parseArray(depth + 1)
            JsTokenKind.LPAREN -> {
                advance()
                val inner = parseExpression(depth + 1)
                expect(JsTokenKind.RPAREN, "缺少右括号")
                inner
            }
            JsTokenKind.STRING -> {
                advance()
                JsLiteralNode(token.value as String, token.position)
            }
            JsTokenKind.NUMBER -> {
                advance()
                JsLiteralNode(token.value as Number, token.position)
            }
            JsTokenKind.IDENT -> {
                advance()
                when (token.text) {
                    "true" -> JsLiteralNode(true, token.position)
                    "false" -> JsLiteralNode(false, token.position)
                    "null", "undefined" -> JsLiteralNode(JSONObject.NULL, token.position)
                    "void" -> {
                        parseUnary(depth + 1)
                        JsLiteralNode(JSONObject.NULL, token.position)
                    }
                    "function" -> parseFunction(depth + 1, token.position)
                    "Array" -> {
                        if (current.kind == JsTokenKind.LPAREN) {
                            advance()
                            val size = parseExpression(depth + 1)
                            expect(JsTokenKind.RPAREN, "Array(...) 缺少右括号")
                            JsArrayCtorNode(size, token.position)
                        } else {
                            JsRefNode(token.text, token.position)
                        }
                    }
                    else -> JsRefNode(token.text, token.position)
                }
            }
            else -> fail(token.position, "此处需要数据值，实际是 '${describe(token)}'")
        }
    }

    private fun parsePostfix(base: JsNode, depth: Int): JsNode {
        if (depth > MAX_JS_DEPTH) {
            fail(current.position, "数据嵌套层级过深")
        }
        var node = base
        while (true) {
            when (current.kind) {
                JsTokenKind.LPAREN -> {
                    val callToken = current
                    advance()
                    val args = ArrayList<JsNode>()
                    if (!accept(JsTokenKind.RPAREN)) {
                        while (true) {
                            args += parseExpression(depth + 1)
                            if (accept(JsTokenKind.COMMA)) {
                                if (accept(JsTokenKind.RPAREN)) {
                                    break
                                }
                                continue
                            }
                            expect(JsTokenKind.RPAREN, "函数调用缺少右括号")
                            break
                        }
                    }
                    node = JsCallNode(node, args, callToken.position)
                }
                JsTokenKind.DOT -> {
                    val dotToken = advance()
                    if (current.kind != JsTokenKind.IDENT) {
                        fail(current.position, "属性名必须是标识符")
                    }
                    val property = advance().text
                    node = JsMemberNode(node, property, null, dotToken.position)
                }
                JsTokenKind.LBRACKET -> {
                    val bracketToken = advance()
                    val key = parseExpression(depth + 1)
                    expect(JsTokenKind.RBRACKET, "下标访问缺少右方括号")
                    node = JsMemberNode(node, null, key, bracketToken.position)
                }
                else -> return node
            }
        }
    }

    private fun parseObject(depth: Int): JsNode {
        val startToken = expect(JsTokenKind.LBRACE, "缺少左大括号")
        val entries = ArrayList<Pair<String, JsNode>>()
        if (accept(JsTokenKind.RBRACE)) {
            return JsObjectNode(entries, startToken.position)
        }
        while (true) {
            val key = parseObjectKey()
            expect(JsTokenKind.COLON, "对象键后缺少冒号")
            val value = parseExpression(depth + 1)
            entries += key to value
            if (accept(JsTokenKind.COMMA)) {
                if (accept(JsTokenKind.RBRACE)) {
                    break
                }
                continue
            }
            expect(JsTokenKind.RBRACE, "对象缺少右大括号")
            break
        }
        return JsObjectNode(entries, startToken.position)
    }

    private fun parseObjectKey(): String {
        val token = current
        return when (token.kind) {
            JsTokenKind.STRING -> {
                advance()
                token.value as String
            }
            JsTokenKind.IDENT, JsTokenKind.NUMBER -> {
                advance()
                token.text
            }
            else -> fail(token.position, "对象键格式不正确：'${describe(token)}'")
        }
    }

    private fun parseArray(depth: Int): JsNode {
        val startToken = expect(JsTokenKind.LBRACKET, "缺少左方括号")
        val items = ArrayList<JsNode>()
        if (accept(JsTokenKind.RBRACKET)) {
            return JsArrayNode(items, startToken.position)
        }
        while (true) {
            items += parseExpression(depth + 1)
            if (accept(JsTokenKind.COMMA)) {
                if (accept(JsTokenKind.RBRACKET)) {
                    break
                }
                continue
            }
            expect(JsTokenKind.RBRACKET, "数组缺少右方括号")
            break
        }
        return JsArrayNode(items, startToken.position)
    }

    private fun parseFunction(depth: Int, functionPosition: Int): JsNode {
        expect(JsTokenKind.LPAREN, "function 后缺少左括号")
        val parameters = ArrayList<String>()
        if (!accept(JsTokenKind.RPAREN)) {
            while (true) {
                if (current.kind != JsTokenKind.IDENT) {
                    fail(current.position, "函数参数必须是标识符")
                }
                parameters += advance().text
                if (accept(JsTokenKind.COMMA)) {
                    if (accept(JsTokenKind.RPAREN)) {
                        break
                    }
                    continue
                }
                expect(JsTokenKind.RPAREN, "函数参数列表缺少右括号")
                break
            }
        }
        expect(JsTokenKind.LBRACE, "函数体缺少左大括号")
        val statements = ArrayList<JsAssignment>()
        while (current.kind != JsTokenKind.RBRACE) {
            if (current.kind == JsTokenKind.EOF) {
                fail(current.position, "函数体未闭合")
            }
            if (current.kind == JsTokenKind.SEMICOLON) {
                advance()
                continue
            }
            if (current.kind == JsTokenKind.IDENT && current.text == "return") {
                break
            }
            statements += parseAssignment(depth + 1)
            accept(JsTokenKind.SEMICOLON)
        }
        if (current.kind != JsTokenKind.IDENT || current.text != "return") {
            fail(current.position, "函数体缺少 return 表达式")
        }
        advance()
        val result = parseExpression(depth + 1)
        accept(JsTokenKind.SEMICOLON)
        expect(JsTokenKind.RBRACE, "函数体缺少右大括号")
        return JsFunctionNode(parameters, statements, result, functionPosition)
    }

    private fun parseAssignment(depth: Int): JsAssignment {
        if (depth > MAX_JS_DEPTH) {
            fail(current.position, "数据嵌套层级过深")
        }
        val rootToken = current
        if (rootToken.kind != JsTokenKind.IDENT) {
            fail(rootToken.position, "函数体只支持属性赋值语句，实际是 '${describe(rootToken)}'")
        }
        advance()
        val accessors = ArrayList<JsAccessor>()
        while (true) {
            when (current.kind) {
                JsTokenKind.DOT -> {
                    advance()
                    if (current.kind != JsTokenKind.IDENT) {
                        fail(current.position, "赋值属性名必须是标识符")
                    }
                    accessors += JsAccessor.Property(advance().text)
                }
                JsTokenKind.LBRACKET -> {
                    advance()
                    val key = parseExpression(depth + 1)
                    expect(JsTokenKind.RBRACKET, "赋值下标缺少右方括号")
                    accessors += JsAccessor.Index(key)
                }
                else -> break
            }
        }
        expect(JsTokenKind.EQUALS, "赋值缺少等号")
        val value = parseExpression(depth + 1)
        return JsAssignment(rootToken.text, accessors, value, rootToken.position)
    }

    private fun evaluate(node: JsNode, variables: MutableMap<String, Any?>): Any {
        return when (node) {
            is JsLiteralNode -> node.value
            is JsRefNode -> {
                if (!variables.containsKey(node.name)) {
                    fail(node.position, "引用了未定义的数据变量 '${node.name}'")
                }
                variables[node.name] ?: JSONObject.NULL
            }
            is JsArrayNode -> JSONArray().apply {
                node.items.forEach { put(evaluate(it, variables)) }
            }
            is JsObjectNode -> JSONObject().apply {
                node.entries.forEach { (key, valueNode) ->
                    put(key, evaluate(valueNode, variables))
                }
            }
            is JsUnaryNode -> evaluateUnary(node, variables)
            is JsArrayCtorNode -> {
                val rawSize = evaluate(node.size, variables)
                val number = rawSize as? Number
                    ?: fail(node.position, "Array(n) 的 n 必须是整数")
                val sizeValue = number.toDouble()
                if (!sizeValue.isFinite() || sizeValue != sizeValue.toLong().toDouble()) {
                    fail(node.position, "Array(n) 的 n 必须是整数")
                }
                if (sizeValue < 0.0 || sizeValue > MAX_ARRAY_CTOR_SIZE) {
                    fail(node.position, "Array(n) 的大小超出范围：$number")
                }
                val size = sizeValue.toLong().toInt()
                val total = allocatedArrayElements + size
                if (total > MAX_ARRAY_CTOR_TOTAL) {
                    fail(node.position, "Array(n) 累计元素总量超出上限：$total")
                }
                allocatedArrayElements = total
                JSONArray().apply {
                    repeat(size) { put(JSONObject.NULL) }
                }
            }
            is JsMemberNode -> {
                val target = evaluate(node.target, variables)
                val keyValue = node.property ?: node.key?.let { evaluate(it, variables) }
                readMember(target, keyValue, node.position)
            }
            is JsCallNode -> {
                val callee = evaluate(node.callee, variables)
                if (callee !is JsFunctionNode) {
                    fail(node.position, "只支持调用 payload 内联函数")
                }
                val args = node.arguments.map { evaluate(it, variables) }
                invokeFunction(callee, args)
            }
            is JsFunctionNode -> node
        }
    }

    private fun evaluateUnary(node: JsUnaryNode, variables: MutableMap<String, Any?>): Any {
        val value = evaluate(node.operand, variables)
        return when (node.operator) {
            "!" -> !isTruthy(value)
            "-" -> when (value) {
                is Long -> -value
                is Int -> -value
                is Number -> -value.toDouble()
                else -> fail(node.position, "一元 '-' 只能作用于数字")
            }
            "+" -> when (value) {
                is Long, is Int -> value
                is Number -> value.toDouble()
                else -> fail(node.position, "一元 '+' 只能作用于数字")
            }
            else -> fail(node.position, "不支持的一元运算符 '${node.operator}'")
        }
    }

    private fun isTruthy(value: Any?): Boolean = when (value) {
        null, JSONObject.NULL -> false
        is Boolean -> value
        is Number -> value.toDouble() != 0.0 && !value.toDouble().isNaN()
        is String -> value.isNotEmpty()
        else -> true
    }

    private fun invokeFunction(function: JsFunctionNode, args: List<Any>): Any {
        val variables = LinkedHashMap<String, Any?>()
        function.parameters.forEachIndexed { index, name ->
            variables[name] = args.getOrNull(index) ?: JSONObject.NULL
        }
        for (statement in function.statements) {
            executeAssignment(statement, variables)
        }
        val result = evaluate(function.result, variables)
        if (result is JsFunctionNode) {
            fail(function.position, "函数返回值不能是未调用的函数")
        }
        return result
    }

    private fun executeAssignment(statement: JsAssignment, variables: MutableMap<String, Any?>) {
        val value = evaluate(statement.value, variables)
        if (statement.accessors.isEmpty()) {
            variables[statement.root] = value
            return
        }
        if (!variables.containsKey(statement.root)) {
            fail(statement.position, "给未定义的数据变量 '${statement.root}' 赋值")
        }
        var target: Any? = variables[statement.root]
        for (index in statement.accessors.indices) {
            val accessor = statement.accessors[index]
            val isLast = index == statement.accessors.lastIndex
            if (isLast) {
                writeMember(target, accessor, value, variables, statement.position)
                return
            }
            target = when (accessor) {
                is JsAccessor.Property -> readMember(target, accessor.name, statement.position)
                is JsAccessor.Index -> readMember(
                    target,
                    evaluate(accessor.key, variables),
                    statement.position,
                )
            }
        }
    }

    private fun writeMember(
        target: Any?,
        accessor: JsAccessor,
        value: Any,
        variables: MutableMap<String, Any?>,
        position: Int,
    ) {
        when (accessor) {
            is JsAccessor.Property -> {
                if (target !is JSONObject) {
                    fail(position, "属性赋值的目标不是对象")
                }
                target.put(accessor.name, value)
            }
            is JsAccessor.Index -> {
                val key = evaluate(accessor.key, variables)
                when (target) {
                    is JSONArray -> {
                        val arrayIndex = (key as? Number)?.toInt()
                            ?: fail(position, "数组下标必须是整数")
                        if (arrayIndex !in 0 until target.length()) {
                            fail(position, "数组下标越界：$arrayIndex（长度 ${target.length()}）")
                        }
                        target.put(arrayIndex, value)
                    }
                    is JSONObject -> target.put(key.toString(), value)
                    else -> fail(position, "下标赋值的目标不是数组或对象")
                }
            }
        }
    }

    private fun readMember(target: Any?, key: Any?, position: Int): Any {
        return when (target) {
            is JSONObject -> {
                val name = key?.toString() ?: fail(position, "对象属性名为空")
                target.opt(name) ?: JSONObject.NULL
            }
            is JSONArray -> {
                val index = (key as? Number)?.toInt()
                    ?: fail(position, "数组下标必须是整数")
                if (index !in 0 until target.length()) {
                    fail(position, "数组下标越界：$index（长度 ${target.length()}）")
                }
                target.opt(index) ?: JSONObject.NULL
            }
            else -> fail(position, "只能从对象或数组读取成员")
        }
    }
}
