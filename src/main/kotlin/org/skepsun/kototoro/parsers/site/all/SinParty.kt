package org.skepsun.kototoro.parsers.site.all

import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentSourceParser
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.core.PagedContentParser
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.*
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid
import org.skepsun.kototoro.parsers.util.json.getBooleanOrDefault
import org.skepsun.kototoro.parsers.util.json.getIntOrDefault
import org.skepsun.kototoro.parsers.util.json.getStringOrNull
import org.skepsun.kototoro.parsers.util.parseJson
import org.skepsun.kototoro.parsers.util.urlEncoded
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.EnumSet
import java.util.Locale

/**
 * SinParty 成人直播解析器。
 *
 * 站点: https://www.sinparty.com/
 * API: https://api.sinparty.com/
 * 最后验证: 2026-12-17
 *
 * 协议要点：
 * - 列表与搜索都走原生 `/v2/web/live-cams/web-rtc/sin`，`sq` 是服务端搜索，可与
 *   `category[]`/`tag[]`/`gender[]` 等筛选组合；无结果时服务端返回 `total=0`、`items=[]`；
 * - 排查 `or`/`od` 及 `sort`/`order_by` 等排序参数均被服务端忽略，结果固定按热门顺序返回，
 *   因此只暴露默认的 [SortOrder.POPULARITY]；
 * - 列表混有 private/offline 房间，这里只保留 `type=public` 且 `live_status=true` 的条目；
 * - 播放地址由公开房间接口给出，只接受 `type=public` 且正在直播的房间；私有/付费/离线房间
 *   直接拒绝，不绕过权限。
 * - 公开列表、搜索、筛选、房间详情和公开直播流均无需登录；账号体系只涉及收藏、私有/付费房间等
 *   受限能力。按不绕过权限的要求，不实现 [org.skepsun.kototoro.parsers.ContentParserAuthProvider]。
 */
