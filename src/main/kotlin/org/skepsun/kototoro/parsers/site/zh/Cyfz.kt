package org.skepsun.kototoro.parsers.site.zh

import okhttp3.Headers
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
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
import org.skepsun.kototoro.parsers.util.attrAsRelativeUrlOrNull
import org.skepsun.kototoro.parsers.util.attrOrNull
import org.skepsun.kototoro.parsers.util.generateUid
import org.skepsun.kototoro.parsers.util.json.getIntOrDefault
import org.skepsun.kototoro.parsers.util.json.getStringOrNull
import org.skepsun.kototoro.parsers.util.json.toJSONObjectOrNull
import org.skepsun.kototoro.parsers.util.parseHtml
import org.skepsun.kototoro.parsers.util.parseJson
import org.skepsun.kototoro.parsers.util.toAbsoluteUrl
import org.skepsun.kototoro.parsers.util.urlEncoded
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.EnumSet

/**
 * 次元方舟动漫网（www.cyfz.org）—— MacCMS 动漫视频站。
 *
 * 站点协议：
 * - 列表与筛选：`/vodshow/{channel}[/by/{time|hits|score}][/class/{genre}][/year/{year}][/page/{page}].html`
 *   可用频道：24=TV动画（默认，避开需权限的 1 号分区）、21=国漫、26=剧场版、22=欧美动漫。
 *   翻页越界时 `.page-tip` 会出现 `当前{page}/{total}页`（且列表区无卡片），需返回空列表防止重复末页。
 * - 搜索：网页搜索带验证码，改用公开接口 `GET /index.php/ajax/suggest?mid=1&wd={query}&limit=30`。
 *   该接口不分页（`page>1` 直接返回空列表），无命中时 `total=0` 返回空列表。
 * - 详情：`/pages/{id}.html`，封面优先取 `.detail-pic img` 的 `data-src`（避开占位图），
 *   线路与选集在 `.anthology` 中；优先保留 `jsm3u8` / 非 `cyfunC` 线路。
 * - 播放：`/vodplay/{id}-{ep}-{sid}.html` 内联 `var player_aaaa={...}`（`encrypt=1` 为 URL 编码），
 *   拦截 `adVideoLp` / `yximgs.com` 广告视频以及 `cyfunC`（`lmm21.com` 嵌套页）。
 */
@ContentSourceParser("CYFZ", "次元方舟", "zh", type = ContentType.VIDEO)
internal class Cyfz(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.CYFZ, pageSize = LIST_PAGE_SIZE, searchPageSize = SEARCH_PAGE_SIZE) {

