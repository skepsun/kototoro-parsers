package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.HttpStatusException
import org.jsoup.nodes.Document
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentSourceParser
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.core.PagedContentParser
import org.skepsun.kototoro.parsers.exception.AuthRequiredException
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
import org.skepsun.kototoro.parsers.model.ContentState
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentTagGroup
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid
import org.skepsun.kototoro.parsers.util.parseHtml
import org.skepsun.kototoro.parsers.util.parseJson
import java.net.URLEncoder
import java.util.EnumSet

/**
 * 91短剧 — AI 成人短剧 / 漫剧 / 真人剧 / 视频站。
 *
 * 站点: https://91crdjai.com（镜像 crdj.net 实测同源可用；发布页 /dizhi/）
 * 最后验证: 2026-12-17（直连可用，无需登录、无 Cloudflare 拦截）
 *
 * 数据模型: 一部作品 = 一个 [Content]，一集 = 一个 [ContentChapter]，播放地址为 HLS(m3u8)。
 *
 * 协议要点:
 * - 作品编号全站唯一，`/duanju/{id}/`（任意分类前缀或带 slug）都会 301 到规范地址，
 *   所以内部 url 统一存 `/duanju/{id}/`，与分类前缀、slug、域名无关。
 * - 列表: 排行榜 `/paihang/[page/N/]`（热度，全站）；分类 `/api/list/fragment?scope=category&key=&sort=hot|new&page=`
 *   返回 HTML 片段，页码越界仍返回 200 + 空态；标签页 `/biaoqian/{slug}/[page/N/]`，越界 404。
 * - 搜索: `GET /api/search?q=&page=&size=` 返回 JSON，但引擎是**向量检索**（`engine=vector`），
 *   垃圾词也会返回 50 条无关推荐（HTML 搜索页同样如此，没有任何空态标记）。
 *   因此解析时只保留标题 / 标签 / 作者里字面包含全部关键词的条目，无命中返回空列表。
 *   向量检索按相关度排序，字面命中的条目基本排在前面，但中间页可能因此偏短。
 * - 分集: 详情页 `.ep-grid a` 即全部集数，选集标题带「全部免费」；播放走 POST
 *   `/api/videos/{id}/episodes/{ep}/playback`，`data.streams.main` 是 m3u8（带时效 auth_key，因此播放前现取）。
 * - 封面: CDN 返回 AES-CBC 密文（`binary/octet-stream`），与黄果短剧同一套 key/iv，直接复用 [HuangguoImageDecoder]。
 * - 排序: 站点仅有「热门 / 最新」。分类页两者都有；标签页顺序固定、不受排序影响；
 *   无筛选时「热门」= 全站排行榜，「最新」只能落到默认分类「成人短剧」的最新序（站点没有全站最新列表）。
 * - 站点没有账号体系入口（全部免费），不实现登录。
 */
@ContentSourceParser("DRAMA91", "91短剧", "zh", type = ContentType.HENTAI_VIDEO)
internal class Drama91(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.DRAMA91, pageSize = PAGE_SIZE) {

    override val configKeyDomain = ConfigKey.Domain("91crdjai.com", "crdj.net")

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(SortOrder.POPULARITY, SortOrder.UPDATED)

    override val defaultSortOrder: SortOrder = SortOrder.POPULARITY

    override val filterCapabilities: ContentListFilterCapabilities
        get() = ContentListFilterCapabilities(
            isMultipleTagsSupported = false,
            isTagsExclusionSupported = false,
            isSearchSupported = true,
            isSearchWithFiltersSupported = false,
            isYearSupported = false,
            isYearRangeSupported = false,
            isOriginalLocaleSupported = false,
            isAuthorSearchSupported = false,
        )

    private val filterOptionsMutex = Mutex()
    private var cachedFilterOptions: Triple<String, Long, ContentListFilterOptions>? = null

