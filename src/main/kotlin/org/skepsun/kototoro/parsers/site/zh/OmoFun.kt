package org.skepsun.kototoro.parsers.site.zh

import okhttp3.Headers
import org.json.JSONException
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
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
import org.skepsun.kototoro.parsers.model.YEAR_UNKNOWN
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.attrAsAbsoluteUrlOrNull
import org.skepsun.kototoro.parsers.util.generateUid
import org.skepsun.kototoro.parsers.util.parseHtml
import org.skepsun.kototoro.parsers.util.toAbsoluteUrl
import org.skepsun.kototoro.parsers.util.toRelativeUrl
import org.skepsun.kototoro.parsers.util.urlEncoded
import java.util.Calendar
import java.util.EnumSet

/**
 * OmoFun动漫视频网（omofun.in）—— mxproCMS 动漫视频站。
 *
 * 站点协议（2026-12 实测）：
 * - 列表与筛选：`/vod/show/{channel}.html`（`anime`=日漫、`movie`=剧场版），
 *   支持 `?class={slug}`、`?year={yyyy|lt__2010}` 组合筛选及 `?page={n}` 分页；
 *   越界页码返回 0 条卡片。
 * - 排序：`?by=time|hits|score` 服务端均返回相同顺序，故仅声明 `SortOrder.UPDATED`。
 * - 搜索：`/vod/search.html?wd={keyword}`（支持 `&page={n}`），无命中返回 0 条 `.module-card-item`。
 * - 详情：`/vod/detail/{id}.html`，封面 `.module-info-poster img`，简介 `meta[name=description]`，
 *   分集 `.module-play-list a[href^=/vod/play/]`。
 * - 播放：`/vod/play/{id}/ep{n}.html` 内联 `/_dyn_plays/{id}/ep{n}` 接口路径，
 *   请求该接口返回 `video_plays` JSON 数组（含多条直链 `.m3u8`）。
 */
@ContentSourceParser("OMOFUN", "OmoFun", "zh", type = ContentType.VIDEO)
internal class OmoFun(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.OMOFUN, pageSize = LIST_PAGE_SIZE) {

    override val configKeyDomain = ConfigKey.Domain("omofun.in")

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(SortOrder.UPDATED)

    override val filterCapabilities: ContentListFilterCapabilities
        get() = ContentListFilterCapabilities(
            isSearchSupported = true,
            isSearchWithFiltersSupported = false,
            isMultipleTagsSupported = false,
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
        val channelTags = CHANNELS.mapTo(LinkedHashSet()) { (key, title) ->
            ContentTag(title, "$PREFIX_CHANNEL$key", source)
        }
        val classTags = GENRE_CLASSES.mapTo(LinkedHashSet()) { (slug, title) ->
            ContentTag(title, "$PREFIX_CLASS$slug", source)
        }
        val yearTags = YEARS.mapTo(LinkedHashSet()) { (value, title) ->
            ContentTag(title, "$PREFIX_YEAR$value", source)
        }
        return ContentListFilterOptions(
            availableContentTypes = EnumSet.of(ContentType.VIDEO),
            availableTags = channelTags + classTags + yearTags,
            tagGroups = listOf(
                ContentTagGroup("频道", channelTags),
                ContentTagGroup("类型", classTags),
                ContentTagGroup("年份", yearTags),
            ),
        )
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        val query = filter.query?.trim().orEmpty()
        if (query.isNotEmpty()) {
            val doc = webClient.httpGet(buildSearchUrl(query, page), getRequestHeaders()).parseHtml()
            return parseSearchCards(doc)
        }
        val doc = webClient.httpGet(buildShowUrl(page, filter), getRequestHeaders()).parseHtml()
        return parseShowCards(doc)
    }

    override suspend fun getDetails(manga: Content): Content {
        val url = manga.url.toAbsoluteUrl(domain)
        val doc = webClient.httpGet(url, getRequestHeaders()).parseHtml()
        return parseDetails(doc, manga, url)
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val pageUrl = chapter.url.toAbsoluteUrl(domain)
        val playHtml = webClient.httpGet(pageUrl, getRequestHeaders()).parseHtml().outerHtml()
        val ajaxPath = extractDynPlaysPath(playHtml)
            ?: throw ParseException("OmoFun：未找到播放接口路径", pageUrl)
        val ajaxUrl = ajaxPath.toAbsoluteUrl(domain)
        val body = webClient.httpGet(ajaxUrl, getRequestHeaders()).body.string()
        val streamUrls = parseDynPlaysJson(body, ajaxUrl)
        if (streamUrls.isEmpty()) {
            throw ParseException("OmoFun：未解析到有效播放流", ajaxUrl)
        }
        return streamUrls.mapIndexed { index, streamUrl ->
            ContentPage(
                id = generateUid("${chapter.url}|$index|$streamUrl"),
                url = streamUrl,
                preview = pageUrl,
                source = source,
            )
        }
    }

