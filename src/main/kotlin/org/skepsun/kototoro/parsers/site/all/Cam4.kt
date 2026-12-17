package org.skepsun.kototoro.parsers.site.all

import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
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
import org.skepsun.kototoro.parsers.model.ContentState
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentTagGroup
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid
import org.skepsun.kototoro.parsers.util.json.getIntOrDefault
import org.skepsun.kototoro.parsers.util.json.getStringOrNull
import org.skepsun.kototoro.parsers.util.parseJson
import org.skepsun.kototoro.parsers.util.parseRaw
import org.skepsun.kototoro.parsers.util.urlEncoded
import java.util.EnumSet
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * CAM4 直播解析器。
 *
 * - 列表：匿名 GraphQL `POST /graph` 的 `broadcasts`，每页 60 条，只保留 `PUBLIC_SHOW`。
 * - 筛选：`gender`（单选枚举）、`filters`（可组合的分类 slug 数组）与 `tag`（单选标签）。
 * - 搜索：匿名 GraphQL `search.live`，仅支持关键字与 `genderPreference`，游标分页。
 * - 播放：`GET /rest/v1.0/profile/{username}/streamInfo` 提取 HLS（`cdnURL`，回退 `edgeURL`）。
 *
 * 私密房、仅 WebRTC 无 HLS 的房与已下播房都跳过或抛出带 URL 上下文的 `ParseException`；
 * 公开内容无需登录，因此未实现账号登录。
 */
