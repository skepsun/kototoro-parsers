package org.skepsun.kototoro.parsers.site.zh

import okhttp3.Headers
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentSourceParser
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.core.PagedContentParser
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.*
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.*
import org.skepsun.kototoro.parsers.util.json.getIntOrDefault
import org.skepsun.kototoro.parsers.util.json.getStringOrNull
import org.skepsun.kototoro.parsers.util.json.toJSONObjectOrNull
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.EnumSet
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 七色番动漫（www.7sefun.top）—— MacCMS 动漫视频站。
 *
 * 站点协议：
 * - 分类筛选：`/vodshow/{channel}-{area}-{by}-{genre}-{lang}----{page}---{year}.html`
 *   频道：1=TV番剧，2=剧场电影，4=特摄剧；排序：time=按时间，hits=按人气，score=按评分。
 * - 搜索：`/vodsearch/----------{page}---.html?wd={query}`，无命中时返回 0 张 `.videos .video` 卡片。
 * - 详情：`/voddetail/{id}.html`，剧集链接在 `.vod-play-list-container a[href^=/vodplay/]`。
 * - 播放：`/vodplay/{id}-{sid}-{nid}.html` 内联 `var player_aaaa={...}`；
 *   若解码后为直链（如 `.mp4`/`.m3u8`）直接返回，若 `from=lmm` 则请求 `dp.no3acg.com/player/ec.php`
 *   并用 AES-128-CBC（key=`2890{uid}tB959C`, iv=`2F131BE91247866E`）解密 `ConFig.url`。
 */
@ContentSourceParser("SEVENSEFUN", "七色番动漫", "zh", type = ContentType.VIDEO)
internal class SevenSeFun(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.SEVENSEFUN, pageSize = LIST_PAGE_SIZE) {

