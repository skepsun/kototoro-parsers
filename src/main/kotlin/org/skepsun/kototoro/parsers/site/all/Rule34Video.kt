package org.skepsun.kototoro.parsers.site.all

import okhttp3.Headers
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentSourceParser
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.core.PagedContentParser
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentListFilterCapabilities
import org.skepsun.kototoro.parsers.model.ContentListFilterOptions
import org.skepsun.kototoro.parsers.model.ContentPage
import org.skepsun.kototoro.parsers.model.ContentParserSource
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentTagGroup
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid
import org.skepsun.kototoro.parsers.util.parseHtml
import org.skepsun.kototoro.parsers.util.toAbsoluteUrl
import org.skepsun.kototoro.parsers.util.toAbsoluteUrlOrNull
import org.skepsun.kototoro.parsers.util.urlEncoded
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import java.util.EnumSet
import java.util.concurrent.ConcurrentHashMap

/**
 * Rule34Video 解析器。
 *
 * 登录说明：站点公开免费视频无需登录即可观看；账号主要用于收藏、历史、评论与上传，
 * 不会提升公开视频的访问权限。因此未实现登录，也不绕过任何权限、验证码或付费限制。
 */
@ContentSourceParser("RULE34VIDEO", "Rule34Video", "", type = ContentType.HENTAI_VIDEO)
internal class Rule34Video(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.RULE34VIDEO, pageSize = 23, searchPageSize = 24) {

