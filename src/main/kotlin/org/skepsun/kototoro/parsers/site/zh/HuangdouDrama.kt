package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Response
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentParserAuthProvider
import org.skepsun.kototoro.parsers.ContentParserCredentialsAuthProvider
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
import org.skepsun.kototoro.parsers.util.getCookies
import org.skepsun.kototoro.parsers.util.insertCookies
import org.skepsun.kototoro.parsers.util.parseHtml
import org.skepsun.kototoro.parsers.util.parseJson
import org.skepsun.kototoro.parsers.util.urlEncoded
import java.util.EnumSet
import java.util.Locale
import java.util.TreeMap

/**
 * 黄豆短剧（站点页面品牌：黄桃短剧 / HUANGTAO）— 竖屏 AI 短剧站。
 *
 * 站点: https://aihuangdou.com
 * 最后验证: 2026-12-17（匿名访问；镜像域名会轮换，发布入口见站点跳转）
 *
 * 数据模型: 一部剧 = 一个 [Content]，一集 = 一个 [ContentChapter]，播放地址是 HLS(m3u8)。
 *
 * 接口（匿名可用，登录仅同步收藏/历史，不改变匿名可见内容）:
 * - 列表: GET /api/list/fragment?scope=ninechannel&key={key}&sort={sort}&page={page}
 *   返回 HTML 片段；频道 key 为 duanju / dongman-sm / videos / zhibo-huifang
 * - 标签: GET /tags/（全站标签分组），GET /tag/{slug}/、/tag/{slug}/{page}/（标签页不支持排序）
 * - 搜索: GET /search/video/{keyword}/、/search/video/{keyword}/{page}/
 *   查无结果时站点仍返回推荐卡；这里只保留可见文本命中查询词的卡片
 * - 详情: GET /drama/{id}/，选集只在 #nineEpisodeGrid 内解析（页面其他位置有重复播放按钮）
 * - 播放: **POST** /api/videos/{id}/episodes/{ep}/playback，响应 data.streams.main 即 m3u8
 *   data.cdn.m3u8Enabled=true 时，播放器请求还需带 x-cdn-auth / x-cdn-app
 * - 登录: POST /api/account/loginByPassword（JSON username/password），GET /api/account/me
 *
 * 注意:
 * - 站点列表排序: new（最新更新，默认）、hot（当前热播）、score（高分推荐）、collect（最多收藏）。
 *   其中 collect 没有直接对应的 [SortOrder] 枚举，这里映射为 [SortOrder.ADDED] 以保留四个真实排序入口。
 * - 封面 CDN 与黄果短剧相同，返回 AES 密文而非图片，由 [intercept] 复用 [HuangguoImageDecoder] 解密。
 * - 频道页越界返回 200 + `.empty-state`，标签/搜索页越界返回 404（由 webClient 抛 NotFoundException）。
 */
