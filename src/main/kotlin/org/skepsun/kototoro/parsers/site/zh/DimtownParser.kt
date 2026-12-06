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
import java.util.EnumSet

/**
 * 次元小镇（dimtown.com）—— Cosplay / 动漫插画图集站。
 *
 * 站点能力：
 * - 分类列表：`/{category}/` 与 `/{category}/page/{page}`，30 组/页。
 * - 服务端 `/?q=` 会忽略关键词并返回首页默认列表，因此如实声明 `isSearchSupported = false`。
 * - 详情与图集：`/{id}.html`，公开图集图片位于 `.gallery-grid .gallery-image`（`button[data-src]` / `img[src]`）；
 *   会员限定图集仅返回公开预览图，不绕过会员权限。
 */
@ContentSourceParser("DIMTOWN", "次元小镇", "zh", type = ContentType.IMAGE_SET)
internal class DimtownParser(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.DIMTOWN, pageSize = LIST_PAGE_SIZE) {

    override val configKeyDomain = ConfigKey.Domain("dimtown.com", "www.dimtown.com")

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
        val tags = CATEGORIES.map { (slug, title) -> ContentTag(title, slug, source) }.toSet()
        return ContentListFilterOptions(
            availableTags = tags,
            tagGroups = listOf(ContentTagGroup("分类", tags)),
        )
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        val doc = webClient.httpGet(listUrl(page, filter)).parseHtml()
        return parseListDoc(doc)
    }

    override suspend fun getDetails(manga: Content): Content {
        val doc = webClient.httpGet(manga.url.toAbsoluteUrl(domain)).parseHtml()
        return parseDetails(doc, manga)
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val doc = webClient.httpGet(chapter.url.toAbsoluteUrl(domain)).parseHtml()
        return parsePages(doc, chapter.url)
    }

    internal fun listUrl(page: Int, filter: ContentListFilter): String {
        val slug = filter.tags.firstOrNull()?.key?.takeIf { k -> CATEGORIES.any { it.first == k } }
            ?: DEFAULT_CATEGORY
        return if (page <= 1) {
            "https://$domain/$slug"
        } else {
            "https://$domain/$slug/page/$page"
        }
    }

    internal fun parseListDoc(doc: Document): List<Content> {
        return doc.select("article.card").mapNotNull { card ->
            parseCard(card)
        }
    }

    private fun parseCard(card: Element): Content? {
        val anchor = card.selectFirst("a[href]") ?: return null
        val relUrl = anchor.attrAsRelativeUrlOrNull("href") ?: return null
        if (!POST_URL_REGEX.matches(relUrl)) return null
        val title = card.selectFirst("h3")?.text()?.trim()
            ?: card.selectFirst("img[alt]")?.attrOrNull("alt")?.trim()
            ?: return null
        if (title.isEmpty()) return null
        val coverUrl = card.selectFirst(".card-image img")?.attrAsAbsoluteUrlOrNull("src")
        val author = card.selectFirst(".card-author .resident-link")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() }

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
            state = ContentState.FINISHED,
            authors = author?.let { setOf(it) } ?: emptySet(),
            source = source,
        )
    }

    internal fun parseDetails(doc: Document, base: Content): Content {
        val title = doc.selectFirst("main h1")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() } ?: base.title
        val coverUrl = doc.selectFirst(".gallery-grid .gallery-image img")?.attrAsAbsoluteUrlOrNull("src")
            ?: doc.selectFirst("meta[property=og:image]")?.attrOrNull("content")
            ?: base.coverUrl
        val description = doc.selectFirst("meta[name=description]")?.attrOrNull("content")?.trim()
            ?.takeIf { it.isNotEmpty() } ?: base.description
        val authors = doc.select("main .resident-link").mapNotNull {
            it.text().trim().takeIf { s -> s.isNotEmpty() }
        }.toSet()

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
            description = description,
            state = ContentState.FINISHED,
            chapters = listOf(chapter),
        )
    }

    internal fun parsePages(doc: Document, chapterUrl: String): List<ContentPage> {
        val urls = linkedSetOf<String>()
        doc.select(".gallery-grid .gallery-image").forEach { item ->
            val src = item.selectFirst("button[data-src]")?.attrAsAbsoluteUrlOrNull("data-src")
                ?: item.selectFirst("img[src]")?.attrAsAbsoluteUrlOrNull("src")
            if (!src.isNullOrEmpty()) urls.add(src)
        }
        if (urls.isEmpty()) {
            doc.select("main article img[src]").forEach { img ->
                val src = img.attrAsAbsoluteUrlOrNull("src")
                if (!src.isNullOrEmpty() && !src.contains("/dimtown-brand/")) {
                    urls.add(src)
                }
            }
        }
        if (urls.isEmpty()) {
            throw ParseException(shortMessage = "次元小镇：未找到公开图集图片（可能需要会员权限）", url = chapterUrl)
        }
        return urls.mapIndexed { index, imgUrl ->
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
        const val DEFAULT_CATEGORY = "cosplay"
        val POST_URL_REGEX = Regex("""^/\d+\.html$""")

        val CATEGORIES = listOf(
            "cosplay" to "COSPLAY",
            "pixiv-illustration" to "动漫插画",
            "role-illustration" to "角色特辑",
            "acg-wallpaper" to "手机壁纸",
            "pc-wallpaper" to "电脑壁纸",
            "vipcos" to "COS精选",
            "vip-illustration" to "精选插画",
            "miaotx" to "头像",
            "jk" to "JK",
            "lolita" to "LOLITA",
            "hanfu" to "汉服",
            "sifu" to "私服",
            "illustration" to "单插画",
            "pixiv-painter" to "画师推荐",
        )
    }
}
