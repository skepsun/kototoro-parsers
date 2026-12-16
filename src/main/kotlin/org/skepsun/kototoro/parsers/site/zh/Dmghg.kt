package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONException
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentSourceParser
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.*
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.*
import java.net.URLDecoder
import java.util.EnumSet
import java.util.LinkedHashSet

/**
 * 动漫共和国 (mxproCMS)
 */
@ContentSourceParser("DMGHG", "动漫共和国", "zh", type = ContentType.VIDEO)
internal class Dmghg(
    context: ContentLoaderContext,
) : WebSelectorParser(
    source = ContentParserSource.DMGHG,
    context = context,
    pageSize = 54,
) {
    override val configKeyDomain = ConfigKey.Domain("www.dmghg1.com")

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override val searchUrlTemplate = ""
    override val requestInterval = 1000

    private val requestMutex = Mutex()
    private var lastRequestAtMs = 0L

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.UPDATED,
        SortOrder.POPULARITY,
        SortOrder.RATING,
    )

    override val filterCapabilities: ContentListFilterCapabilities
        get() = ContentListFilterCapabilities(
            isSearchSupported = true,
            isSearchWithFiltersSupported = false,
            isMultipleTagsSupported = false,
            isYearSupported = true,
        )

    override suspend fun getFilterOptions(): ContentListFilterOptions {
        val categories = listOf(
            "1" to "TV动画",
            "2" to "剧场版",
            "3" to "电影",
            "4" to "电视剧",
            "5" to "短剧",
        ).map { (id, label) ->
            ContentTag(title = label, key = "cat:$id", source = source)
        }

        val genres = listOf(
            "冒险", "热血", "战斗", "搞笑", "奇幻", "科幻", "机战", "爱情",
            "悬疑", "惊悚", "后宫", "校园", "玄幻", "运动", "竞技", "百合",
            "治愈", "萝莉", "耽美", "游戏", "社会", "职场", "泡面番",
        ).map { name ->
            ContentTag(title = name, key = "class:$name", source = source)
        }

        val allTags = LinkedHashSet<ContentTag>(categories.size + genres.size).apply {
            addAll(categories)
            addAll(genres)
        }

        return ContentListFilterOptions(
            availableTags = allTags,
            tagGroups = listOf(
                ContentTagGroup("分类", categories.toSet()),
                ContentTagGroup("剧情", genres.toSet()),
            ),
            availableContentTypes = EnumSet.of(ContentType.VIDEO),
        )
    }

    override fun buildListUrl(page: Int, order: SortOrder, filter: ContentListFilter): String {
        val query = filter.query?.trim().orEmpty()
        if (query.isNotEmpty()) {
            val encoded = query.urlEncoded()
            return if (page <= 1) {
                "https://$domain/index.php/vod/search.html?wd=$encoded"
            } else {
                "https://$domain/index.php/vod/search/page/$page/wd/$encoded.html"
            }
        }

        var catId = "1"
        var genre = ""
        for (tag in filter.tags) {
            when {
                tag.key.startsWith("cat:") -> catId = tag.key.removePrefix("cat:").ifBlank { "1" }
                tag.key.startsWith("class:") -> genre = tag.key.removePrefix("class:")
            }
        }

        val by = when (order) {
            SortOrder.POPULARITY -> "hits"
            SortOrder.RATING -> "score"
            else -> "time"
        }

        val sb = StringBuilder("https://$domain/index.php/vod/show")
        if (by != "time") {
            sb.append("/by/").append(by)
        }
        if (genre.isNotEmpty()) {
            sb.append("/class/").append(genre.urlEncoded())
        }
        sb.append("/id/").append(catId)
        if (page > 1) {
            sb.append("/page/").append(page)
        }
        if (filter.year > 0) {
            sb.append("/year/").append(filter.year)
        }
        sb.append(".html")
        return sb.toString()
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        throttleRequest()
        val url = buildListUrl(page, order, filter)
        val doc = webClient.httpGet(url, getRequestHeaders()).parseHtml()
        return parseListDocument(doc, page = page, isSearch = !filter.query.isNullOrBlank())
    }

    internal fun parseListDocument(doc: Document, page: Int, isSearch: Boolean): List<Content> {
        if (isOutOfBoundsPage(doc, page, isSearch)) {
            return emptyList()
        }

        return if (isSearch) {
            parseSearchCards(doc)
        } else {
            parseShowCards(doc)
        }
    }

    private fun isOutOfBoundsPage(doc: Document, page: Int, isSearch: Boolean): Boolean {
        if (page <= 1) return false
        val pager = doc.selectFirst("#page")
        if (pager == null) {
            return isSearch
        }

        val currentPage = pager.selectFirst(".page-current")?.text()?.trim()?.toIntOrNull()
        if (currentPage == null || currentPage != page) {
            return true
        }

        val lastPage = pager.select("a.page-link[href*=/page/]").mapNotNull { link ->
            PAGE_NUMBER_REGEX.find(link.attr("href"))?.groupValues?.get(1)?.toIntOrNull()
        }.maxOrNull()
        return lastPage != null && page > lastPage
    }

    private fun parseShowCards(doc: Document): List<Content> {
        val seen = LinkedHashSet<String>()
        val items = ArrayList<Content>(pageSize)
        for (card in doc.select("a.module-poster-item")) {
            val href = card.attr("href").trim()
            if (href.isBlank() || !href.contains("/vod/detail/")) continue
            val relUrl = href.toRelativeUrl(domain)
            if (!seen.add(relUrl)) continue

            val title = card.selectFirst(".module-poster-item-title")?.text()?.trim()
                ?.ifBlank { null }
                ?: card.attr("title").trim().ifBlank { null }
                ?: continue

            val coverUrl = extractImageUrl(card.selectFirst("img"))
            val rating = parseDoubanRating(card.selectFirst(".module-item-douban")?.text())
            items.add(
                Content(
                    id = generateUid(relUrl),
                    url = relUrl,
                    publicUrl = relUrl.toAbsoluteUrl(domain),
                    title = title,
                    altTitles = emptySet(),
                    rating = rating,
                    contentRating = null,
                    tags = emptySet(),
                    state = null,
                    authors = emptySet(),
                    coverUrl = coverUrl,
                    largeCoverUrl = null,
                    description = null,
                    chapters = null,
                    source = source,
                ),
            )
        }
        return items
    }

    private fun parseSearchCards(doc: Document): List<Content> {
        val seen = LinkedHashSet<String>()
        val items = ArrayList<Content>()
        // Strictly scope to search result container so fallback recommendation blocks are excluded.
        for (card in doc.select(".module-items.module-card-items .module-card-item")) {
            val titleAnchor = card.selectFirst(".module-card-item-title a[href]")
                ?: card.selectFirst("a.module-card-item-poster[href]")
                ?: continue
            val href = titleAnchor.attr("href").trim()
            if (href.isBlank() || !href.contains("/vod/detail/")) continue
            val relUrl = href.toRelativeUrl(domain)
            if (!seen.add(relUrl)) continue

            val title = card.selectFirst(".module-card-item-title a")?.text()?.trim()
                ?.ifBlank { null }
                ?: card.selectFirst("img")?.attr("alt")?.trim()?.ifBlank { null }
                ?: continue

            val coverUrl = extractImageUrl(card.selectFirst("img"))
            val rating = parseDoubanRating(card.selectFirst(".module-item-douban")?.text())
            items.add(
                Content(
                    id = generateUid(relUrl),
                    url = relUrl,
                    publicUrl = relUrl.toAbsoluteUrl(domain),
                    title = title,
                    altTitles = emptySet(),
                    rating = rating,
                    contentRating = null,
                    tags = emptySet(),
                    state = null,
                    authors = emptySet(),
                    coverUrl = coverUrl,
                    largeCoverUrl = null,
                    description = null,
                    chapters = null,
                    source = source,
                ),
            )
        }
        return items
    }

    override suspend fun getDetails(manga: Content): Content {
        throttleRequest()
        val doc = webClient.httpGet(manga.url.toAbsoluteUrl(domain), getRequestHeaders()).parseHtml()
        return parseDetailsDocument(doc, manga)
    }

    internal fun parseDetailsDocument(doc: Document, manga: Content): Content {
        val coverUrl = extractImageUrl(doc.selectFirst(".module-info-poster .module-item-pic img"))
            ?: manga.coverUrl

        val description = doc.selectFirst(".module-info-introduction-content p")?.text()?.trim()?.ifBlank { null }
            ?: doc.selectFirst(".module-info-introduction-content")?.text()?.trim()?.ifBlank { null }
            ?: manga.description

        val state = parseContentState(doc)
        val authors = parseDirectors(doc).ifEmpty { manga.authors }
        val rating = parseDoubanRating(doc.selectFirst(".module-item-douban")?.text())
            .takeIf { it != RATING_UNKNOWN } ?: manga.rating
        val tags = doc.select(".module-info-tag a[href*=/class/]").mapNotNull { a ->
            val label = a.text().trim()
            if (label.isEmpty()) null else ContentTag(title = label, key = "class:$label", source = source)
        }.toSet().ifEmpty { manga.tags }

        val chapters = parseGroupedChapters(doc)

        return manga.copy(
            publicUrl = manga.url.toAbsoluteUrl(domain),
            coverUrl = coverUrl,
            largeCoverUrl = coverUrl,
            description = description,
            authors = authors,
            rating = rating,
            state = state ?: manga.state,
            tags = tags,
            chapters = chapters,
        )
    }

    private fun parseDirectors(doc: Document): Set<String> {
        for (item in doc.select(".module-info-item")) {
            val label = item.selectFirst(".module-info-item-title")?.text()?.trim().orEmpty()
            if (!label.contains("导演")) continue
            return item.select(".module-info-item-content a").mapNotNull { a ->
                val name = a.text().trim()
                name.takeIf { it.isNotEmpty() && it != "未知" }
            }.toSet()
        }
        return emptySet()
    }

    private fun parseDoubanRating(text: String?): Float {
        val raw = text ?: return RATING_UNKNOWN
        val score = DOUBAN_SCORE_REGEX.find(raw)?.groupValues?.get(1)?.toFloatOrNull()
            ?: return RATING_UNKNOWN
        return if (score > 0f && score <= 10f) score / 10f else RATING_UNKNOWN
    }

    private fun parseContentState(doc: Document): ContentState? {
        for (item in doc.select(".module-info-item")) {
            val label = item.selectFirst(".module-info-item-title")?.text()?.trim().orEmpty()
            if (!label.contains("备注") && !label.contains("状态")) continue
            val value = item.selectFirst(".module-info-item-content")?.text()?.trim().orEmpty()
            return when {
                value.contains("完结") -> ContentState.FINISHED
                value.contains("连载") || value.contains("更新") -> ContentState.ONGOING
                else -> null
            }
        }
        return null
    }

    private fun parseGroupedChapters(doc: Document): List<ContentChapter> {
        val tabs = doc.select("#y-playList .module-tab-item.tab-item")
        val playLists = doc.select(".module-list.sort-list.tab-list .module-play-list-content")
        val chapters = ArrayList<ContentChapter>()

        for (i in tabs.indices) {
            val playList = playLists.getOrNull(i) ?: continue
            val links = playList.select("a.module-play-list-link[href], a[href]")
            // Filter out empty lines (e.g. empty sid3 tab with 0 episodes).
            if (links.isEmpty()) continue

            val tab = tabs[i]
            val branchName = tab.selectFirst("span")?.text()?.trim()
                ?.ifBlank { null }
                ?: tab.attr("data-dropdown-value").trim().ifBlank { null }
                ?: "线路${i + 1}"

            var epCounter = 1
            for (a in links) {
                val href = a.attr("href").trim()
                if (href.isBlank()) continue
                val relUrl = href.toRelativeUrl(domain)
                val title = a.text().trim().ifBlank { "第${epCounter}集" }
                val epNum = EPISODE_NUMBER_REGEX.find(title)?.groupValues?.get(1)?.toFloatOrNull()
                    ?: epCounter.toFloat()

                chapters.add(
                    ContentChapter(
                        id = generateUid("$relUrl|$branchName|$epNum"),
                        url = relUrl,
                        title = title,
                        number = epNum,
                        uploadDate = 0L,
                        volume = 0,
                        branch = branchName,
                        scanlator = null,
                        source = source,
                    ),
                )
                epCounter++
            }
        }

        return chapters
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        throttleRequest()
        val fullUrl = chapter.url.toAbsoluteUrl(domain)
        val doc = webClient.httpGet(fullUrl, getRequestHeaders()).parseHtml()
        val videoUrl = parsePlayUrlFromHtml(doc.outerHtml(), fullUrl)
        return listOf(
            ContentPage(
                id = generateUid(videoUrl),
                url = videoUrl,
                preview = null,
                source = source,
                headers = mapOf(
                    "User-Agent" to (config[userAgentKey] ?: UserAgents.CHROME_DESKTOP),
                ),
            ),
        )
    }

    internal fun parsePlayUrlFromHtml(html: String, pageUrl: String): String {
        val rawUrl = extractPlayerAaaaUrl(html, pageUrl)
            ?: throw ParseException("DMGHG: player_aaaa 未包含有效视频流", pageUrl)
        return encodeStreamUrl(rawUrl)
    }

    private fun extractPlayerAaaaUrl(html: String, pageUrl: String): String? {
        val idx = html.indexOf("player_aaaa")
        if (idx < 0) return null
        val openBrace = html.indexOf('{', idx)
        if (openBrace < 0) return null

        var depth = 0
        var closeBrace = -1
        for (i in openBrace until html.length) {
            when (html[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) {
                        closeBrace = i
                        break
                    }
                }
            }
        }
        if (closeBrace < 0) return null

        val jsonText = html.substring(openBrace, closeBrace + 1)
        val config = try {
            JSONObject(jsonText)
        } catch (e: JSONException) {
            throw ParseException("DMGHG: player_aaaa JSON 解析失败: ${e.message}", pageUrl, e)
        }

        val value = config.optString("url").trim()
        if (value.isEmpty()) return null

        val decoded = when (config.optInt("encrypt")) {
            1 -> URLDecoder.decode(value, "UTF-8")
            2 -> URLDecoder.decode(context.decodeBase64(value).toString(Charsets.UTF_8), "UTF-8")
            else -> value
        }.trim()

        return decoded.takeIf { it.contains(".m3u8") || it.contains(".mp4") }
    }

    internal fun encodeStreamUrl(rawUrl: String): String {
        val schemeIdx = rawUrl.indexOf("://")
        if (schemeIdx < 0) return percentEncodeNonAscii(rawUrl)
        val authorityStart = schemeIdx + 3
        val pathStart = rawUrl.indexOf('/', authorityStart)
        if (pathStart < 0) return rawUrl

        val queryStart = rawUrl.indexOf('?', pathStart)
        val fragmentStart = rawUrl.indexOf('#', pathStart)
        val pathEnd = listOf(queryStart, fragmentStart).filter { it >= 0 }.minOrNull() ?: rawUrl.length

        val prefix = rawUrl.substring(0, pathStart)
        val path = rawUrl.substring(pathStart, pathEnd)
        val suffix = rawUrl.substring(pathEnd)
        return prefix + percentEncodeNonAscii(path) + suffix
    }

    private fun percentEncodeNonAscii(segment: String): String {
        val sb = StringBuilder(segment.length)
        var i = 0
        while (i < segment.length) {
            val cp = segment.codePointAt(i)
            val charCount = Character.charCount(cp)
            when {
                cp == ' '.code -> sb.append("%20")
                cp <= 0x7F -> sb.appendCodePoint(cp)
                else -> {
                    val bytes = String(Character.toChars(cp)).toByteArray(Charsets.UTF_8)
                    for (b in bytes) {
                        sb.append('%')
                        sb.append("%02X".format(b.toInt() and 0xFF))
                    }
                }
            }
            i += charCount
        }
        return sb.toString()
    }

    private fun extractImageUrl(img: Element?): String? {
        if (img == null) return null
        val candidates = listOf(
            img.attrAsAbsoluteUrlOrNull("data-original"),
            img.attrAsAbsoluteUrlOrNull("data-src"),
            img.attrAsAbsoluteUrlOrNull("data-lazy"),
            img.attrAsAbsoluteUrlOrNull("src"),
        )
        return candidates.firstOrNull { url -> url != null && !isPlaceholderImage(url) }
            ?: img.attrAsAbsoluteUrlOrNull("src")
    }

    private fun isPlaceholderImage(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains("load.gif") ||
            lower.contains("loading") ||
            lower.contains("placeholder") ||
            lower.contains("f24134dbcd82032b474c2915663c698a") ||
            lower.contains("421904026173c8b1ee8ac9117df3facc")
    }

    private suspend fun throttleRequest() {
        val intervalMs = requestInterval.toLong()
        if (intervalMs <= 0L) return
        requestMutex.withLock {
            val now = System.currentTimeMillis()
            val elapsed = now - lastRequestAtMs
            if (lastRequestAtMs > 0L && elapsed < intervalMs) {
                delay(intervalMs - elapsed)
            }
            lastRequestAtMs = System.currentTimeMillis()
        }
    }

    private companion object {
        val PAGE_NUMBER_REGEX = Regex("""/page/(\d+)\.html""")
        val EPISODE_NUMBER_REGEX = Regex("""第\s*(\d+(?:\.\d+)?)\s*[话集]""")
        val DOUBAN_SCORE_REGEX = Regex("""(\d+(?:\.\d+)?)""")
    }
}
