package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.jsoup.Jsoup
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentSourceParser
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.core.PagedContentParser
import org.skepsun.kototoro.parsers.exception.NotFoundException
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
import org.skepsun.kototoro.parsers.util.parseRaw
import org.skepsun.kototoro.parsers.util.toAbsoluteUrl
import java.util.EnumSet

/**
 * Pornhub Shorties（竖屏短推荐流）解析器。
 *
 * 站点协议（最后验证: 2026-12-17，代理环境）:
 * - 首页 `GET https://<domain>/shorties`（Gay 入口 `/gay/shorties`）的 HTML 内嵌
 *   `JSON_SHORTIES = insertAfterNthPosition([...])`，每批 5 条；同页 `#shorties[data-token]`
 *   给出会话 token，`ddSeed` / `ddOffset` 给出游标初始值。
 * - 翻页 `GET https://<domain>/shorties/get?seed=&offset=&token=&orientation=`（POST 为 404），
 *   必须携带与首页相同的 session cookie，并附带 `X-Request-Token`、`Referer` 与
 *   `X-Requested-With` 请求头。响应里的 `seed` / `offset` 是下一批游标，`isEmpty=true`
 *   或 `videos` 为空表示流结束；游标与 session 绑定，因此分页状态由 [feedMutex] 保护。
 * - 详情 `GET https://<domain>/shorties/{vkey}` 同样内嵌 `JSON_SHORTIES`，目标 vkey 的
 *   `mediaDefinitions` 含多档 HLS 地址（`validfrom/validto/hash` 短期签名）。[getPages]
 *   每次重新抓详情页提取最新签名地址，不在解析器内直接拉取 m3u8。
 * - 站点没有服务端搜索（`/shorties/search` 404，`?q=` 会被忽略并返回随机推荐），因此
 *   声明搜索不支持，收到 query 直接返回空列表且不发请求。
 * - 排序仅有默认推荐流，无独立排序控件；最接近的枚举是 [SortOrder.RELEVANCE]。
 * - 站点只提供 Straight / Gay 两个 orientation 入口，以单值互斥 tag group 暴露。
 *
 * 登录说明：Shorties 公开流匿名可看，账号只影响收藏/历史等站点功能，本解析器不实现登录，
 * 也不绕过年龄、付费或验证码限制。
 *
 * 域名：`www.pornhub.com` 会按地区跳转到 `cn.pornhub.com` 等镜像，共用内容库；所有请求
 * 都只使用 [domain]。内容 ID 只由 vkey 生成，与域名和会话 token 无关。
 */
@ContentSourceParser("PORNHUB_SHORTIES", "Pornhub Shorties", type = ContentType.HENTAI_VIDEO)
internal class PornhubShorties(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.PORNHUB_SHORTIES, pageSize = PAGE_SIZE) {

    override val configKeyDomain = ConfigKey.Domain("www.pornhub.com", "cn.pornhub.com")

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    /**
     * 站点只提供一条默认推荐流，没有可切换的排序参数；与任何时间/评分枚举都不等价，
     * 最接近的是 [SortOrder.RELEVANCE]。
     */
    override val defaultSortOrder: SortOrder = SortOrder.RELEVANCE

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(SortOrder.RELEVANCE)

    override val filterCapabilities: ContentListFilterCapabilities
        get() = ContentListFilterCapabilities(
            isMultipleTagsSupported = false,
            isTagsExclusionSupported = false,
            isSearchSupported = false,
            isSearchWithFiltersSupported = false,
            isYearSupported = false,
            isYearRangeSupported = false,
            isOriginalLocaleSupported = false,
            isAuthorSearchSupported = false,
        )

    override fun getRequestHeaders(): Headers = Headers.Builder()
        .add(
            "User-Agent",
            config[userAgentKey],
        )
        .add("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8")
        .add("Accept-Language", "en-US,en;q=0.9")
        .build()