    override val configKeyDomain = ConfigKey.Domain("www.cyfz.org")

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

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
        val channelTags = CHANNELS.map { (id, title) -> ContentTag(title, "channel:$id", source) }.toSet()
        val genreTags = GENRES.map { ContentTag(it, "genre:$it", source) }.toSet()
        return ContentListFilterOptions(
            availableTags = channelTags + genreTags,
            tagGroups = listOf(
                ContentTagGroup("频道", channelTags),
                ContentTagGroup("类型", genreTags),
            ),
            availableContentTypes = EnumSet.of(ContentType.VIDEO),
        )
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        val query = filter.query?.trim().orEmpty()
        if (query.isNotEmpty()) {
            if (page > 1) return emptyList()
            val json = webClient.httpGet(searchUrl(query)).parseJson()
            return parseSuggestJson(json)
        }
        val doc = webClient.httpGet(showUrl(page, order, filter)).parseHtml()
        return parseCatalog(doc, page)
    }

    override suspend fun getDetails(manga: Content): Content {
        val url = manga.url.toAbsoluteUrl(domain)
        val doc = webClient.httpGet(url).parseHtml()
        return parseDetails(doc, manga)
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val pageUrl = chapter.url.toAbsoluteUrl(domain)
        val playHtml = webClient.httpGet(pageUrl).parseHtml().html()
        val streamUrl = resolvePlayableStreamUrl(playHtml, pageUrl, chapter.branch)
        return listOf(
            ContentPage(
                id = generateUid(chapter.url),
                url = streamUrl,
                preview = pageUrl,
                source = source,
            ),
        )
    }

    internal fun showUrl(page: Int, order: SortOrder, filter: ContentListFilter): String {
        val channel = filter.tags.firstOrNull { it.key.startsWith("channel:") }
            ?.key?.removePrefix("channel:") ?: DEFAULT_CHANNEL
        val genre = filter.tags.firstOrNull { it.key.startsWith("genre:") }
            ?.key?.removePrefix("genre:")
        val by = when (order) {
            SortOrder.POPULARITY -> "hits"
            SortOrder.RATING -> "score"
            else -> "time"
        }
        val year = filter.year.takeIf { it in 1980..2100 }?.toString()

        val sb = StringBuilder("https://$domain/vodshow/$channel")
        if (by != "time" || genre != null || year != null || page > 1) {
            sb.append("/by/").append(by)
        }
        if (genre != null) {
            sb.append("/class/").append(genre.urlEncoded())
        }
        if (year != null) {
            sb.append("/year/").append(year)
        }
        if (page > 1) {
            sb.append("/page/").append(page)
        }
        sb.append(".html")
        return sb.toString()
    }

    internal fun searchUrl(query: String): String {
        return "https://$domain/index.php/ajax/suggest?mid=1&wd=${query.urlEncoded()}&limit=$SEARCH_PAGE_SIZE"
    }

    internal fun parseSuggestJson(json: JSONObject): List<Content> {
        val code = json.getIntOrDefault("code", 0)
        if (code != 1) {
            throw ParseException(shortMessage = "次元方舟：搜索接口返回异常（code=$code）", url = "https://$domain/")
        }
        val total = json.getIntOrDefault("total", 0)
        val array = json.optJSONArray("list")
        if (total <= 0 || array == null || array.length() == 0) {
            return emptyList()
        }
        val result = ArrayList<Content>(array.length())
        val seen = HashSet<Long>(array.length())
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val id = item.optLong("id", 0L)
            if (id <= 0L) continue
            val title = item.getStringOrNull("name")?.trim().takeUnless { it.isNullOrEmpty() } ?: continue
            val relUrl = "/pages/$id.html"
            val uid = generateUid(relUrl)
            if (!seen.add(uid)) continue
            val pic = item.getStringOrNull("pic")
                ?.trim()
                ?.takeIf { it.isNotEmpty() && !isPlaceholderCover(it) }
                ?.toAbsoluteUrl(domain)
            result.add(
                Content(
                    id = uid,
                    title = title,
                    altTitles = emptySet(),
                    url = relUrl,
                    publicUrl = relUrl.toAbsoluteUrl(domain),
                    rating = RATING_UNKNOWN,
                    contentRating = null,
                    coverUrl = pic,
                    tags = emptySet(),
                    state = null,
                    authors = emptySet(),
                    source = source,
                ),
            )
        }
        return result
    }

    internal fun parseCatalog(document: Document, requestedPage: Int = 1): List<Content> {
        checkVipRestriction(document)

        val pageTip = document.selectFirst(".pages .page-tip")?.text().orEmpty()
        val pageMatch = PAGE_TIP_REGEX.find(pageTip)
        if (pageMatch != null) {
            val currentPage = pageMatch.groupValues[1].toIntOrNull()
            val totalPages = pageMatch.groupValues[2].toIntOrNull()
            if (totalPages != null && (requestedPage > totalPages || (currentPage != null && currentPage > totalPages))) {
                return emptyList()
            }
        }

        val cards = document.select(".public-list-box")
        if (cards.isEmpty() && document.selectFirst(".pages, .vod-list, .list-vod") == null) {
            throw ParseException(shortMessage = "次元方舟：列表页结构缺失", url = "https://$domain/")
        }

        val result = ArrayList<Content>()
        val seen = HashSet<Long>()
        for (card in cards) {
            val anchor = card.selectFirst("a.public-list-exp[href]")
                ?: card.selectFirst("a[href*=/pages/]")
                ?: continue
            val relUrl = anchor.attrAsRelativeUrlOrNull("href") ?: continue
            if (!relUrl.contains("/pages/")) continue
            val uid = generateUid(relUrl)
            if (!seen.add(uid)) continue

            val title = anchor.attrOrNull("title")?.trim().takeUnless { it.isNullOrEmpty() }
                ?: card.selectFirst(".time-title")?.text()?.trim().takeUnless { it.isNullOrEmpty() }
                ?: continue
            val coverUrl = extractCoverUrl(anchor.selectFirst("img"))
            val scoreText = card.selectFirst(".public-list-prb")?.text()?.trim()
            val rating = scoreText?.toFloatOrNull()?.takeIf { it > 0f }?.let { (it / 10f).coerceIn(0f, 1f) }
                ?: RATING_UNKNOWN
            val subtitle = card.selectFirst(".public-list-subtitle")?.text()?.trim().orEmpty()

            result.add(
                Content(
                    id = uid,
                    title = title,
                    altTitles = emptySet(),
                    url = relUrl,
                    publicUrl = relUrl.toAbsoluteUrl(domain),
                    rating = rating,
                    contentRating = ContentRating.SAFE,
                    coverUrl = coverUrl,
                    tags = emptySet(),
                    state = parseState(subtitle),
                    authors = emptySet(),
                    source = source,
                ),
            )
        }
        return result
    }

    internal fun parseDetails(doc: Document, base: Content): Content {
        checkVipRestriction(doc)

        val detailInfo = doc.selectFirst(".detail-info")
            ?: throw ParseException(shortMessage = "次元方舟：详情页结构缺失", url = base.url)

        val title = detailInfo.selectFirst(".slide-info-title")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() } ?: base.title
        val coverUrl = extractCoverUrl(doc.selectFirst(".detail-pic img")) ?: base.coverUrl
        val rating = (doc.selectFirst(".detail-score .fraction") ?: doc.selectFirst(".detail-score"))
            ?.text()?.trim()?.toFloatOrNull()
            ?.takeIf { it > 0f }?.let { (it / 10f).coerceIn(0f, 1f) }
            ?: base.rating

        val tags = linkedSetOf<ContentTag>()
        for (a in detailInfo.select("a[href*=/vodshow/][href*=/class/]")) {
            val tagName = a.text().trim()
            if (tagName.isNotEmpty()) {
                tags.add(ContentTag(tagName, "genre:$tagName", source))
            }
        }

        val authors = linkedSetOf<String>()
        var state = base.state
        for (row in detailInfo.select(".slide-info")) {
            val text = row.text().trim()
            when {
                text.startsWith("备注") -> {
                    parseState(text)?.let { state = it }
                }
                text.startsWith("导演") -> {
                    row.select("a").forEach { a ->
                        val name = a.text().trim()
                        if (name.isNotEmpty() && name != "未知") {
                            authors.add(name)
                        }
                    }
                }
            }
        }

        val description = doc.selectFirst("#height_limit")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: base.description

        val branches = parseAnthologyBranches(doc)
        val chapters = ArrayList<ContentChapter>()
        for ((branch, box) in branches) {
            box.select("a[href*=/vodplay/]").forEachIndexed { epIndex, a ->
                val href = a.attrAsRelativeUrlOrNull("href") ?: return@forEachIndexed
                val epTitle = a.text().trim().ifEmpty { "第${epIndex + 1}集" }
                chapters.add(
                    ContentChapter(
                        id = generateUid(href),
                        title = epTitle,
                        number = (epIndex + 1).toFloat(),
                        volume = 0,
                        url = href,
                        scanlator = null,
                        uploadDate = 0L,
                        branch = branch,
                        source = source,
                    ),
                )
            }
        }

        return base.copy(
            title = title,
            coverUrl = coverUrl,
            largeCoverUrl = coverUrl,
            rating = rating,
            description = description,
            tags = tags.ifEmpty { base.tags },
            authors = authors.ifEmpty { base.authors },
            state = state,
            chapters = chapters,
        )
    }

    internal data class PlayerConfig(val from: String, val url: String)

    internal fun parsePlayerConfig(html: String, pageUrl: String): PlayerConfig {
        val rawJson = PLAYER_JSON_REGEX.find(html)?.groupValues?.get(1)
            ?: throw ParseException(shortMessage = "次元方舟：播放页缺少 player_aaaa", url = pageUrl)
        val json = rawJson.toJSONObjectOrNull()
            ?: throw ParseException(shortMessage = "次元方舟：player_aaaa JSON 解析失败", url = pageUrl)
        val rawUrl = json.getStringOrNull("url")
            ?: throw ParseException(shortMessage = "次元方舟：player_aaaa 缺少 url", url = pageUrl)
        val encrypt = json.getIntOrDefault("encrypt", 0)
        val decoded = when (encrypt) {
            1 -> unescapeJs(rawUrl)
            2 -> {
                val base64Decoded = runCatching {
                    String(Base64.getDecoder().decode(rawUrl), StandardCharsets.UTF_8)
                }.getOrElse { err ->
                    throw ParseException(
                        shortMessage = "次元方舟：player_aaaa Base64 解码失败",
                        url = pageUrl,
                        cause = err,
                    )
                }
                unescapeJs(base64Decoded)
            }
            else -> rawUrl
        }
        val from = json.getStringOrNull("from").orEmpty()
        return PlayerConfig(from = from, url = decoded)
    }

    internal fun resolvePlayableStreamUrl(playHtml: String, pageUrl: String, branch: String? = null): String {
        val playerInfo = parsePlayerConfig(playHtml, pageUrl)
        val streamUrl = playerInfo.url.trim()
        if (isAdVideoUrl(streamUrl)) {
            throw ParseException(shortMessage = "次元方舟：检测到广告视频地址，已拦截（请切换线路）", url = pageUrl)
        }
        if (playerInfo.from.equals("cyfunC", ignoreCase = true) || !isDirectVideoUrl(streamUrl)) {
            throw ParseException(
                shortMessage = "次元方舟：该线路（${branch ?: playerInfo.from}）为嵌套解析页，暂不支持直连播放，请切换其他线路",
                url = pageUrl,
            )
        }
        return streamUrl
    }

    private fun parseAnthologyBranches(doc: Document): List<Pair<String?, Element>> {
        val tabNames = doc.select(".anthology .anthology-tab a.swiper-slide").map { tab ->
            tab.ownText().replace('\u00a0', ' ').trim()
                .ifEmpty { tab.text().replace('\u00a0', ' ').trim() }
        }
        val boxes = doc.select(".anthology .anthology-list .anthology-list-box")
        val rawPairs = boxes.mapIndexed { index, box ->
            val name = tabNames.getOrNull(index)?.takeIf { it.isNotEmpty() }
            name to box
        }
        val nonCyfunC = rawPairs.filterNot { (name, _) -> isCyfunCBranch(name) }
        val candidates = if (nonCyfunC.isNotEmpty()) nonCyfunC else rawPairs
        return candidates.sortedBy { (name, _) ->
            if (isPreferredBranch(name)) 0 else 1
        }
    }

    private fun extractCoverUrl(img: Element?): String? {
        if (img == null) return null
        val candidates = listOf(
            img.attrOrNull("data-src"),
            img.attrOrNull("data-original"),
            img.attrOrNull("src"),
        )
        for (candidate in candidates) {
            val trimmed = candidate?.trim().orEmpty()
            if (trimmed.isEmpty() || isPlaceholderCover(trimmed)) continue
            return trimmed.toAbsoluteUrl(domain)
        }
        return null
    }

    private fun isPlaceholderCover(url: String): Boolean {
        val lower = url.lowercase()
        return lower.startsWith("data:image/") || lower.contains("p.upyun.com")
    }

    private fun isAdVideoUrl(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains("advideolp") || lower.contains("yximgs.com")
    }

    private fun isDirectVideoUrl(url: String): Boolean {
        val lower = url.lowercase()
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false
        if (lower.contains("lmm21.com")) return false
        val path = lower.substringBefore('?').substringBefore('#')
        return path.endsWith(".m3u8") || path.endsWith(".mp4") || path.endsWith(".flv") || path.endsWith(".mkv")
    }

    private fun checkVipRestriction(doc: Document) {
        val msg = doc.selectFirst(".msg-jump .msg-content")?.text().orEmpty()
        if (msg.contains("请升级会员") || msg.contains("没有权限访问")) {
            throw AuthRequiredException(source)
        }
    }

    private fun unescapeJs(input: String): String {
        val sb = StringBuilder(input.length)
        val bytes = ByteArrayOutputStream()
        var i = 0
        while (i < input.length) {
            if (input[i] == '%' && i + 5 < input.length && (input[i + 1] == 'u' || input[i + 1] == 'U')) {
                val hex = input.substring(i + 2, i + 6).toIntOrNull(16)
                if (hex != null) {
                    flushUtf8Bytes(bytes, sb)
                    sb.append(hex.toChar())
                    i += 6
                    continue
                }
            }
            if (input[i] == '%' && i + 2 < input.length) {
                val byteVal = input.substring(i + 1, i + 3).toIntOrNull(16)
                if (byteVal != null) {
                    bytes.write(byteVal)
                    i += 3
                    continue
                }
            }
            flushUtf8Bytes(bytes, sb)
            sb.append(input[i])
            i++
        }
        flushUtf8Bytes(bytes, sb)
        return sb.toString()
    }

    private fun flushUtf8Bytes(bytes: ByteArrayOutputStream, sb: StringBuilder) {
        if (bytes.size() > 0) {
            sb.append(String(bytes.toByteArray(), StandardCharsets.UTF_8))
            bytes.reset()
        }
    }

    private fun isCyfunCBranch(name: String?): Boolean {
        if (name.isNullOrBlank()) return false
        return name.startsWith("次元番C", ignoreCase = true) || name.contains("cyfunC", ignoreCase = true)
    }

    private fun isPreferredBranch(name: String?): Boolean {
        if (name.isNullOrBlank()) return false
        return name.startsWith("次元番G", ignoreCase = true) || name.contains("jsm3u8", ignoreCase = true)
    }

    private fun parseState(text: String): ContentState? = when {
        text.contains("完结") || text.contains("全集") || text.contains("已完结") -> ContentState.FINISHED
        text.contains("更新") || text.contains("连载") -> ContentState.ONGOING
        else -> null
    }

    private companion object {
        const val LIST_PAGE_SIZE = 40
        const val SEARCH_PAGE_SIZE = 30
        const val DEFAULT_CHANNEL = "24"
        val PAGE_TIP_REGEX = Regex("""当前\s*(\d+)\s*/\s*(\d+)\s*页""")
        val PLAYER_JSON_REGEX = Regex("""var\s+player_aaaa\s*=\s*(\{.*?\})\s*[;<]""", RegexOption.DOT_MATCHES_ALL)

        val CHANNELS = listOf(
            "24" to "TV动画",
            "21" to "国漫",
            "26" to "剧场版",
            "22" to "欧美动漫",
        )

        val GENRES = listOf(
            "奇幻", "战斗", "冒险", "搞笑", "日常", "恋爱", "校园", "治愈", "后宫", "科幻",
            "穿越", "机战", "推理", "热血", "百合", "催泪", "励志", "历史", "原创", "小说改",
            "漫画改", "游戏改", "偶像", "少女", "乙女", "智斗", "架空", "泡面", "特摄", "社团",
            "美食", "职场", "运动", "音乐", "魔法",
        )
    }
}