    override suspend fun getFilterOptions(): ContentListFilterOptions = filterOptionsMutex.withLock {
        val now = System.currentTimeMillis()
        cachedFilterOptions?.let { (cachedDomain, at, options) ->
            if (cachedDomain == domain && now - at < FILTER_CACHE_TTL_MS) return@withLock options
        }
        val categoryTags = CATEGORIES.mapTo(linkedSetOf()) { category ->
            ContentTag(title = category.title, key = "$CATEGORY_PREFIX${category.slug}", source = source)
        }
        val url = "https://$domain/biaoqian/"
        val tags = parseTagIndex(fetchDocument(url))
        val options = ContentListFilterOptions(
            availableTags = linkedSetOf<ContentTag>().apply {
                addAll(categoryTags)
                addAll(tags)
            },
            tagGroups = listOf(
                ContentTagGroup(title = "分类", tags = categoryTags, isExclusive = true),
                ContentTagGroup(title = "标签", tags = tags, isExclusive = true),
            ),
            availableContentTypes = EnumSet.of(ContentType.HENTAI_VIDEO),
        )
        cachedFilterOptions = Triple(domain, now, options)
        options
    }

    override fun getRequestHeaders(): Headers = Headers.Builder()
        .add("User-Agent", config[userAgentKey])
        .add("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        .add("Referer", "https://$domain/")
        .build()

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        if (page < 1) return emptyList()
        val query = filter.query?.trim().orEmpty()
        if (query.isNotEmpty()) return searchPage(page, query)
        val tag = filter.tags.firstOrNull()
        val url = buildListUrl(page, order, tag)
        val doc = try {
            fetchDocument(url)
        } catch (e: NotFoundException) {
            if (page > 1) return emptyList()
            throw e
        }
        return parseCards(doc, url, requireGrid = true)
    }

    override suspend fun getDetails(content: Content): Content {
        val id = workIdOf(content.url)
            ?: throw ParseException("91短剧: 无法从作品地址解析编号", content.url)
        val url = "https://$domain${detailPath(id)}"
        return parseDetails(fetchDocument(url), content, id, url)
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val episode = episodeRefOf(chapter.url)
            ?: throw ParseException("91短剧: 无法从章节地址解析集号", chapter.url)
        val url = "https://$domain${playbackPath(episode.first, episode.second)}"
        val headers = getRequestHeaders().newBuilder()
            .set("Accept", "application/json, text/plain, */*")
            .add("Origin", "https://$domain")
            .build()
        val json = try {
            webClient.httpPost(url.toHttpUrl(), JSONObject(), headers).parseJson()
        } catch (e: HttpStatusException) {
            when (e.statusCode) {
                401, 403 -> throw AuthRequiredException(source, e)
                404 -> throw NotFoundException("91短剧: 分集不存在", url)
                else -> throw e
            }
        }
        return parsePlayback(json, chapter, url)
    }

    /** 封面 CDN 返回 AES-CBC 密文，与黄果短剧同一套常量，按图片扩展名解密，其余响应原样透传。 */
    override fun intercept(chain: Interceptor.Chain): Response =
        HuangguoImageDecoder.decodeResponse(chain.proceed(chain.request()))

    // ---------------------------------------------------------------- 列表

    internal fun buildListUrl(page: Int, order: SortOrder, tag: ContentTag?): String {
        val base = "https://$domain"
        val key = tag?.key
        if (key != null && key.startsWith(TAG_PREFIX)) {
            val slug = key.removePrefix(TAG_PREFIX)
            if (!SLUG_REGEX.matches(slug)) throw ParseException("91短剧: 无效的标签 key", key)
            val pagePath = if (page > 1) "page/$page/" else ""
            return "$base/biaoqian/$slug/$pagePath"
        }
        val category = when {
            key == null -> null
            key.startsWith(CATEGORY_PREFIX) ->
                CATEGORIES.firstOrNull { "$CATEGORY_PREFIX${it.slug}" == key }
                    ?: throw ParseException("91短剧: 未知的分类 key", key)
            else -> throw ParseException("91短剧: 无法识别的筛选 key", key)
        }
        if (category == null && order != SortOrder.UPDATED) {
            val pagePath = if (page > 1) "page/$page/" else ""
            return "$base/paihang/$pagePath"
        }
        val channel = (category ?: CATEGORIES.first()).channel
        val sort = if (order == SortOrder.UPDATED) "new" else "hot"
        return "$base/api/list/fragment?scope=category&key=$channel&sort=$sort&page=$page"
    }