    internal fun buildSearchUrl(query: String, page: Int): String {
        val base = "https://$domain/vod/search.html?wd=${query.urlEncoded()}"
        return if (page > 1) "$base&page=$page" else base
    }

    internal fun buildShowUrl(page: Int, filter: ContentListFilter): String {
        val channel = filter.tags
            .firstOrNull { it.key.startsWith(PREFIX_CHANNEL) }
            ?.key
            ?.substringAfter(PREFIX_CHANNEL)
            ?.takeIf { key -> CHANNELS.any { it.first == key } }
            ?: DEFAULT_CHANNEL

        val classSlug = filter.tags
            .firstOrNull { it.key.startsWith(PREFIX_CLASS) }
            ?.key
            ?.substringAfter(PREFIX_CLASS)
            ?.takeIf { it.isNotBlank() }

        val yearValue = when {
            filter.year != YEAR_UNKNOWN -> filter.year.toString()
            else -> filter.tags
                .firstOrNull { it.key.startsWith(PREFIX_YEAR) }
                ?.key
                ?.substringAfter(PREFIX_YEAR)
                ?.takeIf { it.isNotBlank() }
        }

        val params = buildList {
            if (classSlug != null) add("class=${classSlug.urlEncoded()}")
            if (yearValue != null) add("year=${yearValue.urlEncoded()}")
            if (page > 1) add("page=$page")
        }
        val queryString = if (params.isEmpty()) "" else "?${params.joinToString("&")}"
        return "https://$domain/vod/show/$channel.html$queryString"
    }

    internal fun parseShowCards(doc: Document): List<Content> {
        val seen = LinkedHashSet<String>()
        return doc.select(".module-poster-items-base a.module-poster-item[href^=/vod/detail/]").mapNotNull { anchor ->
            val href = anchor.attr("href").trim()
            if (href.isEmpty()) return@mapNotNull null
            val relUrl = href.toRelativeUrl(domain)
            if (!seen.add(relUrl)) return@mapNotNull null

            val title = anchor.attr("title").trim()
                .ifEmpty { anchor.selectFirst(".module-poster-item-title")?.text()?.trim().orEmpty() }
            if (title.isEmpty()) return@mapNotNull null

            val coverUrl = extractCoverUrl(anchor.selectFirst("img"))
            Content(
                id = generateUid(relUrl),
                url = relUrl,
                publicUrl = relUrl.toAbsoluteUrl(domain),
                title = title,
                coverUrl = coverUrl,
                altTitles = emptySet(),
                rating = RATING_UNKNOWN,
                contentRating = null,
                tags = emptySet(),
                state = null,
                authors = emptySet(),
                largeCoverUrl = null,
                description = null,
                chapters = null,
                source = source,
            )
        }
    }

    internal fun parseSearchCards(doc: Document): List<Content> {
        val seen = LinkedHashSet<String>()
        return doc.select(".module-items.module-card-items .module-card-item").mapNotNull { card ->
            val anchor = card.selectFirst("a.module-card-item-poster[href^=/vod/detail/]")
                ?: card.selectFirst(".module-card-item-title a[href^=/vod/detail/]")
                ?: return@mapNotNull null
            val href = anchor.attr("href").trim()
            if (href.isEmpty()) return@mapNotNull null
            val relUrl = href.toRelativeUrl(domain)
            if (!seen.add(relUrl)) return@mapNotNull null

            val img = card.selectFirst(".module-item-pic img")
            val title = card.selectFirst(".module-card-item-title a")?.text()?.trim()
                ?.ifEmpty { img?.attr("alt")?.trim().orEmpty() }
                .orEmpty()
            if (title.isEmpty()) return@mapNotNull null

            val coverUrl = extractCoverUrl(img)
            Content(
                id = generateUid(relUrl),
                url = relUrl,
                publicUrl = relUrl.toAbsoluteUrl(domain),
                title = title,
                coverUrl = coverUrl,
                altTitles = emptySet(),
                rating = RATING_UNKNOWN,
                contentRating = null,
                tags = emptySet(),
                state = null,
                authors = emptySet(),
                largeCoverUrl = null,
                description = null,
                chapters = null,
                source = source,
            )
        }
    }