    override val configKeyDomain = ConfigKey.Domain("www.7sefun.top", "www.7sefun.xyz")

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
        val channelTags = CHANNELS.map { (id, title) -> ContentTag(title, "channel:$id", source) }.toSet()
        val genreTags = GENRES.map { ContentTag(it, "genre:$it", source) }.toSet()
        val areaTags = AREAS.map { ContentTag(it, "area:$it", source) }.toSet()
        val langTags = LANGS.map { ContentTag(it, "lang:$it", source) }.toSet()
        return ContentListFilterOptions(
            availableTags = channelTags + genreTags + areaTags + langTags,
            tagGroups = listOf(
                ContentTagGroup("频道", channelTags),
                ContentTagGroup("剧情", genreTags),
                ContentTagGroup("地区", areaTags),
                ContentTagGroup("语言", langTags),
            ),
        )
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        val query = filter.query?.trim().orEmpty()
        if (query.isNotEmpty()) {
            val doc = webClient.httpGet(searchUrl(query, page)).parseHtml()
            return parseCards(doc)
        }
        val doc = webClient.httpGet(showUrl(page, order, filter)).parseHtml()
        return parseCards(doc)
    }

    override suspend fun getDetails(manga: Content): Content {
        val url = manga.url.toAbsoluteUrl(domain)
        val doc = webClient.httpGet(url).parseHtml()
        return parseDetails(doc, manga)
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val pageUrl = chapter.url.toAbsoluteUrl(domain)
        val playHtml = webClient.httpGet(pageUrl).parseHtml().html()
        val playerInfo = parsePlayerConfig(playHtml, pageUrl)
        val videoUrl = if (isDirectVideoUrl(playerInfo.url)) {
            playerInfo.url
        } else {
            val ecUrl = buildEcPlayerUrl(playerInfo.from, playerInfo.url)
            val ecHeaders = Headers.headersOf("Referer", "https://$domain/")
            val ecHtml = webClient.httpGet(ecUrl, ecHeaders).parseHtml().html()
            decryptEcPlayerUrl(ecHtml, ecUrl)
        }
        return listOf(
            ContentPage(
                id = generateUid(chapter.url),
                url = videoUrl,
                preview = pageUrl,
                source = source,
            ),
        )
    }

    internal fun showUrl(page: Int, order: SortOrder, filter: ContentListFilter): String {
        val channel = filter.tags.firstOrNull { it.key.startsWith("channel:") }
            ?.key?.removePrefix("channel:") ?: DEFAULT_CHANNEL
        val area = filter.tags.firstOrNull { it.key.startsWith("area:") }
            ?.key?.removePrefix("area:")?.urlEncoded().orEmpty()
        val genre = filter.tags.firstOrNull { it.key.startsWith("genre:") }
            ?.key?.removePrefix("genre:")?.urlEncoded().orEmpty()
        val lang = filter.tags.firstOrNull { it.key.startsWith("lang:") }
            ?.key?.removePrefix("lang:")?.urlEncoded().orEmpty()
        val by = when (order) {
            SortOrder.POPULARITY -> "hits"
            SortOrder.RATING -> "score"
            else -> "time"
        }
        val year = filter.year.takeIf { it in 1980..2100 }?.toString().orEmpty()
        val pagePart = if (page > 1) page.toString() else ""
        return "https://$domain/vodshow/$channel-$area-$by-$genre-$lang----$pagePart---$year.html"
    }

    internal fun searchUrl(query: String, page: Int): String {
        val pagePart = if (page > 1) page.toString() else ""
        return "https://$domain/vodsearch/----------$pagePart---.html?wd=${query.urlEncoded()}"
    }

    internal fun parseCards(doc: Document): List<Content> {
        return doc.select(".videos .video").mapNotNull { card ->
            parseCard(card)
        }
    }

    private fun parseCard(card: Element): Content? {
        val anchor = card.selectFirst("a.video-wrapper[href]") ?: return null
        val relUrl = anchor.attrAsRelativeUrl("href")
        if (!relUrl.contains("/voddetail/")) return null
        val img = anchor.selectFirst("img.videoimg")
        val title = card.selectFirst(".video-name")?.text()?.trim().takeUnless { it.isNullOrEmpty() }
            ?: card.selectFirst(".video-by")?.text()?.trim().takeUnless { it.isNullOrEmpty() }
            ?: img?.attrOrNull("alt")?.trim()
            ?: return null
        val coverUrl = img?.attrAsAbsoluteUrlOrNull("src")
            ?: img?.attrAsAbsoluteUrlOrNull("data-original")
        val scoreText = card.selectFirst(".video-time-score")?.text()?.trim()
        val rating = scoreText?.toFloatOrNull()?.let { (it / 10f).coerceIn(0f, 1f) } ?: RATING_UNKNOWN
        return Content(
            id = generateUid(relUrl),
            title = title,
            altTitles = emptySet(),
            url = relUrl,
            publicUrl = relUrl.toAbsoluteUrl(domain),
            rating = rating,
            contentRating = ContentRating.SAFE,
            coverUrl = coverUrl,
            tags = emptySet(),
            state = null,
            authors = emptySet(),
            source = source,
        )
    }

    internal fun parseDetails(doc: Document, base: Content): Content {
        val detailBlock = doc.selectFirst(".video-p-detail")
            ?: throw ParseException(shortMessage = "七色番动漫：详情页结构缺失", url = base.url)
        val rawName = detailBlock.selectFirst(".video-p-name")?.ownText()
            ?.substringBefore("热度：")
            ?.trim()
            .orEmpty()
        val title = rawName.ifEmpty { base.title }
        val coverUrl = doc.selectFirst("img.author-img")?.attrAsAbsoluteUrlOrNull("src") ?: base.coverUrl

        var altTitles = base.altTitles
        val authors = linkedSetOf<String>()
        val tags = linkedSetOf<ContentTag>()
        for (sub in detailBlock.select(".video-p-sub1")) {
            val text = sub.text().trim()
            when {
                text.startsWith("别名：") -> {
                    val alts = text.removePrefix("别名：").split('/', ',').mapNotNull {
                        it.trim().takeIf { s -> s.isNotEmpty() && s != "未知" && s != title }
                    }
                    if (alts.isNotEmpty()) altTitles = alts.toSet()
                }
                text.startsWith("导演：") -> {
                    text.removePrefix("导演：").split('/', ',').forEach {
                        val name = it.trim()
                        if (name.isNotEmpty() && name != "未知") authors.add(name)
                    }
                }
                text.startsWith("类型：") -> {
                    text.removePrefix("类型：").split(',').forEach {
                        val tagName = it.trim()
                        if (tagName.isNotEmpty() && tagName != "未知") {
                            tags.add(ContentTag(tagName, "genre:$tagName", source))
                        }
                    }
                }
            }
        }

        val description = doc.selectFirst(".video-p-subtitle p")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() } ?: base.description
        val statusText = doc.selectFirst(".chat-stream .chat-header")?.ownText()?.trim().orEmpty()
        val state = when {
            statusText.contains("完结") || statusText.contains("全") -> ContentState.FINISHED
            statusText.contains("更新") || statusText.contains("连载") -> ContentState.ONGOING
            else -> base.state
        }

        val chapters = mutableListOf<ContentChapter>()
        val containers = doc.select(".chat-stream .vod-play-list-container")
        val lineNames = doc.select(".chat-stream .chat-header .chat-stream-bfq")
        containers.forEachIndexed { lineIndex, container ->
            val branch = lineNames.getOrNull(lineIndex)?.text()?.trim()?.takeIf { it.isNotEmpty() }
            container.select("a[href*=/vodplay/]").forEachIndexed { epIndex, a ->
                val href = a.attrAsRelativeUrlOrNull("href") ?: return@forEachIndexed
                val epTitle = a.attrOrNull("title")?.trim().takeUnless { it.isNullOrEmpty() }
                    ?: a.text().trim().takeIf { it.isNotEmpty() }
                    ?: "第${epIndex + 1}集"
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
            altTitles = altTitles,
            description = description,
            coverUrl = coverUrl,
            largeCoverUrl = coverUrl,
            authors = authors.ifEmpty { base.authors },
            tags = tags.ifEmpty { base.tags },
            state = state,
            chapters = chapters,
        )
    }

    internal data class PlayerConfig(val from: String, val url: String)

    internal fun parsePlayerConfig(html: String, pageUrl: String): PlayerConfig {
        val rawJson = PLAYER_JSON_REGEX.find(html)?.groupValues?.get(1)
            ?: throw ParseException(shortMessage = "七色番动漫：播放页缺少 player_aaaa", url = pageUrl)
        val json = rawJson.toJSONObjectOrNull()
            ?: throw ParseException(shortMessage = "七色番动漫：player_aaaa JSON 解析失败", url = pageUrl)
        val rawUrl = json.getStringOrNull("url")
            ?: throw ParseException(shortMessage = "七色番动漫：player_aaaa 缺少 url", url = pageUrl)
        val encrypt = json.getIntOrDefault("encrypt", 0)
        val decoded = when (encrypt) {
            1 -> URLDecoder.decode(rawUrl, StandardCharsets.UTF_8.name())
            2 -> URLDecoder.decode(
                String(Base64.getDecoder().decode(rawUrl), StandardCharsets.UTF_8),
                StandardCharsets.UTF_8.name(),
            )
            else -> rawUrl
        }
        val from = json.getStringOrNull("from").orEmpty()
        return PlayerConfig(from = from, url = decoded)
    }

    internal fun decryptEcPlayerUrl(html: String, pageUrl: String): String {
        val jsonStr = EC_CONFIG_REGEX.find(html)?.groupValues?.get(1)
            ?: throw ParseException(shortMessage = "七色番动漫：解析页缺少 ConFig", url = pageUrl)
        val json = runCatching { JSONObject(jsonStr) }.getOrNull()
            ?: throw ParseException(shortMessage = "七色番动漫：ConFig JSON 解析失败", url = pageUrl)
        val code = json.getIntOrDefault("code", 200)
        if (code != 200) {
            throw ParseException(shortMessage = "七色番动漫：上游解析线路不可用（code=$code）", url = pageUrl)
        }
        val encryptedUrl = json.getStringOrNull("url")
            ?: throw ParseException(shortMessage = "七色番动漫：ConFig 缺少 url", url = pageUrl)
        val uid = json.optJSONObject("config")?.getStringOrNull("uid")
            ?: throw ParseException(shortMessage = "七色番动漫：ConFig 缺少 config.uid", url = pageUrl)

        val keyBytes = ("2890${uid}tB959C").toByteArray(StandardCharsets.UTF_8)
        val ivBytes = "2F131BE91247866E".toByteArray(StandardCharsets.UTF_8)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(ivBytes))
        val decrypted = String(
            cipher.doFinal(Base64.getDecoder().decode(encryptedUrl)),
            StandardCharsets.UTF_8,
        ).trim()
        if (!decrypted.startsWith("http")) {
            throw ParseException(shortMessage = "七色番动漫：解密后播放地址无效", url = pageUrl)
        }
        return decrypted
    }

    private fun buildEcPlayerUrl(from: String, playUrl: String): String {
        return "https://dp.no3acg.com/player/ec.php?code=qw&if=1&from=${from.urlEncoded()}&url=${playUrl.urlEncoded()}"
    }

    private fun isDirectVideoUrl(url: String): Boolean {
        val lower = url.lowercase()
        return lower.startsWith("http") &&
            (lower.contains(".m3u8") || lower.contains(".mp4") || !lower.contains(".html"))
    }

    private companion object {
        const val LIST_PAGE_SIZE = 20
        const val DEFAULT_CHANNEL = "1"
        val PLAYER_JSON_REGEX = Regex("""var\s+player_aaaa\s*=\s*(\{.*?\})\s*[;<]""", RegexOption.DOT_MATCHES_ALL)
        val EC_CONFIG_REGEX = Regex("""let\s+ConFig\s*=\s*(\{.*?\})\s*,\s*box\b""", RegexOption.DOT_MATCHES_ALL)

        val CHANNELS = listOf(
            "1" to "TV番剧",
            "2" to "剧场电影",
            "4" to "特摄剧",
        )

        val GENRES = listOf(
            "异世界", "百合", "后宫", "热血", "穿越", "奇幻", "战斗", "搞笑",
            "日常", "科幻", "治愈", "校园", "恋爱", "冒险", "推理", "机战",
            "音乐", "恐怖", "惊悚", "泡面番", "游戏改", "小说改", "漫画改",
            "Netflix", "2025年01月", "2025年04月", "2025年07月",
        )

        val AREAS = listOf("日本")
        val LANGS = listOf("日语", "国语")
    }
}