    /**
     * 解析卡片。列表页可能混入漫画 / 小说卡片（链接不是视频分类前缀），一律跳过。
     * `requireGrid` 为真时，缺少 `.grid` 容器视为协议变化。
     */
    internal fun parseCards(doc: Document, url: String, requireGrid: Boolean): List<Content> {
        val grid = doc.selectFirst(".grid")
        if (grid == null) {
            if (requireGrid) throw ParseException("91短剧: 列表缺少 .grid 容器", url)
            return emptyList()
        }
        val seen = HashSet<String>()
        val result = ArrayList<Content>()
        for (card in grid.select("a.card[href]")) {
            val id = workIdOf(card.attr("href")) ?: continue
            if (!seen.add(id)) continue
            val title = card.selectFirst("h3")?.text()?.trim().orEmpty()
                .ifEmpty { card.attr("data-track-item-name").trim() }
            if (title.isEmpty()) continue
            val cover = normalizeCover(
                card.selectFirst("img.p-img")?.let { it.attr("data-src").ifBlank { it.attr("src") } }.orEmpty(),
            )
            val score = card.selectFirst(".score")?.text()?.replace("★", "")?.trim()?.toFloatOrNull()
            result += buildContent(
                id = id,
                title = title,
                cover = cover,
                rating = scoreToRating(score),
                state = card.selectFirst(".eps-flag")?.text()?.let(::parseState),
                tags = emptySet(),
                authors = emptySet(),
                description = null,
            )
        }
        return result
    }

    internal fun parseTagIndex(doc: Document): Set<ContentTag> {
        val bar = doc.selectFirst("#tagBar")
            ?: throw ParseException("91短剧: 标签榜缺少 #tagBar", "https://$domain/biaoqian/")
        val tags = linkedSetOf<ContentTag>()
        for (a in bar.select("a[data-id][href]")) {
            val slug = slugOf(a.attr("href")) ?: continue
            // 链接文本形如「都市 634」，数字在子 span 里
            val title = a.ownText().trim()
            if (title.isEmpty()) continue
            tags += ContentTag(title = title, key = "$TAG_PREFIX$slug", source = source)
            if (tags.size >= MAX_TAGS) break
        }
        if (tags.isEmpty()) throw ParseException("91短剧: 标签榜没有解析到标签", "https://$domain/biaoqian/")
        return tags
    }

    // ---------------------------------------------------------------- 搜索

    private suspend fun searchPage(page: Int, query: String): List<Content> {
        val encoded = URLEncoder.encode(query, "UTF-8").replace("+", "%20")
        val url = "https://$domain/api/search?q=$encoded&page=$page&size=$PAGE_SIZE"
        val headers = getRequestHeaders().newBuilder().set("Accept", "application/json, text/plain, */*").build()
        val json = try {
            webClient.httpGet(url, headers).parseJson()
        } catch (e: NotFoundException) {
            if (page > 1) return emptyList()
            throw e
        }
        return parseSearch(json, query, url)
    }