    override val configKeyDomain = ConfigKey.Domain("rule34video.com")

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    /**
     * 站点默认排序是 post_date（最新），但 SortOrder 枚举中 POPULARITY、RATING 都排在 NEWEST 之前，
     * 基类默认取第一个受支持的枚举，会错误落到 POPULARITY，因此这里显式声明 NEWEST。
     */
    override val defaultSortOrder: SortOrder = SortOrder.NEWEST

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.NEWEST,
        SortOrder.POPULARITY,
        SortOrder.RATING,
    )

    override val filterCapabilities: ContentListFilterCapabilities
        get() = ContentListFilterCapabilities(
            isSearchSupported = true,
            // 实测 /search/<query>/?tag_ids=...&category_ids=...&model_ids=...&sort_by=... 可用
            isSearchWithFiltersSupported = true,
            // 实测 /latest-updates/?tag_ids=all,<id1>,<id2> 为 AND 交集，可组合标签/分类/模型 ID
            isMultipleTagsSupported = true,
            isTagsExclusionSupported = false,
            isYearSupported = false,
            isYearRangeSupported = false,
            isOriginalLocaleSupported = false,
            isAuthorSearchSupported = false,
        )

    override fun getRequestHeaders(): Headers = Headers.Builder()
        .add("User-Agent", config[userAgentKey])
        .add("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8")
        .add("Accept-Language", "en-US,en;q=0.9")
        .build()

    private val categoryIdCache = ConcurrentHashMap<String, Int>()
    private val tagIdCache = ConcurrentHashMap<String, Int>()
    private val modelIdCache = ConcurrentHashMap<String, Int>()

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        val resolvedFilter = resolveMissingTagIds(filter)
        val url = buildListUrl(page, order, resolvedFilter)
        val doc = webClient.httpGet(url, getRequestHeaders()).parseHtml()
        return parseListPage(doc, url, page)
    }

    /**
     * 列表与搜索 URL。`tag_ids`/`category_ids`/`model_ids` 不带 `all,` 是 ANY，带 `all,` 是 AND；
     * 这里统一采用 AND（与多标签筛选的直觉一致）。
     */
    internal fun buildListUrl(page: Int, order: SortOrder, filter: ContentListFilter): String {
        val safePage = page.coerceAtLeast(1)
        val query = filter.query?.trim().orEmpty()
        val contentFilters = filter.tags.mapNotNull(::parseFilterTag).filter { it.kind != FilterKind.TYPE }
        val typeFilter = filter.tags.mapNotNull(::parseFilterTag).firstOrNull { it.kind == FilterKind.TYPE }
        val params = ArrayList<String>()

        val sortParam = when (order) {
            SortOrder.POPULARITY -> "video_viewed"
            SortOrder.RATING -> "rating"
            SortOrder.NEWEST -> if (query.isNotEmpty()) "post_date" else null
            else -> null
        }
        if (sortParam != null) {
            params += "sort_by=$sortParam"
        }

        val path: String
        if (query.isNotEmpty()) {
            path = pagePath("/search/${query.urlEncoded()}", safePage)
            addIdQueryParams(params, contentFilters, "https://$domain$path")
        } else {
            val single = contentFilters.singleOrNull()
            when {
                single != null && single.slug.isNotEmpty() -> {
                    path = pagePath(filterBasePath(single), safePage)
                }
                contentFilters.isNotEmpty() && contentFilters.all { it.id != null } -> {
                    path = pagePath("/latest-updates", safePage)
                    addIdQueryParams(params, contentFilters, "https://$domain$path")
                }
                contentFilters.isNotEmpty() -> {
                    val unresolvedNonCategory = contentFilters.firstOrNull {
                        it.kind != FilterKind.CATEGORY && it.id == null
                    }
                    if (unresolvedNonCategory != null) {
                        throw unresolvedFilterException(
                            unresolvedNonCategory,
                            "https://$domain/latest-updates/",
                        )
                    }
                    // 保存的筛选项没有数值 ID 时（例如 /categories/ 中无图分类），浏览页仍可用单一路径上下文；
                    // 其余有 ID 的条件通过 query 追加。
                    val pathFilter = contentFilters.firstOrNull { it.id == null && it.slug.isNotEmpty() }
                        ?: contentFilters.firstOrNull { it.slug.isNotEmpty() }
                    if (pathFilter != null) {
                        path = pagePath(filterBasePath(pathFilter), safePage)
                        addIdQueryParams(
                            params,
                            contentFilters.filter { it !== pathFilter },
                            "https://$domain$path",
                        )
                    } else {
                        path = pagePath("/latest-updates", safePage)
                        addIdQueryParams(params, contentFilters, "https://$domain$path")
                    }
                }
                else -> {
                    path = pagePath("/latest-updates", safePage)
                }
            }
        }
        if (typeFilter?.id != null) {
            params += "flag1=${typeFilter.id}"
        }

        val baseUrl = "https://$domain$path"
        return if (params.isEmpty()) baseUrl else "$baseUrl?${params.joinToString("&")}"
    }

    private suspend fun resolveMissingTagIds(filter: ContentListFilter): ContentListFilter {
        val contentFilters = filter.tags.mapNotNull(::parseFilterTag).filter { it.kind != FilterKind.TYPE }
        val queryNeedsIds = !filter.query.isNullOrBlank()
        val needsIds = queryNeedsIds || contentFilters.size > 1
        if (!needsIds) {
            return filter
        }
        val resolvedTags = LinkedHashSet<ContentTag>()
        for (tag in filter.tags) {
            val ref = parseFilterTag(tag)
            if (ref == null || ref.kind == FilterKind.TYPE || ref.id != null) {
                resolvedTags += tag
                continue
            }
            if (ref.slug.isEmpty()) {
                throw unresolvedFilterException(
                    ref,
                    "https://$domain/latest-updates/",
                    "title='${tag.title}', key='${tag.key}'",
                )
            }
            val id = resolveFilterId(ref.kind, ref.slug)
            if (id == null) {
                throw unresolvedFilterException(
                    ref,
                    "https://$domain${filterBasePath(ref.kind, ref.slug)}/",
                    "title='${tag.title}', key='${tag.key}'",
                )
            }
            resolvedTags += tag.copy(key = buildTagKey(ref.kind, ref.slug, id))
        }
        return filter.copy(tags = resolvedTags)
    }

    private suspend fun resolveFilterId(kind: FilterKind, slug: String): Int? {
        val cache = when (kind) {
            FilterKind.TAG -> tagIdCache
            FilterKind.CATEGORY -> categoryIdCache
            FilterKind.MODEL -> modelIdCache
            FilterKind.TYPE -> return null
        }
        cache[slug]?.let { return it }
        val url = "https://$domain${filterBasePath(kind, slug)}/"
        val doc = webClient.httpGet(url, getRequestHeaders()).parseHtml()
        val id = parseFilterContextId(doc, kind) ?: return null
        cache.putIfAbsent(slug, id)
        return id
    }

    private fun parseFilterContextId(doc: Document, kind: FilterKind): Int? {
        val contextAttr = when (kind) {
            FilterKind.TAG -> "data-context-tag"
            FilterKind.CATEGORY -> "data-context-category"
            FilterKind.MODEL -> "data-context-model"
            FilterKind.TYPE -> return null
        }
        doc.selectFirst("[$contextAttr]")
            ?.attr(contextAttr)
            ?.trim()
            ?.toIntOrNull()
            ?.let { return it }
        val expectedFyTypes = when (kind) {
            FilterKind.TAG -> setOf("tag")
            FilterKind.CATEGORY -> setOf("category", "cat")
            FilterKind.MODEL -> setOf("model", "artist")
            FilterKind.TYPE -> emptySet()
        }
        return doc.select("[data-fy-t][data-fy-id]")
            .firstOrNull { it.attr("data-fy-t").trim().lowercase() in expectedFyTypes }
            ?.attr("data-fy-id")
            ?.trim()
            ?.toIntOrNull()
    }

    private fun findListThumbs(listElement: Element): Element? {
        // 线上 `.fs-list` 只包含筛选栏，卡片列表 `.thumbs` 是紧随其后的兄弟节点（中间可能夹注释节点）；
        // 旧版/最小化页面也可能把 `.thumbs` 嵌套在 `.fs-list` 内，两种结构都兼容。
        listElement.selectFirst("div.thumbs")?.let { return it }
        var sibling = listElement.nextElementSibling()
        while (sibling != null) {
            if (sibling.hasClass("thumbs")) {
                return sibling
            }
            if (sibling.hasClass("fs-list")) {
                break
            }
            sibling.selectFirst("div.thumbs")?.let { return it }
            sibling = sibling.nextElementSibling()
        }
        return listElement.parent()?.selectFirst("div.thumbs")
    }

    private fun parseListPage(doc: Document, requestUrl: String, page: Int): List<Content> {
        val listElement = doc.selectFirst("div.fs-ui.fs-list")
            ?: throw ParseException("Rule34Video: list container not found", requestUrl)

        val hasEmptyMarker = listElement.selectFirst(".fs-empty[data-rd-empty]") != null ||
            doc.selectFirst(".fs-empty[data-rd-empty]") != null
        if (hasEmptyMarker) {
            return emptyList()
        }
        val total = listElement.attr("data-total").toIntOrNull()
        if (total == 0) {
            return emptyList()
        }
        val totalPages = listElement.attr("data-pages").toIntOrNull() ?: maxPageFromPagination(doc)
        if (totalPages != null && page > totalPages) {
            return emptyList()
        }
        if (totalPages == null && page > 1) {
            throw ParseException("Rule34Video: pagination metadata not found", requestUrl)
        }

        val thumbs = findListThumbs(listElement)
            ?: throw ParseException("Rule34Video: list items container not found", requestUrl)
        val cards = thumbs.select("div.item.thumb[data-video-card-id]").filterNot { card ->
            card.parents().any { parent ->
                parent.hasClass("recommended") ||
                    parent.hasClass("similar") ||
                    parent.hasClass("related") ||
                    parent.hasClass("fs-empty") ||
                    parent.hasAttr("data-rd-recommended")
            }
        }
        if (cards.isEmpty()) {
            return emptyList()
        }

        val result = ArrayList<Content>(cards.size)
        val seenIds = HashSet<Long>()
        for (card in cards) {
            val link = card.selectFirst("a.th[href]")
                ?: card.selectFirst("a[href*=/video/]")
                ?: continue
            val href = link.attr("href").trim()
            if (href.isEmpty() || !href.contains("/video/")) {
                continue
            }
            val relativeUrl = toSiteRelativeUrl(href)
            val id = generateUid(relativeUrl)
            if (!seenIds.add(id)) {
                continue
            }
            val image = card.selectFirst("img.thumb") ?: card.selectFirst("img")
            val coverRaw = sequenceOf(
                image?.attr("data-src"),
                image?.attr("src"),
                image?.attr("data-rd-jpg"),
            ).map { it?.trim().orEmpty() }.firstOrNull { it.isNotEmpty() }.orEmpty()
            val cover = coverRaw.toAbsoluteUrlOrNull(domain)
            val title = sequenceOf(
                link.attr("title"),
                card.selectFirst(".thumb_title")?.text(),
                image?.attr("alt"),
            ).map { it?.trim().orEmpty() }.firstOrNull { it.isNotEmpty() } ?: "Untitled"
            val duration = card.selectFirst("div.time")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            val ratingText = card.selectFirst(".rating")?.text()
            val rating = parsePercentRating(ratingText)

            result += Content(
                id = id,
                title = title,
                altTitles = emptySet(),
                url = relativeUrl,
                publicUrl = relativeUrl.toAbsoluteUrl(domain),
                rating = rating,
                contentRating = ContentRating.ADULT,
                coverUrl = cover,
                largeCoverUrl = cover,
                tags = emptySet(),
                state = null,
                authors = emptySet(),
                description = duration?.let { "时长: $it" },
                chapters = null,
                source = source,
            )
        }
        return result
    }

    override suspend fun getDetails(manga: Content): Content {
        val relativeUrl = toSiteRelativeUrl(manga.url)
        val detailUrl = relativeUrl.toAbsoluteUrl(domain)
        val html = webClient.httpGet(detailUrl, getRequestHeaders()).body.string()
        val doc = org.jsoup.Jsoup.parse(html, detailUrl)
        val flashvars = parseFlashvars(html)
        val jsonLd = parseJsonLdVideo(doc)

        val title = sequenceOf(
            flashvars["video_title"],
            jsonLd?.optString("name"),
            doc.selectFirst("meta[property=og:title]")?.attr("content"),
            doc.selectFirst("h1")?.text(),
            manga.title,
        ).map { it?.trim().orEmpty() }.firstOrNull { it.isNotEmpty() } ?: manga.title

        val previewUrl = flashvars["preview_url"]?.trim()?.takeIf { it.isNotEmpty() }
            ?.toAbsoluteUrlOrNull(domain)
        val largePreviewUrl = flashvars["preview_url1"]?.trim()?.takeIf { it.isNotEmpty() }
            ?.toAbsoluteUrlOrNull(domain)
        val cover = sequenceOf(
            previewUrl,
            doc.selectFirst("meta[property=og:image]")?.attr("content")?.trim()?.toAbsoluteUrlOrNull(domain),
            jsonLd?.optString("thumbnailUrl")?.trim()?.takeIf { it.isNotEmpty() }?.toAbsoluteUrlOrNull(domain),
            manga.coverUrl,
        ).firstOrNull { !it.isNullOrBlank() }
        val largeCover = sequenceOf(largePreviewUrl, cover).firstOrNull { !it.isNullOrBlank() }

        val about = doc.selectFirst("div#tab_video_info div.vp-desc, div.vp-desc.js-vp-desc, div.vp-desc")
            ?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: jsonLd?.optString("description")?.trim()?.takeIf { it.isNotEmpty() }
            ?: doc.selectFirst("meta[property=og:description], meta[name=description]")?.attr("content")?.trim()
                ?.takeIf { it.isNotEmpty() }
        val duration = parseDurationFromDocument(doc, jsonLd, flashvars)
        val description = listOfNotNull(
            about,
            duration?.let { "时长: $it" },
        ).joinToString("\n").takeIf { it.isNotEmpty() }

        val authors = LinkedHashSet<String>()
        doc.select(".vp-credits a[href*=/members/]").forEach { link ->
            link.text().trim().takeIf { it.isNotEmpty() }?.let(authors::add)
        }
        if (authors.isEmpty()) {
            authors.addAll(manga.authors)
        }

        val tags = parseDetailTags(doc, flashvars)
        val uploadDate = parseUploadDate(jsonLd?.optString("uploadDate"))
        val rating = parseDetailRating(doc)
        val chapter = ContentChapter(
            id = generateUid("$relativeUrl|video"),
            title = "Watch",
            number = 1f,
            volume = 0,
            url = relativeUrl,
            scanlator = null,
            uploadDate = uploadDate,
            branch = null,
            source = source,
        )

        return manga.copy(
            title = title,
            url = relativeUrl,
            publicUrl = detailUrl,
            rating = rating,
            contentRating = ContentRating.ADULT,
            coverUrl = cover,
            largeCoverUrl = largeCover,
            tags = if (tags.isNotEmpty()) tags else manga.tags,
            authors = authors,
            description = description,
            chapters = listOf(chapter),
        )
    }

    private fun parseDetailTags(doc: Document, flashvars: Map<String, String>): Set<ContentTag> {
        val tags = LinkedHashSet<ContentTag>()
        doc.select("div.vp-tags .vp-group").forEach { group ->
            val groupType = group.attr("data-suggest-type").lowercase()
            val links = group.select("a[href]")
            for (link in links) {
                val href = link.attr("href").trim()
                val kind = when {
                    href.contains("/categories/") || groupType == "category" -> FilterKind.CATEGORY
                    href.contains("/models/") || groupType == "model" || groupType == "artist" -> FilterKind.MODEL
                    href.contains("/tags/") || groupType == "tag" -> FilterKind.TAG
                    else -> continue
                }
                val slug = extractPathSlug(href, kind) ?: continue
                val holder = link.closest("[data-item-id], [data-tag-id]")
                val id = holder?.attr("data-item-id")?.toIntOrNull()
                    ?: holder?.attr("data-tag-id")?.toIntOrNull()
                val title = link.text().trim().ifEmpty { slug.replace('-', ' ') }
                tags += ContentTag(title, buildTagKey(kind, slug, id), source)
            }
        }
        if (tags.isEmpty()) {
            // 兜底：评论区/老模板可能只有 flashvars 里的逗号分隔名称，没有 ID，仍可用 slug 路径筛选
            flashvars["video_categories"]?.split(',')?.forEach { raw ->
                val slug = slugify(raw)
                if (slug.isNotEmpty()) {
                    tags += ContentTag(raw.trim(), buildTagKey(FilterKind.CATEGORY, slug, null), source)
                }
            }
            flashvars["video_models"]?.split(',')?.forEach { raw ->
                val slug = slugify(raw)
                if (slug.isNotEmpty()) {
                    tags += ContentTag(raw.trim(), buildTagKey(FilterKind.MODEL, slug, null), source)
                }
            }
            flashvars["video_tags"]?.split(',')?.forEach { raw ->
                val slug = slugify(raw)
                if (slug.isNotEmpty()) {
                    tags += ContentTag(raw.trim(), buildTagKey(FilterKind.TAG, slug, null), source)
                }
            }
        }
        return tags
    }

    private fun parseDetailRating(doc: Document): Float {
        val ratingText = doc.selectFirst("a.rate-like[aria-label]")?.attr("aria-label")
            ?: doc.selectFirst(".vp-rating .vp-score")?.text()
            ?: doc.selectFirst(".vp-rating .voters")?.text()
        val percent = RATING_PERCENT_REGEX.find(ratingText.orEmpty())?.groupValues?.get(1)?.toFloatOrNull()
        return percent?.takeIf { it > 0f }?.let { (it / 100f).coerceIn(0f, 1f) } ?: RATING_UNKNOWN
    }

    private fun parseDurationFromDocument(
        doc: Document,
        jsonLd: JSONObject?,
        flashvars: Map<String, String>,
    ): String? {
        val metaDuration = doc.select("div.vp-meta .item_info, div.vp-meta span.item_info").mapNotNull { element ->
            val text = element.text().trim()
            if (DURATION_REGEX.matches(text)) text else null
        }.firstOrNull()
        if (metaDuration != null) {
            return metaDuration
        }
        parseIsoDurationToClock(jsonLd?.optString("duration"))?.let { return it }
        return flashvars["video_duration"]?.trim()?.takeIf { DURATION_REGEX.matches(it) }
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val relativeUrl = toSiteRelativeUrl(chapter.url)
        val detailUrl = relativeUrl.toAbsoluteUrl(domain)
        val html = webClient.httpGet(detailUrl, getRequestHeaders()).body.string()
        val flashvars = parseFlashvars(html)
        if (flashvars.isEmpty()) {
            throw ParseException("Rule34Video: flashvars not found on detail page", detailUrl)
        }
        val previewUrl = flashvars["preview_url"]?.trim()?.takeIf { it.isNotEmpty() }
            ?.toAbsoluteUrlOrNull(domain)
        val streams = extractVideoStreams(flashvars)
        if (streams.isEmpty()) {
            throw ParseException("Rule34Video: no MP4 video sources found", detailUrl)
        }
        val videoId = Regex("""/video/(\d+)(?:/|$)""").find(relativeUrl)?.groupValues?.get(1)
            ?: relativeUrl
        return streams.map { stream ->
            val fileName = stream.url
                .substringBefore('?')
                .substringBefore('#')
                .trimEnd('/')
                .substringAfterLast('/')
            ContentPage(
                // 只用视频 ID、清晰度和文件名生成 ID，避免 get_file 路径中的临时 hash 变化导致 ID 不稳定。
                id = generateUid("$videoId|${stream.quality}|$fileName"),
                url = stream.url,
                preview = previewUrl,
                headers = mapOf("Referer" to detailUrl),
                source = source,
            )
        }
    }

    private fun extractVideoStreams(flashvars: Map<String, String>): List<VideoStream> {
        val streams = LinkedHashMap<String, VideoStream>()
        var order = 0
        for ((key, rawUrl) in flashvars) {
            if (!VIDEO_SOURCE_KEY_REGEX.matches(key)) {
                continue
            }
            val url = rawUrl.trim().toAbsoluteUrl(domain)
            val path = url.substringBefore('#').substringBefore('?').trimEnd('/')
            if (path.isEmpty() || !path.lowercase().endsWith(".mp4")) {
                continue
            }
            val qualityText = flashvars["${key}_text"]
            val quality = parseQuality(qualityText) ?: parseQualityFromUrl(path) ?: 0
            val hd = flashvars["${key}_hd"]?.trim() == "1" || quality >= 720
            val dedupeKey = path
            if (dedupeKey !in streams) {
                streams[dedupeKey] = VideoStream(url = url, quality = quality, hd = hd, order = order)
            }
            order++
        }
        return streams.values.sortedWith(
            compareByDescending<VideoStream> { it.quality }
                .thenByDescending { it.hd }
                .thenBy { it.order },
        )
    }

    private fun parseQuality(text: String?): Int? {
        if (text.isNullOrBlank()) {
            return null
        }
        val value = Regex("""(\d{3,4})\s*[pP]""").find(text)?.groupValues?.get(1)?.toIntOrNull()
            ?: Regex("""^\s*(\d{3,4})\s*$""").find(text)?.groupValues?.get(1)?.toIntOrNull()
        return value?.takeIf { it in 144..4320 }
    }

    private fun parseQualityFromUrl(path: String): Int? =
        Regex("""_(\d{3,4})p?\.mp4$""", RegexOption.IGNORE_CASE)
            .find(path)
            ?.groupValues
            ?.get(1)
            ?.toIntOrNull()
            ?.takeIf { it in 144..4320 }

    override suspend fun getFilterOptions(): ContentListFilterOptions {
        val latestDoc = webClient.httpGet("https://$domain/latest-updates/", getRequestHeaders()).parseHtml()
        val tagsDoc = webClient.httpGet("https://$domain/tags/", getRequestHeaders()).parseHtml()
        val categoriesDoc = webClient.httpGet("https://$domain/categories/", getRequestHeaders()).parseHtml()

        val typeTags = parseTypeTags(latestDoc)
        val wikiTags = parseWikiTags(tagsDoc)
        val categories = LinkedHashMap<String, ContentTag>()
        val tags = LinkedHashSet<ContentTag>()
        for (tag in wikiTags) {
            val ref = parseFilterTag(tag) ?: continue
            if (ref.kind == FilterKind.CATEGORY) {
                categories.putIfAbsent(ref.slug, tag)
            } else if (ref.kind == FilterKind.TAG) {
                tags += tag
            }
        }
        for (tag in parseCategoryPage(categoriesDoc)) {
            val ref = parseFilterTag(tag) ?: continue
            if (ref.kind == FilterKind.CATEGORY) {
                categories.putIfAbsent(ref.slug, tag)
            }
        }

        val tagGroups = ArrayList<ContentTagGroup>(3)
        if (typeTags.isNotEmpty()) {
            tagGroups += ContentTagGroup(title = "Type", tags = typeTags, isExclusive = true)
        }
        if (categories.isNotEmpty()) {
            tagGroups += ContentTagGroup(
                title = "Categories",
                tags = categories.values.toCollection(LinkedHashSet()),
                isExclusive = false,
            )
        }
        if (tags.isNotEmpty()) {
            tagGroups += ContentTagGroup(title = "Tags", tags = tags, isExclusive = false)
        }
        val availableTags = LinkedHashSet<ContentTag>()
        typeTags.forEach(availableTags::add)
        categories.values.forEach(availableTags::add)
        tags.forEach(availableTags::add)

        return ContentListFilterOptions(
            availableTags = availableTags,
            tagGroups = tagGroups,
            availableContentRating = EnumSet.of(ContentRating.ADULT),
            availableContentTypes = EnumSet.of(ContentType.HENTAI_VIDEO),
        )
    }

    private fun parseTypeTags(doc: Document): Set<ContentTag> {
        val tags = LinkedHashSet<ContentTag>()
        doc.select("button.js-tags[data-parameters]").forEach { button ->
            val parameter = button.attr("data-parameters")
            if (!parameter.startsWith("flag1:")) {
                return@forEach
            }
            val id = parameter.substringAfter("flag1:", "").substringBefore(';').trim().toIntOrNull()
            val name = button.attr("data-name").trim().ifEmpty { button.text().trim() }
            if (id != null && name.isNotEmpty() && !name.equals("All", ignoreCase = true)) {
                tags += ContentTag(name, "flag1:$id", source)
            }
        }
        if (tags.isNotEmpty()) {
            return tags
        }
        val groups = doc.selectFirst("div.fs-ui.fs-list")?.attr("data-groups").orEmpty()
        groups.split(',').forEach { entry ->
            val parts = entry.split(':')
            val id = parts.getOrNull(0)?.trim()?.toIntOrNull()
            val name = parts.getOrNull(2)?.trim().orEmpty()
            if (id != null && name.isNotEmpty()) {
                tags += ContentTag(name, "flag1:$id", source)
            }
        }
        return tags
    }

    private fun parseWikiTags(doc: Document): List<ContentTag> {
        val result = ArrayList<ContentTag>()
        doc.select("article.twt-row[data-twt-dir]").forEach { row ->
            val kind = when (row.attr("data-twt-t").lowercase()) {
                "cat" -> FilterKind.CATEGORY
                "tag" -> FilterKind.TAG
                "model", "artist" -> FilterKind.MODEL
                else -> return@forEach
            }
            val slug = row.attr("data-twt-dir").trim().trim('/').ifEmpty { return@forEach }
            val id = row.attr("data-twt-oid").toIntOrNull()
            val link = row.selectFirst("a.twt-row__n[href]")
            val title = link?.text()?.trim()?.takeIf { it.isNotEmpty() }
                ?: row.selectFirst(".twt-row__h")?.text()?.trim()?.takeIf { it.isNotEmpty() }
                ?: slug.replace('-', ' ')
            result += ContentTag(title, buildTagKey(kind, slug, id), source)
        }
        return result
    }

    private fun parseCategoryPage(doc: Document): List<ContentTag> {
        val container = doc.selectFirst("#list_categories_categories_list_items") ?: doc
        val result = ArrayList<ContentTag>()
        container.select("a.th[href*=/categories/]").forEach { link ->
            val href = link.attr("href")
            val slug = extractPathSlug(href, FilterKind.CATEGORY) ?: return@forEach
            val card = link.closest("div.thumb.item") ?: link.parent() ?: link
            val id = Regex("""/contents/categories/(\d+)/""")
                .find(card.html())
                ?.groupValues
                ?.get(1)
                ?.toIntOrNull()
            val title = link.selectFirst(".thumb_title")?.text()?.trim()?.takeIf { it.isNotEmpty() }
                ?: link.attr("title")?.trim()?.takeIf { it.isNotEmpty() }
                ?: slug.replace('-', ' ')
            result += ContentTag(title, buildTagKey(FilterKind.CATEGORY, slug, id), source)
        }
        return result
    }

    private fun maxPageFromPagination(doc: Document): Int? {
        val links = doc.select("div.pagination a[href]")
        var maxPage: Int? = null
        for (link in links) {
            val href = link.attr("href")
            val page = Regex("""/(\d+)/?(?:\?|$)""").find(href)?.groupValues?.get(1)?.toIntOrNull()
            if (page != null && page > (maxPage ?: 0)) {
                maxPage = page
            }
        }
        return maxPage
    }

    private fun addIdQueryParams(params: MutableList<String>, filters: List<FilterTag>, url: String) {
        fun addForKind(kind: FilterKind, param: String) {
            val items = filters.filter { it.kind == kind }
            if (items.isEmpty()) {
                return
            }
            val unresolved = items.firstOrNull { it.id == null }
            if (unresolved != null) {
                throw unresolvedFilterException(unresolved, url)
            }
            params += "$param=all,${items.joinToString(",") { it.id.toString() }}"
        }
        addForKind(FilterKind.TAG, "tag_ids")
        addForKind(FilterKind.CATEGORY, "category_ids")
        addForKind(FilterKind.MODEL, "model_ids")
    }

    private fun parseFilterTag(tag: ContentTag): FilterTag? {
        val key = tag.key.trim().trim('/')
        if (key.isEmpty()) {
            return null
        }
        val parts = key.split(':')
        return when (parts[0].lowercase()) {
            "tag" -> parseKindParts(parts, FilterKind.TAG)
            "category", "cat" -> parseKindParts(parts, FilterKind.CATEGORY)
            "model", "artist" -> parseKindParts(parts, FilterKind.MODEL)
            "flag1", "type" -> parseKindParts(parts, FilterKind.TYPE)
            else -> {
                val numeric = key.toIntOrNull()
                FilterTag(FilterKind.TAG, slug = if (numeric == null) key else "", id = numeric)
            }
        }
    }

    private fun parseKindParts(parts: List<String>, kind: FilterKind): FilterTag? {
        val second = parts.getOrNull(1)?.trim().orEmpty()
        if (second.isEmpty()) {
            return null
        }
        if (parts.size >= 3) {
            val third = parts[2].trim()
            val id = second.toIntOrNull() ?: third.toIntOrNull()
            val slug = if (second.toIntOrNull() != null) third else second
            return FilterTag(kind, slug = slug, id = id)
        }
        val id = second.toIntOrNull()
        return if (id != null) {
            FilterTag(kind, slug = "", id = id)
        } else {
            FilterTag(kind, slug = second, id = null)
        }
    }

    private fun buildTagKey(kind: FilterKind, slug: String, id: Int?): String = when (kind) {
        FilterKind.TAG -> if (id != null) "tag:$slug:$id" else "tag:$slug"
        FilterKind.CATEGORY -> if (id != null) "category:$slug:$id" else "category:$slug"
        FilterKind.MODEL -> if (id != null) "model:$slug:$id" else "model:$slug"
        FilterKind.TYPE -> "flag1:${id ?: slug}"
    }

    private fun extractPathSlug(href: String, kind: FilterKind): String? {
        val marker = when (kind) {
            FilterKind.TAG -> "/tags/"
            FilterKind.CATEGORY -> "/categories/"
            FilterKind.MODEL -> "/models/"
            FilterKind.TYPE -> return null
        }
        val index = href.indexOf(marker)
        if (index < 0) {
            return null
        }
        val slug = href.substring(index + marker.length).substringBefore('/').substringBefore('?').trim()
        return slug.ifEmpty { null }
    }

    private fun toSiteRelativeUrl(href: String): String {
        val trimmed = href.trim()
        if (trimmed.isEmpty()) {
            return "/"
        }
        val absolute = trimmed.toAbsoluteUrl(domain)
        val path = absolute.replace(Regex("""^[a-zA-Z][a-zA-Z0-9+.-]*://[^/]+"""), "")
        return if (path.startsWith('/')) path else "/$path"
    }

    private fun parseFlashvars(html: String): Map<String, String> {
        val objectStart = findFlashvarsObjectStart(html) ?: return emptyMap()
        val result = LinkedHashMap<String, String>()
        val length = html.length
        var index = objectStart + 1
        while (index < length) {
            index = skipJsTrivia(html, index)
            if (index >= length) {
                break
            }
            val ch = html[index]
            if (ch == '}') {
                break
            }
            if (ch == ',') {
                index++
                continue
            }
            if (!isJsIdentifierStart(ch)) {
                index++
                continue
            }
            val keyStart = index
            index++
            while (index < length && isJsIdentifierPart(html[index])) {
                index++
            }
            val key = html.substring(keyStart, index)
            index = skipJsTrivia(html, index)
            if (index >= length) {
                break
            }
            if (html[index] != ':') {
                index = skipNonStringValue(html, index)
                continue
            }
            index = skipJsTrivia(html, index + 1)
            if (index >= length) {
                break
            }
            when (html[index]) {
                '\'', '"' -> {
                    val closing = findJsStringEnd(html, index)
                    if (closing < 0) {
                        break
                    }
                    result[key] = unescapeJsString(html.substring(index + 1, closing))
                    index = closing + 1
                }
                '{', '[' -> {
                    index = skipBalancedJs(html, index) ?: break
                }
                else -> {
                    index = skipNonStringValue(html, index)
                }
            }
        }
        return result
    }

    private fun findFlashvarsObjectStart(html: String): Int? {
        val length = html.length
        var index = 0
        while (index < length) {
            if (html[index] == 'v' &&
                index + 3 < length &&
                html.regionMatches(index, "var", 0, 3) &&
                (index == 0 || !isJsIdentifierPart(html[index - 1])) &&
                html[index + 3].isWhitespace()
            ) {
                var cursor = index + 4
                while (cursor < length && html[cursor].isWhitespace()) {
                    cursor++
                }
                if (cursor + FLASHVARS_NAME.length <= length &&
                    html.regionMatches(cursor, FLASHVARS_NAME, 0, FLASHVARS_NAME.length)
                ) {
                    cursor += FLASHVARS_NAME.length
                    if (cursor < length && isJsIdentifierPart(html[cursor])) {
                        index++
                        continue
                    }
                    while (cursor < length && html[cursor].isWhitespace()) {
                        cursor++
                    }
                    if (cursor < length && html[cursor] == '=') {
                        cursor++
                        while (cursor < length && html[cursor].isWhitespace()) {
                            cursor++
                        }
                        if (cursor < length && html[cursor] == '{') {
                            return cursor
                        }
                    }
                }
            }
            index++
        }
        return null
    }

    private fun skipBalancedJs(html: String, start: Int): Int? {
        val length = html.length
        val stack = StringBuilder()
        var index = start
        while (index < length) {
            when (val ch = html[index]) {
                '\'', '"' -> {
                    val closing = findJsStringEnd(html, index)
                    if (closing < 0) {
                        return null
                    }
                    index = closing + 1
                }
                '/' -> {
                    if (index + 1 < length) {
                        val next = html[index + 1]
                        if (next == '/') {
                            index = skipLineComment(html, index + 2)
                            continue
                        }
                        if (next == '*') {
                            index = skipBlockComment(html, index + 2)
                            continue
                        }
                    }
                    index++
                }
                '{', '[' -> {
                    stack.append(ch)
                    index++
                }
                '}', ']' -> {
                    if (stack.isEmpty()) {
                        return null
                    }
                    val expected = if (ch == '}') '{' else '['
                    if (stack[stack.length - 1] != expected) {
                        return null
                    }
                    stack.setLength(stack.length - 1)
                    index++
                    if (stack.isEmpty()) {
                        return index
                    }
                }
                else -> index++
            }
        }
        return null
    }

    private fun skipNonStringValue(html: String, start: Int): Int {
        val length = html.length
        var index = start
        while (index < length) {
            when (val ch = html[index]) {
                ',', '}' -> return index
                '\'', '"' -> {
                    val closing = findJsStringEnd(html, index)
                    if (closing < 0) {
                        return length
                    }
                    index = closing + 1
                }
                '{', '[' -> {
                    index = skipBalancedJs(html, index) ?: return length
                }
                '/' -> {
                    if (index + 1 < length) {
                        val next = html[index + 1]
                        if (next == '/') {
                            index = skipLineComment(html, index + 2)
                            continue
                        }
                        if (next == '*') {
                            index = skipBlockComment(html, index + 2)
                            continue
                        }
                    }
                    index++
                }
                else -> index++
            }
        }
        return length
    }

    private fun findJsStringEnd(html: String, quoteIndex: Int): Int {
        val quote = html[quoteIndex]
        val length = html.length
        var index = quoteIndex + 1
        while (index < length) {
            val ch = html[index]
            if (ch == '\\') {
                index += 2
                continue
            }
            if (ch == quote) {
                return index
            }
            index++
        }
        return -1
    }

    private fun skipJsTrivia(html: String, start: Int): Int {
        val length = html.length
        var index = start
        while (index < length) {
            val ch = html[index]
            if (ch.isWhitespace()) {
                index++
                continue
            }
            if (ch == '/' && index + 1 < length) {
                val next = html[index + 1]
                if (next == '/') {
                    index = skipLineComment(html, index + 2)
                    continue
                }
                if (next == '*') {
                    index = skipBlockComment(html, index + 2)
                    continue
                }
            }
            break
        }
        return index
    }

    private fun skipLineComment(html: String, start: Int): Int {
        val length = html.length
        var index = start
        while (index < length && html[index] != '\n' && html[index] != '\r') {
            index++
        }
        return index
    }

    private fun skipBlockComment(html: String, start: Int): Int {
        val length = html.length
        var index = start
        while (index + 1 < length && !(html[index] == '*' && html[index + 1] == '/')) {
            index++
        }
        return if (index + 1 < length) index + 2 else length
    }

    private fun isJsIdentifierStart(ch: Char): Boolean =
        ch == '_' || ch in 'A'..'Z' || ch in 'a'..'z'

    private fun isJsIdentifierPart(ch: Char): Boolean =
        isJsIdentifierStart(ch) || ch in '0'..'9'

    private fun unescapeJsString(value: String): String {
        val builder = StringBuilder(value.length)
        var index = 0
        while (index < value.length) {
            val current = value[index]
            if (current != '\\' || index + 1 >= value.length) {
                builder.append(current)
                index++
                continue
            }
            val next = value[index + 1]
            when (next) {
                '\\' -> {
                    builder.append('\\')
                    index += 2
                }
                '\'' -> {
                    builder.append('\'')
                    index += 2
                }
                '"' -> {
                    builder.append('"')
                    index += 2
                }
                '/' -> {
                    builder.append('/')
                    index += 2
                }
                'b' -> {
                    builder.append('\b')
                    index += 2
                }
                'f' -> {
                    builder.append('\u000C')
                    index += 2
                }
                'n' -> {
                    builder.append('\n')
                    index += 2
                }
                'r' -> {
                    builder.append('\r')
                    index += 2
                }
                't' -> {
                    builder.append('\t')
                    index += 2
                }
                'u' -> {
                    val hex = if (index + 6 <= value.length) {
                        value.substring(index + 2, index + 6)
                    } else {
                        ""
                    }
                    val isHex = hex.length == 4 &&
                        hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
                    if (isHex) {
                        builder.append(hex.toInt(16).toChar())
                        index += 6
                    } else {
                        builder.append('\\').append(next)
                        index += 2
                    }
                }
                else -> {
                    builder.append('\\').append(next)
                    index += 2
                }
            }
        }
        return builder.toString()
    }

    private fun parseJsonLdVideo(doc: Document): JSONObject? {
        for (script in doc.select("script[type=application/ld+json]")) {
            val raw = script.data().trim()
            if (raw.isEmpty()) {
                continue
            }
            val parsed = try {
                JSONObject(raw)
            } catch (_: JSONException) {
                try {
                    JSONArray(raw)
                } catch (_: JSONException) {
                    null
                }
            }
            when (parsed) {
                is JSONObject -> {
                    if (parsed.optString("@type").equals("VideoObject", ignoreCase = true) ||
                        parsed.has("duration") || parsed.has("contentUrl")
                    ) {
                        return parsed
                    }
                    val graph = parsed.optJSONArray("@graph")
                    if (graph != null) {
                        for (i in 0 until graph.length()) {
                            val node = graph.optJSONObject(i) ?: continue
                            if (node.optString("@type").equals("VideoObject", ignoreCase = true)) {
                                return node
                            }
                        }
                    }
                }
                is JSONArray -> {
                    for (i in 0 until parsed.length()) {
                        val node = parsed.optJSONObject(i) ?: continue
                        if (node.optString("@type").equals("VideoObject", ignoreCase = true)) {
                            return node
                        }
                    }
                }
                else -> Unit
            }
        }
        return null
    }

    private fun parseIsoDurationToClock(value: String?): String? {
        if (value.isNullOrBlank()) {
            return null
        }
        val match = ISO_DURATION_REGEX.matchEntire(value.trim()) ?: return null
        val hours = match.groupValues[1].toLongOrNull() ?: 0L
        val minutes = match.groupValues[2].toLongOrNull() ?: 0L
        val seconds = match.groupValues[3].toLongOrNull() ?: 0L
        return when {
            hours > 0 -> "%d:%02d:%02d".format(hours, minutes, seconds)
            minutes > 0 -> "%d:%02d".format(minutes, seconds)
            seconds > 0 -> "0:%02d".format(seconds)
            else -> null
        }
    }

    private fun parseUploadDate(value: String?): Long {
        if (value.isNullOrBlank()) {
            return 0L
        }
        return try {
            OffsetDateTime.parse(value.trim()).toInstant().toEpochMilli()
        } catch (_: DateTimeParseException) {
            0L
        }
    }

    private fun parsePercentRating(text: String?): Float {
        val percent = RATING_PERCENT_REGEX.find(text.orEmpty())?.groupValues?.get(1)?.toFloatOrNull()
        return percent?.takeIf { it > 0f }?.let { (it / 100f).coerceIn(0f, 1f) } ?: RATING_UNKNOWN
    }

    private fun slugify(name: String): String =
        name.trim().lowercase().replace(Regex("""[^a-z0-9]+"""), "-").trim('-')

    private fun unresolvedFilterException(
        filter: FilterTag,
        url: String,
        detail: String? = null,
    ): ParseException {
        val field = filter.kind.name.lowercase()
        val slugPart = if (filter.slug.isNotEmpty()) " '${filter.slug}'" else ""
        val detailPart = if (detail.isNullOrBlank()) "" else " ($detail)"
        return ParseException(
            "Rule34Video: failed to resolve $field filter ID$slugPart$detailPart",
            url,
        )
    }

    private fun filterBasePath(filter: FilterTag): String = filterBasePath(filter.kind, filter.slug)

    private fun filterBasePath(kind: FilterKind, slug: String): String = when (kind) {
        FilterKind.CATEGORY -> "/categories/$slug"
        FilterKind.MODEL -> "/models/$slug"
        FilterKind.TAG -> "/tags/$slug"
        FilterKind.TYPE -> "/latest-updates"
    }

    private fun pagePath(base: String, page: Int): String =
        if (page <= 1) "$base/" else "$base/$page/"

    private enum class FilterKind {
        TAG,
        CATEGORY,
        MODEL,
        TYPE,
    }

    private data class FilterTag(
        val kind: FilterKind,
        val slug: String,
        val id: Int?,
    )

    private data class VideoStream(
        val url: String,
        val quality: Int,
        val hd: Boolean,
        val order: Int,
    )

    private companion object {
        const val FLASHVARS_NAME = "flashvars"
        val VIDEO_SOURCE_KEY_REGEX = Regex("""^video_(?:url|alt_url\d*)$""")
        val RATING_PERCENT_REGEX = Regex("""(\d+(?:\.\d+)?)\s*%""")
        val DURATION_REGEX = Regex("""^\d{1,2}(?::\d{2}){1,2}$""")
        val ISO_DURATION_REGEX = Regex(
            """^P(?:\d+D)?T?(?:(\d+)H)?(?:(\d+)M)?(?:(\d+(?:\.\d+)?)S)?$""",
            RegexOption.IGNORE_CASE,
        )
    }
}