@ContentSourceParser("SINPARTY", "SinParty", "", type = ContentType.HENTAI_VIDEO)
internal class SinParty(context: ContentLoaderContext) : PagedContentParser(
    context = context,
    source = ContentParserSource.SINPARTY,
    pageSize = PAGE_SIZE,
) {

    override val configKeyDomain = ConfigKey.Domain("www.sinparty.com", "sinparty.com")

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

    private val apiDomainKey = ConfigKey.Text(
        key = "api_domain",
        title = "API 域名（默认 $DEFAULT_API_DOMAIN）",
        defaultValue = DEFAULT_API_DOMAIN,
    )

    private val apiDomain: String
        get() = config[apiDomainKey]
            .trim()
            .removePrefix("https://")
            .removePrefix("http://")
            .trimEnd('/')
            .ifEmpty { DEFAULT_API_DOMAIN }

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
        keys.add(apiDomainKey)
    }

    override fun getRequestHeaders(): Headers = super.getRequestHeaders().newBuilder()
        .add("Accept", "application/json, text/plain, */*")
        .add("Accept-Language", "en")
        .add("Referer", "https://$domain/")
        .build()

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(SortOrder.POPULARITY)

    override val defaultSortOrder: SortOrder
        get() = SortOrder.POPULARITY

    override val filterCapabilities: ContentListFilterCapabilities
        get() = ContentListFilterCapabilities(
            isMultipleTagsSupported = true,
            isTagsExclusionSupported = false,
            isSearchSupported = true,
            isSearchWithFiltersSupported = true,
            isYearSupported = false,
            isYearRangeSupported = false,
            isOriginalLocaleSupported = false,
            isAuthorSearchSupported = false,
        )

    @Volatile
    private var cachedFilterOptions: ContentListFilterOptions? = null

    override suspend fun getFilterOptions(): ContentListFilterOptions {
        cachedFilterOptions?.let { return it }
        val url = filterOptionsUrl()
        val json = fetchJson(url)
        val data = json.optJSONObject("data")
            ?: throw ParseException("SinParty: filter options response missing data", url)
        val filters = data.optJSONObject("filters")
            ?: throw ParseException("SinParty: filter options response missing filters", url)
        val options = buildFilterOptions(filters)
        cachedFilterOptions = options
        return options
    }

    internal fun filterOptionsUrl(): String =
        "https://$apiDomain$FILTERS_PATH?so=$DEFAULT_ORIENTATION"

    internal fun buildListUrl(page: Int, order: SortOrder, filter: ContentListFilter): String {
        require(order == SortOrder.POPULARITY) { "SinParty: unsupported sort order $order" }
        require(page >= 1) { "SinParty: page must be >= 1" }
        val parts = ArrayList<String>()
        parts += "so=${orientationFor(filter).urlEncoded()}"
        parts += "per_page=$pageSize"
        parts += "page=$page"
        filter.query?.trim()?.takeIf { it.isNotEmpty() }?.let { query ->
            parts += "sq=${query.urlEncoded()}"
        }
        for ((param, values) in collectTagParams(filter)) {
            for (value in values) {
                parts += "$param=${value.urlEncoded()}"
            }
        }
        return "https://$apiDomain$LIST_PATH?${parts.joinToString("&")}"
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        if (page < 1) return emptyList()
        val requestUrl = buildListUrl(page, order, filter)
        val json = fetchJson(requestUrl)
        val data = json.optJSONObject("data")
            ?: throw ParseException("SinParty: list response missing data", requestUrl)
        val total = data.getIntOrDefault("total", -1)
        if (total < 0) {
            throw ParseException("SinParty: list response missing total", requestUrl)
        }
        val items = data.optJSONArray("items")
            ?: throw ParseException("SinParty: list response missing items", requestUrl)
        val totalPages = if (total == 0) 0 else (total + pageSize - 1) / pageSize
        // 超界页服务端会保留 total 但返回空 items，这里不能重复请求/返回末页
        if (total == 0 || page > totalPages) return emptyList()
        val result = ArrayList<Content>(items.length())
        for (index in 0 until items.length()) {
            val item = items.optJSONObject(index) ?: continue
            val content = item.toContent() ?: continue
            result += content
        }
        return result
    }

    override suspend fun getDetails(manga: Content): Content {
        val userHash = extractUserHash(manga.url)
            ?: throw ParseException("SinParty: missing creator_user_hash in content url", manga.publicUrl)
        val requestUrl = roomApiUrl(userHash)
        val json = fetchJson(requestUrl)
        val data = json.optJSONObject("data")
            ?: throw ParseException("SinParty: room response missing data", requestUrl)
        val type = data.getStringOrNull("type")?.trim().orEmpty()
        val isLive = data.getBooleanOrDefault("isLive", false)
        val isPublic = type.equals("public", ignoreCase = true)
        val isPrivate = type.isNotEmpty() && !isPublic
        val isPlayable = isLive && isPublic
        val cover = httpUrlOrNull(data.getStringOrNull("thumbnail_url"))
            ?: httpUrlOrNull(data.getStringOrNull("snapshot"))
        val description = data.getStringOrNull("details")?.trim()?.takeIf { it.isNotEmpty() }
        val slug = manga.url.substringAfter('/').substringBefore('?').trim()
        val title = manga.title.trim().takeIf { it.isNotEmpty() } ?: slug.ifEmpty { manga.publicUrl }
        return manga.copy(
            title = title,
            description = description ?: manga.description,
            coverUrl = cover ?: manga.coverUrl,
            largeCoverUrl = cover ?: manga.largeCoverUrl ?: manga.coverUrl,
            contentRating = ContentRating.ADULT,
            chapters = listOf(
                ContentChapter(
                    id = generateUid("$userHash/live"),
                    title = when {
                        isPrivate -> "Private"
                        isPlayable -> "Live"
                        else -> "Offline"
                    },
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
        val userHash = extractUserHash(chapter.url)
            ?: throw ParseException("SinParty: missing creator_user_hash in chapter url", chapter.url)
        val requestUrl = roomApiUrl(userHash)
        val json = fetchJson(requestUrl)
        val data = json.optJSONObject("data")
            ?: throw ParseException("SinParty: room response missing data", requestUrl)
        val type = data.getStringOrNull("type")?.trim().orEmpty()
        if (type.isNotEmpty() && !type.equals("public", ignoreCase = true)) {
            throw ParseException("SinParty: room is not public (type=$type)", requestUrl)
        }
        if (!data.getBooleanOrDefault("isLive", false)) {
            throw ParseException("SinParty: room is offline", requestUrl)
        }
        if (type.isEmpty()) {
            throw ParseException("SinParty: room response missing type", requestUrl)
        }
        val playbackUrl = httpUrlOrNull(data.getStringOrNull("playback_url"))
            ?: throw ParseException("SinParty: room playback_url is missing or invalid", requestUrl)
        return listOf(
            ContentPage(
                id = generateUid(playbackUrl),
                url = playbackUrl,
                preview = null,
                headers = mapOf(
                    "User-Agent" to config[userAgentKey],
                    "Referer" to "https://$domain/",
                ),
                source = source,
            ),
        )
    }

    private suspend fun fetchJson(url: String): JSONObject {
        val response = webClient.httpGet(url, getRequestHeaders())
        val json = try {
            response.parseJson()
        } catch (e: JSONException) {
            throw ParseException(
                shortMessage = "SinParty: request failed: ${e.message ?: e.javaClass.simpleName}",
                url = url,
                cause = e,
            )
        }
        val status = json.getStringOrNull("status").orEmpty()
        if (!status.equals("Success", ignoreCase = true)) {
            val message = json.getStringOrNull("message").orEmpty()
            val detail = message.ifBlank { status.ifBlank { "unknown" } }
            throw ParseException("SinParty: API error: $detail", url)
        }
        return json
    }

    private fun orientationFor(filter: ContentListFilter): String {
        val selected = ArrayList<String>()
        for (tag in filter.tags) {
            if (!tag.key.startsWith("$ORIENTATION_PREFIX:")) continue
            val value = tag.key.substringAfter(':').trim()
            if (value !in ORIENTATION_VALUES) {
                throw ParseException("SinParty: unsupported orientation tag ${tag.key}", publicSiteUrl())
            }
            selected += value
        }
        return selected.minOrNull() ?: DEFAULT_ORIENTATION
    }

    private fun collectTagParams(filter: ContentListFilter): Map<String, Set<String>> {
        val params = sortedMapOf<String, MutableSet<String>>()
        fun add(param: String, value: String) {
            val trimmed = value.trim()
            if (trimmed.isNotEmpty()) {
                params.getOrPut(param) { sortedSetOf() }.add(trimmed)
            }
        }
        for (tag in filter.tags) {
            val key = tag.key.trim()
            val separator = key.indexOf(':')
            if (separator <= 0 || separator == key.lastIndex) {
                throw ParseException("SinParty: unsupported tag key $key", publicSiteUrl())
            }
            val prefix = key.substring(0, separator)
            if (prefix == ORIENTATION_PREFIX) continue // 已在 so 参数中处理
            val param = TAG_PARAM_NAMES[prefix]
                ?: throw ParseException("SinParty: unsupported tag key $key", publicSiteUrl())
            add(param, key.substring(separator + 1))
        }
        filter.locale?.language?.trim()?.takeIf { it.isNotEmpty() }?.let { add("language[]", it) }
        return params
    }

    private fun JSONObject.toContent(): Content? {
        if (!getStringOrNull("type")?.trim().orEmpty().equals("public", ignoreCase = true)) return null
        if (!getBooleanOrDefault("live_status", false)) return null
        // 构造房间至少需要 slug（公开页）和 creator_user_hash（房间接口），畸形项直接跳过
        val slug = getStringOrNull("slug")?.trim()?.trim('/')?.takeIf { it.isNotEmpty() }
            ?: return null
        val userHash = getStringOrNull("creator_user_hash")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val title = getStringOrNull("title")?.trim()?.takeIf { it.isNotEmpty() } ?: slug
        val cover = posterUrl(getStringOrNull("poster_set_template"))
            ?: httpUrlOrNull(getStringOrNull("thumbnail_url"))
        val tags = linkedSetOf<ContentTag>()
        optJSONArray("categories")?.let { categories ->
            for (index in 0 until categories.length()) {
                val category = categories.optString(index).trim()
                if (category.isNotEmpty()) {
                    tags += ContentTag(
                        title = filterLabel(CATEGORY_PREFIX, category),
                        key = "$CATEGORY_PREFIX:$category",
                        source = source,
                    )
                }
            }
        }
        return Content(
            id = generateUid(userHash),
            title = title,
            altTitles = emptySet(),
            url = "/$slug?user_hash=$userHash",
            publicUrl = "https://$domain/$slug",
            rating = RATING_UNKNOWN,
            contentRating = ContentRating.ADULT,
            coverUrl = cover,
            tags = tags,
            state = null,
            authors = emptySet(),
            largeCoverUrl = cover,
            description = getStringOrNull("topic")?.trim()?.takeIf { it.isNotEmpty() },
            source = source,
        )
    }

    private fun buildFilterOptions(filters: JSONObject): ContentListFilterOptions {
        val groups = ArrayList<ContentTagGroup>()
        groups += orientationGroup()
        groups += genderGroup()
        addFilterGroup(groups, "Categories", CATEGORY_PREFIX, filterValues(filters, CATEGORY_PREFIX))
        addFilterGroup(groups, "Tags", TAG_PREFIX, filterValues(filters, TAG_PREFIX))
        addFilterGroup(groups, "Age", "age", filterValues(filters, "age"))
        addFilterGroup(groups, "Build", "build", filterValues(filters, "build"))
        addFilterGroup(groups, "Body Hair", "bodyhair", filterValues(filters, "bodyhair"))
        addFilterGroup(groups, "Body Mods", "bodymods", filterValues(filters, "bodymods"))
        addFilterGroup(groups, "Cup Size", "cupsize", filterValues(filters, "cupsize"))
        addFilterGroup(groups, "Cock Size", "cocksize", filterValues(filters, "cocksize"))
        addFilterGroup(groups, "Ethnicity", "ethnicity", filterValues(filters, "ethnicity"))
        addFilterGroup(groups, "Eye Color", "eyecolor", filterValues(filters, "eyecolor"))
        addFilterGroup(groups, "Features", "feature", filterValues(filters, "feature"))
        addFilterGroup(groups, "Fetishes", "fetishes", filterValues(filters, "fetishes"))
        addFilterGroup(groups, "Hair Color", "haircolor", filterValues(filters, "haircolor"))
        addFilterGroup(groups, "Live State", "livestate", filterValues(filters, "livestate"))
        addFilterGroup(groups, "Pubic Hair", "pubichair", filterValues(filters, "pubichair"))
        addFilterGroup(groups, "Sexual Preference", "sexpref", filterValues(filters, "sexpref"))
        addFilterGroup(groups, "Theme", "theme", filterValues(filters, "theme"))
        addFilterGroup(groups, "Zodiac", "zodiac", filterValues(filters, "zodiac"))
        addFilterGroup(groups, "Region", "region", filterValues(filters, "region"))
        addFilterGroup(groups, "Circumcised", "circumcised", filterValues(filters, "circumcised"))
        // 站点 filters.language 是可用语言代码，同时作为 locale 筛选与 API 语言参数
        val locales = filterValues(filters, "language").mapNotNullTo(linkedSetOf()) { code ->
            Locale.forLanguageTag(code).takeIf { it.language.isNotEmpty() }
        }
        val allTags = groups.flatMapTo(linkedSetOf()) { it.tags }
        return ContentListFilterOptions(
            availableTags = allTags,
            tagGroups = groups,
            availableStates = emptySet(),
            availableContentRating = EnumSet.of(ContentRating.ADULT),
            availableContentTypes = EnumSet.of(ContentType.HENTAI_VIDEO),
            availableDemographics = emptySet(),
            availableLocales = locales,
        )
    }

    private fun orientationGroup(): ContentTagGroup = ContentTagGroup(
        title = "Orientation",
        tags = linkedSetOf(
            ContentTag("Straight", "$ORIENTATION_PREFIX:has_straight", source),
            ContentTag("Gay", "$ORIENTATION_PREFIX:has_gay", source),
            ContentTag("Trans", "$ORIENTATION_PREFIX:has_transgender", source),
        ),
        isExclusive = true,
    )

    private fun genderGroup(): ContentTagGroup = ContentTagGroup(
        title = "Gender",
        tags = linkedSetOf(
            ContentTag("Female", "gender:f", source),
            ContentTag("Male", "gender:m", source),
            ContentTag("Trans Woman", "gender:tm2f", source),
            ContentTag("Trans Man", "gender:tf2m", source),
        ),
    )

    private fun addFilterGroup(
        destination: MutableList<ContentTagGroup>,
        title: String,
        prefix: String,
        values: List<String>,
    ) {
        if (values.isEmpty()) return
        val tags = values.mapTo(linkedSetOf()) { value ->
            ContentTag(
                title = filterLabel(prefix, value),
                key = "$prefix:$value",
                source = source,
            )
        }
        if (tags.isNotEmpty()) {
            destination += ContentTagGroup(title, tags)
        }
    }

    /**
     * filters 接口的筛选值既可能是数组，也按 girls/guys/trans 分组；分组值合并去重后暴露。
     * 接口只返回 slug，没有显示名，这里对 slug 做可读化处理，少数无分隔符的值单独映射。
     */
    private fun filterValues(filters: JSONObject, key: String): List<String> {
        val node = filters.opt(key) ?: return emptyList()
        val arrays = ArrayList<JSONArray>()
        when (node) {
            is JSONArray -> arrays += node
            is JSONObject -> {
                val segments = linkedSetOf("girls", "guys", "trans")
                val keys = node.keys()
                while (keys.hasNext()) {
                    segments += keys.next()
                }
                for (segment in segments) {
                    node.optJSONArray(segment)?.let { arrays += it }
                }
            }
            else -> return emptyList()
        }
        val values = linkedSetOf<String>()
        for (array in arrays) {
            for (index in 0 until array.length()) {
                val value = array.optString(index).trim()
                if (value.isNotEmpty()) {
                    values += value
                }
            }
        }
        return values.toList()
    }

    private fun filterLabel(prefix: String, value: String): String = when {
        prefix == "age" -> value.replace('-', '–')
        prefix == "cupsize" -> CUP_SIZE_LABELS[value] ?: humanize(value)
        prefix == "language" -> LANGUAGE_LABELS[value] ?: value.uppercase(Locale.ROOT)
        else -> FILTER_VALUE_LABELS[value] ?: humanize(value)
    }

    private fun humanize(value: String): String {
        val words = value.split('-', '_', '/').filter { it.isNotEmpty() }
        if (words.isEmpty()) return value
        return words.joinToString(" ") { word ->
            val lower = word.lowercase(Locale.ROOT)
            if (lower in ACRONYMS) {
                lower.uppercase(Locale.ROOT)
            } else {
                lower.replaceFirstChar(Char::titlecase)
            }
        }
    }

    private fun extractUserHash(contentUrl: String): String? {
        val query = contentUrl.substringAfter('?', missingDelimiterValue = "")
        if (query.isEmpty()) return null
        for (pair in query.split('&')) {
            val name = pair.substringBefore('=', missingDelimiterValue = "")
            if (name != "user_hash") continue
            val raw = pair.substringAfter('=', missingDelimiterValue = "")
            if (raw.isEmpty()) return null
            val decoded = runCatching { URLDecoder.decode(raw, Charsets.UTF_8.name()) }.getOrNull() ?: return null
            return decoded.trim().takeIf { it.isNotEmpty() }
        }
        return null
    }

    private fun roomApiUrl(userHash: String): String {
        val encodedHash = URLEncoder.encode(userHash, Charsets.UTF_8.name()).replace("+", "%20")
        return "https://$apiDomain$ROOM_PATH/$encodedHash"
    }

    private fun posterUrl(template: String?): String? {
        val value = template?.trim().orEmpty()
        if (value.isEmpty()) return null
        return httpUrlOrNull(value.replace("{size}", POSTER_SIZE))
    }

    private fun httpUrlOrNull(value: String?): String? = value
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?.toHttpUrlOrNull()
        ?.toString()

    private fun publicSiteUrl(): String = "https://$domain/"

    private companion object {
        const val PAGE_SIZE = 60
        const val DEFAULT_API_DOMAIN = "api.sinparty.com"
        const val LIST_PATH = "/v2/web/live-cams/web-rtc/sin"
        const val ROOM_PATH = "/v2/web/live-cams/web-rtc"
        const val FILTERS_PATH = "/v2/web/live-cams/list/filters"
        const val DEFAULT_ORIENTATION = "has_straight"
        const val ORIENTATION_PREFIX = "orientation"
        const val CATEGORY_PREFIX = "category"
        const val TAG_PREFIX = "tag"
        const val POSTER_SIZE = "360"

        val ORIENTATION_VALUES = setOf("has_straight", "has_gay", "has_transgender")

        val TAG_PARAM_NAMES = mapOf(
            "age" to "age[]",
            "bodyhair" to "bodyhair[]",
            "bodymods" to "bodymods[]",
            "build" to "build[]",
            "circumcised" to "circumcised[]",
            "cocksize" to "cocksize[]",
            "cupsize" to "cupsize[]",
            "ethnicity" to "ethnicity[]",
            "eyecolor" to "eyecolor[]",
            "feature" to "feature[]",
            "fetishes" to "fetishes[]",
            "gender" to "gender[]",
            "haircolor" to "haircolor[]",
            "language" to "language[]",
            "livestate" to "livestate[]",
            "pubichair" to "pubichair[]",
            "sexpref" to "sexpref[]",
            "theme" to "theme[]",
            "zodiac" to "zodiac[]",
            "region" to "region[]",
            "category" to "category[]",
            "tag" to "tag[]",
        )

        val ACRONYMS = setOf("bbc", "bdsm", "bbw", "milf", "pov", "xxx", "lgbt", "gfe", "pse")

        val CUP_SIZE_LABELS = mapOf(
            "a" to "A Cup",
            "b" to "B Cup",
            "c" to "C Cup",
            "dd/e" to "DD/E Cup",
            "ddd/f" to "DDD/F Cup",
            "g" to "G Cup",
            "h" to "H Cup",
            "i" to "I Cup",
            "j" to "J Cup",
            "k_cup_plus" to "K Cup+",
        )

        val FILTER_VALUE_LABELS = mapOf(
            "moderatehair" to "Moderate Hair",
            "shavedtrimmed" to "Shaved / Trimmed",
            "bbw" to "BBW",
            "bigboy" to "Big Boy",
            "pocket_size" to "Pocket Size",
            "partychat" to "Party Chat",
            "private_shows" to "Private Shows",
            "spy_mode" to "Spy Mode",
            "voip" to "VoIP",
            "privatechat" to "Private Chat",
            "pregoldshow" to "Pre-Gold Show",
            "non-nude" to "Non-Nude",
        )

        val LANGUAGE_LABELS = mapOf(
            "en" to "English",
            "de" to "German",
            "es" to "Spanish",
            "fr" to "French",
            "it" to "Italian",
            "sv" to "Swedish",
            "pt" to "Portuguese",
            "nl" to "Dutch",
            "zh" to "Chinese",
            "ru" to "Russian",
        )
    }
}