    internal fun parseSearch(json: JSONObject, query: String, url: String): List<Content> {
        if (json.optInt("status", -1) != 1) {
            throw ParseException("91短剧: 搜索接口失败: ${json.optString("msg")}", url)
        }
        val items = json.optJSONObject("data")?.optJSONArray("items")
            ?: throw ParseException("91短剧: 搜索响应缺少 items", url)
        val needles = query.lowercase().split(WHITESPACE).filter(String::isNotEmpty)
        val seen = HashSet<String>()
        val result = ArrayList<Content>()
        for (index in 0 until items.length()) {
            val item = items.optJSONObject(index) ?: continue
            val id = item.opt("id")?.toString()?.trim()?.takeIf { ID_REGEX.matches(it) } ?: continue
            val title = item.optString("title").trim()
            if (title.isEmpty() || !seen.add(id)) continue
            val tagNames = stringList(item.optJSONArray("tags"))
            val author = item.optJSONObject("author")?.optString("name")?.trim().orEmpty()
            // 向量检索会对任何关键词返回推荐，只保留字面命中的条目
            val haystack = (listOf(title, author) + tagNames).joinToString("\n").lowercase()
            if (needles.any { it !in haystack }) continue
            result += buildContent(
                id = id,
                title = title,
                cover = normalizeCover(item.optString("cover")),
                rating = RATING_UNKNOWN,
                state = null,
                tags = emptySet(), // 搜索结果的标签只有名称，站点 slug 是拼音无法反推；详情页再给出可路由标签
                authors = setOfNotNull(author.takeIf(String::isNotEmpty)),
                description = null,
            )
        }
        return result
    }

    // ---------------------------------------------------------------- 详情

    internal fun parseDetails(doc: Document, content: Content, id: String, url: String): Content {
        val dataNode = doc.selectFirst("#videoInitialData")
            ?: throw ParseException("91短剧: 详情缺少 #videoInitialData", url)
        val data = try {
            JSONObject(dataNode.data().ifBlank { dataNode.text() })
        } catch (e: org.json.JSONException) {
            throw ParseException("91短剧: 详情数据不是合法 JSON", url, e)
        }
        if (data.optString("id") != id) throw ParseException("91短剧: 详情编号与请求不一致", url)
        val main = doc.selectFirst("main") ?: throw ParseException("91短剧: 详情缺少 main", url)
        val title = main.selectFirst(".detail-title")?.text()?.trim().orEmpty()
        if (title.isEmpty()) throw ParseException("91短剧: 详情缺少标题", url)

        val meta = main.select(".work-meta > div").associate { row ->
            (row.selectFirst("dt")?.text()?.trim().orEmpty()) to row.selectFirst("dd")
        }
        val tags = linkedSetOf<ContentTag>()
        meta["分类"]?.selectFirst("a[href]")?.let { link ->
            CATEGORIES.firstOrNull { link.attr("href").trim('/') == it.slug }?.let {
                tags += ContentTag(title = it.title, key = "$CATEGORY_PREFIX${it.slug}", source = source)
            }
        }
        for (a in main.select(".d-tags a[href]")) {
            val slug = slugOf(a.attr("href")) ?: continue
            val name = a.text().trim()
            if (name.isNotEmpty()) tags += ContentTag(title = name, key = "$TAG_PREFIX$slug", source = source)
        }
        val cover = main.selectFirst(".d-poster img")?.let { it.attr("data-src").ifBlank { it.attr("src") } }
            ?.let(::normalizeCover)
        val chapters = parseEpisodes(doc, id, url)
        return content.copy(
            title = title,
            description = main.selectFirst("#viBody")?.text()?.trim()?.takeIf(String::isNotEmpty)
                ?: content.description,
            coverUrl = cover ?: content.coverUrl,
            largeCoverUrl = cover ?: content.largeCoverUrl,
            tags = tags.ifEmpty { content.tags },
            state = meta["状态"]?.text()?.let(::parseState) ?: content.state,
            rating = scoreToRating(main.selectFirst(".rv")?.text()?.trim()?.toFloatOrNull())
                .takeIf { it != RATING_UNKNOWN } ?: content.rating,
            chapters = chapters,
        )
    }

