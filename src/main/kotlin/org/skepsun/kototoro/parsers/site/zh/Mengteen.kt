package org.skepsun.kototoro.parsers.site.zh

import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentSourceParser
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.core.PagedContentParser
import org.skepsun.kototoro.parsers.exception.NotFoundException
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.*
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.*
import java.text.SimpleDateFormat
import java.util.EnumSet
import java.util.Locale

/**
 * 萌 teen / 635k（www.635k.com）—— 中文丝袜美腿图集站（Z-BlogPHP + Jz52_piclight 主题）。
 *
 * 站点能力：
 * - 列表：首页 `/` 与 `/page_{page}.html`；分类 `/{slug}.html` 与 `/{slug}_{page}.html`；
 *   标签详情 key 为 `tags-{标签名}`，对应站点 `/tags-{urlEncodedTag}.html` 与 `/tags-{urlEncodedTag}_{page}.html`，10 组/页。
 *   越界页可能返回带末页卡片的 200 页面或 404，两种情况均返回空列表。
 * - 搜索：服务端搜索 `/{search}/{urlEncodedQuery}.html` 与 `/{search}/{urlEncodedQuery}_{page}.html`，20 条/页；
 *   站点没有搜索筛选或排序组合，查不到时返回空 `#post_list_box`，解析时仅取结果列表并剔除推荐/空态区块。
 * - 详情：`/post/{id}.html`，标题在 `h1.focusbox-title`，标签在 `article .tags a`；
 *   多页图集通过 `ul#dm-fy a[href]` 的 `?page=N` 分页，`getPages` 遍历全部分页并按图片 URL 去重。
 * - 站点无账号/登录体系，也没有排序控件，默认即按发布时间倒序，因此仅暴露 `SortOrder.UPDATED`。
 */
