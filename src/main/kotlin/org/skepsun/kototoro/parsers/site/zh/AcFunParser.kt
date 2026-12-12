package org.skepsun.kototoro.parsers.site.zh

import okhttp3.Headers
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentParserAuthProvider
import org.skepsun.kototoro.parsers.ContentSourceParser
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.core.PagedContentParser
import org.skepsun.kototoro.parsers.exception.AuthRequiredException
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.*
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.*
import org.skepsun.kototoro.parsers.util.json.getBooleanOrDefault
import org.skepsun.kototoro.parsers.util.json.getStringOrNull
import org.skepsun.kototoro.parsers.util.json.mapJSONNotNull
import org.skepsun.kototoro.parsers.util.json.toJSONObjectOrNull
import java.util.EnumSet

/**
 * AcFun 弹幕视频网（www.acfun.cn）番剧解析器。
 *
 * 站点协议：
 * - 番剧列表：`https://www.acfun.cn/bangumilist?filters={sort},{state},{type},{style}&pageNum={page}`，42 部/页。
 * - 番剧搜索：`https://www.acfun.cn/rest/pc-direct/search/bgm?keyword={query}&pCursor={page}`，返回 JSON `bgmList`。
 * - 番剧详情与播放：`/bangumi/aa{bangumiId}` / `/bangumi/aa{bangumiId}_36188_{itemId}`
 *   页面内联 `window.bangumiData` 与 `window.bangumiList`，视频流位于 `currentVideoInfo.ksPlayJson` 的
 *   `adaptationSet[0].representation[0].url`（m3u8）；付费集（`needPay == true`）显式报错不绕过。
 */
