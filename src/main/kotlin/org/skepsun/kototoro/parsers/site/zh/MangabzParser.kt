package org.skepsun.kototoro.parsers.site.zh

import org.jsoup.nodes.Document
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentSourceParser
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.*
import org.skepsun.kototoro.parsers.util.*
import java.util.EnumSet

/**
 * Mangabz（www.mangabz.com），DM5 系繁体漫画站点。
 *
 * 站点协议：
 * - 列表筛选：`/manga-list-{tag}-{state}-{sort}-p{page}/`（无筛选且第 1 页时为 `/manga-list/`）。
 *   `sort`: `10`=人氣（POPULARITY），`2`=更新時間（UPDATED）。
 * - 搜索：`/search?title={query}&language=1&page={page}`，无命中时返回 0 张 `.mh-item` 卡片。
 * - 阅读：内联 `MANGABZ_*` 变量，接口 `/m{cid}/chapterimage.ashx`。
 */
@ContentSourceParser("MANGABZ", "Mangabz", "zh")
internal class MangabzParser(context: ContentLoaderContext) :
    Dm5FamilyParser(context, ContentParserSource.MANGABZ, pageSize = 12) {

    override val configKeyDomain = ConfigKey.Domain("www.mangabz.com", "mangabz.com")
    override val varPrefix: String = "MANGABZ"
    override val chapterEndpoint: String = "chapterimage.ashx"
    override val includeGtkParam: Boolean = false

    override val filterCapabilities: ContentListFilterCapabilities
        get() = ContentListFilterCapabilities(
            isSearchSupported = true,
            isSearchWithFiltersSupported = false,
            isMultipleTagsSupported = false,
            isTagsExclusionSupported = false,
        )

    override suspend fun getFilterOptions(): ContentListFilterOptions {
        val tags = GENRES.map { (id, title) -> ContentTag(title, id, source) }.toSet()
        return ContentListFilterOptions(
            availableTags = tags,
            tagGroups = listOf(ContentTagGroup("分類", tags)),
            availableStates = EnumSet.of(ContentState.ONGOING, ContentState.FINISHED),
        )
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        val query = filter.query?.trim().orEmpty()
        if (query.isNotEmpty()) {
            val doc = fetchSearchHtmlOrNull(searchUrl(query, page)) ?: return emptyList()
            return parseCardList(doc)
        }
        val doc = webClient.httpGet(listUrl(page, order, filter)).parseHtml()
        return parseCardList(doc)
    }

    override suspend fun getDetails(manga: Content): Content {
        val doc = webClient.httpGet(manga.url.toAbsoluteUrl(domain)).parseHtml()
        return parseDetails(doc, manga)
    }

    internal fun listUrl(page: Int, order: SortOrder, filter: ContentListFilter): String {
        val tagId = filter.tags.firstOrNull()?.key ?: "0"
        val stateId = when (filter.states.firstOrNull()) {
            ContentState.ONGOING -> "1"
            ContentState.FINISHED -> "2"
            else -> "0"
        }
        val sortId = if (order == SortOrder.UPDATED) "2" else "10"
        if (tagId == "0" && stateId == "0" && sortId == "10") {
            return if (page <= 1) "https://$domain/manga-list/" else "https://$domain/manga-list-p$page/"
        }
        val pagePart = if (page > 1) "-p$page" else ""
        return "https://$domain/manga-list-$tagId-$stateId-$sortId$pagePart/"
    }

    internal fun searchUrl(query: String, page: Int): String {
        val pagePart = if (page > 1) "&page=$page" else ""
        return "https://$domain/search?title=${query.urlEncoded()}&language=1$pagePart"
    }

    internal fun parseDetails(doc: Document, base: Content): Content {
        val titleEl = doc.selectFirst(".detail-info-title")
            ?: throw ParseException(shortMessage = "Mangabz：详情页结构缺失", url = base.url)
        val title = titleEl.text().trim().takeIf { it.isNotEmpty() } ?: base.title
        val coverUrl = doc.selectFirst(".detail-info-cover")?.attrAsAbsoluteUrlOrNull("src") ?: base.coverUrl
        val authors = doc.select(".detail-info-tip a").mapNotNull {
            it.text().trim().takeIf { s -> s.isNotEmpty() }
        }.toSet()
        val stateText = doc.selectFirst(".detail-info-tip span:contains(狀態) span")?.text()?.trim().orEmpty()
        val state = when {
            stateText.contains("完") -> ContentState.FINISHED
            stateText.contains("連") || stateText.contains("连") -> ContentState.ONGOING
            else -> base.state
        }
        val tags = doc.select(".detail-info-tip span.item").mapNotNull { el ->
            val name = el.text().trim()
            val id = GENRE_NAME_TO_ID[name]
            if (name.isNotEmpty() && id != null) ContentTag(name, id, source) else null
        }.toSet()
        val descEl = doc.selectFirst(".detail-info-content")
        val description = descEl?.let {
            it.text().replace("[+展開]", "").replace("[-折疊]", "").trim()
        }?.takeIf { it.isNotEmpty() } ?: base.description

        val chapters = parseChaptersFromContainer(doc)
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

    private companion object {
        val GENRES = listOf(
            "31" to "熱血", "26" to "戀愛", "1" to "校園", "2" to "冒險",
            "25" to "科幻", "11" to "生活", "17" to "懸疑", "15" to "魔法",
            "34" to "運動",
        )
        val GENRE_NAME_TO_ID = GENRES.associate { (id, name) -> name to id }
    }
}