    internal fun parseDetails(doc: Document, base: Content, url: String = base.publicUrl): Content {
        val heading = doc.selectFirst(".module-info-heading h1, h1")
        val playLinks = doc.select("a.module-play-list-link[href^=/vod/play/], .module-play-list a[href^=/vod/play/]")
        if (heading == null && playLinks.isEmpty()) {
            throw ParseException("OmoFun：详情页结构缺失", url)
        }

        val title = heading?.text()?.trim()?.takeIf { it.isNotEmpty() } ?: base.title
        val coverUrl = extractCoverUrl(doc.selectFirst(".module-info-poster img")) ?: base.coverUrl
        val description = doc.selectFirst(".module-info-introduction-content")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: doc.selectFirst("meta[name=description]")?.attr("content")?.trim()
                ?.takeIf { it.isNotEmpty() }
            ?: base.description

        val authors = LinkedHashSet<String>()
        var state: ContentState? = base.state
        for (item in doc.select(".module-info-items .module-info-item")) {
            val label = item.selectFirst(".module-info-item-title")?.text()?.trim().orEmpty()
            when {
                label.startsWith("导演") || label.startsWith("主演") -> {
                    item.select(".module-info-item-content a").mapNotNullTo(authors) {
                        it.text().trim().takeIf { name -> name.isNotEmpty() }
                    }
                }
                label.startsWith("备注") -> {
                    val remark = item.selectFirst(".module-info-item-content")?.text()?.trim().orEmpty()
                    state = parseContentState(remark) ?: state
                }
            }
        }

        val detailTags = doc.select(".module-info-tag-link a[href*=class=]").mapNotNull { a ->
            val slug = a.attr("href").substringAfter("class=", "").substringBefore("&").trim()
            val label = a.text().trim()
            if (slug.isEmpty() || slug.equals("None", ignoreCase = true) || label.isEmpty()) {
                null
            } else {
                ContentTag(label, "$PREFIX_CLASS$slug", source)
            }
        }.toSet()

        val chapters = parseChapters(doc)
        return base.copy(
            title = title,
            coverUrl = coverUrl,
            largeCoverUrl = coverUrl,
            description = description,
            authors = authors.ifEmpty { base.authors },
            state = state,
            tags = detailTags.ifEmpty { base.tags },
            chapters = chapters,
        )
    }

    private fun parseContentState(remark: String): ContentState? = when {
        remark.contains("完结") || remark.contains("全集") -> ContentState.FINISHED
        remark.contains("更新") || remark.contains("连载") -> ContentState.ONGOING
        else -> null
    }

    private fun parseChapters(doc: Document): List<ContentChapter> {
        val tabNames = doc.select("#y-playList .module-tab-item span")
            .map { it.text().trim() }
            .filter { it.isNotEmpty() }
        val playLists = doc.select(".module-play-list")
        if (playLists.isEmpty()) return emptyList()

        val multiBranch = playLists.size > 1 && tabNames.size >= playLists.size
        val chapters = ArrayList<ContentChapter>()
        val seenUrls = LinkedHashSet<String>()

        playLists.forEachIndexed { listIdx, listEl ->
            val branch = if (multiBranch) tabNames.getOrNull(listIdx) else null
            val anchors = listEl.select("a[href^=/vod/play/]")
            anchors.forEachIndexed { epIdx, anchor ->
                val href = anchor.attr("href").trim()
                if (href.isEmpty()) return@forEachIndexed
                val relUrl = href.toRelativeUrl(domain)
                val dedupKey = if (branch != null) "$branch|$relUrl" else relUrl
                if (!seenUrls.add(dedupKey)) return@forEachIndexed

                val epTitle = anchor.text().trim().ifEmpty { "第${epIdx + 1}集" }
                val epNum = EPISODE_NUM_REGEX.find(epTitle)?.groupValues?.get(1)?.toFloatOrNull()
                    ?: (epIdx + 1).toFloat()

                chapters.add(
                    ContentChapter(
                        id = generateUid(relUrl),
                        url = relUrl,
                        title = epTitle,
                        number = epNum,
                        uploadDate = 0L,
                        volume = 0,
                        branch = branch,
                        scanlator = null,
                        source = source,
                    ),
                )
            }
        }
        return chapters
    }

