package org.skepsun.kototoro.parsers.site.zh

import org.jsoup.nodes.Document
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentSourceParser
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.core.PagedContentParser
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentListFilterCapabilities
import org.skepsun.kototoro.parsers.model.ContentListFilterOptions
import org.skepsun.kototoro.parsers.model.ContentPage
import org.skepsun.kototoro.parsers.model.ContentParserSource
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentTagGroup
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.util.attrAsAbsoluteUrlOrNull
import org.skepsun.kototoro.parsers.util.attrAsRelativeUrl
import org.skepsun.kototoro.parsers.util.attrAsRelativeUrlOrNull
import org.skepsun.kototoro.parsers.util.attrOrNull
import org.skepsun.kototoro.parsers.util.generateUid
import org.skepsun.kototoro.parsers.util.parseHtml
import org.skepsun.kototoro.parsers.util.toAbsoluteUrl
import java.util.EnumSet

@ContentSourceParser(name = "PO85", title = "85PO", locale = "zh", type = ContentType.HENTAI_VIDEO)
internal class Po85(
    context: ContentLoaderContext,
) : PagedContentParser(
    context = context,
    source = ContentParserSource.PO85,
    // 搜索结果页实测每页 24 部（#list_videos_videos_list_search_result_items > .item）。
    // pageSize 必须与站点真实每页条数一致：返回条数大于 pageSize 时 Paginator 的 offset→page
    // 换算会跳页，翻页看起来就从「没变」变成「直接结束」。
    pageSize = 24,
) {

    override val configKeyDomain: ConfigKey.Domain = ConfigKey.Domain("www.85po.com")

    /** 上一次解析到的搜索分页信息（站点用 AJAX 块翻页，页码不在 URL 里）。 */
    private var searchPagination: SearchPagination? = null

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.NEWEST,      // 最新影片
        SortOrder.POPULARITY,  // 热门影片
        SortOrder.RATING,      // 最赞影片
    )

    override val filterCapabilities: ContentListFilterCapabilities
        get() = ContentListFilterCapabilities(
            isSearchSupported = true,
            isSearchWithFiltersSupported = true,
            isMultipleTagsSupported = false,
        )

    override suspend fun getFilterOptions(): ContentListFilterOptions {
        val tags = LinkedHashSet<ContentTag>()
        val tagGroups = ArrayList<ContentTagGroup>()

        val listTags = LinkedHashSet<ContentTag>().apply {
            add(ContentTag("最新影片", "path:/latest-updates/", source))
            add(ContentTag("最赞", "path:/top-rated/", source))
            add(ContentTag("热门", "path:/most-popular/", source))
            add(ContentTag("4K影片", "path:/4k/", source))
        }
        tags.addAll(listTags)
        tagGroups.add(ContentTagGroup("榜单/频道", listTags))

        // Attempt to fetch tags from /tags/ page
        runCatching {
            val doc = webClient.httpGet("https://$domain/tags/", getRequestHeaders()).parseHtml()
            val categoryTags = LinkedHashSet<ContentTag>()
            doc.select("a[href*='/tags/']").forEach { 
                val text = it.text().trim().replace(Regex("""\s+\d+$"""), "") // Remove count
                val href = it.attrAsRelativeUrl("href")
                if (text.length > 1 && !href.endsWith("/tags/")) {
                    categoryTags.add(ContentTag(text, "path:$href", source))
                }
            }
            if (categoryTags.isNotEmpty()) {
                tags.addAll(categoryTags)
                tagGroups.add(ContentTagGroup("所有标签", categoryTags))
            }
        }.onFailure {
             // Fallback if tag page fails
             val fallback = LinkedHashSet<ContentTag>().apply {
                 add(ContentTag("真实偷拍", "path:/tags/zhen-shi-tou-pai/", source))
             }
             tags.addAll(fallback)
             tagGroups.add(ContentTagGroup("热门标签", fallback))
        }

        return ContentListFilterOptions(
            availableTags = tags,
            tagGroups = tagGroups,
        )
    }

    override suspend fun getListPage(
        page: Int,
        order: SortOrder,
        filter: ContentListFilter,
    ): List<Content> {
        val url = buildUrl(page, order, filter)
        val headers = if (url.contains("mode=async")) {
            // 站点自己的翻页链接就是 jQuery $.ajax，补上同样的请求标记头
            getRequestHeaders().newBuilder().set("X-Requested-With", "XMLHttpRequest").build()
        } else {
            getRequestHeaders()
        }
        val doc = webClient.httpGet(url, headers).parseHtml()
        filter.query?.takeIf { it.isNotBlank() }?.let { rememberSearchPagination(doc, it) }

        // 与 pageSize 对齐：站点每页条数大于 pageSize 时，超出部分会让 offset→page 换算失准
        return parseItems(doc).take(pageSize)
    }

    /**
     * 卡片只能从列表容器里取。旧实现用 `.card` / `a[href*='/v/']` 这种全局选择器，会把页头下拉里的
     * `.drop-card`（每页恒定 6 个）当成搜索结果，于是每次搜索、每一页的头几条都是同一批。
     */
    internal fun parseItems(doc: Document): List<Content> {
        doc.select(".drop-card").forEach { it.remove() }
        val anchors = doc.select(".list-videos a[href*='/v/']").ifEmpty { doc.select("a[href*='/v/']") }
        val items = ArrayList<Content>(anchors.size)
        val seen = HashSet<String>()
        for (a in anchors) {
            val href = a.attrAsRelativeUrlOrNull("href") ?: continue
            if (!href.startsWith("/v/") || href.length < 5 || !seen.add(href)) continue

            val img = a.selectFirst("img")
            val title = a.attr("title").takeIf { it.isNotBlank() }
                ?: a.selectFirst("strong.title, .title")?.text()?.trim()
                ?: img?.attr("alt")?.trim()
                ?: continue
            if (title.length < 2) continue

            val coverUrl = img?.attrAsAbsoluteUrlOrNull("data-webp")
                ?: img?.attrAsAbsoluteUrlOrNull("data-src")
                ?: img?.attrAsAbsoluteUrlOrNull("src")

            items.add(
                Content(
                    id = generateUid(href),
                    url = href,
                    publicUrl = href.toAbsoluteUrl(domain),
                    title = title,
                    altTitles = emptySet(),
                    coverUrl = coverUrl,
                    largeCoverUrl = null,
                    authors = emptySet(),
                    tags = emptySet(),
                    state = null,
                    description = null,
                    contentRating = ContentRating.ADULT,
                    source = source,
                    rating = RATING_UNKNOWN,
                )
            )
        }
        return items
    }

    /**
     * 搜索分页不体现在 URL 路径里：站点翻页链接是 `.../#search` + `data-action="ajax"`，
     * 真正的页码藏在 KVS 块的 `data-parameters` 里（`from_videos+from_albums:N`）。
     * 所以除了关键词，还得把站点自己的分页参数抄下来，否则第 2 页起拿回的仍是第 1 页。
     */
    internal fun rememberSearchPagination(doc: Document, query: String) {
        val container = doc.selectFirst("#${SEARCH_BLOCK}_pagination") ?: return
        var blockId: String? = null
        val paramsByPage = LinkedHashMap<Int, String>()
        for (a in container.select("a[data-action=ajax]")) {
            if (blockId == null) {
                blockId = a.attr("data-block-id").takeIf { it.isNotBlank() }
            }
            val page = a.text().trim().toIntOrNull() ?: continue
            val raw = a.attr("data-parameters").takeIf { it.isNotBlank() } ?: continue
            paramsByPage[page] = raw
        }
        val id = blockId ?: return
        if (paramsByPage.isEmpty()) return
        searchPagination = SearchPagination(query.trim(), id, paramsByPage)
    }

    internal fun buildUrl(page: Int, order: SortOrder, filter: ContentListFilter): String {
        val query = filter.query?.trim()
        if (!query.isNullOrBlank()) {
            // 关键词落在路径段里，空格必须是 %20（URLEncoder 给的 + 在路径中是字面加号）
            val encodedQuery = java.net.URLEncoder.encode(query, "UTF-8").replace("+", "%20")
            val baseUrl = "https://$domain/search/$encodedQuery/"
            if (page <= 1) return baseUrl

            val pagination = searchPagination?.takeIf { it.query == query }
            val rawParams = pagination?.paramsByPage?.get(page)
            if (pagination != null && rawParams != null) {
                val queryString = rawParams.split(';').mapNotNull { part ->
                    // `;` 分隔参数、第一个 `:` 之后是值、参数名里的 `+` 表示同时设置多个参数
                    val separator = part.indexOf(':')
                    if (separator <= 0) return@mapNotNull null
                    val value = part.substring(separator + 1)
                    part.substring(0, separator).split('+')
                        .filter { it.isNotBlank() }
                        .joinToString("&") { "$it=$value" }
                }.joinToString("&")
                val asyncPrefix = "?mode=async&function=get_block&block_id=${pagination.blockId}"
                return baseUrl + asyncPrefix + if (queryString.isEmpty()) "" else "&$queryString"
            }

            // 兜底：还没见过任何一页分页 DOM 时，按站点 AJAX 的取值约定拼（from_videos/from_albums 即页码）
            return baseUrl +
                "?mode=async&function=get_block&block_id=$SEARCH_BLOCK" +
                "&q=$encodedQuery&from_videos=$page&from_albums=$page"
        }

        val pathTag = filter.tags.find { it.key.startsWith("path:") }?.key?.substringAfter(":")
        
        val base = if (pathTag != null) {
            "https://$domain$pathTag"
        } else {
            when (order) {
                SortOrder.POPULARITY -> "https://$domain/most-popular/"
                SortOrder.RATING -> "https://$domain/top-rated/"
                else -> "https://$domain/latest-updates/"
            }
        }

        // Pagination: /page/ format for lists, but tags might use different logic
        // If it's a tag and page > 1, the user said it doesn't change URL, 
        // but often /2/ works or ?page=2. Since /2/ failed, try ?from= and other guesses.
        val paginationPath = if (page > 1) {
            if (base.contains("/tags/")) {
                 // Try multiple patterns for tags if standard fails
                 // Guesses: /2/, ?page=2, ?from=31
                 "?from=${(page - 1) * 24 + 1}" // KVS standard
            } else {
                 "$page/"
            }
        } else ""

        val result = if (base.endsWith("/")) "$base$paginationPath" else "$base/$paginationPath"
        return result
    }

    override suspend fun getDetails(manga: Content): Content {
        val doc = webClient.httpGet(manga.publicUrl, getRequestHeaders()).parseHtml()

        val title = doc.selectFirst("h1")?.text() ?: manga.title
        val desc = doc.selectFirst("meta[name=description]")?.attr("content")
            ?: doc.selectFirst("meta[property=og:description]")?.attr("content")
        
        val tags = LinkedHashSet<ContentTag>()
        doc.select(".video-tags a, .tags a, a[href*='/tags/']").forEach { 
            val tagText = it.text().trim()
            if (tagText.isNotBlank() && tagText != title && tagText.length < 20 && !tagText.contains("85PO")) {
                tags.add(ContentTag(title = tagText, key = tagText, source = source))
            }
        }

        val chapter = ContentChapter(
            id = generateUid("${manga.url}_video"),
            url = manga.url,
            title = "Video",
            number = 1f,
            uploadDate = 0,
            volume = 0,
            branch = null,
            scanlator = null,
            source = source,
        )

        return manga.copy(
            title = title,
            description = desc,
            tags = tags,
            chapters = listOf(chapter),
        )
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val baseUrl = chapter.url.toAbsoluteUrl(domain)
        val doc = webClient.httpGet(baseUrl, getRequestHeaders()).parseHtml()
        
        val sources = ArrayList<String>()
        val seenUrls = HashSet<String>()

        fun addSource(url: String?) {
            val u = url?.takeIf { it.isNotBlank() } ?: return
            if (seenUrls.add(u)) sources.add(u)
        }

        // 1. Specific 85PO download/stream links
        doc.select("a[href*='/get_file/']").forEach { 
            addSource(it.attrAsAbsoluteUrlOrNull("href"))
        }

        // 2. Iframes (often used for external players)
        doc.select("iframe[src]").forEach {
            val iframeUrl = it.attrAsAbsoluteUrlOrNull("src") ?: return@forEach
            if (iframeUrl.contains("player") || iframeUrl.contains("video") || iframeUrl.contains(domain)) {
                runCatching {
                    val iframeHeaders = getRequestHeaders().newBuilder().set("Referer", baseUrl).build()
                    val iframeDoc = webClient.httpGet(iframeUrl, iframeHeaders).parseHtml()
                    findUrlsByRegex(iframeDoc.outerHtml()).forEach { u -> addSource(u) }
                }
            }
        }

        // 3. Regex in main page
        findUrlsByRegex(doc.outerHtml()).forEach { addSource(it) }

        return sources.map { url ->
            val headersMap = mutableMapOf<String, String>()
            headersMap["Referer"] = baseUrl
            headersMap["User-Agent"] = getRequestHeaders()["User-Agent"] ?: ""
            
            ContentPage(
                id = generateUid(url),
                url = url,
                preview = null,
                headers = headersMap,
                source = source,
            )
        }
    }

    private fun findUrlsByRegex(html: String): List<String> {
        val found = ArrayList<String>()
        Regex("""https?://[^"'\s>]+\.m3u8[?#][^"'\s>]*""", RegexOption.IGNORE_CASE).findAll(html).forEach { found.add(it.value) }
        Regex("""https?://[^"'\s>]+\.m3u8""", RegexOption.IGNORE_CASE).findAll(html).forEach { found.add(it.value) }
        Regex("""https?://[^"'\s>]+\.mp4[?#][^"'\s>]*""", RegexOption.IGNORE_CASE).findAll(html).forEach { found.add(it.value) }
        Regex("""https?://[^"'\s>]+\.mp4""", RegexOption.IGNORE_CASE).findAll(html).forEach { found.add(it.value) }
        
        // Base64
        Regex("""(?i)base64,([A-Za-z0-9+/=]+)""").findAll(html).forEach { m ->
            runCatching {
                val decoded = java.util.Base64.getDecoder().decode(m.groupValues[1]).toString(Charsets.UTF_8)
                if (decoded.contains("http")) found.add(decoded)
            }
        }
        return found
    }

    private data class SearchPagination(
        val query: String,
        val blockId: String,
        /** 页码 -> 站点自己的 `data-parameters` 原串 */
        val paramsByPage: Map<Int, String>,
    )

    private companion object {

        /** KVS 搜索结果块的 block id，站点翻页 JS 就是靠它定位块的。 */
        const val SEARCH_BLOCK = "list_videos_videos_list_search_result"
    }
}
