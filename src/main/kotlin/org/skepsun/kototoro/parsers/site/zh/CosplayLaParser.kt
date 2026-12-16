package org.skepsun.kototoro.parsers.site.zh

import okhttp3.Headers
import org.jsoup.nodes.Document
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentSourceParser
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.core.PagedContentParser
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.*
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.*
import java.util.EnumSet
import javax.net.ssl.SSLException

/**
 * cosplay啦（www.cosplayla.com）—— Cosplay 图集站点。
 *
 * 站点能力：
 * - 频道分类：`/picture/?page={page}`（全部）、`/picture-4/?page={page}`（cos正片）、`/picture-5/?page={page}`（cos预告片），30 组/页。
 * - 站点 `/search/?search_id=1&kw=...` 会忽略关键词并返回默认列表，因此如实声明 `isSearchSupported = false`。
 * - 详情与图集：`/picture/picture-nr-{id}.html`，作品信息在 `.xinxi`，图片在 `.pic_list .p img[src]`。
 * - 2026-12 起站点 HTTPS 证书过期，HTTP 仍可访问；请求先走 HTTPS，TLS 失败时回退到同路径 HTTP。
 */
@ContentSourceParser("COSPLAYLA", "cosplay啦", "zh", type = ContentType.IMAGE_SET)
internal class CosplayLaParser(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.COSPLAYLA, pageSize = LIST_PAGE_SIZE) {

    override val configKeyDomain = ConfigKey.Domain("www.cosplayla.com", "cos.cosplayla.com")

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(SortOrder.UPDATED)

    override val filterCapabilities: ContentListFilterCapabilities
        get() = ContentListFilterCapabilities(
            isSearchSupported = false,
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
        val tags = CHANNELS.map { (path, title) -> ContentTag(title, path, source) }.toSet()
        return ContentListFilterOptions(
            availableTags = tags,
            tagGroups = listOf(ContentTagGroup("分类", tags)),
        )
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        val doc = fetchDocument(listUrl(page, filter))
        return parseListDoc(doc)
    }

    override suspend fun getDetails(manga: Content): Content {
        val doc = fetchDocument(manga.url.toAbsoluteUrl(domain))
        return parseDetails(doc, manga)
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val doc = fetchDocument(chapter.url.toAbsoluteUrl(domain))
        return parsePages(doc, chapter.url)
    }

    private suspend fun fetchDocument(url: String): Document = try {
        webClient.httpGet(url).parseHtml()
    } catch (e: SSLException) {
        if (!url.startsWith("https://")) throw e
        webClient.httpGet("http://" + url.removePrefix("https://")).parseHtml()
    }

    internal fun listUrl(page: Int, filter: ContentListFilter): String {
        val path = filter.tags.firstOrNull()?.key?.takeIf { key -> CHANNELS.any { it.first == key } }
            ?: DEFAULT_PATH
        val pagePart = if (page > 1) "?page=$page" else ""
        return "https://$domain/$path/$pagePart"
    }

    internal fun parseListDoc(doc: Document): List<Content> {
        return doc.select(".pic_list .pic_kuang").mapNotNull { card ->
            val link = card.selectFirst(".pic_kuang_txt a[href]")
                ?: card.selectFirst("a[href]")
                ?: return@mapNotNull null
            val relUrl = link.attrAsRelativeUrlOrNull("href") ?: return@mapNotNull null
            val title = card.selectFirst(".pic_kuang_txt")?.text()?.trim()
                ?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val coverUrl = card.selectFirst("img[src]")?.attrAsAbsoluteUrlOrNull("src")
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
                authors = emptySet(),
                source = source,
            )
        }
    }

    internal fun parseDetails(doc: Document, base: Content): Content {
        val info = doc.selectFirst(".xinxi")
            ?: throw ParseException(shortMessage = "cosplay啦：详情页缺少 .xinxi", url = base.url)
        val title = info.selectFirst(".txt")?.text()?.trim()?.takeIf { it.isNotEmpty() } ?: base.title
        val authors = linkedSetOf<String>()
        val descParts = mutableListOf<String>()
        info.select(".txt1, .txt2, .time").forEach { el ->
            val t = el.text().trim()
            if (t.isEmpty()) return@forEach
            descParts.add(t)
            if (t.startsWith("CN：")) {
                t.removePrefix("CN：").trim().takeIf { it.isNotEmpty() }?.let(authors::add)
            }
        }
        val coverUrl = doc.selectFirst(".pic_list .p img[src]")?.attrAsAbsoluteUrlOrNull("src")
            ?: base.coverUrl

        val chapter = ContentChapter(
            id = generateUid(base.url),
            title = title,
            number = 1f,
            volume = 0,
            url = base.url,
            scanlator = null,
            uploadDate = 0L,
            branch = null,
            source = source,
        )

        return base.copy(
            title = title,
            coverUrl = coverUrl,
            largeCoverUrl = coverUrl,
            authors = authors.ifEmpty { base.authors },
            description = descParts.joinToString("\n").ifEmpty { base.description },
            state = ContentState.FINISHED,
            chapters = listOf(chapter),
        )
    }

    internal fun parsePages(doc: Document, chapterUrl: String): List<ContentPage> {
        val imgs = doc.select(".pic_list .p img[src]").mapNotNull { img ->
            img.attrAsAbsoluteUrlOrNull("src")
        }
        if (imgs.isEmpty()) {
            throw ParseException(shortMessage = "cosplay啦：图集页面没有图片", url = chapterUrl)
        }
        return imgs.mapIndexed { index, imgUrl ->
            ContentPage(
                id = generateUid("$chapterUrl#p=${index + 1}"),
                url = imgUrl,
                preview = imgUrl,
                source = source,
            )
        }
    }

    private companion object {
        const val LIST_PAGE_SIZE = 30
        const val DEFAULT_PATH = "picture"
        val CHANNELS = listOf(
            "picture" to "全部图集",
            "picture-4" to "cos正片",
            "picture-5" to "cos预告片",
        )
    }
}
