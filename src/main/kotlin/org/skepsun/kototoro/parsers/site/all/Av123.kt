package org.skepsun.kototoro.parsers.site.all

import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONException
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentParserAuthProvider
import org.skepsun.kototoro.parsers.ContentSourceParser
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.core.PagedContentParser
import org.skepsun.kototoro.parsers.exception.AuthRequiredException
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
import org.skepsun.kototoro.parsers.model.YEAR_UNKNOWN
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.cssUrl
import org.skepsun.kototoro.parsers.util.generateUid
import org.skepsun.kototoro.parsers.util.parseHtml
import org.skepsun.kototoro.parsers.util.parseJson
import org.skepsun.kototoro.parsers.util.toAbsoluteUrl
import org.skepsun.kototoro.parsers.util.toAbsoluteUrlOrNull
import org.skepsun.kototoro.parsers.util.toRelativeUrl
import org.skepsun.kototoro.parsers.util.urlDecode
import org.skepsun.kototoro.parsers.util.urlEncoded
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeParseException
import java.util.EnumSet
import java.util.LinkedHashSet

/**
 * 123AV 解析器。
 *
 * 站点公开视频无需登录即可浏览和观看；登录只影响收藏、关注等个人数据，因此只实现浏览器登录
 * （[ContentParserAuthProvider]）。站点登录与注册接口强制 Turnstile 验证码，不实现账号密码登录，
 * 也不绕过任何验证码、权限或 Cloudflare 校验。
 */