@ContentSourceParser(
    "HUANGDOU",
    "黄豆短剧",
    "zh",
    type = ContentType.HENTAI_VIDEO,
)
internal class HuangdouDrama(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.HUANGDOU, pageSize = 22),
    ContentParserAuthProvider,
    ContentParserCredentialsAuthProvider,
    Interceptor {

    /**
     * 站点没有固定发布页，主域名可被轮换；保留最近验证过的镜像供用户切换。
     * 所有请求只使用当前的 [domain]，不写死任一域名。
     */
    override val configKeyDomain = ConfigKey.Domain(
        "aihuangdou.com",
        "a0de7.sezbfidww.cc",
    )

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.UPDATED,
        SortOrder.POPULARITY,
        SortOrder.RATING,
        SortOrder.ADDED,
    )

    override val defaultSortOrder: SortOrder = SortOrder.UPDATED

    override val filterCapabilities: ContentListFilterCapabilities
        get() = ContentListFilterCapabilities(
            isSearchSupported = true,
        )

    override val authUrl: String
        get() = "https://$domain/login/"

    override fun getRequestHeaders(): Headers = super.getRequestHeaders().newBuilder()
        .add("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        .add("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
        .add("Referer", "https://$domain/")
        .build()

    private fun getApiHeaders(): Headers = Headers.Builder()
        .add("User-Agent", config[userAgentKey])
        .add("Accept", "application/json, text/plain, */*")
        .add("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
        .add("Referer", "https://$domain/")
        .add("Origin", "https://$domain")
        .build()

    private val filterOptionsMutex = Mutex()

    @Volatile
    private var filterOptionsCache: CachedFilterOptions? = null

    override suspend fun getFilterOptions(): ContentListFilterOptions {
        val currentDomain = domain
        val cached = filterOptionsCache
        if (cached != null && cached.domain == currentDomain &&
            System.currentTimeMillis() - cached.loadedAt <= FILTER_OPTIONS_TTL_MS
        ) {
            return cached.options
        }
        return filterOptionsMutex.withLock {
            val activeDomain = domain
            val now = System.currentTimeMillis()
            val lockedCache = filterOptionsCache
            if (lockedCache != null && lockedCache.domain == activeDomain &&
                now - lockedCache.loadedAt <= FILTER_OPTIONS_TTL_MS
            ) {
                return@withLock lockedCache.options
            }
            val url = "https://$activeDomain/tags/"
            val doc = webClient.httpGet(url.toHttpUrl(), getRequestHeaders()).parseHtml()
            val options = parseFilterOptions(doc, url)
            filterOptionsCache = CachedFilterOptions(
                domain = activeDomain,
                options = options,
                loadedAt = System.currentTimeMillis(),
            )
            options
        }
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        val safePage = page.coerceAtLeast(1)
        val query = filter.query?.trim().orEmpty()
        val url = buildListUrl(safePage, order, filter)
        val doc = webClient.httpGet(url.toHttpUrl(), getRequestHeaders()).parseHtml()
        return if (query.isNotEmpty()) {
            parseSearchList(doc, url, query)
        } else {
            parseList(doc, url)
        }
    }

    internal fun buildListUrl(page: Int, order: SortOrder, filter: ContentListFilter): String {
        val query = filter.query?.trim().orEmpty()
        if (query.isNotEmpty()) {
            return searchUrl(query, page)
        }
        val tag = filter.tags.firstOrNull()
        if (tag != null) {
            channelOf(tag)?.let { channel ->
                return fragmentUrl(page, order, channel)
            }
            val tagKey = tag.key.trim()
            if (!TAG_SLUG_VALUE_REGEX.matches(tagKey)) {
                throw ParseException(
                    "黄豆短剧: 标签 key 无效 tag.key=${tag.key}",
                    "https://$domain/tag/${tag.key}/",
                )
            }
            return tagUrl(tagKey, page)
        }
        // 站点没有全站分页列表，默认展示第一个频道（AI短剧）。
        return fragmentUrl(page, order, CHANNELS.first())
    }

    internal fun parseList(doc: Document, url: String): List<Content> = parseCards(doc, url)

    internal fun parseSearchList(doc: Document, url: String, query: String): List<Content> {
        val tokens = searchTokens(query)
        if (tokens.isEmpty()) return emptyList()
        return parseCards(doc, url) { card ->
            val visibleText = normalizeSearchText(card.text())
            tokens.all { visibleText.contains(it) }
        }
    }

    internal fun parseCards(
        doc: Document,
        url: String,
        predicate: (Element) -> Boolean = { true },
    ): List<Content> {
        val cards = doc.select("article.drama-card")
        if (cards.isEmpty()) {
            if (doc.selectFirst(".empty-state") != null) return emptyList()
            throw ParseException("黄豆短剧: 列表页缺少作品卡片", url)
        }
        val result = LinkedHashMap<String, Content>()
        for (card in cards) {
            // 广告卡片没有 /drama/ 链接，部分还带 data-ssp-shell，直接跳过。
            if (card.hasAttr("data-ssp-shell")) continue
            if (!predicate(card)) continue
            val link = card.selectFirst("a.poster-link[href]") ?: card.selectFirst("a[href]")
            val href = link?.attr("href")?.trim().orEmpty()
            val dramaId = dramaIdOf(href) ?: continue
            val title = card.selectFirst(".card-info h3")?.text()?.trim()?.takeIf { it.isNotEmpty() }
                ?: link?.attr("data-track-item-name")?.trim()?.takeIf { it.isNotEmpty() }
                ?: continue
            val relativeUrl = detailPath(href)
            if (result.containsKey(relativeUrl)) continue
            val cover = normalizeCover(coverFrom(card))
            val stateText = card.selectFirst(".eps-flag")?.text()
            val description = card.selectFirst(".card-desc")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            result[relativeUrl] = Content(
                id = generateUid(relativeUrl),
                title = title,
                altTitles = emptySet(),
                url = relativeUrl,
                publicUrl = "https://$domain$relativeUrl/",
                rating = parseRating(card.selectFirst(".card-score")?.text()),
                contentRating = ContentRating.ADULT,
                coverUrl = cover,
                tags = tagsFromCard(card),
                state = parseState(stateText),
                authors = emptySet(),
                largeCoverUrl = cover,
                description = description,
                chapters = null,
                source = source,
            )
        }
        return result.values.toList()
    }

    override suspend fun getDetails(manga: Content): Content {
        val dramaId = dramaIdOf(manga.url)
            ?: throw ParseException("黄豆短剧: 无法从条目地址解析作品编号", manga.url)
        val url = "https://$domain${detailPath(manga.url)}/"
        val doc = webClient.httpGet(url.toHttpUrl(), getRequestHeaders()).parseHtml()
        return parseDetails(doc, manga, dramaId, url)
    }

    internal fun parseDetails(doc: Document, seed: Content, dramaId: Int, url: String): Content {
        val top = doc.selectFirst("section.detail-top[data-drama-id]")
            ?: doc.selectFirst("section.detail-top")
            ?: throw ParseException("黄豆短剧: 详情页缺少作品信息区域", url)
        val attrId = top.attr("data-drama-id").trim().toIntOrNull()
        if (attrId != null && attrId != dramaId) {
            throw ParseException("黄豆短剧: 详情页作品编号不匹配", url)
        }
        val title = (top.selectFirst("h1") ?: doc.selectFirst("h1"))
            ?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw ParseException("黄豆短剧: 详情页缺少作品标题", url)
        val description = doc.getElementById("nineDetailIntro")
            ?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: seed.description
        val detailRating = parseRating(doc.selectFirst(".detail-stats em")?.text())
        val rating = if (detailRating != RATING_UNKNOWN) detailRating else seed.rating
        val stateText = buildString {
            doc.selectFirst(".detail-cover-status")?.text()?.trim()?.takeIf { it.isNotEmpty() }?.let {
                append(it).append(' ')
            }
            doc.selectFirst(".detail-stats")?.text()?.trim()?.takeIf { it.isNotEmpty() }?.let {
                append(it)
            }
        }
        val cover = normalizeCover(coverFrom(top)) ?: seed.coverUrl
        val tags = parseDetailTags(doc).ifEmpty { seed.tags }
        val chapters = parseChapters(doc, dramaId, stateText, url)
        val relativeUrl = detailPath(url)
        return seed.copy(
            title = title,
            url = relativeUrl,
            publicUrl = "https://$domain$relativeUrl/",
            rating = rating,
            contentRating = ContentRating.ADULT,
            coverUrl = cover,
            tags = tags,
            state = parseState(stateText) ?: seed.state,
            largeCoverUrl = cover,
            description = description,
            chapters = chapters,
        )
    }

    internal fun parseChapters(
        doc: Document,
        dramaId: Int,
        stateText: String,
        url: String,
    ): List<ContentChapter> {
        val grid = doc.getElementById("nineEpisodeGrid") ?: doc.selectFirst("#nineEpisodeGrid")
        val chapters = TreeMap<Int, ContentChapter>()
        if (grid != null) {
            for (anchor in grid.select("a[href]")) {
                val href = anchor.attr("href").trim()
                val match = VIDEO_PATH_REGEX.find(href) ?: continue
                val videoId = match.groupValues[1].toIntOrNull() ?: continue
                if (videoId != dramaId) continue
                val episode = match.groupValues[2].toIntOrNull() ?: 1
                if (episode <= 0) continue
                val numberHint = anchor.selectFirst("b")?.text()?.trim()?.toIntOrNull()
                if (numberHint != null && numberHint != episode) continue
                val titleHint = EPISODE_TITLE_REGEX.find(anchor.attr("title"))
                    ?.groupValues?.get(1)?.toIntOrNull()
                if (titleHint != null && titleHint != episode) continue
                val path = chapterPath(dramaId, episode)
                chapters.putIfAbsent(
                    episode,
                    ContentChapter(
                        id = generateUid(path),
                        title = "第${episode}集",
                        number = episode.toFloat(),
                        volume = 0,
                        url = path,
                        scanlator = null,
                        uploadDate = 0L,
                        branch = null,
                        source = source,
                    ),
                )
            }
        }
        if (chapters.isNotEmpty()) return chapters.values.toList()
        if (stateText.contains("单片上线")) {
            val path = chapterPath(dramaId, 1)
            return listOf(
                ContentChapter(
                    id = generateUid(path),
                    title = "第1集",
                    number = 1f,
                    volume = 0,
                    url = path,
                    scanlator = null,
                    uploadDate = 0L,
                    branch = null,
                    source = source,
                ),
            )
        }
        throw ParseException("黄豆短剧: 详情页缺少分集列表", url)
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val ref = episodeRefOf(chapter.url)
            ?: throw ParseException("黄豆短剧: 无法从章节地址解析作品和集数", chapter.url)
        val url = "https://$domain${playPath(ref.first, ref.second)}"
        val response = webClient.httpPost(url.toHttpUrl(), JSONObject(), getApiHeaders())
        return listOf(parsePlaybackResponse(response.parseJson(), chapter, ref.first, ref.second, url))
    }

    internal fun parsePlaybackResponse(
        json: JSONObject,
        chapter: ContentChapter,
        videoId: Int,
        episode: Int,
        url: String,
    ): ContentPage {
        val status = json.intField("status")
            ?: throw ParseException("黄豆短剧: 播放接口缺少 status 字段", url)
        if (status != 1) {
            val message = json.stringField("msg") ?: "视频不存在或不可播放"
            if (status == 0) throw NotFoundException(message, url)
            throw ParseException("黄豆短剧: 播放接口返回失败状态 status=$status", url)
        }
        val data = json.optJSONObject("data")
            ?: throw ParseException("黄豆短剧: 播放接口缺少 data 字段", url)
        val returnedId = data.longField("id")
            ?: throw ParseException("黄豆短剧: 播放接口缺少 data.id 字段", url)
        if (returnedId != videoId.toLong()) {
            throw ParseException("黄豆短剧: 播放接口返回的作品编号与请求不匹配", url)
        }
        val returnedEpisode = data.intField("n") ?: data.intField("ep")
            ?: throw ParseException("黄豆短剧: 播放接口缺少 data.n 字段", url)
        if (returnedEpisode != episode) {
            throw ParseException("黄豆短剧: 播放接口返回的集数与请求不匹配", url)
        }
        val manifestMethod = data.stringField("manifest_method")
            ?: throw ParseException("黄豆短剧: 播放接口缺少 manifest_method 字段", url)
        if (!manifestMethod.equals("GET", ignoreCase = true)) {
            throw ParseException("黄豆短剧: 不支持的播放清单请求方式 manifest_method=$manifestMethod", url)
        }
        val streams = data.optJSONObject("streams")
            ?: throw ParseException("黄豆短剧: 播放接口缺少 streams 字段", url)
        val streamUrl = streams.stringField("main")
            ?: throw ParseException("黄豆短剧: 播放接口缺少 streams.main 字段", url)
        if (streamUrl.toHttpUrlOrNull() == null) {
            throw ParseException("黄豆短剧: streams.main 不是有效的播放地址", url)
        }
        val cdn = data.optJSONObject("cdn")
            ?: throw ParseException("黄豆短剧: 播放接口缺少 cdn 字段", url)
        val m3u8Enabled = cdn.booleanField("m3u8Enabled")
            ?: throw ParseException("黄豆短剧: 播放接口缺少 cdn.m3u8Enabled 字段", url)
        val headers = LinkedHashMap<String, String>()
        headers["User-Agent"] = config[userAgentKey]
        headers["Referer"] = "https://$domain/"
        if (m3u8Enabled) {
            val authKey = cdn.stringField("authKey")
                ?: throw ParseException("黄豆短剧: 播放接口缺少 cdn.authKey 字段", url)
            if (authKey != "x-cdn-auth") {
                throw ParseException("黄豆短剧: 不支持的 cdn.authKey=$authKey", url)
            }
            val authValue = cdn.rawStringField("authValue")
                ?.takeIf { it.isNotEmpty() }
                ?: throw ParseException("黄豆短剧: 播放接口缺少 cdn.authValue 字段", url)
            if (authValue.any { it.isWhitespace() || it.isISOControl() }) {
                throw ParseException("黄豆短剧: cdn.authValue 字段格式无效", url)
            }
            val app = cdn.stringField("app")
                ?: throw ParseException("黄豆短剧: 播放接口缺少 cdn.app 字段", url)
            if (!APP_REGEX.matches(app)) {
                throw ParseException("黄豆短剧: cdn.app 字段格式无效", url)
            }
            headers[authKey] = authValue
            headers["x-cdn-app"] = app
        }
        return ContentPage(
            id = generateUid("${chapter.id}:stream"),
            url = streamUrl,
            preview = null,
            headers = headers,
            source = source,
        )
    }

    override fun intercept(chain: Interceptor.Chain): Response =
        HuangguoImageDecoder.decodeResponse(chain.proceed(chain.request()))

    override suspend fun isAuthorized(): Boolean {
        val now = System.currentTimeMillis()
        return context.cookieJar.getCookies(domain).any {
            it.name == "_USER_TOKEN_" && it.value.isNotBlank() && it.expiresAt > now
        }
    }

    override suspend fun getUsername(): String {
        if (!isAuthorized()) throw AuthRequiredException(source)
        val url = "https://$domain/api/account/me"
        val json = webClient.httpGet(url.toHttpUrl(), getApiHeaders()).parseJson()
        val status = json.intField("status")
            ?: throw ParseException("黄豆短剧: 账号接口缺少 status 字段", url)
        if (status != 1) throw AuthRequiredException(source)
        val data = json.optJSONObject("data")
            ?: throw ParseException("黄豆短剧: 账号接口缺少 data 字段", url)
        val user = data.optJSONObject("user") ?: data
        val username = listOf("name", "nickname", "username")
            .firstNotNullOfOrNull { user.stringField(it) }
            ?: throw ParseException("黄豆短剧: 账号接口缺少用户名字段", url)
        return username
    }

    override suspend fun login(username: String, password: String): Boolean {
        val url = "https://$domain/api/account/loginByPassword"
        val payload = JSONObject()
            .put("username", username)
            .put("password", password)
        val json = webClient.httpPost(url.toHttpUrl(), payload, getApiHeaders()).parseJson()
        if (json.intField("status") != 1) return false
        val data = json.optJSONObject("data")
        val token = data?.stringField("token")
        if (token != null) {
            context.cookieJar.insertCookies(domain, "_USER_TOKEN_=$token; Path=/; HttpOnly")
        }
        return true
    }

    internal fun parseFilterOptions(doc: Document, url: String): ContentListFilterOptions {
        val channelTags = CHANNELS.map { ContentTag(it.title, it.key, source) }
        val groups = ArrayList<ContentTagGroup>()
        val allTags = LinkedHashSet<ContentTag>()
        val seenKeys = HashSet<String>()
        channelTags.forEach { tag ->
            allTags += tag
            seenKeys += tag.key
        }
        groups += ContentTagGroup("频道", channelTags.toSet())
        for (board in doc.select("section.tag-board")) {
            if (allTags.size >= MAX_FILTER_TAGS) break
            val title = (board.selectFirst("header h2") ?: board.selectFirst("h2"))
                ?.text()?.trim()?.takeIf { it.isNotEmpty() }
                ?: "标签"
            val boardTags = LinkedHashSet<ContentTag>()
            val links = board.select("ol.tag-board-list li a[href]").ifEmpty {
                board.select("a[href]")
            }
            for (link in links) {
                if (allTags.size >= MAX_FILTER_TAGS) break
                val slug = tagSlugOf(link.attr("href")) ?: continue
                val name = link.selectFirst(".tag-board-name")?.text()?.trim()?.takeIf { it.isNotEmpty() }
                    ?: link.ownText().trim().takeIf { it.isNotEmpty() }
                    ?: link.text().trim()
                if (name.isEmpty()) continue
                val tag = ContentTag(name, slug, source)
                if (seenKeys.add(slug)) {
                    boardTags += tag
                    allTags += tag
                }
            }
            if (boardTags.isNotEmpty()) {
                groups += ContentTagGroup(title, boardTags)
            }
        }
        if (groups.size <= 1) {
            throw ParseException("黄豆短剧: 标签页缺少标签分组", url)
        }
        return ContentListFilterOptions(
            availableTags = allTags,
            tagGroups = groups,
            availableContentRating = EnumSet.of(ContentRating.ADULT),
            availableContentTypes = EnumSet.of(ContentType.HENTAI_VIDEO),
        )
    }

    internal fun detailPath(url: String): String {
        val dramaId = dramaIdOf(url)
            ?: throw ParseException("黄豆短剧: 无法从地址解析作品编号", url)
        return "/drama/$dramaId"
    }

    internal fun dramaIdOf(url: String): Int? =
        DRAMA_ID_REGEX.find(url)?.groupValues?.get(1)?.toIntOrNull()

    internal fun chapterPath(videoId: Int, episode: Int): String =
        if (episode <= 1) "/video/$videoId/" else "/video/$videoId/$episode/"

    internal fun playPath(videoId: Int, episode: Int): String =
        "/api/videos/$videoId/episodes/$episode/playback"

    internal fun episodeRefOf(url: String): Pair<Int, Int>? {
        PLAYBACK_PATH_REGEX.find(url)?.let { match ->
            val videoId = match.groupValues[1].toIntOrNull()
            val episode = match.groupValues[2].toIntOrNull()
            if (videoId != null && videoId > 0 && episode != null && episode > 0) {
                return videoId to episode
            }
        }
        VIDEO_PATH_REGEX.find(url)?.let { match ->
            val videoId = match.groupValues[1].toIntOrNull()
            val episode = match.groupValues[2].toIntOrNull() ?: 1
            if (videoId != null && videoId > 0 && episode > 0) {
                return videoId to episode
            }
        }
        return null
    }

    internal fun normalizeCover(raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return null
        if (value.startsWith("data:", ignoreCase = true)) return null
        val absolute = when {
            value.startsWith("//") -> "https:$value"
            value.startsWith("https://") || value.startsWith("http://") -> value
            else -> return null
        }
        if (absolute.contains("/static/web/images/") || absolute.contains("drama-loading.png")) {
            return null
        }
        return absolute.substringBefore('?').substringBefore('#')
    }

    private fun fragmentUrl(page: Int, order: SortOrder, channel: Channel): String =
        "https://$domain/api/list/fragment?scope=ninechannel&key=${channel.key}" +
            "&sort=${sortParam(order)}&page=$page"

    private fun tagUrl(slug: String, page: Int): String =
        if (page <= 1) {
            "https://$domain/tag/$slug/"
        } else {
            "https://$domain/tag/$slug/$page/"
        }

    private fun searchUrl(query: String, page: Int): String {
        val encoded = query.urlEncoded().replace("+", "%20")
        return if (page <= 1) {
            "https://$domain/search/video/$encoded/"
        } else {
            "https://$domain/search/video/$encoded/$page/"
        }
    }

    private fun sortParam(order: SortOrder): String = when (order) {
        SortOrder.POPULARITY -> "hot"
        SortOrder.RATING -> "score"
        SortOrder.ADDED -> "collect"
        else -> "new"
    }

    private fun channelOf(tag: ContentTag): Channel? {
        val key = tag.key.trim()
        CHANNELS.firstOrNull { it.key == key || it.pathSlug == key }?.let { return it }
        val title = normalizeChannelTitle(tag.title)
        return CHANNELS.firstOrNull { normalizeChannelTitle(it.title) == title }
    }

    private fun channelOfHref(href: String): Channel? {
        val slug = CHANNEL_PATH_REGEX.find(href)?.groupValues?.get(1) ?: return null
        return CHANNELS.firstOrNull { it.pathSlug == slug }
    }

    private fun normalizeChannelTitle(value: String): String =
        value.lowercase(Locale.ROOT).replace(WHITESPACE_REGEX, "")

    private fun tagsFromCard(card: Element): Set<ContentTag> {
        val meta = card.select(".card-info p").firstOrNull { !it.hasClass("card-desc") } ?: return emptySet()
        val metaText = meta.clone().apply { select("span").remove() }.text()
        val channelTitle = metaText.split('·').firstOrNull()?.trim().orEmpty()
        if (channelTitle.isEmpty()) return emptySet()
        val normalized = normalizeChannelTitle(channelTitle)
        val channel = CHANNELS.firstOrNull { normalizeChannelTitle(it.title) == normalized }
            ?: return emptySet()
        return setOf(ContentTag(channel.title, channel.key, source))
    }

    private fun parseDetailTags(doc: Document): Set<ContentTag> {
        val container = doc.selectFirst(".detail-tags") ?: return emptySet()
        val result = LinkedHashMap<String, ContentTag>()
        for (anchor in container.select("a[href]")) {
            val href = anchor.attr("href").trim()
            val channel = channelOfHref(href)
            if (channel != null) {
                result.putIfAbsent(channel.key, ContentTag(channel.title, channel.key, source))
                continue
            }
            val slug = tagSlugOf(href)
            if (slug != null && TAG_SLUG_VALUE_REGEX.matches(slug)) {
                val title = anchor.text().trim().ifEmpty { slug }
                result.putIfAbsent(slug, ContentTag(title, slug, source))
            }
        }
        return result.values.toSet()
    }

    private fun coverFrom(root: Element): String? {
        val image = root.selectFirst(".detail-cover img.poster-img")
            ?: root.selectFirst("img.poster-img")
            ?: root.selectFirst(".detail-cover img")
            ?: root.selectFirst("img[data-src]")
        val dataSrc = image?.attr("data-src")?.trim().orEmpty()
        val raw = if (dataSrc.isNotEmpty()) dataSrc else image?.attr("src")?.trim().orEmpty()
        return raw.takeIf { it.isNotEmpty() }
    }

    private fun parseRating(text: String?): Float {
        val value = text?.let { RATING_REGEX.find(it)?.groupValues?.get(1) }?.toFloatOrNull()
            ?: return RATING_UNKNOWN
        if (value <= 0f) return RATING_UNKNOWN
        return (value / 10f).coerceIn(0f, 1f)
    }

    private fun parseState(text: String?): ContentState? {
        val value = text?.trim().orEmpty()
        if (value.isEmpty()) return null
        return when {
            value.contains("完结") || value.contains("全集") || value.contains("单片上线") ->
                ContentState.FINISHED
            value.contains("更新") || value.contains("连载") -> ContentState.ONGOING
            else -> null
        }
    }

    private fun searchTokens(query: String): List<String> =
        normalizeSearchText(query).split(' ').filter { it.isNotEmpty() }

    private fun normalizeSearchText(value: String): String =
        value.lowercase(Locale.ROOT).replace(WHITESPACE_REGEX, " ").trim()

    private fun tagSlugOf(value: String): String? {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return null
        return TAG_HREF_REGEX.find(trimmed)?.groupValues?.get(1)
            ?: trimmed.trim('/').takeIf { TAG_SLUG_VALUE_REGEX.matches(it) }
    }

    private fun JSONObject.stringField(name: String): String? {
        if (!has(name) || isNull(name)) return null
        return when (val value = opt(name)) {
            is String -> value.trim().takeIf { it.isNotEmpty() }
            is Number -> value.toString()
            else -> null
        }
    }

    private fun JSONObject.rawStringField(name: String): String? {
        if (!has(name) || isNull(name)) return null
        return when (val value = opt(name)) {
            is String -> value
            is Number -> value.toString()
            else -> null
        }
    }

    private fun JSONObject.intField(name: String): Int? = stringField(name)?.toIntOrNull()

    private fun JSONObject.longField(name: String): Long? = stringField(name)?.toLongOrNull()

    private fun JSONObject.booleanField(name: String): Boolean? = when (val value = opt(name)) {
        is Boolean -> value
        is String -> when (value.trim().lowercase(Locale.ROOT)) {
            "true", "1" -> true
            "false", "0" -> false
            else -> null
        }
        else -> null
    }

    private data class Channel(
        val key: String,
        val title: String,
        val pathSlug: String,
    )

    private data class CachedFilterOptions(
        val domain: String,
        val options: ContentListFilterOptions,
        val loadedAt: Long,
    )

    private companion object {
        const val MAX_FILTER_TAGS = 120
        const val FILTER_OPTIONS_TTL_MS = 10 * 60 * 1000L
        val CHANNELS = listOf(
            Channel(key = "duanju", title = "AI短剧", pathSlug = "ai-duanju"),
            Channel(key = "dongman-sm", title = "AI漫剧", pathSlug = "ai-manju"),
            Channel(key = "videos", title = "AI魔改", pathSlug = "ai-mogai"),
            Channel(key = "zhibo-huifang", title = "AI美女", pathSlug = "ai-meinv"),
        )

        val WHITESPACE_REGEX = Regex("""[\s\u00A0\u3000]+""")
        val RATING_REGEX = Regex("""(\d+(?:\.\d+)?)""")
        val EPISODE_TITLE_REGEX = Regex("""第\s*(\d+)\s*集""")
        val APP_REGEX = Regex("""[0-9]{1,12}""")
        val TAG_SLUG_VALUE_REGEX = Regex("""[A-Za-z0-9_-]+""")
        val DRAMA_ID_REGEX = Regex("""/drama/(\d+)(?:[/?#]|$)""")
        val TAG_HREF_REGEX = Regex("""/tag/([^/?#]+)(?:/|$|[?#])""")
        val CHANNEL_PATH_REGEX = Regex("""/(ai-duanju|ai-manju|ai-mogai|ai-meinv)(?:/|$|[?#])""")
        val VIDEO_PATH_REGEX = Regex("""(?:^|/)video/(\d+)(?:/(\d+))?/?(?:[?#]|$)""")
        val PLAYBACK_PATH_REGEX = Regex("""/api/videos/(\d+)/episodes/(\d+)/playback/?(?:[?#]|$)""")
    }
}