    private val orientationTags: Set<ContentTag> = linkedSetOf(
        ContentTag("Straight", ORIENTATION_STRAIGHT, source),
        ContentTag("Gay", ORIENTATION_GAY, source),
    )

    private val feedMutex = Mutex()

    @Volatile
    private var feedState: FeedState? = null

    // region list

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        if (page < 1 || page > MAX_PAGE) {
            return emptyList()
        }
        val orientation = resolveOrientation(filter)
        if (!filter.query.isNullOrEmpty()) {
            // 站点没有服务端搜索，不能把首页随机推荐当作搜索结果返回。
            return emptyList()
        }
        return feedMutex.withLock {
            loadFeedPage(page, orientation)
        }
    }

    private suspend fun loadFeedPage(page: Int, orientation: String): List<Content> {
        var state = feedState
        if (page == 1) {
            // 首页强制重新抓取，以刷新可能过期的 token / seed / offset 并重置游标。
            val landing = fetchLanding(orientation)
            feedState = FeedState(
                orientation = orientation,
                token = landing.token,
                seed = landing.seed,
                offset = landing.offset,
                page = 1,
                exhausted = landing.items.isEmpty(),
            )
            return landing.items
        }
        if (state != null && state.orientation == orientation && state.exhausted && page > state.page) {
            return emptyList()
        }
        if (state == null || state.orientation != orientation || state.page >= page) {
            // 冷实例、切换 orientation 或回退/重试页码时，从首页建立新会话后顺序推进。
            val landing = fetchLanding(orientation)
            state = FeedState(
                orientation = orientation,
                token = landing.token,
                seed = landing.seed,
                offset = landing.offset,
                page = 1,
                exhausted = landing.items.isEmpty(),
            )
            feedState = state
        }
        val active = state ?: return emptyList()
        var items: List<Content> = emptyList()
        while (active.page < page && !active.exhausted) {
            val requestUrl = buildFeedUrl(active)
            items = fetchNextBatch(requestUrl, active)
            active.page += 1
            if (items.isEmpty()) {
                active.exhausted = true
            }
        }
        return if (active.page == page) items else emptyList()
    }

    private suspend fun fetchLanding(orientation: String): Landing {
        val url = "https://$domain${landingPath(orientation)}"
        val html = webClient.httpGet(url, getRequestHeaders()).parseRaw()
        val doc = Jsoup.parse(html, url)
        val token = sequenceOf(
            "#shorties[data-token]",
            ".slider-container[data-token]",
            "#profilePanel[data-token]",
        ).mapNotNull { selector ->
            doc.selectFirst(selector)?.attr("data-token")?.trim()?.takeIf { it.isNotEmpty() }
        }.firstOrNull()
            ?: throw ParseException("Pornhub Shorties: feed token not found", url)
        val seed = SEED_REGEX.find(html)?.groupValues?.get(1)?.toLongOrNull()
            ?: throw ParseException("Pornhub Shorties: ddSeed not found", url)
        val offset = OFFSET_REGEX.find(html)?.groupValues?.get(1)?.toLongOrNull()
            ?: throw ParseException("Pornhub Shorties: ddOffset not found", url)
        if (seed < 0 || offset < 0) {
            throw ParseException("Pornhub Shorties: invalid feed cursor (seed=$seed, offset=$offset)", url)
        }
        val items = parseItems(extractShortiesArray(html, url))
        return Landing(
            items = items,
            token = token,
            seed = seed,
            offset = offset,
        )
    }

    private fun buildFeedUrl(state: FeedState): String = "https://$domain/shorties/get".toHttpUrl()
        .newBuilder()
        .addQueryParameter("seed", state.seed.toString())
        .addQueryParameter("offset", state.offset.toString())
        .addQueryParameter("token", state.token)
        .addQueryParameter("orientation", state.orientation)
        .build()
        .toString()

    private suspend fun fetchNextBatch(url: String, state: FeedState): List<Content> {
        val headers = getRequestHeaders().newBuilder()
            .add("Accept", "application/json, text/javascript, */*; q=0.01")
            .add("X-Request-Token", state.token)
            .add("X-Requested-With", "XMLHttpRequest")
            .add("Referer", "https://$domain${landingPath(state.orientation)}")
            .build()
        val body = webClient.httpGet(url, headers).parseRaw()
        val json = try {
            JSONObject(body)
        } catch (e: JSONException) {
            throw ParseException("Pornhub Shorties: invalid feed response JSON", url, e)
        }
        val videos = json.optJSONArray("videos")
            ?: throw ParseException("Pornhub Shorties: feed response missing videos", url)
        val seed = json.optLong("seed", state.seed)
        val offset = json.optLong("offset", state.offset)
        if (seed < 0 || offset < 0) {
            throw ParseException("Pornhub Shorties: invalid feed cursor in response", url)
        }
        state.seed = seed
        state.offset = offset
        val isEmpty = json.optBoolean("isEmpty", false)
        val items = if (isEmpty) emptyList() else parseItems(videos)
        state.exhausted = isEmpty || items.isEmpty()
        return items
    }

    private fun parseItems(array: JSONArray): List<Content> {
        val result = ArrayList<Content>(array.length())
        val seen = HashSet<String>(array.length())
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val vkey = item.optString("vkey").trim()
            if (!VKEY_REGEX.matches(vkey) || !seen.add(vkey)) {
                continue
            }
            val content = parseItem(item, vkey) ?: continue
            result += content
        }
        return result
    }

    private fun parseItem(item: JSONObject, vkey: String): Content? {
        val title = item.optString("videoTitle").trim()
        if (title.isEmpty()) {
            return null
        }
        val cover = extractCover(item) ?: return null
        val author = item.optString("name").trim().takeIf { it.isNotEmpty() }
        val description = item.optString("metaDescription").trim().takeIf { it.isNotEmpty() }
        val relativeUrl = detailPath(vkey)
        return Content(
            id = generateUid(vkey),
            title = title,
            altTitles = emptySet(),
            url = relativeUrl,
            publicUrl = relativeUrl.toAbsoluteUrl(domain),
            rating = RATING_UNKNOWN,
            contentRating = ContentRating.ADULT,
            coverUrl = cover,
            largeCoverUrl = cover,
            tags = emptySet(),
            state = null,
            authors = setOfNotNull(author),
            description = description,
            chapters = null,
            source = source,
        )
    }

    private fun extractCover(item: JSONObject): String? = sequenceOf(
        item.optString("largePreviewUrl"),
        item.optString("imageUrl"),
    ).map { it.trim() }
        .map { if (it.startsWith("//")) "https:$it" else it }
        .firstOrNull { it.startsWith("https://") && !it.contains("blank.gif") }

    private fun resolveOrientation(filter: ContentListFilter): String {
        if (filter.tagsExclude.isNotEmpty()) {
            throw ParseException("Pornhub Shorties: excluded tags are not supported", siteUrl())
        }
        if (filter.tags.size > 1) {
            throw ParseException("Pornhub Shorties: only one orientation tag is supported", siteUrl())
        }
        val tag = filter.tags.singleOrNull() ?: return ORIENTATION_STRAIGHT
        return when (tag.key) {
            ORIENTATION_STRAIGHT, ORIENTATION_GAY -> tag.key
            else -> throw ParseException("Pornhub Shorties: unsupported tag key '${tag.key}'", siteUrl())
        }
    }

    // endregion

    // region details & pages

    override suspend fun getDetails(manga: Content): Content {
        val vkey = extractVkey(manga.url)
        val relativeUrl = detailPath(vkey)
        val detailUrl = relativeUrl.toAbsoluteUrl(domain)
        val html = webClient.httpGet(detailUrl, getRequestHeaders()).parseRaw()
        val item = findShortiesItem(html, detailUrl, vkey)
            ?: throw NotFoundException("Pornhub Shorties: shortie '$vkey' not found", detailUrl)
        val parsed = parseItem(item, vkey)
            ?: throw ParseException("Pornhub Shorties: shortie '$vkey' missing title or cover", detailUrl)
        val chapter = ContentChapter(
            id = generateUid("$vkey|shortie"),
            title = "Watch",
            number = 1f,
            volume = 0,
            url = relativeUrl,
            scanlator = null,
            uploadDate = 0L,
            branch = null,
            source = source,
        )
        return manga.copy(
            title = parsed.title,
            url = relativeUrl,
            publicUrl = detailUrl,
            coverUrl = parsed.coverUrl ?: manga.coverUrl,
            largeCoverUrl = parsed.largeCoverUrl ?: manga.largeCoverUrl,
            contentRating = ContentRating.ADULT,
            authors = if (parsed.authors.isNotEmpty()) parsed.authors else manga.authors,
            description = parsed.description ?: manga.description,
            chapters = listOf(chapter),
        )
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val vkey = extractVkey(chapter.url)
        val detailUrl = detailPath(vkey).toAbsoluteUrl(domain)
        val html = webClient.httpGet(detailUrl, getRequestHeaders()).parseRaw()
        val item = findShortiesItem(html, detailUrl, vkey)
            ?: throw NotFoundException("Pornhub Shorties: shortie '$vkey' not found", detailUrl)
        val media = item.optJSONArray("mediaDefinitions")
            ?: throw ParseException("Pornhub Shorties: mediaDefinitions not found for '$vkey'", detailUrl)
        val streams = LinkedHashMap<Int, String>()
        for (i in 0 until media.length()) {
            val definition = media.optJSONObject(i) ?: continue
            if (!definition.optString("format").equals("hls", ignoreCase = true)) {
                continue
            }
            val streamUrl = definition.optString("videoUrl").trim()
            if (!streamUrl.startsWith("https://")) {
                continue
            }
            val quality = definition.optString("quality").trim().toIntOrNull()
                ?: definition.optInt("height", 0).takeIf { it > 0 }
                ?: continue
            if (quality !in MIN_QUALITY..MAX_QUALITY) {
                continue
            }
            if (!streams.containsKey(quality) && streamUrl !in streams.values) {
                streams[quality] = streamUrl
            }
        }
        if (streams.isEmpty()) {
            throw ParseException("Pornhub Shorties: no HLS stream found for '$vkey'", detailUrl)
        }
        val cover = extractCover(item)
        val headers = mapOf(
            "Referer" to detailUrl,
            "User-Agent" to config[userAgentKey],
        )
        return streams.entries.sortedByDescending { it.key }.map { (quality, streamUrl) ->
            ContentPage(
                id = generateUid("$vkey|hls|$quality"),
                url = streamUrl,
                preview = cover,
                headers = headers,
                source = source,
            )
        }
    }

    private fun findShortiesItem(html: String, url: String, vkey: String): JSONObject? {
        val array = extractShortiesArray(html, url)
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            if (item.optString("vkey").trim() == vkey) {
                return item
            }
        }
        return null
    }

    private fun extractVkey(url: String): String {
        val normalized = url.substringBefore('?').substringBefore('#').trimEnd('/')
        val site = siteUrl()
        if (normalized.isEmpty() || normalized == "shorties" || normalized.endsWith("/shorties")) {
            throw ParseException("Pornhub Shorties: vkey not found in '$url'", site)
        }
        val vkey = normalized.substringAfterLast('/')
        if (!VKEY_REGEX.matches(vkey)) {
            throw ParseException("Pornhub Shorties: invalid vkey in '$url'", site)
        }
        return vkey
    }

    // endregion

    // region filter options & parsing helpers

    override suspend fun getFilterOptions(): ContentListFilterOptions = ContentListFilterOptions(
        availableTags = orientationTags,
        tagGroups = listOf(
            ContentTagGroup(
                title = "Orientation",
                tags = orientationTags,
                isExclusive = true,
            ),
        ),
        availableContentRating = setOf(ContentRating.ADULT),
        availableContentTypes = setOf(ContentType.HENTAI_VIDEO),
    )

    /**
     * 迭代扫描 `JSON_SHORTIES = insertAfterNthPosition([...])` 中的 JSON 数组。
     *
     * 不使用可能回溯或爆栈的复杂正则；括号深度只在字符串字面量之外统计，并正确处理转义。
     */
    internal fun extractShortiesArray(html: String, url: String): JSONArray {
        var searchFrom = 0
        while (true) {
            val markerIndex = html.indexOf(JSON_MARKER, searchFrom)
            if (markerIndex < 0) {
                throw ParseException("Pornhub Shorties: JSON_SHORTIES assignment not found", url)
            }
            var index = skipWhitespace(html, markerIndex + JSON_MARKER.length)
            val isAssignment = index < html.length &&
                html[index] == '=' &&
                (index + 1 >= html.length || html[index + 1] != '=')
            if (isAssignment) {
                index = skipWhitespace(html, index + 1)
                if (html.startsWith(INSERT_CALL, index)) {
                    index = skipWhitespace(html, index + INSERT_CALL.length)
                    if (index >= html.length || html[index] != '(') {
                        throw ParseException("Pornhub Shorties: malformed JSON_SHORTIES payload", url)
                    }
                    index = skipWhitespace(html, index + 1)
                }
                if (index >= html.length || html[index] != '[') {
                    throw ParseException("Pornhub Shorties: malformed JSON_SHORTIES payload", url)
                }
                val end = findClosingBracket(html, index)
                    ?: throw ParseException("Pornhub Shorties: unterminated JSON_SHORTIES array", url)
                return try {
                    JSONArray(html.substring(index, end + 1))
                } catch (e: JSONException) {
                    throw ParseException("Pornhub Shorties: malformed JSON_SHORTIES payload", url, e)
                }
            }
            searchFrom = markerIndex + JSON_MARKER.length
        }
    }

    private fun findClosingBracket(text: String, start: Int): Int? {
        var depth = 0
        var inString = false
        var escaped = false
        var index = start
        while (index < text.length) {
            val ch = text[index]
            if (inString) {
                when {
                    escaped -> escaped = false
                    ch == '\\' -> escaped = true
                    ch == '"' -> inString = false
                }
            } else {
                when (ch) {
                    '"' -> inString = true
                    '[' -> depth += 1
                    ']' -> {
                        depth -= 1
                        if (depth == 0) {
                            return index
                        }
                    }
                }
            }
            index += 1
        }
        return null
    }

    private fun skipWhitespace(text: String, start: Int): Int {
        var index = start
        while (index < text.length && text[index].isWhitespace()) {
            index += 1
        }
        return index
    }

    private fun landingPath(orientation: String): String =
        if (orientation == ORIENTATION_GAY) "/gay/shorties" else "/shorties"

    private fun detailPath(vkey: String): String = "/shorties/$vkey"

    private fun siteUrl(): String = "https://$domain/shorties"

    private data class FeedState(
        val orientation: String,
        val token: String,
        var seed: Long,
        var offset: Long,
        var page: Int,
        var exhausted: Boolean,
    )

    private data class Landing(
        val items: List<Content>,
        val token: String,
        val seed: Long,
        val offset: Long,
    )

    // endregion

    private companion object {
        private const val PAGE_SIZE = 5
        private const val MAX_PAGE = 500
        private const val ORIENTATION_STRAIGHT = "straight"
        private const val ORIENTATION_GAY = "gay"
        private const val JSON_MARKER = "JSON_SHORTIES"
        private const val INSERT_CALL = "insertAfterNthPosition"
        private const val MIN_QUALITY = 144
        private const val MAX_QUALITY = 4320

        private val VKEY_REGEX = Regex("[a-z0-9]{5,64}")
        private val SEED_REGEX = Regex("\\bddSeed\\s*=\\s*(\\d{1,19})")
        private val OFFSET_REGEX = Regex("\\bddOffset\\s*=\\s*(\\d{1,19})")
    }
}