@ContentSourceParser(
    name = "CAM4",
    title = "CAM4",
    locale = "",
    type = ContentType.HENTAI_VIDEO,
)
internal class Cam4(context: ContentLoaderContext) : PagedContentParser(
    context,
    ContentParserSource.CAM4,
    pageSize = PAGE_SIZE,
    searchPageSize = SEARCH_PAGE_SIZE,
) {

    override val configKeyDomain = ConfigKey.Domain("www.cam4.com", "cam4.com")

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override fun getRequestHeaders(): Headers = Headers.Builder()
        .add("User-Agent", config[userAgentKey])
        .add("Accept", "application/json, text/plain, */*")
        .add("Accept-Language", "en")
        .add("Referer", "https://$domain/")
        .add("Origin", "https://$domain")
        .build()

    override val defaultSortOrder: SortOrder = SortOrder.POPULARITY

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.POPULARITY, // trending（站点默认）
        SortOrder.POPULARITY_ASC, // leastViewers
        SortOrder.NEWEST, // recent
    )

    override val filterCapabilities: ContentListFilterCapabilities
        get() = ContentListFilterCapabilities(
            isSearchSupported = true,
            isSearchWithFiltersSupported = false,
            isMultipleTagsSupported = true,
            isTagsExclusionSupported = false,
            isYearSupported = false,
            isYearRangeSupported = false,
            isAuthorSearchSupported = false,
            isOriginalLocaleSupported = false,
        )

    @Volatile
    private var cachedFilterOptions: ContentListFilterOptions? = null

    /** 站点 filter 元数据给出的语言代码 → slug 映射，优先于 Locale 英文名猜测。 */
    private val languageSlugs = ConcurrentHashMap<String, String>()

    /** 搜索游标只对「关键字 + 性别偏好」有效，按页码缓存上一页返回的 `nextCursor`。 */
    private val searchCursors = Cam4SearchCursorCache(
        maxGroups = SEARCH_CURSOR_CACHE_GROUPS,
        ttlMillis = SEARCH_CURSOR_TTL_MS,
    )

    override suspend fun getFilterOptions(): ContentListFilterOptions {
        cachedFilterOptions?.let { return it }
        val url = graphUrl()
        val variables = JSONObject().apply {
            put(
                "input",
                JSONObject().apply {
                    put("orderBy", DEFAULT_ORDER)
                    put(
                        "cursor",
                        JSONObject().apply {
                            put("first", 1)
                            put("offset", 0)
                        },
                    )
                },
            )
        }
        val json = fetchGraphJson(url, null, variables, FILTER_OPTIONS_QUERY)
        val broadcasts = json.optJSONObject("data")?.optJSONObject("broadcasts")
            ?: throw ParseException("CAM4: filter options response missing data.broadcasts", url)
        val options = buildFilterOptions(broadcasts, url)
        cachedFilterOptions = options
        return options
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        if (page < 1) return emptyList()
        val rawQuery = filter.query
        if (rawQuery != null) {
            return getSearchPage(page, rawQuery.trim(), filter)
        }
        val url = graphUrl()
        val input = JSONObject().apply {
            put("orderBy", orderFor(order))
            put("filters", buildFiltersArray(filter))
            selectedGender(filter)?.let { put("gender", it) }
            selectedNicheTag(filter)?.let { put("tag", it) }
            put(
                "cursor",
                JSONObject().apply {
                    put("first", PAGE_SIZE)
                    put("offset", (page - 1) * PAGE_SIZE)
                },
            )
        }
        val variables = JSONObject().apply { put("input", input) }
        val json = fetchGraphJson(url, null, variables, BROADCASTS_QUERY)
        val broadcasts = json.optJSONObject("data")?.optJSONObject("broadcasts")
            ?: throw ParseException("CAM4: list response missing data.broadcasts", url)
        val total = broadcasts.getIntOrDefault("total", -1)
        if (total < 0) {
            throw ParseException("CAM4: list response missing total", url)
        }
        val items = broadcasts.optJSONArray("items")
            ?: throw ParseException("CAM4: list response missing items", url)
        val totalPages = if (total == 0) 0 else (total + PAGE_SIZE - 1) / PAGE_SIZE
        if (total == 0 || page > totalPages) return emptyList()
        return items.toContents()
    }

    override suspend fun getDetails(manga: Content): Content {
        val username = extractUsername(manga.url)
            ?: throw ParseException(
                "CAM4: missing username in content url",
                manga.publicUrl.ifBlank { manga.url },
            )
        val url = streamInfoUrl(username)
        val streamInfo = fetchStreamInfo(url)
        requireHlsUrl(streamInfo, url)
        val cover = manga.coverUrl ?: manga.largeCoverUrl
        return manga.copy(
            title = username,
            publicUrl = "https://$domain/u/$username",
            contentRating = ContentRating.ADULT,
            coverUrl = cover,
            largeCoverUrl = manga.largeCoverUrl ?: cover,
            state = ContentState.ONGOING,
            authors = manga.authors.ifEmpty { setOf(username) },
            chapters = listOf(
                ContentChapter(
                    id = generateUid("$username/live"),
                    title = "Live",
                    number = 1f,
                    volume = 0,
                    url = manga.url,
                    scanlator = null,
                    uploadDate = 0L,
                    branch = null,
                    source = source,
                ),
            ),
        )
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val username = extractUsername(chapter.url)
            ?: throw ParseException("CAM4: missing username in chapter url", chapter.url)
        val url = streamInfoUrl(username)
        val streamInfo = fetchStreamInfo(url)
        val hlsUrl = requireHlsUrl(streamInfo, url)
        return listOf(
            ContentPage(
                id = generateUid(username),
                url = hlsUrl,
                preview = null,
                headers = mapOf(
                    "User-Agent" to config[userAgentKey],
                    "Referer" to "https://$domain/",
                ),
                source = source,
            ),
        )
    }

    internal fun graphUrl(): String = "https://$domain/graph"

    internal fun streamInfoUrl(username: String): String =
        "https://$domain/rest/v1.0/profile/${username.urlEncoded()}/streamInfo"

    private suspend fun getSearchPage(
        page: Int,
        query: String,
        filter: ContentListFilter,
    ): List<Content> {
        // 站点搜索框最少输入 3 个字符（前端常量 Pp=3），更短的查询直接视为无结果。
        if (query.length < MIN_SEARCH_LENGTH) return emptyList()
        val genderPreference = selectedGender(filter) ?: GENDER_ALL
        val cacheKey = "$genderPreference\u0000$query"
        val url = graphUrl()
        if (page == 1) {
            searchCursors.clear(cacheKey)
            val result = fetchSearchPage(url, query, genderPreference, cursor = null)
            updateSearchCursor(cacheKey, page, result.nextCursor)
            return result.items
        }

        val cachedCursor = searchCursors.get(cacheKey, page)
        if (cachedCursor != null) {
            if (cachedCursor == NO_NEXT_CURSOR) return emptyList()
            val result = fetchSearchPage(url, query, genderPreference, cachedCursor)
            updateSearchCursor(cacheKey, page, result.nextCursor)
            return result.items
        }

        if (page > MAX_SEARCH_REPLAY_PAGES) {
            throw ParseException(
                "CAM4: search cursor for page $page is unavailable and exceeds replay limit $MAX_SEARCH_REPLAY_PAGES",
                url,
            )
        }
        // 新实例、缓存淘汰或过期时从第 1 页重放，直到拿到目标页或确认没有下一页。
        searchCursors.clear(cacheKey)
        var currentPage = 1
        var cursor: String? = null
        while (true) {
            val result = fetchSearchPage(url, query, genderPreference, cursor)
            if (currentPage == page) {
                updateSearchCursor(cacheKey, currentPage, result.nextCursor)
                return result.items
            }
            val nextCursor = result.nextCursor ?: return emptyList()
            updateSearchCursor(cacheKey, currentPage, nextCursor)
            cursor = nextCursor
            currentPage++
        }
    }

    private suspend fun fetchSearchPage(
        url: String,
        query: String,
        genderPreference: String,
        cursor: String?,
    ): SearchPageResult {
        val variables = JSONObject().apply {
            put("term", query)
            put("size", SEARCH_PAGE_SIZE)
            if (cursor != null) {
                put("cursor", cursor)
            }
            put("genderPreference", genderPreference)
        }
        val json = fetchGraphJson(url, "getLiveSearchResults", variables, SEARCH_QUERY)
        val live = json.optJSONObject("data")
            ?.optJSONObject("search")
            ?.optJSONObject("live")
            ?: throw ParseException("CAM4: search response missing data.search.live", url)
        val items = live.optJSONArray("items")
            ?: throw ParseException("CAM4: search response missing items", url)
        val nextCursor = live.getStringOrNull("nextCursor")?.trim()?.takeIf { it.isNotEmpty() }
        return SearchPageResult(items.toContents(), nextCursor)
    }

    private fun updateSearchCursor(cacheKey: String, page: Int, nextCursor: String?) {
        if (nextCursor != null) {
            searchCursors.put(cacheKey, page + 1, nextCursor)
        } else {
            // 记录「确实没有下一页」的终态，避免同一实例重复请求时无谓重放。
            searchCursors.put(cacheKey, page + 1, NO_NEXT_CURSOR)
        }
    }

    private data class SearchPageResult(
        val items: List<Content>,
        val nextCursor: String?,
    )

    private suspend fun fetchGraphJson(
        url: String,
        operationName: String?,
        variables: JSONObject,
        query: String,
    ): JSONObject {
        val payload = JSONObject().apply {
            put("operationName", operationName ?: JSONObject.NULL)
            put("variables", variables)
            put("query", query)
        }
        val response = webClient.httpPost(url.toHttpUrl(), payload, getRequestHeaders())
        val json = try {
            response.parseJson()
        } catch (e: JSONException) {
            throw ParseException("CAM4: invalid JSON response", url, e)
        }
        val errors = json.optJSONArray("errors")
        if (errors != null && errors.length() > 0) {
            val first = errors.optJSONObject(0)
            val message = first?.getStringOrNull("message")?.trim()?.takeIf { it.isNotEmpty() }
                ?: errors.optString(0).trim().takeIf { it.isNotEmpty() }
                ?: "unknown error"
            throw ParseException("CAM4: GraphQL error: $message", url)
        }
        return json
    }

    private suspend fun fetchStreamInfo(url: String): JSONObject {
        val response = webClient.httpGet(url.toHttpUrl(), getRequestHeaders())
        val body = response.parseRaw()
        if (body.isBlank()) {
            throw ParseException("CAM4: stream info response is empty (room offline)", url)
        }
        return try {
            JSONObject(body)
        } catch (e: JSONException) {
            throw ParseException("CAM4: invalid stream info JSON", url, e)
        }
    }

    private fun requireHlsUrl(streamInfo: JSONObject, url: String): String {
        val cdnUrl = hlsUrlOrNull(streamInfo.getStringOrNull("cdnURL"))
        if (cdnUrl != null) return cdnUrl
        val edgeUrl = hlsUrlOrNull(streamInfo.getStringOrNull("edgeURL"))
        if (edgeUrl != null) return edgeUrl
        throw ParseException(
            "CAM4: live HLS stream is unavailable (room offline or WebRTC-only)",
            url,
        )
    }

    private fun hlsUrlOrNull(value: String?): String? {
        val raw = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val httpUrl = raw.toHttpUrlOrNull() ?: return null
        if (!httpUrl.encodedPath.contains(".m3u8", ignoreCase = true)) return null
        return httpUrl.toString()
    }

    private fun buildFilterOptions(
        broadcasts: JSONObject,
        responseUrl: String,
    ): ContentListFilterOptions {
        val categoriesArray = broadcasts.optJSONArray("filterCategories")
            ?: throw ParseException("CAM4: filter options response missing filterCategories", responseUrl)
        val filtersArray = broadcasts.optJSONArray("filters")
            ?: throw ParseException("CAM4: filter options response missing filters", responseUrl)
        val tagsArray = broadcasts.optJSONArray("tags") ?: JSONArray()

        val categoryTitles = LinkedHashMap<String, String>()
        for (index in 0 until categoriesArray.length()) {
            val item = categoriesArray.optJSONObject(index) ?: continue
            val id = item.getStringOrNull("id")?.trim().orEmpty()
            if (id.isEmpty()) continue
            categoryTitles[id] = displayLabel(item, id)
        }

        val filtersByCategory = LinkedHashMap<String, LinkedHashSet<ContentTag>>()
        val languageCodes = LinkedHashMap<String, String>()
        for (index in 0 until filtersArray.length()) {
            val item = filtersArray.optJSONObject(index) ?: continue
            val category = item.getStringOrNull("category")?.trim().orEmpty()
            val slug = item.getStringOrNull("slug")?.trim().orEmpty()
            if (slug.isEmpty()) continue
            val tag = ContentTag(
                title = displayLabel(item, slug),
                key = "$FILTER_PREFIX:$slug",
                source = source,
            )
            filtersByCategory.getOrPut(category) { linkedSetOf() } += tag
            if (category == "language") {
                val code = item.getStringOrNull("i18nKey")
                    ?.substringAfterLast('.')
                    ?.trim()
                    ?.lowercase(Locale.ROOT)
                    .orEmpty()
                if (LANGUAGE_CODE_REGEX.matches(code)) {
                    languageCodes[code] = slug
                }
            }
        }

        val groups = ArrayList<ContentTagGroup>()
        groups += genderGroup()
        val addedCategories = LinkedHashSet<String>()
        for ((categoryId, title) in categoryTitles) {
            val tags = filtersByCategory[categoryId] ?: continue
            if (tags.isEmpty()) continue
            groups += ContentTagGroup(title = title, tags = tags)
            addedCategories += categoryId
        }
        for ((categoryId, tags) in filtersByCategory) {
            if (categoryId in addedCategories || tags.isEmpty()) continue
            groups += ContentTagGroup(
                title = categoryId.takeIf { it.isNotEmpty() }?.let(::humanizeSlug) ?: "Other",
                tags = tags,
            )
        }

        val nicheTags = LinkedHashSet<ContentTag>()
        for (index in 0 until tagsArray.length()) {
            val item = tagsArray.optJSONObject(index) ?: continue
            val slug = item.getStringOrNull("slug")?.trim().orEmpty()
            if (slug.isEmpty()) continue
            nicheTags += ContentTag(
                title = displayLabel(item, slug),
                key = "$TAG_PREFIX:$slug",
                source = source,
            )
        }
        if (nicheTags.isNotEmpty()) {
            groups += ContentTagGroup(title = "Tags", tags = nicheTags, isExclusive = true)
        }

        val availableTags = LinkedHashSet<ContentTag>()
        for (group in groups) {
            availableTags += group.tags
        }
        val locales = LinkedHashSet<Locale>()
        for (code in languageCodes.keys) {
            val locale = Locale.forLanguageTag(code)
            if (locale.language.isNotEmpty()) {
                locales += locale
            }
        }
        if (languageCodes.isNotEmpty()) {
            languageSlugs.putAll(languageCodes)
        }
        return ContentListFilterOptions(
            availableTags = availableTags,
            tagGroups = groups,
            availableStates = emptySet(),
            availableContentRating = EnumSet.of(ContentRating.ADULT),
            availableContentTypes = EnumSet.of(ContentType.HENTAI_VIDEO),
            availableDemographics = emptySet(),
            availableLocales = locales,
        )
    }

    private fun genderGroup(): ContentTagGroup = ContentTagGroup(
        title = "Gender",
        tags = GENDER_LABELS.entries.mapTo(linkedSetOf()) { (value, title) ->
            ContentTag(title, "$GENDER_PREFIX:$value", source)
        },
        isExclusive = true,
    )

    private fun buildFiltersArray(filter: ContentListFilter): JSONArray {
        val slugs = LinkedHashSet<String>()
        for (tag in filter.tags) {
            val key = tag.key.trim()
            if (!key.startsWith("$FILTER_PREFIX:")) continue
            val slug = key.substringAfter(':').trim()
            if (slug.isNotEmpty()) {
                slugs += slug
            }
        }
        filter.locale?.let { locale ->
            val language = locale.language
            if (!language.isNullOrBlank() && !language.equals("und", ignoreCase = true)) {
                slugs += languageSlugFor(locale)
            }
        }
        val array = JSONArray()
        for (slug in slugs) {
            array.put(slug)
        }
        return array
    }

    private fun selectedGender(filter: ContentListFilter): String? {
        for (tag in filter.tags) {
            val key = tag.key.trim()
            if (!key.startsWith("$GENDER_PREFIX:")) continue
            val value = key.substringAfter(':').trim().lowercase(Locale.ROOT)
            if (value in GENDER_LABELS) return value
        }
        return null
    }

    private fun selectedNicheTag(filter: ContentListFilter): String? {
        for (tag in filter.tags) {
            val key = tag.key.trim()
            if (!key.startsWith("$TAG_PREFIX:")) continue
            val slug = key.substringAfter(':').trim()
            if (slug.isNotEmpty()) return slug
        }
        return null
    }

    private fun orderFor(order: SortOrder): String = when (order) {
        SortOrder.POPULARITY -> DEFAULT_ORDER
        SortOrder.POPULARITY_ASC -> "leastViewers"
        SortOrder.NEWEST -> "recent"
        else -> DEFAULT_ORDER
    }

    private fun languageSlugFor(locale: Locale): String {
        val code = locale.language.lowercase(Locale.ROOT)
        languageSlugs[code]?.let { return it }
        LANGUAGE_SLUG_OVERRIDES[code]?.let { return it }
        val display = locale.getDisplayLanguage(Locale.ENGLISH)
        return display.lowercase(Locale.ROOT)
            .replace(NON_ALPHANUMERIC, "-")
            .trim('-')
            .ifEmpty { code }
    }

    private fun JSONArray.toContents(): List<Content> {
        val result = ArrayList<Content>(length())
        for (index in 0 until length()) {
            val item = optJSONObject(index) ?: continue
            result += item.toContent() ?: continue
        }
        return result
    }

    private fun JSONObject.toContent(): Content? {
        if (!getStringOrNull("showType").orEmpty().equals(PUBLIC_SHOW, ignoreCase = true)) {
            return null
        }
        val username = getStringOrNull("username")
            ?.trim()
            ?.takeIf { it.isNotEmpty() && '/' !in it && '?' !in it && '#' !in it }
            ?: return null
        val preview = optJSONObject("preview")
        val cover = httpUrlOrNull(preview?.getStringOrNull("poster"))
            ?: httpUrlOrNull(getStringOrNull("profileImageURL"))
        return Content(
            id = generateUid(username),
            title = username,
            altTitles = emptySet(),
            url = "/u/$username",
            publicUrl = "https://$domain/u/$username",
            rating = RATING_UNKNOWN,
            contentRating = ContentRating.ADULT,
            coverUrl = cover,
            tags = parseTags(),
            state = ContentState.ONGOING,
            authors = setOf(username),
            largeCoverUrl = cover,
            description = null,
            source = source,
        )
    }

    private fun JSONObject.parseTags(): Set<ContentTag> {
        val tags = LinkedHashSet<ContentTag>()
        val gender = getStringOrNull("gender")?.trim()?.lowercase(Locale.ROOT)
        if (gender != null && gender in GENDER_LABELS) {
            tags += ContentTag(
                title = GENDER_LABELS.getValue(gender),
                key = "$GENDER_PREFIX:$gender",
                source = source,
            )
        }
        optJSONArray("tags")?.let { array ->
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val slug = item.getStringOrNull("slug")?.trim().orEmpty()
                if (slug.isEmpty()) continue
                tags += ContentTag(
                    title = displayLabel(item, slug),
                    key = "$TAG_PREFIX:$slug",
                    source = source,
                )
            }
        }
        return tags
    }

    private fun displayLabel(item: JSONObject, fallback: String): String {
        val i18n = item.getStringOrNull("i18nValue")?.trim().orEmpty()
        if (i18n.isNotEmpty()) return i18n
        val name = item.getStringOrNull("name")?.trim().orEmpty()
        if (name.isNotEmpty()) return name
        return humanizeSlug(fallback)
    }

    private fun humanizeSlug(value: String): String = value
        .split('-', '_')
        .filter { it.isNotEmpty() }
        .joinToString(" ") { part ->
            val lowercase = part.lowercase(Locale.ROOT)
            lowercase.substring(0, 1).uppercase(Locale.ROOT) + lowercase.substring(1)
        }

    private fun httpUrlOrNull(value: String?): String? {
        val raw = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val absolute = when {
            raw.startsWith("//") -> "https:$raw"
            raw.startsWith("/") -> "https://$domain$raw"
            else -> raw
        }
        return absolute.toHttpUrlOrNull()?.toString()
    }

    private fun extractUsername(value: String): String? {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            val url = trimmed.toHttpUrlOrNull() ?: return null
            val segments = url.pathSegments.filter { it.isNotEmpty() }
            val username = when {
                segments.size == 2 && (segments[0] == "u" || segments[0] == "profile") -> segments[1]
                segments.size == 1 && segments[0] != "u" && segments[0] != "profile" -> segments[0]
                else -> return null
            }
            return username.takeIf { it.isNotBlank() && '/' !in it }
        }
        val path = trimmed.substringBefore('?').substringBefore('#').trimEnd('/')
        val username = when {
            path == "/u" || path == "/profile" -> return null
            path.startsWith("/u/") -> path.removePrefix("/u/")
            path.startsWith("/profile/") -> path.removePrefix("/profile/")
            path.startsWith("/") -> path.trimStart('/')
            else -> path
        }
        if (username.isBlank() || '/' in username) return null
        return username
    }

    private companion object {
        const val PAGE_SIZE = 60
        const val SEARCH_PAGE_SIZE = 50
        const val MIN_SEARCH_LENGTH = 3
        const val SEARCH_CURSOR_CACHE_GROUPS = 128
        const val SEARCH_CURSOR_TTL_MS = 5 * 60 * 1000L
        const val MAX_SEARCH_REPLAY_PAGES = 20
        const val NO_NEXT_CURSOR = ""
        const val DEFAULT_ORDER = "trending"
        const val PUBLIC_SHOW = "PUBLIC_SHOW"
        const val GENDER_ALL = "all"
        const val GENDER_PREFIX = "gender"
        const val FILTER_PREFIX = "filter"
        const val TAG_PREFIX = "tag"

        val GENDER_LABELS: Map<String, String> = linkedMapOf(
            "female" to "Female",
            "male" to "Male",
            "transgender" to "Transgender",
            "couple" to "Couple",
        )

        val LANGUAGE_CODE_REGEX = Regex("[a-z]{2,3}")
        val NON_ALPHANUMERIC = Regex("[^a-z0-9]+")

        /** Java 的英文语言名与 CAM4 的语言筛选 slug 有少量历史译名差异。 */
        val LANGUAGE_SLUG_OVERRIDES: Map<String, String> = mapOf(
            "be" to "byelorussian",
            "bn" to "bengali",
            "dz" to "bhutani",
            "fy" to "frisian",
            "gd" to "scots-gaelic",
            "ik" to "inupiak",
            "kl" to "greenlandic",
            "km" to "cambodian",
            "ky" to "kirghiz",
            "lo" to "laothian",
            "mi" to "maori",
            "na" to "nauruan",
            "or" to "oriya",
            "rm" to "rhaeto-romance",
            "rn" to "kirundi",
            "sg" to "sangho",
            "si" to "sinhalese",
            "ss" to "siswati",
            "st" to "sesotho",
            "tn" to "setswana",
            "ug" to "uighur",
            "vo" to "volapuk",
        )

        const val BROADCASTS_QUERY = """
query (${'$'}input: BroadcastsInput) {
  broadcasts(input: ${'$'}input) {
    total
    items {
      ... on BroadcastItem {
        id
        username
        country
        sexualOrientation
        profileImageURL
        preview { sourceType src poster orientation }
        viewers
        verified
        broadcastType
        showType
        gender
        tags { name slug i18nKey i18nValue }
        hasNewBroadcasterBadge
        hasLiveTouchBadge
        hasBoostBadge
        hasDailyAwardBadge
        hasViewerCountBadge
        realCountry
      }
    }
    order { name i18nKey i18nValue value }
    filterCategories { id name i18nKey i18nValue }
    filters { id category i18nKey i18nValue name slug }
    tags { name slug i18nValue }
  }
}
"""

        const val FILTER_OPTIONS_QUERY = """
query FilterOptions(${'$'}input: BroadcastsInput) {
  broadcasts(input: ${'$'}input) {
    filterCategories { id name i18nKey i18nValue }
    filters { id category i18nKey i18nValue name slug }
    tags { name slug i18nValue }
  }
}
"""

        const val SEARCH_QUERY = """
query getLiveSearchResults(${'$'}term: String!, ${'$'}size: Int, ${'$'}cursor: String, ${'$'}genderPreference: GenderPreference) {
  search {
    id
    live(term: ${'$'}term, size: ${'$'}size, cursor: ${'$'}cursor, genderPreference: ${'$'}genderPreference) {
      id
      nextCursor
      items {
        userId
        username
        gender
        country
        orientation
        type
        showType
        profileImageURL
        preview { sourceType src poster orientation }
        hasNewBroadcasterBadge
        hasLiveTouchBadge
        highlights { start length }
        tags { name slug i18nKey i18nValue }
      }
    }
  }
}
"""
    }
}