    internal fun extractDynPlaysPath(html: String): String? {
        return DYN_PLAYS_PATH_REGEX.find(html)?.groupValues?.get(1)
    }

    internal fun parseDynPlaysJson(body: String, url: String = ""): List<String> {
        val json = try {
            JSONObject(body)
        } catch (e: JSONException) {
            throw ParseException("OmoFun：播放接口 JSON 解析失败: ${e.message}", url, e)
        }
        val array = json.optJSONArray("video_plays") ?: return emptyList()

        val candidates = ArrayList<Pair<Int, String>>()
        val seen = LinkedHashSet<String>()
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val rawUrl = item.optString("play_data").trim().replace("\\/", "/")
            if (!isValidDirectVideoUrl(rawUrl) || !seen.add(rawUrl)) continue
            val srcSite = item.optString("src_site").trim().lowercase()
            candidates.add(streamPriority(rawUrl, srcSite) to rawUrl)
        }

        return candidates.sortedBy { it.first }.map { it.second }
    }

    private fun streamPriority(url: String, srcSite: String): Int {
        val lower = url.lowercase()
        val isM3u8 = lower.contains(".m3u8")
        val isPreferredHost = PREFERRED_STREAM_HOSTS.any { lower.contains(it) } ||
            srcSite in PREFERRED_SRC_SITES
        return when {
            isM3u8 && isPreferredHost -> 0
            isM3u8 -> 1
            else -> 2
        }
    }

    private fun isValidDirectVideoUrl(url: String): Boolean {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return false
        if (url.contains("/_player_x_/")) return false
        val lower = url.lowercase()
        return lower.contains(".m3u8") || lower.contains(".mp4")
    }

    private fun extractCoverUrl(img: Element?): String? {
        if (img == null) return null
        val candidates = listOfNotNull(
            img.attrAsAbsoluteUrlOrNull("data-original"),
            img.attrAsAbsoluteUrlOrNull("data-src"),
            img.attrAsAbsoluteUrlOrNull("src"),
        )
        return candidates.firstOrNull { !isPlaceholderImage(it) }
    }

    private fun isPlaceholderImage(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains("loading.gif") ||
            lower.contains("load.gif") ||
            lower.contains("placeholder") ||
            lower.contains("nopic") ||
            lower.contains("6cf71c9bd9202fb914469fbcfc105955.gif")
    }

    companion object {
        private const val LIST_PAGE_SIZE = 40
        private const val DEFAULT_CHANNEL = "anime"
        private const val PREFIX_CHANNEL = "channel:"
        private const val PREFIX_CLASS = "class:"
        private const val PREFIX_YEAR = "year:"

        private val EPISODE_NUM_REGEX = Regex("""第\s*(\d+(?:\.\d+)?)\s*[集话]""")
        private val DYN_PLAYS_PATH_REGEX = Regex("""["'](/_dyn_plays/[^"'\s]+)["']""")

        private val PREFERRED_STREAM_HOSTS = listOf(
            "bfvvs.com",
            "bfikuncdn.com",
            "gsuus.com",
            "jisuzyv.com",
            "ukubf",
        )
        private val PREFERRED_SRC_SITES = setOf("ikzy", "ukzy", "jszy", "bfzy")

        private val CHANNELS = listOf(
            "anime" to "日漫",
            "movie" to "剧场版",
        )

        private val GENRE_CLASSES = listOf(
            "qi-huan" to "奇幻",
            "mao-xian" to "冒险",
            "dong-zuo" to "动作",
            "xi-ju" to "喜剧",
            "ai-qing" to "爱情",
            "ke-huan" to "科幻",
            "xuan-yi" to "悬疑",
            "ju-qing" to "剧情",
        )

        private val YEARS: List<Pair<String, String>> by lazy {
            val currentYear = Calendar.getInstance().get(Calendar.YEAR)
            (currentYear downTo 2010).map { it.toString() to it.toString() } +
                listOf("lt__2010" to "2010以前")
        }
    }
}
