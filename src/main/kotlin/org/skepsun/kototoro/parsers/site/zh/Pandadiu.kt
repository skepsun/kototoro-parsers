package org.skepsun.kototoro.parsers.site.zh

import okhttp3.Headers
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
import java.text.SimpleDateFormat
import java.util.EnumSet
import java.util.Locale
import java.util.TimeZone

/**
 * Cosplay联盟（www.pandadiu.com）—— Cosplay 图集站点。
 *
 * 站点能力：
 * - 频道：COS 组（30 COS最新、31 正片、75 场照）与写真组（26 写真最新、65 摄影、89 国风、66 JK制服、88 Lolita）。
 * - 排序：列表页只有频道切换，没有排序参数，站点默认按发布时间从新到旧展示。
 * - 搜索：`/index.php?m=search&c=index&a=init&typeid=1&siteid=1&q={query}&page={page}`，不支持与频道组合。
 * - 详情：`/show-{channel}-{id}-1.html`，图集图片全部在单页 `.show_cos .con` 中；`-2.html` 等页码返回同一内容。
 * - 登录：站点没有面向图集访问的账号登录入口，公开页面无需登录。
 */
@ContentSourceParser("PANDADIU", "Cosplay联盟", "zh", type = ContentType.IMAGE_SET)
internal class Pandadiu(context: ContentLoaderContext) :
    PagedContentParser(
        context,
        ContentParserSource.PANDADIU,
        pageSize = LIST_PAGE_SIZE,
        searchPageSize = SEARCH_PAGE_SIZE,
    ) {

    override val configKeyDomain = ConfigKey.Domain("www.pandadiu.com")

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
        .add("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8")
        .add("Accept-Language", "zh-CN,zh;q=0.9")
        .build()

    override suspend fun getFilterOptions(): ContentListFilterOptions {
        val cosTags = COS_CHANNELS.map { (id, title) -> ContentTag(title, id, source) }.toSet()
        val photoTags = PHOTO_CHANNELS.map { (id, title) -> ContentTag(title, id, source) }.toSet()
        return ContentListFilterOptions(
            availableTags = cosTags + photoTags,
            tagGroups = listOf(
                ContentTagGroup("COS", cosTags, isExclusive = true),
                ContentTagGroup("写真", photoTags, isExclusive = true),
            ),
            availableContentRating = EnumSet.of(ContentRating.SAFE, ContentRating.SUGGESTIVE),
            availableContentTypes = EnumSet.of(ContentType.IMAGE_SET),
        )
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        val query = filter.query?.trim().orEmpty()
        val searchQuery = query.ifEmpty { detailTagQuery(filter.tags.firstOrNull()).orEmpty() }
        val url = if (searchQuery.isNotEmpty()) searchUrl(searchQuery, page) else listUrl(page, filter)
        val doc = webClient.httpGet(url, getRequestHeaders()).parseHtml()
        return if (searchQuery.isNotEmpty()) parseSearchDoc(doc, page) else parseListDoc(doc, page)
    }

    override suspend fun getDetails(manga: Content): Content {
        val doc = webClient.httpGet(manga.url.toAbsoluteUrl(domain), getRequestHeaders()).parseHtml()
        return parseDetails(doc, manga)
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val doc = webClient.httpGet(chapter.url.toAbsoluteUrl(domain), getRequestHeaders()).parseHtml()
        return parsePages(doc, chapter.url)
    }

    internal fun listUrl(page: Int, filter: ContentListFilter): String {
        val tag = filter.tags.firstOrNull()
        detailTagQuery(tag)?.let { query -> return searchUrl(query, page) }
        val channelId = tag?.key
            ?.takeIf { key -> ALL_CHANNELS.any { it.first == key } }
            ?: DEFAULT_CHANNEL_ID
        return "https://$domain/list-$channelId-$page.html"
    }

    internal fun searchUrl(query: String, page: Int): String =
        "https://$domain/index.php?m=search&c=index&a=init&typeid=1&siteid=1&q=${query.urlEncoded()}&page=$page"

    internal fun parseTotalPages(doc: Document): Int? {
        val pages = doc.selectFirst("#pages") ?: return null
        var maxPage = 0
        for (element in pages.select("a[href], span")) {
            val pageNumber = if (element.tagName() == "span") {
                element.text().trim().toIntOrNull()
            } else {
                if (element.hasClass("a1")) continue
                val text = element.text().trim()
                if (text == "上一页" || text == "下一页") continue
                val href = element.attr("href")
                LIST_PAGE_NUMBER_REGEX.find(href)?.groupValues?.get(1)?.toIntOrNull()
                    ?: SEARCH_PAGE_NUMBER_REGEX.find(href)?.groupValues?.get(1)?.toIntOrNull()
            }
            if (pageNumber != null && pageNumber > maxPage) {
                maxPage = pageNumber
            }
        }
        return maxPage.takeIf { it > 0 }
    }

    internal fun parseListDoc(doc: Document, page: Int = 1): List<Content> {
        val url = doc.location()
        val container = doc.selectFirst(".cos_list_con")
            ?: throw ParseException(shortMessage = "Cosplay联盟：列表页缺少 .cos_list_con", url = url)
        val totalPages = parseTotalPages(doc)
        if (totalPages != null && page > totalPages) {
            return emptyList()
        }
        return container.select("ul > li").mapNotNull { card ->
            parseListCard(card)
        }
    }

    internal fun parseSearchDoc(doc: Document, page: Int = 1): List<Content> {
        val url = doc.location()
        val container = doc.selectFirst(".cos-list")
            ?: throw ParseException(shortMessage = "Cosplay联盟：搜索页缺少 .cos-list", url = url)
        val totalPages = parseTotalPages(doc)
        if (totalPages != null && page > totalPages) {
            return emptyList()
        }
        return container.select("a.newlist-cos[href]").mapNotNull { card ->
            val relUrl = card.attrAsRelativeUrlOrNull("href") ?: return@mapNotNull null
            if (!SHOW_PATH_REGEX.matches(relUrl)) return@mapNotNull null
            val title = card.selectFirst("h4")?.text()?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@mapNotNull null
            val coverUrl = (card.selectFirst("img.weui-media-box__thumb[src]")
                ?: card.selectFirst("img[src]"))
                ?.attrAsAbsoluteUrlOrNull("src")
                ?.normalizeImageUrl()
            buildContent(relUrl, title, coverUrl)
        }
    }

    internal fun parseDetails(doc: Document, base: Content): Content {
        val url = doc.location().ifBlank { base.url.toAbsoluteUrl(domain) }
        val show = doc.selectFirst(".show_cos")
            ?: throw ParseException(shortMessage = "Cosplay联盟：详情页缺少 .show_cos", url = url)
        val title = show.selectFirst(".title h1")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw ParseException(shortMessage = "Cosplay联盟：详情页缺少标题", url = url)
        val con = show.selectFirst(".con")
            ?: throw ParseException(shortMessage = "Cosplay联盟：详情页缺少 .con", url = url)
        val images = parseImageUrls(con)
        if (images.isEmpty()) {
            throw ParseException(shortMessage = "Cosplay联盟：图集页面没有图片", url = url)
        }

        val metadata = linkedMapOf<String, String>()
        show.select(".title ul li").forEach { li ->
            val raw = li.text().trim()
            if (raw.isEmpty()) return@forEach
            val separator = raw.indexOfFirst { it == '：' || it == ':' }
            if (separator > 0) {
                val label = raw.substring(0, separator).trim()
                val value = raw.substring(separator + 1).trim()
                if (label.isNotEmpty() && value.isNotEmpty()) {
                    metadata[label] = value
                }
            }
        }
        val publishDate = PUBLISH_DATE_REGEX
            .find(show.selectFirst(".title .status")?.text().orEmpty())
            ?.groupValues?.get(1)

        val authors = linkedSetOf<String>()
        metadata.forEach { (label, value) ->
            if (label.equals("Cn", ignoreCase = true) || label == "模特") {
                authors.add(value)
            }
        }

        val tags = linkedSetOf<ContentTag>()
        metadata.forEach { (label, value) ->
            when (label) {
                "原作" -> tags.add(ContentTag(value, "original:$value", source))
                "角色" -> tags.add(ContentTag(value, "character:$value", source))
            }
        }
        show.select(".footer .tag a").forEach { link ->
            val tagTitle = link.text().trim()
            if (tagTitle.isNotEmpty()) {
                tags.add(ContentTag(tagTitle, "tag:$tagTitle", source))
            }
        }

        val paragraphs = con.select("p").mapNotNull { p ->
            p.text().trim().takeIf { it.isNotEmpty() }
        }
        val description = buildList {
            metadata.forEach { (label, value) -> add("$label：$value") }
            publishDate?.let { add("发布日期：$it") }
            addAll(paragraphs)
        }.joinToString("\n").takeIf { it.isNotEmpty() }

        val chapter = ContentChapter(
            id = generateUid(base.url),
            title = title,
            number = 1f,
            volume = 0,
            url = base.url,
            scanlator = null,
            uploadDate = parseDate(publishDate),
            branch = null,
            source = source,
        )

        return base.copy(
            title = title,
            coverUrl = images.first(),
            largeCoverUrl = images.first(),
            tags = tags,
            state = ContentState.FINISHED,
            contentRating = contentRatingForUrl(base.url),
            authors = authors.ifEmpty { base.authors },
            description = description ?: base.description,
            chapters = listOf(chapter),
        )
    }

    internal fun parsePages(doc: Document, chapterUrl: String): List<ContentPage> {
        val url = doc.location().ifBlank { chapterUrl.toAbsoluteUrl(domain) }
        val show = doc.selectFirst(".show_cos")
            ?: throw ParseException(shortMessage = "Cosplay联盟：详情页缺少 .show_cos", url = url)
        val con = show.selectFirst(".con")
            ?: throw ParseException(shortMessage = "Cosplay联盟：详情页缺少 .con", url = url)
        val images = parseImageUrls(con)
        if (images.isEmpty()) {
            throw ParseException(shortMessage = "Cosplay联盟：图集页面没有图片", url = url)
        }
        return images.mapIndexed { index, imgUrl ->
            ContentPage(
                id = generateUid("$chapterUrl#p=${index + 1}"),
                url = imgUrl,
                preview = imgUrl,
                source = source,
            )
        }
    }

    private fun parseListCard(card: Element): Content? {
        val titleLink = card.selectFirst(".text a.elli[href]")
            ?: card.selectFirst(".text a[href]")
            ?: return null
        val relUrl = titleLink.attrAsRelativeUrlOrNull("href") ?: return null
        if (!SHOW_PATH_REGEX.matches(relUrl)) return null
        val title = titleLink.text().trim().takeIf { it.isNotEmpty() } ?: return null
        val coverUrl = card.selectFirst(".cover img[src]")
            ?.attrAsAbsoluteUrlOrNull("src")
            ?.normalizeImageUrl()
        return buildContent(relUrl, title, coverUrl)
    }

    private fun buildContent(relUrl: String, title: String, coverUrl: String?): Content = Content(
        id = generateUid(relUrl),
        title = title,
        altTitles = emptySet(),
        url = relUrl,
        publicUrl = relUrl.toAbsoluteUrl(domain),
        rating = RATING_UNKNOWN,
        contentRating = contentRatingForUrl(relUrl),
        coverUrl = coverUrl,
        tags = emptySet(),
        state = ContentState.FINISHED,
        authors = emptySet(),
        source = source,
    )

    private fun parseImageUrls(con: Element): List<String> =
        con.select("img[src]")
            .mapNotNull { img -> img.attrAsAbsoluteUrlOrNull("src")?.normalizeImageUrl() }
            .distinct()

    private fun String.normalizeImageUrl(): String {
        if (!startsWith("http://")) return this
        val hosts = linkedSetOf("www.pandadiu.com", "pandadiu.com", domain)
        if (domain.startsWith("www.")) {
            hosts.add(domain.removePrefix("www."))
        } else {
            hosts.add("www.$domain")
        }
        for (host in hosts) {
            if (startsWith("http://$host/")) {
                return "https://" + removePrefix("http://")
            }
        }
        return this
    }

    private fun detailTagQuery(tag: ContentTag?): String? {
        val key = tag?.key ?: return null
        if (DETAIL_TAG_PREFIXES.none { key.startsWith(it) }) return null
        return tag.title.trim().takeIf { it.isNotEmpty() }
            ?: key.substringAfter(':').trim().takeIf { it.isNotEmpty() }
    }

    private fun contentRatingForUrl(url: String): ContentRating {
        val channelId = SHOW_CHANNEL_REGEX.find(url)?.groupValues?.get(1)
        return if (channelId in COS_CHANNEL_IDS) ContentRating.SAFE else ContentRating.SUGGESTIVE
    }

    private fun parseDate(date: String?): Long {
        if (date.isNullOrEmpty()) return 0L
        val format = SimpleDateFormat("yyyy-MM-dd", Locale.CHINA)
        format.timeZone = TimeZone.getTimeZone("Asia/Shanghai")
        return try {
            format.parse(date)?.time ?: 0L
        } catch (_: java.text.ParseException) {
            0L
        }
    }

    private companion object {
        const val LIST_PAGE_SIZE = 30
        const val SEARCH_PAGE_SIZE = 10
        const val DEFAULT_CHANNEL_ID = "30"
        val COS_CHANNELS = listOf(
            "30" to "COS最新",
            "31" to "正片",
            "75" to "场照",
        )
        val PHOTO_CHANNELS = listOf(
            "26" to "写真最新",
            "65" to "摄影",
            "89" to "国风",
            "66" to "JK制服",
            "88" to "Lolita",
        )
        val ALL_CHANNELS = COS_CHANNELS + PHOTO_CHANNELS
        val COS_CHANNEL_IDS = COS_CHANNELS.map { it.first }.toSet()
        val DETAIL_TAG_PREFIXES = listOf("original:", "character:", "tag:")
        val SHOW_PATH_REGEX = Regex("""^/show-\d+-\d+-1\.html$""")
        val SHOW_CHANNEL_REGEX = Regex("""/show-(\d+)-\d+-\d+\.html""")
        val LIST_PAGE_NUMBER_REGEX = Regex("""list-\d+-(\d+)\.html""")
        val SEARCH_PAGE_NUMBER_REGEX = Regex("""[?&]page=(\d+)""")
        val PUBLISH_DATE_REGEX = Regex("""发布日期[：:]\s*(\d{4}-\d{2}-\d{2})""")
    }
}