@ContentSourceParser("MENGTEEN", "Mengteen", "zh", type = ContentType.IMAGE_SET)
internal class Mengteen(context: ContentLoaderContext) : PagedContentParser(
    context,
    ContentParserSource.MENGTEEN,
    pageSize = LIST_PAGE_SIZE,
    searchPageSize = SEARCH_PAGE_SIZE,
) {

    override val configKeyDomain = ConfigKey.Domain("www.635k.com", "635k.com")

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(SortOrder.UPDATED)

    override val filterCapabilities: ContentListFilterCapabilities
        get() = ContentListFilterCapabilities(
            isSearchSupported = true,
            isSearchWithFiltersSupported = false,
            isMultipleTagsSupported = false,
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
        val tags = CATEGORIES.map { (slug, title) -> ContentTag(title, slug, source) }.toSet()
        return ContentListFilterOptions(
            availableTags = tags,
            tagGroups = listOf(ContentTagGroup("分类", tags)),
            availableContentRating = EnumSet.of(ContentRating.SUGGESTIVE),
            availableContentTypes = EnumSet.of(ContentType.IMAGE_SET),
        )
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        val doc = try {
            fetchDocument(listUrl(page, filter))
        } catch (e: NotFoundException) {
            if (page > 1) {
                return emptyList()
            }
            throw e
        }
        return parseListDoc(doc, page)
    }

    override suspend fun getDetails(manga: Content): Content {
        val doc = fetchDocument(manga.url.toAbsoluteUrl(domain))
        return parseDetails(doc, manga)
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val firstUrl = chapter.url.toAbsoluteUrl(domain)
        val firstDoc = fetchDocument(firstUrl)
        val urls = linkedSetOf<String>()
        val firstImages = parseGalleryImages(firstDoc, firstUrl)
        if (firstImages.isEmpty()) {
            throw ParseException(shortMessage = "Mengteen：图集页面没有图片", url = firstUrl)
        }
        urls.addAll(firstImages)

        for (pageUrl in parseGalleryPageUrls(firstDoc, chapter.url)) {
            val doc = fetchDocument(pageUrl)
            val images = parseGalleryImages(doc, pageUrl)
            if (images.isEmpty()) {
                throw ParseException(shortMessage = "Mengteen：图集分页没有图片", url = pageUrl)
            }
            urls.addAll(images)
        }

        return urls.mapIndexed { index, imgUrl ->
            ContentPage(
                id = generateUid("${chapter.url}#p=${index + 1}"),
                url = imgUrl,
                preview = imgUrl,
                source = source,
            )
        }
    }

    private suspend fun fetchDocument(url: String): Document = webClient.httpGet(url, getRequestHeaders()).parseHtml()

    internal fun listUrl(page: Int, filter: ContentListFilter): String {
        val query = filter.query?.trim().orEmpty()
        if (query.isNotEmpty()) {
            val encoded = encodePathSegment(query)
            return if (page <= 1) {
                "https://$domain/search/$encoded.html"
            } else {
                "https://$domain/search/${encoded}_$page.html"
            }
        }
        val section = filter.tags.firstOrNull()?.key?.let(::resolveListSection)
        return when {
            section == null && page <= 1 -> "https://$domain/"
            section == null -> "https://$domain/page_$page.html"
            page <= 1 -> "https://$domain/$section.html"
            else -> "https://$domain/${section}_$page.html"
        }
    }

    private fun resolveListSection(key: String): String? {
        if (CATEGORIES.any { it.first == key }) {
            return key
        }
        if (!key.startsWith(TAG_KEY_PREFIX)) {
            return null
        }
        val rawTag = key.removePrefix(TAG_KEY_PREFIX).trim()
        if (rawTag.isEmpty()) {
            return null
        }
        val tag = if (PERCENT_ESCAPE_REGEX.containsMatchIn(rawTag)) {
            runCatching { rawTag.urlDecode() }.getOrDefault(rawTag).trim()
        } else {
            rawTag
        }
        if (tag.isEmpty() || tag.any { it == '/' || it == '?' || it == '#' }) {
            return null
        }
        return TAG_KEY_PREFIX + encodePathSegment(tag)
    }

    internal fun parseListDoc(doc: Document, requestedPage: Int = 1): List<Content> {
        // Z-Blog 对超出范围的页码可能仍返回带卡片的 200 页面，必须先用分页器末页号拦截。
        if (requestedPage > parseMaxPage(doc)) {
            return emptyList()
        }
        val container = doc.selectFirst("#post_list_box")
            ?: throw ParseException(
                shortMessage = "Mengteen：列表页缺少 #post_list_box",
                url = doc.location(),
            )
        container.select(".pageload, .related, .related-list, .recommend, .you-may-like").remove()
        return container.children()
            .filter { it.hasClass("lpost") }
            .mapNotNull { parseCard(it) }
    }

    private fun parseMaxPage(doc: Document): Int {
        val pagination = doc.selectFirst(".pagelist") ?: return 1
        var maxPage = 1
        pagination.select("a, b, strong").forEach { element ->
            val text = element.text().trim()
            val number = text.toIntOrNull()
            if (number != null) {
                maxPage = maxOf(maxPage, number)
            } else if (text.contains("尾页") || text.contains("末页")) {
                pageNumberFromHref(element.attr("href"))?.let { maxPage = maxOf(maxPage, it) }
            }
        }
        return maxPage
    }

    private fun pageNumberFromHref(href: String): Int? {
        val path = href.substringBefore('#').substringBefore('?')
        return PAGE_SUFFIX_REGEX.find(path)?.groupValues?.get(1)?.toIntOrNull()
    }

    private fun parseCard(card: Element): Content? {
        val link = card.selectFirst("h2 a[href]") ?: card.selectFirst("a[href]") ?: return null
        val relUrl = link.attrAsRelativeUrlOrNull("href") ?: return null
        if (!POST_URL_REGEX.matches(relUrl)) {
            return null
        }
        val title = link.text().trim().takeIf { it.isNotEmpty() } ?: return null
        val coverUrl = card.selectFirst(".list-img img")?.let(::parseImageUrl)
            ?: card.selectFirst("img")?.let(::parseImageUrl)
        val category = card.selectFirst(".list-meta a.item-meta[href]")
            ?: card.selectFirst(".list-meta a[href]")
        val tag = category?.let(::parseTag)

        return Content(
            id = generateUid(relUrl),
            title = title,
            altTitles = emptySet(),
            url = relUrl,
            publicUrl = relUrl.toAbsoluteUrl(domain),
            rating = RATING_UNKNOWN,
            contentRating = ContentRating.SUGGESTIVE,
            coverUrl = coverUrl,
            tags = tag?.let(::setOf) ?: emptySet(),
            state = ContentState.FINISHED,
            authors = emptySet(),
            source = source,
        )
    }

    internal fun parseDetails(doc: Document, base: Content): Content {
        val url = base.url.toAbsoluteUrl(domain)
        val article = doc.selectFirst("article#lightgallery")
            ?: throw ParseException(shortMessage = "Mengteen：详情页缺少图集正文", url = url)
        val title = doc.selectFirst("h1.focusbox-title")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw ParseException(shortMessage = "Mengteen：详情页缺少标题", url = url)
        val coverUrl = article.selectFirst("img")?.let(::parseImageUrl)
            ?: doc.selectFirst("meta[property=og:image]")?.attrOrNull("content")
            ?: base.coverUrl
        val tags = article.select(".tags a[href]").mapNotNull(::parseTag).toSet()
        val description = doc.selectFirst("meta[name=description]")?.attrOrNull("content")?.trim()
            ?.takeIf { it.isNotEmpty() } ?: base.description

        val chapter = ContentChapter(
            id = generateUid(base.url),
            title = title,
            number = 1f,
            volume = 0,
            url = base.url,
            scanlator = null,
            uploadDate = parseUploadDate(doc),
            branch = null,
            source = source,
        )

        return base.copy(
            title = title,
            coverUrl = coverUrl,
            largeCoverUrl = coverUrl,
            tags = tags.ifEmpty { base.tags },
            description = description,
            state = ContentState.FINISHED,
            chapters = listOf(chapter),
        )
    }

    internal fun parseGalleryPageUrls(doc: Document, chapterUrl: String): List<String> {
        val base = chapterUrl.toAbsoluteUrl(domain).toHttpUrlOrNull() ?: return emptyList()
        val pages = sortedMapOf<Int, String>()
        doc.select("ul#dm-fy a[href]").forEach { anchor ->
            val href = anchor.attr("href")
            val page = GALLERY_PAGE_REGEX.find(href)?.groupValues?.get(1)?.toIntOrNull() ?: return@forEach
            if (page <= 1) {
                return@forEach
            }
            val path = href.substringBefore('?').substringBefore('#')
            val encodedPath = when {
                path.startsWith("http://") || path.startsWith("https://") -> path.toHttpUrlOrNull()?.encodedPath
                path.startsWith("/") -> path
                else -> base.resolve(path)?.encodedPath
            } ?: return@forEach
            if (encodedPath != base.encodedPath) {
                return@forEach
            }
            pages.putIfAbsent(page, "https://$domain$encodedPath?page=$page")
        }
        return pages.values.toList()
    }

    private fun parseGalleryImages(doc: Document, pageUrl: String): List<String> {
        val article = doc.selectFirst("article#lightgallery")
            ?: throw ParseException(shortMessage = "Mengteen：图集页缺少正文", url = pageUrl)
        return article.select("img").mapNotNull(::parseImageUrl).distinct()
    }

    private fun parseImageUrl(img: Element): String? {
        val url = img.attrAsAbsoluteUrlOrNull("data-src") ?: img.attrAsAbsoluteUrlOrNull("src") ?: return null
        return url.takeIf { it.startsWith("https://") || it.startsWith("http://") }
    }

    private fun parseTag(anchor: Element): ContentTag? {
        val title = anchor.text().trim().takeIf { it.isNotEmpty() } ?: return null
        val rel = anchor.attrAsRelativeUrlOrNull("href") ?: return null
        val slug = rel.substringBefore('?').substringBefore('#')
            .removePrefix("/")
            .removeSuffix(".html")
            .urlDecode()
        if (slug.isEmpty()) {
            return null
        }
        return ContentTag(title = title, key = slug, source = source)
    }

    private fun parseUploadDate(doc: Document): Long {
        val candidates = listOf(
            doc.selectFirst(".focusbox time.item-meta")?.text(),
            doc.selectFirst("time.item-meta")?.text(),
            doc.selectFirst("time[datetime]")?.attrOrNull("datetime"),
        )
        for (raw in candidates) {
            val parsed = parseDate(raw)
            if (parsed > 0L) {
                return parsed
            }
        }
        return 0L
    }

    private fun parseDate(raw: String?): Long {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) {
            return 0L
        }
        for (pattern in DATE_PATTERNS) {
            try {
                val format = SimpleDateFormat(pattern, Locale.ROOT)
                format.isLenient = false
                val date = format.parse(text) ?: continue
                if (date.time > 0L) {
                    return date.time
                }
            } catch (_: java.text.ParseException) {
                // Try the next supported date format.
            }
        }
        return 0L
    }

    private fun encodePathSegment(value: String): String = value
        .urlEncoded()
        .replace("+", "%20")

    private companion object {
        const val LIST_PAGE_SIZE = 10
        const val SEARCH_PAGE_SIZE = 20
        const val TAG_KEY_PREFIX = "tags-"

        val POST_URL_REGEX = Regex("""^/post/\d+\.html$""")
        val PAGE_SUFFIX_REGEX = Regex("""_(\d+)\.html$""")
        val GALLERY_PAGE_REGEX = Regex("""[?&]page=(\d+)(?:&|#|$)""")
        val PERCENT_ESCAPE_REGEX = Regex("""%[0-9A-Fa-f]{2}""")
        val DATE_PATTERNS = listOf("yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd")

        val CATEGORIES = listOf(
            "IESSyisiquxiang" to "异思趣向",
            "liguiligui" to "Ligui丽柜",
            "kelanvshenKelagirls" to "克拉女神",
            "shenshiSHENSHIjinjiqihua" to "绅士摄影",
            "ssasishe" to "SSA丝社",
            "simusmou" to "丝慕SMOU",
            "siyiSIEE" to "丝意SIEE",
            "siwataotu" to "丝袜套图",
            "musinvlang" to "慕丝女郎",
            "mengsinvshen" to "梦丝女神",
        )
    }
}
