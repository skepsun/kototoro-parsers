package org.skepsun.kototoro.parsers.site.zh

import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.model.*
import org.skepsun.kototoro.parsers.util.*
import java.util.EnumSet
import java.util.concurrent.ConcurrentHashMap

/**
 * Shared parser for mxproCMS video sites whose browse list is exposed by
 * `/index.php/ajax/data?mid=1&page=N` (10 items/page, newest first).
 *
 * The HTML category pages (`/index.php/vod/type/id/{id}.html`) aggregate several
 * sections and ignore their own page/order parameters. They are therefore read
 * once and paginated locally in [pageSize] slices, while search keeps the site's
 * real HTML pagination (16 results/page).
 */
internal abstract class MxproCmsVideoParser(
    context: ContentLoaderContext,
    source: ContentParserSource,
    private val siteHost: String,
) : WebSelectorParser(
    source = source,
    context = context,
    pageSize = DEFAULT_PAGE_SIZE,
    searchPageSize = SEARCH_PAGE_SIZE,
) {

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(SortOrder.UPDATED)

    override val searchUrlTemplate = "https://$siteHost/index.php/vod/search.html?wd={keyword}"
    override val selectLists = "div.module-card-item-title > a"

    override val preferShorterName = true
    override val preferTitleAttribute = true

    override val selectChannelNames = "#y-playList > div > span"
    override val selectEpisodeLists = ".module-play-list-content"
    override val enableNestedUrl = true
    override val matchVideoUrl =
        """https?://[^\s"'<>]+\.(?:mp4|m3u8|flv|mkv)(?:\?[^\s"'<>]*)?"""

    override val cookies = "quality=1080"

    // mxproCMS /vod/type/id/{id}.html — one aggregated page per category.
    override val categoryFilterUrlTemplate = "https://$siteHost/index.php/vod/type/id/{filter}.html"
    override val categoryTags = listOf(
        "1" to "日韩动漫",
        "2" to "国产动漫",
        "3" to "港台动漫",
        "4" to "欧美动漫",
        "5" to "动漫综合",
    )
    override val selectFilterLists = "a.module-poster-item"

    private val categoryCache = ConcurrentHashMap<String, List<Content>>()

    override suspend fun getListPage(
        page: Int,
        order: SortOrder,
        filter: ContentListFilter,
    ): List<Content> {
        val keyword = filter.query?.trim().orEmpty()
        val categoryTag = filter.tags.firstOrNull { it.key.startsWith("$categoryTagParam:") }

        if (keyword.isEmpty() && categoryTag == null) {
            return getDefaultPage(page)
        }
        if (keyword.isEmpty() && categoryTag != null) {
            return getCategoryPage(page, order, filter, categoryTag)
        }
        return super.getListPage(page, order, filter)
    }

    private suspend fun getDefaultPage(page: Int): List<Content> {
        val url = "https://$domain/index.php/ajax/data?mid=1&page=$page"
        val json = webClient.httpGet(url, getRequestHeaders()).parseJsonObject()
        if (json.optInt("code") != 1) return emptyList()
        val list = json.optJSONArray("list") ?: return emptyList()

        val items = ArrayList<Content>(minOf(list.length(), pageSize))
        for (i in 0 until list.length()) {
            val entry = list.optJSONObject(i) ?: continue
            val title = entry.optString("vod_name").trim()
            if (title.isEmpty()) continue

            val href = entry.optString("detail_link").trim().ifEmpty {
                val id = entry.optInt("vod_id")
                if (id > 0) "/index.php/vod/detail/id/$id.html" else ""
            }
            if (href.isEmpty()) continue

            val cover = entry.optString("vod_pic").trim().toAbsoluteUrlOrNull(domain)
            items.add(
                Content(
                    id = generateUid(href),
                    url = href.toRelativeUrl(domain),
                    publicUrl = href.toAbsoluteUrl(domain),
                    title = title,
                    coverUrl = cover,
                    altTitles = emptySet(),
                    rating = RATING_UNKNOWN,
                    contentRating = null,
                    tags = emptySet(),
                    state = null,
                    authors = emptySet(),
                    largeCoverUrl = null,
                    description = null,
                    chapters = null,
                    source = source,
                )
            )
        }
        return items
    }

    private suspend fun getCategoryPage(
        page: Int,
        order: SortOrder,
        filter: ContentListFilter,
        categoryTag: ContentTag,
    ): List<Content> {
        val url = buildListUrl(1, order, filter)
        val cacheKey = "${categoryTag.key}|$url"
        val all = categoryCache[cacheKey] ?: run {
            val doc = webClient.httpGet(url, getRequestHeaders()).parseHtml()
            parseListItems(doc, isBrowseMode = true, limit = Int.MAX_VALUE)
                .also { categoryCache[cacheKey] = it }
        }

        val from = (page - 1).coerceAtLeast(0) * pageSize
        if (from >= all.size) return emptyList()
        return all.subList(from, minOf(all.size, from + pageSize))
    }

    private companion object {
        const val DEFAULT_PAGE_SIZE = 10
        const val SEARCH_PAGE_SIZE = 16
    }
}
