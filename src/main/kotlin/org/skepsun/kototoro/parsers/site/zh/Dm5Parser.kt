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
 * DM5 / 极速漫画共用标准站点解析器（共用 `/manhua-list/`、`/search?title=` 与 `.banner_detail_form` 结构）。
 */
internal abstract class Dm5StandardSiteParser(
    context: ContentLoaderContext,
    source: ContentParserSource,
) : Dm5FamilyParser(context, source, pageSize = 36) {

    override val varPrefix: String = "DM5"
    override val chapterEndpoint: String = "chapterfun.ashx"
    override val includeGtkParam: Boolean = true

    override val filterCapabilities: ContentListFilterCapabilities
        get() = ContentListFilterCapabilities(
            isSearchSupported = true,
            isSearchWithFiltersSupported = false,
            isMultipleTagsSupported = false,
            isTagsExclusionSupported = false,
        )

    override suspend fun getFilterOptions(): ContentListFilterOptions {
        val genreTags = GENRES.map { (slug, title) -> ContentTag(title, slug, source) }.toSet()
        val areaTags = AREAS.map { (slug, title) -> ContentTag(title, slug, source) }.toSet()
        val audienceTags = AUDIENCES.map { (slug, title) -> ContentTag(title, slug, source) }.toSet()
        val payTags = PAYS.map { (slug, title) -> ContentTag(title, slug, source) }.toSet()
        return ContentListFilterOptions(
            availableTags = genreTags + areaTags + audienceTags + payTags,
            tagGroups = listOf(
                ContentTagGroup("题材", genreTags),
                ContentTagGroup("地区", areaTags),
                ContentTagGroup("受众", audienceTags),
                ContentTagGroup("收费", payTags),
            ),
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
        val tagSlug = filter.tags.firstOrNull()?.key
        if (tagSlug != null && !tagSlug.startsWith("pay")) {
            val suffix = if (page > 1) "-p$page" else ""
            return "https://$domain/manhua-$tagSlug$suffix/"
        }
        val parts = mutableListOf("manhua-list")
        if (tagSlug != null && tagSlug.startsWith("pay")) {
            parts.add(tagSlug)
        }
        when (filter.states.firstOrNull()) {
            ContentState.ONGOING -> parts.add("st1")
            ContentState.FINISHED -> parts.add("st2")
            else -> {}
        }
        if (order == SortOrder.UPDATED) {
            parts.add("s2")
        }
        if (page > 1) {
            parts.add("p$page")
        }
        return "https://$domain/${parts.joinToString("-")}/"
    }

    internal fun searchUrl(query: String, page: Int): String {
        val pagePart = if (page > 1) "&page=$page" else ""
        return "https://$domain/search?title=${query.urlEncoded()}&language=1$pagePart"
    }

    internal fun parseDetails(doc: Document, base: Content): Content {
        val form = doc.selectFirst(".banner_detail_form")
            ?: throw ParseException(shortMessage = "${source.name}：详情页结构缺失", url = base.url)
        val title = form.selectFirst(".info p.title")?.ownText()?.trim()
            ?.takeIf { it.isNotEmpty() } ?: base.title
        val coverUrl = form.selectFirst(".cover img")?.attrAsAbsoluteUrlOrNull("src") ?: base.coverUrl
        val authors = form.select(".info p.subtitle a").mapNotNull {
            it.text().trim().takeIf { s -> s.isNotEmpty() }
        }.toSet()
        val stateText = form.selectFirst(".info p.tip .block:contains(状态) span")?.text()?.trim().orEmpty()
        val state = when {
            stateText.contains("完") -> ContentState.FINISHED
            stateText.contains("连") -> ContentState.ONGOING
            else -> base.state
        }
        val tags = form.select(".info p.tip .block:contains(题材) a").mapNotNull { a ->
            val slug = a.attr("href").trim('/').removePrefix("manhua-")
            val name = a.text().trim()
            if (slug.isNotEmpty() && name.isNotEmpty()) ContentTag(name, slug, source) else null
        }.toSet()
        val description = form.selectFirst(".info p.content")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() } ?: base.description
        val copyrightNotice = doc.selectFirst(".warning-bar, .copyright-tip")?.text()?.trim()
        val chapters = parseChaptersFromContainer(doc)
        if (chapters.isEmpty() && !copyrightNotice.isNullOrEmpty()) {
            throw ParseException(shortMessage = "${source.name}：该作品受版权限制无法阅读", url = base.url)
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

    private companion object {
        val GENRES = listOf(
            "rexue" to "热血", "aiqing" to "恋爱", "xiaoyuan" to "校园", "maoxian" to "冒险",
            "hougong" to "后宫", "kehuan" to "科幻", "zhanzheng" to "战争", "xuanyi" to "悬疑",
            "zhentan" to "推理", "gaoxiao" to "搞笑", "qihuan" to "奇幻", "mofa" to "魔法",
            "dongfangshengui" to "神鬼", "lishi" to "历史", "tongren" to "同人", "jingji" to "运动",
            "jiecao" to "绅士", "jizhan" to "机甲",
        )
        val AREAS = listOf(
            "hktw" to "港台", "jpkr" to "日韩", "china" to "大陆", "euus" to "欧美",
        )
        val AUDIENCES = listOf(
            "shaonan" to "少年向", "shaonv" to "少女向", "qingnian" to "青年向",
        )
        val PAYS = listOf(
            "pay0" to "免费", "pay1" to "付费", "pay2" to "VIP免费",
        )
    }
}

/**
 * 动漫屋（www.dm5.com）。
 */
@ContentSourceParser("DONGMANWU", "动漫屋", "zh")
internal class Dm5Parser(context: ContentLoaderContext) :
    Dm5StandardSiteParser(context, ContentParserSource.DONGMANWU) {

    override val configKeyDomain = ConfigKey.Domain("www.dm5.com", "dm5.com")
}