@ContentSourceParser("AV123", "123AV", "", type = ContentType.HENTAI_VIDEO)
internal class Av123(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.AV123, pageSize = 12, searchPageSize = 12),
    ContentParserAuthProvider {

    // 实测只有 123av.com 可用：www 只是 301 跳转，123av.me 已迁移，123av.org/.net/.tv 均不可访问。
    override val configKeyDomain = ConfigKey.Domain("123av.com")

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override fun getRequestHeaders(): Headers = Headers.Builder()
        .add("User-Agent", config[userAgentKey])
        .add("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8")
        .add("Accept-Language", "en-US,en;q=0.9")
        .build()

    /**
     * 站点默认排序是 release_date（最新发行），SortOrder 枚举中 POPULARITY 排在 NEWEST 之前，
     * 因此显式声明默认排序，避免基类取到 POPULARITY。
     */
    override val defaultSortOrder: SortOrder = SortOrder.NEWEST

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.NEWEST,
        SortOrder.ADDED,
        SortOrder.POPULARITY,
        SortOrder.POPULARITY_TODAY,
        SortOrder.POPULARITY_WEEK,
        SortOrder.POPULARITY_MONTH,
        SortOrder.RELEVANCE,
    )

    override val filterCapabilities: ContentListFilterCapabilities
        get() = ContentListFilterCapabilities(
            // 只有单个分类/标签路径（/genres/x 或 /tags/x 等），实测多标签路径 404、重复 genre 参数被忽略。
            isMultipleTagsSupported = false,
            isTagsExclusionSupported = false,
            isSearchSupported = true,
            // 实测搜索只接受 keyword 与 sort；year、actress、type 会被站点静默忽略，不能声明为可组合。
            isSearchWithFiltersSupported = false,
            isYearSupported = true,
            isYearRangeSupported = false,
            isOriginalLocaleSupported = false,
            isAuthorSearchSupported = false,
        )

    override val authUrl: String
        get() = "https://$domain/en"

    override suspend fun isAuthorized(): Boolean = fetchAuthUser() != null

    override suspend fun getUsername(): String {
        val url = authMeUrl()
        val user = fetchAuthUser() ?: throw AuthRequiredException(source)
        val username = sequenceOf("username", "login", "name", "email")
            .map { user.optString(it).trim() }
            .firstOrNull { it.isNotEmpty() }
        if (username == null) {
            throw ParseException("123AV: field user.username missing in auth response", url)
        }
        return username
    }

    private fun authMeUrl(): String = "https://$domain/api/v1/auth/me"

    /**
     * 读取站点 `/api/v1/auth/me`。未登录时该接口返回 HTTP 200 与 `{"user": null}`，
     * 会话过期时也可能直接返回 401；两种情况都视为未登录，其余解析错误保留上下文抛出。
     */
    private suspend fun fetchAuthUser(): JSONObject? {
        val url = authMeUrl()
        val json = try {
            webClient.httpGet(
                url,
                getRequestHeaders().newBuilder()
                    .set("Accept", "application/json")
                    .build(),
            ).parseJson()
        } catch (_: AuthRequiredException) {
            return null
        } catch (e: JSONException) {
            throw ParseException("123AV: invalid JSON in auth response: ${e.message}", url)
        }
        return when (val user = json.opt("user")) {
            null, JSONObject.NULL -> null
            is JSONObject -> user
            else -> throw ParseException("123AV: field user has unexpected type in auth response", url)
        }
    }

    override suspend fun getFilterOptions(): ContentListFilterOptions {
        val url = "https://$domain/en/genres"
        val doc = webClient.httpGet(url, getRequestHeaders()).parseHtml()
        val main = doc.selectFirst("main.feed")
        val anchors = if (main != null) {
            main.select("a.gchip[href]")
        } else {
            doc.select("a.gchip[href]")
        }
        val genres = LinkedHashSet<ContentTag>()
        val seenKeys = HashSet<String>()
        anchors.forEach { anchor ->
            val href = anchor.attr("href").trim()
            val slug = parseCategorySlug(href, "genres") ?: return@forEach
            val key = "genre:$slug"
            if (!seenKeys.add(key)) {
                return@forEach
            }
            val title = sequenceOf(
                anchor.selectFirst(".gchip__name")?.text(),
                anchor.attr("data-name"),
                anchor.text(),
            ).map { it?.trim().orEmpty() }
                .firstOrNull { it.isNotEmpty() }
                ?: slug.replace('-', ' ')
            genres += ContentTag(title, key, source)
        }
        if (genres.isEmpty()) {
            throw ParseException("123AV: genres not found", url)
        }

        val typeTags = linkedSetOf(
            ContentTag("Censored", "type:censored", source),
            ContentTag("Uncensored", "type:uncensored", source),
            ContentTag("Uncensored Leaked", "type:uncensored-leaked", source),
        )
        val actressCountTags = linkedSetOf(
            ContentTag("Single", "actress-count:single", source),
            ContentTag("Multiple", "actress-count:multi", source),
        )
        return ContentListFilterOptions(
            availableTags = genres,
            availableContentTypes = EnumSet.of(ContentType.HENTAI_VIDEO),
            availableContentRating = EnumSet.of(ContentRating.ADULT),
            tagGroups = buildList {
                add(ContentTagGroup(title = "类型", tags = typeTags, isExclusive = true))
                add(ContentTagGroup(title = "演员数量", tags = actressCountTags, isExclusive = true))
                add(ContentTagGroup(title = "分类", tags = genres))
            },
        )
    }

    private enum class TagKind(val pathSegment: String, val keyPrefix: String) {
        GENRE("genres", "genre"),
        TAG("tags", "tag"),
        MAKER("makers", "maker"),
        ACTRESS("actresses", "actress"),
        SERIES("series", "series"),
        TYPE("", "type"),
    }

    private data class FilterTag(
        val kind: TagKind,
        val slug: String,
        val isActressCount: Boolean = false,
    )

    /**
     * 构造列表/搜索 URL。站点筛选表单只支持单一分类路径（genres/tags/makers/actresses/series），
     * 可叠加 type、year、actress 数量与 sort；搜索只保留 keyword、sort 与 page。
     */
    internal fun buildListUrl(page: Int, order: SortOrder, filter: ContentListFilter): String {
        val safePage = page.coerceAtLeast(1)
        val contextUrl = "https://$domain/en"
        if (filter.tagsExclude.isNotEmpty()) {
            throw ParseException("123AV: tag exclusion is not supported", contextUrl)
        }
        val parsedTags = filter.tags.map { parseFilterTag(it, contextUrl) }
        val categoryTags = parsedTags.filter { it.kind != TagKind.TYPE && !it.isActressCount }
        val typeTags = parsedTags.filter { it.kind == TagKind.TYPE }
        val actressCountTags = parsedTags.filter { it.isActressCount }
        if (categoryTags.size > 1) {
            throw ParseException(
                "123AV: only one category tag is supported: ${filter.tags.joinToString(", ") { it.key }}",
                contextUrl,
            )
        }
        if (typeTags.size > 1) {
            throw ParseException(
                "123AV: only one type tag is supported: ${typeTags.joinToString(", ") { it.slug }}",
                contextUrl,
            )
        }
        if (actressCountTags.size > 1) {
            throw ParseException(
                "123AV: only one actress count tag is supported: ${actressCountTags.joinToString(", ") { it.slug }}",
                contextUrl,
            )
        }

        val query = filter.query?.trim().orEmpty()
        val params = ArrayList<String>()
        val path: String
        if (query.isNotEmpty()) {
            // 站点搜索结果页会忽略 year/actress/type 与路径分类，不能把它们拼进搜索 URL 伪装成组合筛选。
            path = "/en/search"
            params += "keyword=${query.urlEncoded()}"
            val sortParam = sortParam(order, isSearch = true)
            if (sortParam != null) {
                params += "sort=$sortParam"
            }
        } else {
            val category = categoryTags.singleOrNull()
            if (category != null) {
                path = "/en/${category.kind.pathSegment}/${encodePathSegment(category.slug)}"
                val type = typeTags.singleOrNull()
                if (type != null) {
                    params += "type=${type.slug}"
                }
            } else {
                val type = typeTags.singleOrNull()
                if (type != null) {
                    path = "/en/${type.slug}"
                } else {
                    path = "/en/all"
                }
            }
            if (filter.year != YEAR_UNKNOWN) {
                params += "year=${filter.year}"
            }
            val actressCount = actressCountTags.singleOrNull()
            if (actressCount != null) {
                params += "actress=${actressCount.slug}"
            }
            val sortParam = sortParam(order, isSearch = false)
            if (sortParam != null) {
                params += "sort=$sortParam"
            }
        }
        if (safePage > 1) {
            params += "page=$safePage"
        }
        val queryString = params.joinToString("&")
        return "https://$domain$path" + if (queryString.isEmpty()) "" else "?$queryString"
    }

    private fun sortParam(order: SortOrder, isSearch: Boolean): String? = when (order) {
        SortOrder.NEWEST -> if (isSearch) "release_date" else null
        SortOrder.ADDED -> "recent"
        SortOrder.POPULARITY -> "hot"
        SortOrder.POPULARITY_TODAY -> "today"
        SortOrder.POPULARITY_WEEK -> "week"
        SortOrder.POPULARITY_MONTH -> "month"
        SortOrder.RELEVANCE -> if (isSearch) "relevant" else null
        else -> null
    }

    private fun parseFilterTag(tag: ContentTag, contextUrl: String): FilterTag {
        val key = tag.key
        val separator = key.indexOf(':')
        if (separator <= 0 || separator == key.lastIndex) {
            throw ParseException("123AV: invalid tag filter key: $key", contextUrl)
        }
        val prefix = key.substring(0, separator)
        val slug = key.substring(separator + 1)
        if (prefix == "actress-count") {
            if (slug != "single" && slug != "multi") {
                throw ParseException("123AV: unsupported actress count tag: $key", contextUrl)
            }
            return FilterTag(TagKind.ACTRESS, slug, isActressCount = true)
        }
        val kind = when (prefix) {
            "genre" -> TagKind.GENRE
            "tag" -> TagKind.TAG
            "maker" -> TagKind.MAKER
            "actress" -> TagKind.ACTRESS
            "series" -> TagKind.SERIES
            "type" -> TagKind.TYPE
            else -> throw ParseException("123AV: unsupported tag filter key: $key", contextUrl)
        }
        if (kind == TagKind.TYPE) {
            if (slug !in TYPE_SLUGS) {
                throw ParseException("123AV: unsupported type tag: $key", contextUrl)
            }
            return FilterTag(kind, slug)
        }
        if (!isValidSlug(slug)) {
            throw ParseException("123AV: invalid tag slug in filter key: $key", contextUrl)
        }
        return FilterTag(kind, slug)
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        if (page <= 0) {
            return emptyList()
        }
        val url = buildListUrl(page, order, filter)
        val doc = webClient.httpGet(url, getRequestHeaders()).parseHtml()
        return parseListPage(doc, url, page)
    }

    private fun parseListPage(doc: Document, requestUrl: String, requestedPage: Int): List<Content> {
        val main = doc.selectFirst("main.feed")
            ?: throw ParseException("123AV: list container not found", requestUrl)
        if (main.selectFirst(".empty") != null) {
            return emptyList()
        }
        val totalPages = parseTotalPages(main)
        if (requestedPage.coerceAtLeast(1) > totalPages) {
            return emptyList()
        }
        val grid = main.selectFirst(".wrap > .grid")
            ?: throw ParseException("123AV: list grid not found", requestUrl)
        val cards = grid.select("div.card").filterNot(::isRecommendationCard)
        if (cards.isEmpty()) {
            return emptyList()
        }

        val result = ArrayList<Content>(cards.size)
        val seenIds = HashSet<Long>()
        for (card in cards) {
            val titleLink = card.selectFirst("h3.card__title a.card__link[href]")
                ?: card.selectFirst("a.card__link[href]")
                ?: card.selectFirst("a.card__cover[href]")
                ?: continue
            val href = titleLink.attr("href").trim()
            if (href.isEmpty()) {
                continue
            }
            val relativeUrl = toSiteRelativeUrl(href)
            if (!relativeUrl.startsWith("/en/v/") && !relativeUrl.startsWith("/v/")) {
                continue
            }
            val id = generateUid(relativeUrl)
            if (!seenIds.add(id)) {
                continue
            }
            val title = sequenceOf(
                card.selectFirst("h3.card__title a.card__link")?.text(),
                titleLink.text(),
                card.selectFirst("h3.card__title")?.text(),
                card.selectFirst("img.card__img")?.attr("alt"),
            ).map { it?.trim()?.replace(WHITESPACE_REGEX, " ").orEmpty() }
                .firstOrNull { it.isNotEmpty() }
                ?: continue
            val image = card.selectFirst("img.card__img") ?: card.selectFirst("img")
            val coverRaw = sequenceOf(
                image?.attr("data-src"),
                image?.attr("src"),
            ).map { it?.trim().orEmpty() }.firstOrNull { it.isNotEmpty() }.orEmpty()
            val cover = coverRaw.toAbsoluteUrlOrNull(domain)
            val duration = card.selectFirst(".card__dur")?.text()?.trim()?.takeIf { it.isNotEmpty() }

            result += Content(
                id = id,
                title = title,
                altTitles = emptySet(),
                url = relativeUrl,
                publicUrl = relativeUrl.toAbsoluteUrl(domain),
                rating = RATING_UNKNOWN,
                contentRating = ContentRating.ADULT,
                coverUrl = cover,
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

    private fun isRecommendationCard(card: Element): Boolean {
        val markers = buildList {
            addAll(card.classNames())
            card.parents().forEach { parent ->
                addAll(parent.classNames())
            }
        }
        if (markers.any { marker ->
                marker.contains("recommend", ignoreCase = true) ||
                    marker.contains("related", ignoreCase = true) ||
                    marker.contains("similar", ignoreCase = true)
            }
        ) {
            return true
        }
        return card.parents().any { it.hasAttr("data-rd-recommended") }
    }

    /**
     * 从 `.pager__total`、跳页输入框 `max`、`rel=last`、分页链接与当前页解析总页数。
     * 没有分页器的单页列表视为 1 页，超过总页数直接返回空列表。
     */
    private fun parseTotalPages(main: Element): Int {
        val candidates = ArrayList<Int>()
        val totalText = main.selectFirst(".pager__total")?.text().orEmpty()
        PAGE_TOTAL_REGEX.findAll(totalText).lastOrNull()?.groupValues?.getOrNull(1)?.toIntOrNull()?.let(candidates::add)
        main.select("input[name=page][max]").forEach { input ->
            input.attr("max").trim().toIntOrNull()?.let(candidates::add)
        }
        main.select("a[rel=last][href]").forEach { anchor ->
            queryParam(anchor.attr("href"), "page")?.toIntOrNull()?.let(candidates::add)
        }
        main.select(".pager__pages a[href]").forEach { anchor ->
            queryParam(anchor.attr("href"), "page")?.toIntOrNull()?.let(candidates::add)
            anchor.text().trim().toIntOrNull()?.let(candidates::add)
        }
        main.select(".pager__pages .is-on, .pager__pages [aria-current=page]").forEach { current ->
            current.text().trim().toIntOrNull()?.let(candidates::add)
        }
        return candidates.maxOrNull()?.coerceAtLeast(1) ?: 1
    }

    private fun queryParam(url: String, name: String): String? {
        val absolute = url.toAbsoluteUrl(domain).toHttpUrlOrNull() ?: return null
        return absolute.queryParameter(name)
    }

    override suspend fun getDetails(manga: Content): Content {
        val relativeUrl = toSiteRelativeUrl(manga.url)
        val detailUrl = relativeUrl.toAbsoluteUrl(domain)
        val doc = webClient.httpGet(detailUrl, getRequestHeaders()).parseHtml()
        val title = sequenceOf(
            doc.selectFirst("h1.watch__title")?.text(),
            doc.selectFirst("h1")?.text(),
            manga.title,
        ).map { it?.trim()?.replace(WHITESPACE_REGEX, " ").orEmpty() }
            .firstOrNull { it.isNotEmpty() }
            ?: throw ParseException("123AV: field title missing on detail page", detailUrl)

        val rows = parseInfoRows(doc)
        val cover = sequenceOf(
            doc.selectFirst(".watch__main .player[style]")?.attr("style")?.let(::backgroundImageUrl),
            doc.selectFirst(".watch__main .player")?.attr("style")?.let(::backgroundImageUrl),
            doc.selectFirst(".player[style]")?.attr("style")?.let(::backgroundImageUrl),
        ).filterNotNull()
            .map { it.toAbsoluteUrlOrNull(domain) }
            .firstOrNull { !it.isNullOrBlank() }
            ?: manga.coverUrl
        val largeCover = cover

        val code = rows["code"]?.text?.takeIf { it.isNotBlank() }
        val releaseDateRaw = rows["release date"]?.text ?: rows["release"]?.text
        val duration = rows["duration"]?.text?.takeIf { it.isNotBlank() }
        val authors = parseAuthors(rows)
        val tags = parseDetailTags(doc, rows)
        val description = buildDescription(rows, manga.description, title)
        val uploadDate = parseReleaseDate(releaseDateRaw)

        val chapterUrl = relativeUrl
        val chapters = listOf(
            ContentChapter(
                id = generateUid("$relativeUrl|video"),
                title = "Watch",
                number = 1f,
                volume = 0,
                url = chapterUrl,
                scanlator = null,
                uploadDate = uploadDate,
                branch = null,
                source = source,
            ),
        )
        return manga.copy(
            title = title,
            altTitles = setOfNotNull(code?.takeIf { it != title }),
            rating = RATING_UNKNOWN,
            contentRating = ContentRating.ADULT,
            coverUrl = cover,
            largeCoverUrl = largeCover,
            tags = tags,
            state = null,
            authors = authors,
            description = description,
            chapters = chapters,
        )
    }

    private data class InfoRow(val label: String, val element: Element) {
        val text: String
            get() = element.text().trim().replace(WHITESPACE_REGEX, " ")
    }

    private fun parseInfoRows(doc: Document): Map<String, InfoRow> {
        val rows = LinkedHashMap<String, InfoRow>()
        val containers = doc.select("dl.watch__info .watch__info-row")
            .ifEmpty { doc.select(".watch__info .watch__info-row") }
        for (container in containers) {
            val label = container.selectFirst("dt")?.text()?.trim().orEmpty()
            val value = container.selectFirst("dd") ?: continue
            if (label.isEmpty()) {
                continue
            }
            val normalized = label.lowercase().replace(WHITESPACE_REGEX, " ")
            rows.putIfAbsent(normalized, InfoRow(label, value))
        }
        return rows
    }

    private fun parseAuthors(rows: Map<String, InfoRow>): Set<String> {
        val row = sequenceOf("cast", "actress", "actresses", "actors")
            .mapNotNull(rows::get)
            .firstOrNull()
            ?: return emptySet()
        val authors = LinkedHashSet<String>()
        row.element.select("a.chip, a[href]").forEach { anchor ->
            anchor.text().trim().replace(WHITESPACE_REGEX, " ").takeIf { it.isNotEmpty() }?.let(authors::add)
        }
        if (authors.isEmpty()) {
            row.text.split(',', '、', ';')
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.equals("N/A", ignoreCase = true) }
                .forEach(authors::add)
        }
        return authors
    }

    private fun parseDetailTags(doc: Document, rows: Map<String, InfoRow>): Set<ContentTag> {
        val tags = LinkedHashSet<ContentTag>()
        doc.select("dl.watch__info a[href]").forEach { anchor ->
            parseTagFromLink(anchor.attr("href"), anchor.text())?.let(tags::add)
        }
        if (tags.none { it.key.startsWith("type:") }) {
            val typeRow = rows["type"]
            val typeText = typeRow?.text?.takeIf { it.isNotBlank() }
            if (typeRow != null && typeText != null) {
                val anchor = typeRow.element.selectFirst("a[href]")
                if (anchor != null) {
                    parseTagFromLink(anchor.attr("href"), anchor.text())?.let(tags::add)
                } else {
                    val slug = when (typeText.lowercase()) {
                        "censored" -> "censored"
                        "uncensored" -> "uncensored"
                        "uncensored leaked", "leaked" -> "uncensored-leaked"
                        else -> null
                    }
                    if (slug != null) {
                        tags += ContentTag(typeText, "type:$slug", source)
                    }
                }
            }
        }
        return tags
    }

    private fun parseTagFromLink(href: String, title: String): ContentTag? {
        val trimmed = href.trim()
        if (trimmed.isEmpty()) {
            return null
        }
        val path = trimmed.toHttpUrlOrNull()?.encodedPath
            ?: trimmed.substringBefore('#').substringBefore('?')
        val segments = path.split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) {
            return null
        }
        val route = stripLocalePrefix(segments)
        val kind = when (route.firstOrNull()) {
            "genres" -> TagKind.GENRE
            "tags" -> TagKind.TAG
            "makers" -> TagKind.MAKER
            "actresses" -> TagKind.ACTRESS
            "series" -> TagKind.SERIES
            else -> null
        }
        if (kind != null && route.size >= 2) {
            val slug = route[1].urlDecode()
            if (isValidSlug(slug)) {
                val displayTitle = title.trim().replace(WHITESPACE_REGEX, " ")
                    .ifEmpty { slug.replace('-', ' ').replaceFirstChar { it.uppercase() } }
                return ContentTag(displayTitle, "${kind.keyPrefix}:$slug", source)
            }
        }
        if (route.size == 1) {
            val typeSlug = route[0].lowercase()
            if (typeSlug in TYPE_SLUGS) {
                val displayTitle = title.trim().replace(WHITESPACE_REGEX, " ")
                    .ifEmpty { TYPE_TITLES[typeSlug] ?: typeSlug }
                return ContentTag(displayTitle, "type:$typeSlug", source)
            }
        }
        return null
    }

    private fun stripLocalePrefix(segments: List<String>): List<String> {
        val rootIndex = segments.indexOfFirst { segment ->
            segment in ROUTE_ROOTS || segment.lowercase() in TYPE_SLUGS
        }
        return if (rootIndex > 0) segments.drop(rootIndex) else segments
    }

    private fun isValidSlug(slug: String): Boolean {
        if (slug.isEmpty() || slug == "." || slug.contains("..")) {
            return false
        }
        return slug.none { ch ->
            ch == '/' || ch == '\\' || ch == '?' || ch == '#' ||
                ch.isWhitespace() || Character.isSpaceChar(ch) || Character.isISOControl(ch)
        }
    }

    private fun encodePathSegment(value: String): String {
        val bytes = value.toByteArray(Charsets.UTF_8)
        val result = StringBuilder(bytes.size * 3)
        for (byte in bytes) {
            val code = byte.toInt() and 0xFF
            val ch = code.toChar()
            if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' ||
                ch == '-' || ch == '.' || ch == '_' || ch == '~'
            ) {
                result.append(ch)
            } else {
                result.append('%')
                result.append(HEX_DIGITS[code ushr 4])
                result.append(HEX_DIGITS[code and 0x0F])
            }
        }
        return result.toString()
    }

    private fun parseCategorySlug(href: String, section: String): String? {
        val path = href.toHttpUrlOrNull()?.encodedPath
            ?: href.substringBefore('#').substringBefore('?')
        val route = stripLocalePrefix(path.split('/').filter { it.isNotEmpty() })
        if (route.size < 2 || route[0] != section) {
            return null
        }
        return route[1].urlDecode().takeIf(::isValidSlug)
    }

    private fun buildDescription(
        rows: Map<String, InfoRow>,
        fallback: String?,
        title: String,
    ): String {
        val lines = rows.values.mapNotNull { row ->
            row.text.takeIf { it.isNotEmpty() }?.let { "${descriptionLabel(row.label)}: $it" }
        }
        return lines.joinToString("\n").ifEmpty { fallback?.takeIf { it.isNotBlank() } ?: title }
    }

    private fun descriptionLabel(label: String): String = when (label.trim().lowercase()) {
        "code" -> "番号"
        "type" -> "类型"
        "release date", "release" -> "发行日期"
        "duration" -> "时长"
        "cast", "actress", "actresses", "actors" -> "演员"
        "maker", "studio" -> "片商"
        "series" -> "系列"
        "genres", "genre" -> "分类"
        "tags", "tag" -> "标签"
        else -> label.trim()
    }

    private fun parseReleaseDate(raw: String?): Long {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) {
            return 0L
        }
        return try {
            LocalDate.parse(value).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        } catch (_: DateTimeParseException) {
            0L
        }
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val chapterRelativeUrl = toSiteRelativeUrl(chapter.url)
        val detailUrl = chapterRelativeUrl.toAbsoluteUrl(domain)
        val doc = webClient.httpGet(detailUrl, getRequestHeaders()).parseHtml()
        val xData = doc.selectFirst(".watch__main[x-data]")?.attr("x-data")
            ?: doc.select("[x-data]").firstOrNull { it.attr("x-data").contains("player(") }?.attr("x-data")
            ?: throw ParseException("123AV: field x-data player not found on detail page", detailUrl)
        val embedUrl = extractEmbedUrl(xData, detailUrl)
        val embedHttpUrl = embedUrl.toHttpUrlOrNull()
            ?: throw ParseException("123AV: invalid embed url in episode data", detailUrl)
        if (!embedHttpUrl.isHttps || embedHttpUrl.host.isBlank()) {
            throw ParseException(
                "123AV: invalid embed url: only https with non-empty host is allowed",
                detailUrl,
            )
        }
        val token = extractEpisodeToken(embedHttpUrl, detailUrl)
        val embedOrigin = httpOrigin(embedHttpUrl)
        val streamApiUrl = "$embedOrigin/stream?id=${token.urlEncoded()}"
        val streamJson = try {
            webClient.httpGet(
                streamApiUrl,
                Headers.Builder()
                    .add("User-Agent", config[userAgentKey])
                    .add("Accept", "application/json")
                    .add("Referer", embedUrl)
                    .add("Origin", embedOrigin)
                    .build(),
            ).parseJson()
        } catch (e: JSONException) {
            throw ParseException("123AV: invalid JSON in stream response: ${e.message}", streamApiUrl)
        }

        val status = streamJson.optString("status").trim()
        if (status.isNotEmpty() && !status.equals("ok", ignoreCase = true)) {
            throw ParseException("123AV: stream API returned unexpected status: $status", streamApiUrl)
        }
        val media = streamJson.optJSONObject("media")
            ?: throw ParseException("123AV: field media missing in stream response", streamApiUrl)
        val streamRaw = media.optString("stream").trim()
        if (streamRaw.isEmpty()) {
            throw ParseException("123AV: field media.stream missing in stream response", streamApiUrl)
        }
        val streamUrl = resolveUrl(streamRaw, embedOrigin)
        val preview = embedHttpUrl.queryParameter("poster")?.trim()?.takeIf { it.isNotEmpty() }
            ?: doc.selectFirst(".watch__main .player[style]")?.attr("style")
                ?.let(::backgroundImageUrl)
                ?.toAbsoluteUrlOrNull(domain)

        return listOf(
            ContentPage(
                id = generateUid(streamUrl),
                url = streamUrl,
                preview = preview,
                headers = linkedMapOf(
                    "User-Agent" to config[userAgentKey],
                    "Referer" to "$embedOrigin/",
                    "Origin" to embedOrigin,
                ),
                source = source,
            ),
        )
    }

    private fun extractEmbedUrl(xData: String, detailUrl: String): String {
        val decoded = decodeJsXData(xData)
        val match = EPISODE_URL_REGEX.find(decoded)
            ?: throw ParseException("123AV: field episode url missing in player data", detailUrl)
        val rawUrl = match.groupValues[1].trim()
        if (rawUrl.isEmpty()) {
            throw ParseException("123AV: field episode url is empty in player data", detailUrl)
        }
        val normalized = rawUrl.replace(Regex("""\\+/"""), "/")
        return normalized.replace("\\u0026", "&").replace("&amp;", "&")
    }

    private fun decodeJsXData(raw: String): String {
        val unicode = UNICODE_ESCAPE_REGEX.replace(raw) { match ->
            match.groupValues[1].toInt(16).toChar().toString()
        }
        return unicode
            .replace("\\/", "/")
            .replace("\\'", "'")
            .replace("\\\"", "\"")
    }

    private fun extractEpisodeToken(embedUrl: HttpUrl, detailUrl: String): String {
        val match = EPISODE_PATH_REGEX.matchEntire(embedUrl.encodedPath)
            ?: throw ParseException("123AV: field episode token missing in embedding url", detailUrl)
        val token = match.groupValues[1]
        if (!TOKEN_REGEX.matches(token)) {
            throw ParseException("123AV: invalid episode token in embedding url", detailUrl)
        }
        return token
    }

    private fun httpOrigin(url: HttpUrl): String {
        val defaultPort = if (url.scheme == "https") 443 else 80
        return buildString {
            append(url.scheme).append("://").append(url.host)
            if (url.port != defaultPort) {
                append(':').append(url.port)
            }
        }
    }

    private fun resolveUrl(value: String, origin: String): String = when {
        value.startsWith("https://") || value.startsWith("http://") -> value
        value.startsWith("//") -> "https:$value"
        value.startsWith('/') -> "$origin$value"
        else -> "$origin/$value"
    }

    private fun backgroundImageUrl(style: String): String? =
        style.cssUrl()?.trim()?.trim('\'', '"')?.takeIf { it.isNotEmpty() }

    private fun toSiteRelativeUrl(url: String): String {
        val trimmed = url.trim()
        if (trimmed.startsWith("/")) {
            return trimmed
        }
        val parsed = trimmed.toHttpUrlOrNull()
        if (parsed != null) {
            val path = parsed.encodedPath
            val query = parsed.encodedQuery
            return path + if (query.isNullOrEmpty()) "" else "?$query"
        }
        return trimmed.toRelativeUrl(domain)
    }

    companion object {
        private val TYPE_SLUGS = setOf("censored", "uncensored", "uncensored-leaked")
        private val TYPE_TITLES = mapOf(
            "censored" to "Censored",
            "uncensored" to "Uncensored",
            "uncensored-leaked" to "Uncensored Leaked",
        )
        private val ROUTE_ROOTS = setOf("genres", "tags", "makers", "actresses", "series")
        private const val HEX_DIGITS = "0123456789ABCDEF"
        private val TOKEN_REGEX = Regex("""^[A-Za-z0-9_-]+$""")
        private val EPISODE_PATH_REGEX = Regex("""^/e/([A-Za-z0-9_-]+)/?$""")
        private val WHITESPACE_REGEX = Regex("""\s+""")
        private val PAGE_TOTAL_REGEX = Regex("""(\d+)""")
        private val UNICODE_ESCAPE_REGEX = Regex("""\\u([0-9a-fA-F]{4})""")
        private val EPISODE_URL_REGEX = Regex(""""url"\s*:\s*"([^"]+)"""")
    }
}