    internal fun parseEpisodes(doc: Document, id: String, url: String): List<ContentChapter> {
        val numbers = sortedSetOf<Int>()
        for (a in doc.select(".ep-grid a[href]")) {
            val match = EPISODE_LINK_REGEX.find(a.attr("href")) ?: continue
            if (match.groupValues[1] != id) continue
            numbers += match.groupValues[2].toIntOrNull() ?: continue
        }
        val declared = EPISODE_COUNT_REGEX.find(doc.selectFirst(".ep-panel .sec-head")?.text().orEmpty())
            ?.groupValues?.get(1)?.toIntOrNull()
        if (numbers.isEmpty() || (declared != null && declared != numbers.size)) {
            throw ParseException("91短剧: 选集解析失败（声明 ${declared ?: "?"} 集，解析 ${numbers.size} 集）", url)
        }
        return numbers.map { number ->
            val path = playbackPath(id, number)
            ContentChapter(
                id = generateUid(path),
                title = "第${number}集",
                number = number.toFloat(),
                volume = 0,
                url = path,
                scanlator = null,
                uploadDate = 0L,
                branch = null,
                source = source,
            )
        }
    }

    // ---------------------------------------------------------------- 播放

    internal fun parsePlayback(json: JSONObject, chapter: ContentChapter, url: String): List<ContentPage> {
        if (json.optInt("status", -1) != 1) {
            val message = json.optString("msg").trim()
            when {
                AUTH_HINT_REGEX.containsMatchIn(message) -> throw AuthRequiredException(source)
                message.contains("不存在") -> throw NotFoundException("91短剧: $message", url)
                else -> throw ParseException("91短剧: 播放接口失败: ${message.ifEmpty { "未知错误" }}", url)
            }
        }
        val data = json.optJSONObject("data") ?: throw ParseException("91短剧: 播放响应缺少 data", url)
        val stream = data.optJSONObject("streams")?.optString("main")?.trim().orEmpty()
        if (!stream.startsWith("https://") && !stream.startsWith("http://")) {
            throw ParseException("91短剧: 播放接口未返回有效的 m3u8 地址", url)
        }
        val headers = linkedMapOf(
            "User-Agent" to config[userAgentKey],
            "Referer" to "https://$domain/",
        )
        // 站点可按需对 m3u8 启用 CDN 鉴权头，开启时必须原样带上
        val cdn = data.optJSONObject("cdn")
        if (cdn != null && cdn.optBoolean("m3u8Enabled")) {
            val value = cdn.optString("authValue").trim()
            val app = cdn.opt("app")?.toString()?.trim().orEmpty()
            if (cdn.optString("authKey") != "x-cdn-auth" || value.isEmpty() || !APP_REGEX.matches(app)) {
                throw ParseException("91短剧: CDN 鉴权信息无效", url)
            }
            headers["x-cdn-auth"] = value
            headers["x-cdn-app"] = app
        }
        return listOf(
            ContentPage(
                id = generateUid("${chapter.url}:stream"),
                url = stream,
                preview = null,
                headers = headers,
                source = source,
            ),
        )
    }

    // ---------------------------------------------------------------- 辅助

    private suspend fun fetchDocument(url: String): Document {
        val response = try {
            webClient.httpGet(url, getRequestHeaders())
        } catch (e: NotFoundException) {
            throw e
        } catch (e: HttpStatusException) {
            if (e.statusCode == 404) throw NotFoundException("91短剧: 页面不存在", url)
            throw e
        }
        if (response.code == 404) {
            response.close()
            throw NotFoundException("91短剧: 页面不存在", url)
        }
        return response.parseHtml()
    }

    private fun buildContent(
        id: String,
        title: String,
        cover: String?,
        rating: Float,
        state: ContentState?,
        tags: Set<ContentTag>,
        authors: Set<String>,
        description: String?,
    ): Content {
        val path = detailPath(id)
        return Content(
            id = generateUid(path),
            title = title,
            altTitles = emptySet(),
            url = path,
            publicUrl = "https://$domain$path",
            rating = rating,
            contentRating = ContentRating.ADULT,
            coverUrl = cover,
            tags = tags,
            state = state,
            authors = authors,
            largeCoverUrl = cover,
            description = description,
            source = source,
        )
    }

