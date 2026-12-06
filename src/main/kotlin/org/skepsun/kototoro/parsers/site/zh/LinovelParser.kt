package org.skepsun.kototoro.parsers.site.zh

import okhttp3.Headers
import org.jsoup.Jsoup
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
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.EnumSet

/**
 * 轻之文库（www.linovel.net）—— 原创轻小说平台。
 *
 * 站点协议：
 * - 分类列表：`/cat/{catId}.html?sort={sort}&sign={sign}&page={page}`，36 本/页；
 *   `catId=-1` 为全部，`sort`: `hot`=综合、`updates`=最近更新、`fav`=最多收藏。
 * - 搜索：`/search/index?kw={query}&page={page}`，卡片为 `a.search-book[href^=/book/]`，无命中时返回 0 条。
 * - 详情：`/book/{id}.html`，目录在 `.section-list .section`（含分卷标题 `.volume-title` 与章节 `.chapter a`）。
 * - 正文：`/book/{id}/{cid}.html` 的 `.article-text` 内含 `<p>` 段落与插图 `<img>`。
 */
@ContentSourceParser("LINOVEL", "轻之文库", "zh", type = ContentType.NOVEL)
internal class LinovelParser(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.LINOVEL, pageSize = LIST_PAGE_SIZE),
    ContentParserAuthProvider {

    override val authUrl: String
        get() = "https://$domain/auth/login"

    override suspend fun isAuthorized(): Boolean {
        val cookies = context.cookieJar.getCookies(domain)
        return cookies.any { it.name in AUTH_COOKIE_NAMES && it.value.isNotBlank() }
    }

    override suspend fun getUsername(): String {
        if (!isAuthorized()) {
            throw AuthRequiredException(source)
        }
        val doc = webClient.httpGet("https://$domain/").parseHtml()
        return doc.selectFirst(".user-nick, .nav-user .name, .header-user .username")
            ?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw AuthRequiredException(source)
    }

    override val configKeyDomain = ConfigKey.Domain("www.linovel.net")

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.POPULARITY,
        SortOrder.UPDATED,
        SortOrder.RATING,
    )

    override val filterCapabilities: ContentListFilterCapabilities
        get() = ContentListFilterCapabilities(
            isSearchSupported = true,
            isSearchWithFiltersSupported = false,
            isMultipleTagsSupported = true,
            isTagsExclusionSupported = false,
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
        val catTags = CATEGORIES.map { (id, title) -> ContentTag(title, "cat:$id", source) }.toSet()
        val signTags = SIGNS.map { (id, title) -> ContentTag(title, "sign:$id", source) }.toSet()
        return ContentListFilterOptions(
            availableTags = catTags + signTags,
            tagGroups = listOf(
                ContentTagGroup("分类", catTags),
                ContentTagGroup("签约", signTags),
            ),
        )
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        val query = filter.query?.trim().orEmpty()
        if (query.isNotEmpty()) {
            val doc = webClient.httpGet(searchUrl(query, page)).parseHtml()
            return parseSearchCards(doc)
        }
        val doc = webClient.httpGet(listUrl(page, order, filter)).parseHtml()
        return parseCategoryCards(doc)
    }

    override suspend fun getDetails(manga: Content): Content {
        val doc = webClient.httpGet(manga.url.toAbsoluteUrl(domain)).parseHtml()
        return parseDetails(doc, manga)
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val pageUrl = chapter.url.toAbsoluteUrl(domain)
        val doc = webClient.httpGet(pageUrl).parseHtml()
        val bodyHtml = extractChapterHtml(doc, pageUrl)
        return listOf(
            ContentPage(
                id = generateUid(chapter.url),
                url = buildChapterDocument(chapter.title, bodyHtml).toDataUrl(),
                preview = null,
                source = source,
            ),
        )
    }

    override suspend fun getPageUrl(page: ContentPage): String = page.url

    internal fun listUrl(page: Int, order: SortOrder, filter: ContentListFilter): String {
        val catId = filter.tags.firstOrNull { it.key.startsWith("cat:") }
            ?.key?.removePrefix("cat:") ?: "-1"
        val signId = filter.tags.firstOrNull { it.key.startsWith("sign:") }
            ?.key?.removePrefix("sign:") ?: "-1"
        val sort = when (order) {
            SortOrder.UPDATED -> "updates"
            SortOrder.RATING -> "fav"
            else -> "hot"
        }
        val pagePart = if (page > 1) "&page=$page" else ""
        return "https://$domain/cat/$catId.html?sort=$sort&sign=$signId$pagePart"
    }

    internal fun searchUrl(query: String, page: Int): String {
        val pagePart = if (page > 1) "&page=$page" else ""
        return "https://$domain/search/index?kw=${query.urlEncoded()}$pagePart"
    }

    internal fun parseCategoryCards(doc: Document): List<Content> {
        return doc.select(".rank-book-list .rank-book, .book-list .book-item, .rank-book-list > div").mapNotNull { card ->
            val anchor = card.selectFirst("a.book-name[href^=/book/]") ?: return@mapNotNull null
            parseCardElement(card, anchor, anchor.text().trim())
        }
    }

    internal fun parseSearchCards(doc: Document): List<Content> {
        return doc.select("a.search-book[href^=/book/]").mapNotNull { anchor ->
            val title = anchor.selectFirst(".book-name")?.text()?.trim().orEmpty()
            parseCardElement(anchor, anchor, title)
        }
    }

    private fun parseCardElement(container: Element, linkEl: Element, title: String): Content? {
        val relUrl = linkEl.attrAsRelativeUrlOrNull("href") ?: return null
        if (title.isEmpty() || !BOOK_URL_REGEX.matches(relUrl)) return null
        val coverUrl = container.selectFirst(".book-cover img")?.attrAsAbsoluteUrlOrNull("src")
        val description = container.selectFirst(".book-intro")?.text()?.trim()?.takeIf { it.isNotEmpty() }
        val tags = container.select(".book-tags a.book-tag[href^=/cat/]").mapNotNull { tagEl ->
            val catId = CAT_ID_REGEX.find(tagEl.attr("href"))?.groupValues?.get(1) ?: return@mapNotNull null
            val tagTitle = tagEl.text().trim()
            if (tagTitle.isNotEmpty()) ContentTag(tagTitle, "cat:$catId", source) else null
        }.toSet()

        return Content(
            id = generateUid(relUrl),
            title = title,
            altTitles = emptySet(),
            url = relUrl,
            publicUrl = relUrl.toAbsoluteUrl(domain),
            rating = RATING_UNKNOWN,
            contentRating = ContentRating.SAFE,
            coverUrl = coverUrl,
            tags = tags,
            state = null,
            authors = emptySet(),
            description = description,
            source = source,
        )
    }

    internal fun parseDetails(doc: Document, base: Content): Content {
        val title = doc.selectFirst("h1.book-title")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw ParseException(shortMessage = "轻之文库：详情页缺少书名", url = base.url)
        val coverUrl = doc.selectFirst(".book-cover img")?.attrAsAbsoluteUrlOrNull("src") ?: base.coverUrl
        val tags = doc.select(".book-cats a[href^=/cat/]").mapNotNull { a ->
            val catId = CAT_ID_REGEX.find(a.attr("href"))?.groupValues?.get(1) ?: return@mapNotNull null
            val name = a.text().trim()
            if (name.isNotEmpty()) ContentTag(name, "cat:$catId", source) else null
        }.toSet()
        val authors = doc.select("a[href^=/user/info]").mapNotNull { a ->
            val text = a.text().trim()
            if (text.isNotEmpty() && !text.endsWith("的作品")) text else null
        }.toSet()
        val description = doc.selectFirst(".about-text.text-content-actual")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() } ?: base.description
        val dataText = doc.selectFirst(".book-data")?.text().orEmpty()
        val state = when {
            dataText.contains("已完结") -> ContentState.FINISHED
            dataText.contains("连载中") -> ContentState.ONGOING
            else -> base.state
        }

        val chapters = mutableListOf<ContentChapter>()
        var chapterIndex = 0
        doc.select(".section-list .section").forEachIndexed { volIdx, section ->
            val volumeTitle = section.selectFirst(".volume-title")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            for (a in section.select(".chapter a[href^=/book/]")) {
                val href = a.attrAsRelativeUrlOrNull("href") ?: continue
                val epTitle = a.text().trim().ifEmpty { "第${chapterIndex + 1}话" }
                val fullTitle = if (volumeTitle != null) "$volumeTitle · $epTitle" else epTitle
                chapterIndex++
                chapters.add(
                    ContentChapter(
                        id = generateUid(href),
                        title = fullTitle,
                        number = chapterIndex.toFloat(),
                        volume = volIdx + 1,
                        url = href,
                        scanlator = null,
                        uploadDate = 0L,
                        branch = null,
                        source = source,
                    ),
                )
            }
        }

        return base.copy(
            title = title,
            coverUrl = coverUrl,
            largeCoverUrl = coverUrl,
            authors = authors.ifEmpty { base.authors },
            tags = tags.ifEmpty { base.tags },
            state = state,
            description = description,
            chapters = chapters,
        )
    }

    internal fun extractChapterHtml(doc: Document, pageUrl: String): String {
        val container = doc.selectFirst(".article-text")
            ?: throw ParseException(shortMessage = "轻之文库：未找到章节正文（可能需要登录或购买）", url = pageUrl)
        val body = Jsoup.parseBodyFragment(container.html(), doc.baseUri()).body()
        body.select("script, style, ins, iframe").remove()
        val html = body.html().trim()
        if (html.isEmpty()) {
            throw ParseException(shortMessage = "轻之文库：章节正文为空", url = pageUrl)
        }
        return html
    }

    private fun buildChapterDocument(chapterTitle: String?, bodyHtml: String): String = buildString {
        append("<!DOCTYPE html><html><head><meta charset=\"utf-8\">")
        if (!chapterTitle.isNullOrBlank()) {
            append("<title>").append(chapterTitle).append("</title>")
        }
        append("</head><body>")
        if (!chapterTitle.isNullOrBlank()) {
            append("<h1>").append(chapterTitle).append("</h1>")
        }
        append(bodyHtml)
        append("</body></html>")
    }

    private fun String.toDataUrl(): String {
        val encoded = Base64.getEncoder().encodeToString(toByteArray(StandardCharsets.UTF_8))
        return "data:text/html;charset=utf-8;base64,$encoded"
    }

    private companion object {
        const val LIST_PAGE_SIZE = 18
        val BOOK_URL_REGEX = Regex("""^/book/\d+\.html$""")
        val CAT_ID_REGEX = Regex("""/cat/(-?\d+)\.html""")
        val AUTH_COOKIE_NAMES = setOf("linovel_token", "uid", "remember_web")

        val CATEGORIES = listOf(
            "2000" to "文库精选",
            "1" to "幻想",
            "2" to "战斗",
            "3" to "恋爱",
            "4" to "异界",
            "5" to "搞笑",
            "6" to "日常",
            "7" to "校园",
            "8" to "后宫",
            "10" to "科幻",
            "11" to "治愈",
            "12" to "超能力",
            "13" to "节操",
            "14" to "妖怪",
            "15" to "恐怖",
            "16" to "妹控",
        )

        val SIGNS = listOf(
            "2" to "商业签约",
            "3" to "文库签约",
            "4" to "授权签约",
            "8" to "官方合作",
            "9" to "正版授权",
            "0" to "未签约",
        )
    }
}