@ContentSourceParser(
    "ACFUN", "AcFun", "zh", type = ContentType.VIDEO,
    siteUrl = "https://www.acfun.cn/",
    iconUrl = "https://www.acfun.cn/favicon.ico",
)
internal class AcFunParser(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.ACFUN, pageSize = LIST_PAGE_SIZE),
    ContentParserAuthProvider {

    override val authUrl: String
        get() = "https://$domain/login/"

    override suspend fun isAuthorized(): Boolean {
        val cookies = context.cookieJar.getCookies(domain)
        return cookies.any { it.name in AUTH_COOKIE_NAMES && it.value.isNotBlank() }
    }

    override suspend fun getUsername(): String {
        if (!isAuthorized()) {
            throw AuthRequiredException(source)
        }
        val json = webClient.httpGet("https://$domain/rest/pc-direct/user/personalInfo").parseJson()
        return json.optJSONObject("info")?.getStringOrNull("userName")
            ?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw AuthRequiredException(source)
    }

    override val configKeyDomain = ConfigKey.Domain("www.acfun.cn")

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.POPULARITY,
        SortOrder.UPDATED,
    )

    override val filterCapabilities: ContentListFilterCapabilities
        get() = ContentListFilterCapabilities(
            isSearchSupported = true,
            isSearchWithFiltersSupported = false,
            isMultipleTagsSupported = true,
            isTagsExclusionSupported = false,
            isYearSupported = true,
        )

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override fun getRequestHeaders(): Headers = super.getRequestHeaders().newBuilder()
        .add("Referer", "https://$domain/")
        .add("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        .add("Accept-Language", "zh-CN,zh;q=0.9")
        .build()

    override suspend fun getFilterOptions(): ContentListFilterOptions {
        val typeTags = TYPES.map { (id, title) -> ContentTag(title, "type:$id", source) }.toSet()
        val styleTags = STYLES.map { (id, title) -> ContentTag(title, "style:$id", source) }.toSet()
        return ContentListFilterOptions(
            availableTags = typeTags + styleTags,
            tagGroups = listOf(
                ContentTagGroup("类型", typeTags),
                ContentTagGroup("风格", styleTags),
            ),
            availableStates = EnumSet.of(ContentState.ONGOING, ContentState.FINISHED),
        )
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        val query = filter.query?.trim().orEmpty()
        if (query.isNotEmpty()) {
            val bgmJson = webClient.httpGet(searchUrl(query, page)).parseJson()
            val bgmItems = parseSearchJson(bgmJson)
            val videoJson = webClient.httpGet(videoSearchUrl(query, page)).parseJson()
            val videoItems = parseVideoSearchJson(videoJson)
            return bgmItems + videoItems
        }
        val doc = webClient.httpGet(listUrl(page, order, filter)).parseHtml()
        return parseListDoc(doc)
    }

    override suspend fun getDetails(manga: Content): Content {
        val url = manga.url.toAbsoluteUrl(domain)
        val doc = webClient.httpGet(url).parseHtml()
        return parseDetails(doc.html(), manga)
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val pageUrl = chapter.url.toAbsoluteUrl(domain)
        val html = webClient.httpGet(pageUrl).parseHtml().html()
        val videoUrl = extractVideoUrl(html, pageUrl)
        return listOf(
            ContentPage(
                id = generateUid(chapter.url),
                url = videoUrl,
                preview = pageUrl,
                source = source,
            ),
        )
    }

    internal fun listUrl(page: Int, order: SortOrder, filter: ContentListFilter): String {
        val sortId = if (order == SortOrder.UPDATED) "11" else "10"
        val stateId = when (filter.states.firstOrNull()) {
            ContentState.ONGOING -> "21"
            ContentState.FINISHED -> "22"
            else -> "20"
        }
        val typeId = filter.tags.firstOrNull { it.key.startsWith("type:") }
            ?.key?.removePrefix("type:") ?: "60"
        val yearId = YEAR_TO_ID[filter.year] ?: "40"
        val styleId = filter.tags.firstOrNull { it.key.startsWith("style:") }
            ?.key?.removePrefix("style:") ?: "805306368"
        return "https://$domain/bangumilist?filters=$sortId,$stateId,$typeId,$yearId,$styleId&pageNum=$page"
    }

    internal fun searchUrl(query: String, page: Int): String {
        return "https://$domain/rest/pc-direct/search/bgm?keyword=${query.urlEncoded()}&pCursor=$page"
    }

    internal fun videoSearchUrl(query: String, page: Int): String {
        return "https://$domain/rest/pc-direct/search/video?keyword=${query.urlEncoded()}&pCursor=$page"
    }

    internal fun parseListDoc(doc: Document): List<Content> {
        return doc.select("ul.ac-mod-ul li.ac-mod-li").mapNotNull { li ->
            parseListCard(li)
        }
    }

    private fun parseListCard(li: Element): Content? {
        val anchor = li.selectFirst("a.ac-mod-link[href]") ?: return null
        val relUrl = anchor.attrAsRelativeUrlOrNull("href") ?: return null
        val title = li.selectFirst(".ac-mod-title span")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() } ?: return null
        val coverUrl = li.selectFirst("img.ac-mod-cover")?.attrAsAbsoluteUrlOrNull("src")
        val statusText = li.selectFirst(".ac-mod-title em")?.text()?.trim().orEmpty()
        val state = when {
            statusText.contains("全") -> ContentState.FINISHED
            statusText.contains("更新") -> ContentState.ONGOING
            else -> null
        }
        return Content(
            id = generateUid(relUrl),
            title = title,
            altTitles = emptySet(),
            url = relUrl,
            publicUrl = relUrl.toAbsoluteUrl(domain),
            rating = RATING_UNKNOWN,
            contentRating = ContentRating.SAFE,
            coverUrl = coverUrl,
            tags = emptySet(),
            state = state,
            authors = emptySet(),
            source = source,
        )
    }

    internal fun parseSearchJson(json: JSONObject): List<Content> {
        val array = json.optJSONArray("bgmList") ?: return emptyList()
        return array.mapJSONNotNull { item ->
            val bgmId = item.optLong("bgmId", 0L)
            if (bgmId <= 0L) return@mapJSONNotNull null
            val title = item.getStringOrNull("bgmTitle")?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@mapJSONNotNull null
            val relUrl = "/bangumi/aa$bgmId"
            val coverUrl = item.getStringOrNull("coverImageV")
                ?: item.getStringOrNull("coverImageH")
            Content(
                id = generateUid(relUrl),
                title = title,
                altTitles = emptySet(),
                url = relUrl,
                publicUrl = relUrl.toAbsoluteUrl(domain),
                rating = RATING_UNKNOWN,
                contentRating = ContentRating.SAFE,
                coverUrl = coverUrl,
                tags = emptySet(),
                state = null,
                authors = emptySet(),
                description = item.getStringOrNull("bgmIntro"),
                source = source,
            )
        }
    }

    internal fun parseVideoSearchJson(json: JSONObject): List<Content> {
        val array = json.optJSONArray("videoList") ?: return emptyList()
        return array.mapJSONNotNull { item ->
            val cid = item.optLong("contentId", 0L)
            if (cid <= 0L) return@mapJSONNotNull null
            val title = item.getStringOrNull("title")?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@mapJSONNotNull null
            val relUrl = "/v/ac$cid"
            val coverUrl = item.getStringOrNull("coverUrl")
            val author = item.getStringOrNull("userName")?.trim()?.takeIf { it.isNotEmpty() }
            Content(
                id = generateUid(relUrl),
                title = title,
                altTitles = emptySet(),
                url = relUrl,
                publicUrl = relUrl.toAbsoluteUrl(domain),
                rating = RATING_UNKNOWN,
                contentRating = ContentRating.SAFE,
                coverUrl = coverUrl,
                tags = emptySet(),
                state = ContentState.FINISHED,
                authors = author?.let { setOf(it) } ?: emptySet(),
                source = source,
            )
        }
    }

    internal fun parseDetails(html: String, base: Content): Content {
        if (base.url.startsWith("/v/ac")) {
            return parseVideoDetails(html, base)
        }
        val bangumiData = BANGUMI_DATA_REGEX.find(html)?.groupValues?.get(1)?.toJSONObjectOrNull()
            ?: throw ParseException(shortMessage = "AcFun：详情页缺少 bangumiData", url = base.url)
        val bangumiList = BANGUMI_LIST_REGEX.find(html)?.groupValues?.get(1)?.toJSONObjectOrNull()
            ?: throw ParseException(shortMessage = "AcFun：详情页缺少 bangumiList", url = base.url)

        val bangumiId = bangumiData.optLong("bangumiId", 0L)
        val title = bangumiData.getStringOrNull("bangumiTitle")?.trim()
            ?.takeIf { it.isNotEmpty() } ?: base.title
        val coverUrl = bangumiData.getStringOrNull("bangumiCoverImageV")
            ?: bangumiData.getStringOrNull("bangumiCoverImageH")
            ?: base.coverUrl
        val description = bangumiData.getStringOrNull("bangumiIntro")?.trim()
            ?.takeIf { it.isNotEmpty() } ?: base.description
        val updateStatus = bangumiData.optInt("updateStatus", 0)
        val state = when (updateStatus) {
            1 -> ContentState.FINISHED
            2 -> ContentState.ONGOING
            else -> base.state
        }
        val tags = bangumiData.optJSONArray("bangumiStyleList")?.mapJSONNotNull { style ->
            val styleId = style.optLong("id", 0L)
            val name = style.getStringOrNull("name")?.trim()
            if (styleId > 0L && !name.isNullOrEmpty()) {
                ContentTag(name, "style:$styleId", source)
            } else {
                null
            }
        }?.toSet().orEmpty()

        val chapters = bangumiList.optJSONArray("items")?.mapJSONNotNullIndexed { index, ep ->
            val itemId = ep.optLong("itemId", 0L)
            if (itemId <= 0L) return@mapJSONNotNullIndexed null
            val epName = ep.getStringOrNull("episodeName")?.trim().orEmpty()
            val epSub = ep.getStringOrNull("title")?.trim().orEmpty()
            val epTitle = when {
                epName.isNotEmpty() && epSub.isNotEmpty() && epName != epSub -> "$epName $epSub"
                epName.isNotEmpty() -> epName
                epSub.isNotEmpty() -> epSub
                else -> "第${index + 1}话"
            }
            val epUrl = if (bangumiId > 0L) "/bangumi/aa${bangumiId}_36188_$itemId" else "${base.url}_36188_$itemId"
            ContentChapter(
                id = generateUid(epUrl),
                title = epTitle,
                number = (index + 1).toFloat(),
                volume = 0,
                url = epUrl,
                scanlator = null,
                uploadDate = 0L,
                branch = null,
                source = source,
            )
        }.orEmpty()

        return base.copy(
            title = title,
            coverUrl = coverUrl,
            largeCoverUrl = coverUrl,
            description = description,
            tags = tags.ifEmpty { base.tags },
            state = state,
            chapters = chapters,
        )
    }

    internal fun parseVideoDetails(html: String, base: Content): Content {
        val videoInfo = VIDEO_INFO_REGEX.find(html)?.groupValues?.get(1)?.toJSONObjectOrNull()
            ?: throw ParseException(shortMessage = "AcFun：投稿页缺少 videoInfo", url = base.url)
        val dougaId = videoInfo.optLong("dougaId", 0L)
        val title = videoInfo.getStringOrNull("title")?.trim()?.takeIf { it.isNotEmpty() } ?: base.title
        val coverUrl = videoInfo.getStringOrNull("coverUrl") ?: base.coverUrl
        val description = videoInfo.getStringOrNull("description")?.trim()
            ?.takeIf { it.isNotEmpty() } ?: base.description
        val author = videoInfo.optJSONObject("user")?.getStringOrNull("name")?.trim()
            ?.takeIf { it.isNotEmpty() }
        val tags = videoInfo.optJSONArray("tagList")?.mapJSONNotNull { tag ->
            val name = tag.getStringOrNull("name")?.trim()
            if (!name.isNullOrEmpty()) ContentTag(name, "style:805306423", source) else null
        }?.toSet().orEmpty()
        val videos = videoInfo.optJSONArray("videoList")
        val chapters = if (videos != null && videos.length() > 0) {
            videos.mapJSONNotNullIndexed { index, v ->
                val vTitle = v.getStringOrNull("title")?.trim()?.takeIf { it.isNotEmpty() }
                    ?: "P${index + 1}"
                val vUrl = if (dougaId > 0L && index > 0) "/v/ac${dougaId}_${index + 1}" else base.url
                ContentChapter(
                    id = generateUid(vUrl),
                    title = vTitle,
                    number = (index + 1).toFloat(),
                    volume = 0,
                    url = vUrl,
                    scanlator = null,
                    uploadDate = 0L,
                    branch = null,
                    source = source,
                )
            }
        } else {
            listOf(
                ContentChapter(
                    id = generateUid(base.url),
                    title = title,
                    number = 1f,
                    volume = 0,
                    url = base.url,
                    scanlator = null,
                    uploadDate = 0L,
                    branch = null,
                    source = source,
                ),
            )
        }
        return base.copy(
            title = title,
            coverUrl = coverUrl,
            largeCoverUrl = coverUrl,
            description = description,
            authors = author?.let { setOf(it) } ?: base.authors,
            tags = tags.ifEmpty { base.tags },
            state = ContentState.FINISHED,
            chapters = chapters,
        )
    }

    internal fun extractVideoUrl(html: String, pageUrl: String): String {
        val dataJson = BANGUMI_DATA_REGEX.find(html)?.groupValues?.get(1)?.toJSONObjectOrNull()
            ?: VIDEO_INFO_REGEX.find(html)?.groupValues?.get(1)?.toJSONObjectOrNull()
            ?: throw ParseException(shortMessage = "AcFun：播放页缺少视频配置", url = pageUrl)
        if (dataJson.getBooleanOrDefault("needPay", false) &&
            !dataJson.getBooleanOrDefault("paidForUser", false)
        ) {
            throw ParseException(shortMessage = "AcFun：该集为付费/大会员内容，不支持绕过", url = pageUrl)
        }
        val videoInfo = dataJson.optJSONObject("currentVideoInfo")
            ?: throw ParseException(shortMessage = "AcFun：缺少 currentVideoInfo", url = pageUrl)
        val ksPlayJson = videoInfo.getStringOrNull("ksPlayJson")?.toJSONObjectOrNull()
            ?: throw ParseException(shortMessage = "AcFun：缺少 ksPlayJson", url = pageUrl)
        val adaptation = ksPlayJson.optJSONArray("adaptationSet")?.optJSONObject(0)
        val reps = adaptation?.optJSONArray("representation")
        val firstRep = reps?.optJSONObject(0)
        val url = firstRep?.getStringOrNull("url")
            ?: throw ParseException(shortMessage = "AcFun：未找到可用视频流地址", url = pageUrl)
        return url
    }

    private inline fun <T> org.json.JSONArray.mapJSONNotNullIndexed(block: (Int, JSONObject) -> T?): List<T> {
        val result = ArrayList<T>(length())
        for (i in 0 until length()) {
            val obj = optJSONObject(i) ?: continue
            block(i, obj)?.let(result::add)
        }
        return result
    }

    private companion object {
        const val LIST_PAGE_SIZE = 42
        val BANGUMI_DATA_REGEX = Regex("""window\.bangumiData\s*=\s*(\{.*?\});""")
        val BANGUMI_LIST_REGEX = Regex("""window\.bangumiList\s*=\s*(\{.*?\});""")
        val VIDEO_INFO_REGEX = Regex("""window\.videoInfo\s*=\s*(\{.*?\});""")
        val AUTH_COOKIE_NAMES = setOf("acPasstoken", "auth_key")

        val YEAR_TO_ID = mapOf(
            2026 to "55",
            2025 to "56",
        )

        val TYPES = listOf(
            "61" to "番剧",
            "62" to "电视剧",
            "63" to "真人短剧",
            "64" to "漫剧",
        )

        val STYLES = listOf(
            "805306423" to "二次元",
            "805306375" to "恋爱",
            "805306369" to "校园",
            "805306371" to "战斗",
            "805306373" to "热血",
            "805306372" to "奇幻",
            "805306374" to "搞笑",
            "805306427" to "古装",
            "805306425" to "现代情感",
        )
    }
}