/**
 * 搜索游标的有界 LRU 缓存。
 *
 * 每组（同一关键字 + 性别偏好）保存各页的下一页游标；超过容量时淘汰最久未使用的组，
 * 超过 TTL 的游标在下一次访问或写入时清除。
 */
internal class Cam4SearchCursorCache(
    private val maxGroups: Int,
    private val ttlMillis: Long,
    private val now: () -> Long = System::currentTimeMillis,
) {

    private data class CursorEntry(
        val cursor: String,
        val expiresAt: Long,
    )

    private val groups = object : LinkedHashMap<String, LinkedHashMap<Int, CursorEntry>>(16, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, LinkedHashMap<Int, CursorEntry>>,
        ): Boolean = size > maxGroups
    }

    @Synchronized
    fun get(key: String, page: Int): String? {
        val timestamp = now()
        pruneExpired(timestamp)
        val pages = groups[key] ?: return null
        val entry = pages[page] ?: return null
        if (entry.expiresAt <= timestamp) {
            pages.remove(page)
            if (pages.isEmpty()) groups.remove(key)
            return null
        }
        return entry.cursor
    }

    @Synchronized
    fun put(key: String, page: Int, cursor: String) {
        val timestamp = now()
        pruneExpired(timestamp)
        val pages = groups.getOrPut(key) { LinkedHashMap() }
        pages[page] = CursorEntry(cursor, timestamp + ttlMillis)
    }

    @Synchronized
    fun remove(key: String, page: Int) {
        val pages = groups[key] ?: return
        pages.remove(page)
        if (pages.isEmpty()) groups.remove(key)
    }

    @Synchronized
    fun clear(key: String) {
        groups.remove(key)
    }

    private fun pruneExpired(timestamp: Long) {
        val iterator = groups.entries.iterator()
        while (iterator.hasNext()) {
            val pages = iterator.next().value
            val pageIterator = pages.entries.iterator()
            while (pageIterator.hasNext()) {
                if (pageIterator.next().value.expiresAt <= timestamp) {
                    pageIterator.remove()
                }
            }
            if (pages.isEmpty()) iterator.remove()
        }
    }
}