    internal fun detailPath(id: String): String = "/duanju/$id/"

    internal fun playbackPath(id: String, episode: Int): String = "/api/videos/$id/episodes/$episode/playback"

    internal fun workIdOf(href: String): String? = WORK_LINK_REGEX.find(href.substringBefore('?'))?.groupValues?.get(1)

    internal fun episodeRefOf(path: String): Pair<String, Int>? {
        val match = EPISODE_PATH_REGEX.find(path) ?: return null
        val episode = match.groupValues[2].toIntOrNull()?.takeIf { it > 0 } ?: return null
        return match.groupValues[1] to episode
    }

    private fun slugOf(href: String): String? =
        TAG_LINK_REGEX.find(href.substringBefore('?'))?.groupValues?.get(1)

    private fun parseState(text: String): ContentState? = when {
        text.contains("完结") -> ContentState.FINISHED
        text.contains("更新") || text.contains("连载") -> ContentState.ONGOING
        else -> null
    }

    /** 站点评分 0–10，仓库要求 0–1；缺失或 0 视为未评分。 */
    private fun scoreToRating(score: Float?): Float =
        if (score == null || score <= 0f) RATING_UNKNOWN else (score / 10f).coerceIn(0f, 1f)

    /** 封面 URL 带时效 auth_key，实测去掉后仍然 200，裁掉查询串让收藏后的封面长期有效。 */
    internal fun normalizeCover(raw: String): String? {
        val value = raw.trim()
        if (value.isEmpty() || value.startsWith("data:")) return null
        val absolute = if (value.startsWith("//")) "https:$value" else value
        return absolute.substringBefore('?').takeIf { it.startsWith("https://") || it.startsWith("http://") }
    }

    private fun stringList(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        return (0 until array.length()).mapNotNull { array.optString(it).trim().takeIf(String::isNotEmpty) }
    }

    private class Category(val slug: String, val channel: String, val title: String)

    private companion object {

        const val PAGE_SIZE = 22
        const val MAX_TAGS = 96
        const val FILTER_CACHE_TTL_MS = 10 * 60 * 1000L

        const val CATEGORY_PREFIX = "cat:"
        const val TAG_PREFIX = "tag:"

        /** slug 是站内路由前缀，channel 是列表片段接口的 key（两者不同名）。 */
        val CATEGORIES = listOf(
            Category("duanju", "duanju", "成人短剧"),
            Category("manju", "dongman-sm", "成人漫剧"),
            Category("zhenrenju", "zhibo-huifang", "真人剧"),
            Category("shipin", "videos", "成人视频"),
        )

        val WHITESPACE = Regex("\\s+")
        val ID_REGEX = Regex("[1-9][0-9]*")
        val SLUG_REGEX = Regex("[a-z0-9-]{1,64}")
        val APP_REGEX = Regex("[0-9]{1,12}")
        val WORK_LINK_REGEX = Regex("^/(?:duanju|manju|zhenrenju|shipin)/([1-9][0-9]*)(?:-[^/]*)?/?$")
        val TAG_LINK_REGEX = Regex("^/biaoqian/([a-z0-9-]{1,64})/?$")
        val EPISODE_LINK_REGEX = Regex("^/(?:duanju|manju|zhenrenju|shipin)/([1-9][0-9]*)(?:-[^/]*)?/([1-9][0-9]*)/?$")
        val EPISODE_PATH_REGEX = Regex("^/api/videos/([1-9][0-9]*)/episodes/([0-9]+)/playback$")
        val EPISODE_COUNT_REGEX = Regex("共\\s*([0-9]+)\\s*集")
        val AUTH_HINT_REGEX = Regex("登录|会员|VIP|vip|付费|购买")
    }
}
