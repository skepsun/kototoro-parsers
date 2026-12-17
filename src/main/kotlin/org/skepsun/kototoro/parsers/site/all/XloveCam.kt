package org.skepsun.kototoro.parsers.site.all

import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentSourceParser
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.core.PagedContentParser
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.*
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid
import org.skepsun.kototoro.parsers.util.json.getBooleanOrDefault
import org.skepsun.kototoro.parsers.util.json.getStringOrNull
import org.skepsun.kototoro.parsers.util.parseHtml
import org.skepsun.kototoro.parsers.util.parseJson
import org.skepsun.kototoro.parsers.util.urlEncoded
import java.util.EnumSet
import java.util.Locale

/**
 * XloveCam 成人直播解析器。
 *
 * 站点: https://www.xlovecam.com/
 * 最后验证: 2026-12-17
 *
 * 协议要点：
 * - 列表/搜索使用公开的 `POST /en/performerAction/onlineList/`，`config[nickname]` 是服务端
 *   昵称搜索；搜索只认关键字与排序，标签筛选会被服务端忽略，因此搜索分支不发送筛选参数，
 *   并在解析时再次过滤只保留公开免费直播；
 * - 列表默认包含 private（showType=2）与 offline（showType=3）房间。站点筛选参数
 *   `config[filter][2][]=1`（Chat type = Free chat）能只返回公开免费直播，浏览与筛选时若
 *   未显式选择 Chat type 则自动附带；仍逐条校验 `showType == 1` 且存在公开 HLS 播放地址；
 * - 排序、分类等 16 组筛选项来自首页 `script#app-data` 的 `online.filter.data`，标签 key
 *   优先使用站点稳定 slug 路径（例如 `/en/models/blond/`），没有可用 slug 时使用
 *   `<groupId>:<itemId>`；
 * - 详情页（在线/离线）从 `script#app-data` 读取房间状态与公开流地址；公开直播流只接受
 *   免费公开（showType=1、isInFreeShow 不为 false）的房间，private/VIP/离线房间不绕过权限；
 * - 公开列表、搜索、筛选、详情和公开直播流均无需登录；账号体系只涉及收藏、私有/付费房间等
 *   受限能力。按不绕过权限的要求，不实现 [org.skepsun.kototoro.parsers.ContentParserAuthProvider]。
 */
@ContentSourceParser("XLOVECAM", "XloveCam", "", type = ContentType.HENTAI_VIDEO)
internal class XloveCam(context: ContentLoaderContext) : PagedContentParser(
    context = context,
    source = ContentParserSource.XLOVECAM,
    pageSize = PAGE_SIZE,
) {

    override val configKeyDomain = ConfigKey.Domain("www.xlovecam.com", "xlovecam.com")

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override fun getRequestHeaders(): Headers = super.getRequestHeaders().newBuilder()
        .add("Accept", "application/json, text/javascript, */*; q=0.01")
        .add("Accept-Language", "en-US,en;q=0.9")
        .add("Referer", "https://$domain/en/")
        .add("Origin", "https://$domain")
        .add("X-Requested-With", "XMLHttpRequest")
        .build()

    private fun htmlHeaders(): Headers = getRequestHeaders().newBuilder()
        .removeAll("X-Requested-With")
        .add("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        .build()

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.POPULARITY,
        SortOrder.POPULARITY_WEEK,
        SortOrder.RATING,
        SortOrder.NEWEST,
        SortOrder.UPDATED,
        SortOrder.ALPHABETICAL,
        SortOrder.POPULARITY_MONTH,
        SortOrder.RATING_ASC,
        SortOrder.POPULARITY_YEAR,
    )

    override val defaultSortOrder: SortOrder
        get() = SortOrder.POPULARITY

    override val filterCapabilities: ContentListFilterCapabilities
        get() = ContentListFilterCapabilities(
            isMultipleTagsSupported = true,
            isTagsExclusionSupported = false,
            isSearchSupported = true,
            isSearchWithFiltersSupported = false,
            isYearSupported = false,
            isYearRangeSupported = false,
            isOriginalLocaleSupported = false,
            isAuthorSearchSupported = false,
        )

    @Volatile
    private var cachedCatalog: FilterCatalog? = null

    // 直播列表会随时上下播，终止页缓存必须有 TTL 与容量上限，并在第一页重载时主动失效。
    private val terminalPages = LinkedHashMap<String, TerminalEntry>(16, 0.75f, true)

    internal var cacheClock: () -> Long = { System.currentTimeMillis() }

    override suspend fun getFilterOptions(): ContentListFilterOptions {
        cachedCatalog?.let { return it.options }
        return loadFilterCatalog().options
    }

    internal fun filterOptionsUrl(): String = "https://$domain/en/"

    internal fun listUrl(rawOffset: Int): String =
        "https://$domain/en/performerAction/onlineList/?x-req=1&x-off-s=$rawOffset"

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        if (page < 1) return emptyList()
        val sortId = sortIdFor(order)
        val query = filter.query?.trim().orEmpty()
        if (query.isNotEmpty()) {
            // 站点搜索忽略标签筛选，只发送关键字与排序。
            val signature = searchSignature(query, sortId)
            if (isTerminal(signature, page)) return emptyList()
            val rawOffset = (page - 1) * PAGE_SIZE
            val requestUrl = listUrl(rawOffset)
            val payload = buildPayload(
                query = query,
                sortId = sortId,
                groups = emptyMap(),
                rawOffset = rawOffset,
            )
            val json = fetchListJson(requestUrl, payload)
            return parseListResponse(json, requestUrl, page, signature)
        }
        if (filter.tagsExclude.isNotEmpty()) return emptyList()
        val selected = resolveFilterTags(filter.tags) ?: return emptyList()
        val groups = LinkedHashMap<Int, MutableSet<Int>>()
        selected.forEach { selection ->
            groups.getOrPut(selection.groupId) { linkedSetOf() }.add(selection.itemId)
        }
        if (!groups.containsKey(CHAT_TYPE_GROUP_ID)) {
            groups[CHAT_TYPE_GROUP_ID] = linkedSetOf(FREE_CHAT_ITEM_ID)
        }
        val signature = filterSignature(sortId, groups)
        if (isTerminal(signature, page)) return emptyList()
        val rawOffset = (page - 1) * PAGE_SIZE
        val requestUrl = listUrl(rawOffset)
        val payload = buildPayload(
            query = "",
            sortId = sortId,
            groups = groups,
            rawOffset = rawOffset,
        )
        val json = fetchListJson(requestUrl, payload)
        return parseListResponse(json, requestUrl, page, signature)
    }

    private suspend fun loadFilterCatalog(): FilterCatalog {
        cachedCatalog?.let { return it }
        val url = filterOptionsUrl()
        val doc = fetchHtml(url)
        val json = parseAppData(doc, url)
        val catalog = try {
            buildFilterCatalog(json, url)
        } catch (e: JSONException) {
            throw ParseException(
                shortMessage = "XloveCam: invalid filter JSON: ${e.message ?: e.javaClass.simpleName}",
                url = url,
                cause = e,
            )
        }
        cachedCatalog = catalog
        return catalog
    }

    private fun buildFilterCatalog(root: JSONObject, url: String): FilterCatalog {
        val online = root.optJSONObject("online")
            ?: throw ParseException("XloveCam: app-data missing online", url)
        val filter = online.optJSONObject("filter")
            ?: throw ParseException("XloveCam: app-data missing online.filter", url)
        val data = filter.optJSONArray("data")
            ?: throw ParseException("XloveCam: app-data missing online.filter.data", url)

        val rawGroups = ArrayList<RawFilterGroup>(data.length())
        val uriCounts = HashMap<String, Int>()
        for (groupIndex in 0 until data.length()) {
            val group = data.optJSONObject(groupIndex) ?: continue
            val groupId = group.intOrNull("id")?.takeIf { it > 0 } ?: continue
            val groupTitle = group.getStringOrNull("title")
                ?.let { org.jsoup.parser.Parser.unescapeEntities(it, false).trim() }
                ?.takeIf { it.isNotEmpty() }
                ?: "Filter $groupId"
            val itemList = group.optJSONArray("itemList") ?: continue
            val items = ArrayList<RawFilterItem>(itemList.length())
            for (itemIndex in 0 until itemList.length()) {
                val item = itemList.optJSONObject(itemIndex) ?: continue
                val itemId = item.intOrNull("id")?.takeIf { it > 0 } ?: continue
                // 解析器只接入免费公开直播，其它 Chat type（Private shows 等）必为空结果。
                if (groupId == CHAT_TYPE_GROUP_ID && itemId != FREE_CHAT_ITEM_ID) continue
                val rawTitle = item.getStringOrNull("title")?.trim().orEmpty()
                if (rawTitle.isEmpty()) continue
                val title = org.jsoup.parser.Parser.unescapeEntities(rawTitle, false).trim()
                if (title.isEmpty()) continue
                val uri = normalizeFilterUri(item.getStringOrNull("uri"))
                if (uri != null) {
                    uriCounts[uri] = (uriCounts[uri] ?: 0) + 1
                }
                items += RawFilterItem(groupId, itemId, title, uri)
            }
            if (items.isNotEmpty()) {
                rawGroups += RawFilterGroup(groupTitle, items)
            }
        }

        val availableTags = LinkedHashSet<ContentTag>()
        val tagGroups = ArrayList<ContentTagGroup>(rawGroups.size)
        val byKey = HashMap<String, FilterSelection>()
        val byUri = HashMap<String, FilterSelection>()
        val byAlias = HashMap<String, FilterSelection>()
        for (rawGroup in rawGroups) {
            val groupTags = LinkedHashSet<ContentTag>()
            for (item in rawGroup.items) {
                val key = if (item.uri != null && uriCounts[item.uri] == 1) {
                    item.uri
                } else {
                    "${item.groupId}:${item.id}"
                }
                val selection = FilterSelection(
                    groupId = item.groupId,
                    itemId = item.id,
                    title = item.title,
                    key = key,
                    uri = item.uri,
                )
                byKey[key] = selection
                byAlias["${item.groupId}:${item.id}"] = selection
                if (item.uri != null) {
                    byUri.putIfAbsent(item.uri, selection)
                }
                val tag = ContentTag(title = item.title, key = key, source = source)
                groupTags += tag
                availableTags += tag
            }
            if (groupTags.isNotEmpty()) {
                tagGroups += ContentTagGroup(
                    title = rawGroup.title,
                    tags = groupTags,
                    isExclusive = false,
                )
            }
        }
        val options = ContentListFilterOptions(
            availableTags = availableTags,
            tagGroups = tagGroups,
            availableStates = emptySet(),
            availableContentRating = EnumSet.of(ContentRating.ADULT),
            availableContentTypes = EnumSet.of(ContentType.HENTAI_VIDEO),
            availableDemographics = emptySet(),
            availableLocales = emptySet(),
        )
        return FilterCatalog(
            options = options,
            byKey = byKey,
            byUri = byUri,
            byAlias = byAlias,
        )
    }

    private suspend fun resolveFilterTags(tags: Set<ContentTag>): List<FilterSelection>? {
        if (tags.isEmpty()) return emptyList()
        val catalog = cachedCatalog ?: loadFilterCatalog()
        val result = ArrayList<FilterSelection>(tags.size)
        for (tag in tags) {
            val key = tag.key.trim()
            val selection = catalog.byKey[key] ?: catalog.byAlias[key] ?: return null
            result += selection
        }
        return result
    }

    private fun searchSignature(query: String, sortId: Int): String =
        "q=$query|s=$sortId"

    private fun filterSignature(sortId: Int, groups: Map<Int, Set<Int>>): String {
        val sb = StringBuilder("q=|s=").append(sortId).append("|f=")
        for ((groupId, itemIds) in groups.toSortedMap()) {
            sb.append(groupId).append(':').append(itemIds.sorted().joinToString(",")).append(';')
        }
        return sb.toString()
    }

    private fun isTerminal(signature: String, page: Int): Boolean = synchronized(terminalPages) {
        if (page <= 1) {
            terminalPages.remove(signature)
            return false
        }
        val entry = terminalPages[signature] ?: return false
        if (cacheClock() >= entry.expiresAt) {
            terminalPages.remove(signature)
            return false
        }
        entry.terminalPage < page
    }

    private fun markTerminal(signature: String, page: Int) {
        synchronized(terminalPages) {
            val now = cacheClock()
            if (!terminalPages.containsKey(signature)) {
                val iterator = terminalPages.entries.iterator()
                while (iterator.hasNext()) {
                    if (now >= iterator.next().value.expiresAt) {
                        iterator.remove()
                    }
                }
                while (terminalPages.size >= MAX_TERMINAL_ENTRIES) {
                    terminalPages.remove(terminalPages.keys.first())
                }
            }
            terminalPages[signature] = TerminalEntry(page, now + TERMINAL_TTL_MILLIS)
        }
    }

    private fun buildPayload(
        query: String,
        sortId: Int,
        groups: Map<Int, Set<Int>>,
        rawOffset: Int,
    ): String {
        val pairs = ArrayList<Pair<String, String>>(16)
        pairs += "config[nickname]" to query
        pairs += "config[favorite]" to "0"
        pairs += "config[recent]" to "0"
        pairs += "config[vip]" to "0"
        pairs += "config[sort][id]" to sortId.toString()
        for ((groupId, itemIds) in groups.toSortedMap()) {
            for (itemId in itemIds.sorted()) {
                pairs += "config[filter][$groupId][]" to itemId.toString()
            }
        }
        pairs += "offset[from]" to rawOffset.toString()
        pairs += "offset[length]" to PAGE_SIZE.toString()
        pairs += "origin" to "void"
        pairs += "stat" to "0"
        return pairs.joinToString("&") { (key, value) ->
            "${key.urlEncoded()}=${value.urlEncoded()}"
        }
    }

    private suspend fun fetchListJson(url: String, payload: String): JSONObject {
        val response = webClient.httpPost(url.toHttpUrl(), payload, getRequestHeaders())
        return try {
            response.parseJson()
        } catch (e: JSONException) {
            throw ParseException(
                shortMessage = "XloveCam: invalid list JSON: ${e.message ?: e.javaClass.simpleName}",
                url = url,
                cause = e,
            )
        }
    }

    private fun parseListResponse(
        json: JSONObject,
        url: String,
        page: Int,
        signature: String,
    ): List<Content> {
        val content = json.optJSONObject("content")
            ?: throw ParseException("XloveCam: list response missing content", url)
        val performerList = content.optJSONArray("performerList")
            ?: throw ParseException("XloveCam: list response missing performerList", url)
        val hasMore = content.getBooleanOrDefault("moreItemAvailable", false)
        val result = ArrayList<Content>(performerList.length())
        for (index in 0 until performerList.length()) {
            val item = performerList.optJSONObject(index) ?: continue
            val contentItem = item.toListContent() ?: continue
            result += contentItem
        }
        if (performerList.length() == 0 || !hasMore) {
            markTerminal(signature, page)
        }
        return result
    }

    private fun JSONObject.toListContent(): Content? {
        if (intOrNull("showType") != PUBLIC_SHOW_TYPE) return null
        val performerId = intOrNull("id")?.takeIf { it > 0 } ?: return null
        val nickname = getStringOrNull("nickname")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (httpUrlOrNull(getStringOrNull("hlsPlaylist")) == null) return null
        val cover = httpUrlOrNull(getStringOrNull("profileImg"))
        val path = modelPath(nickname)
        return Content(
            id = generateUid("model/$performerId"),
            title = nickname,
            altTitles = emptySet(),
            url = path,
            publicUrl = "https://$domain$path",
            rating = normalizeRating(doubleOrNull("rating")),
            contentRating = ContentRating.ADULT,
            coverUrl = cover,
            tags = emptySet(),
            state = ContentState.ONGOING,
            authors = setOf(nickname),
            largeCoverUrl = cover,
            description = null,
            chapters = null,
            source = source,
        )
    }

    override suspend fun getDetails(manga: Content): Content {
        val relativePath = normalizeModelPath(manga.url)
            ?: manga.title.trim().takeIf { it.isNotEmpty() }?.let { modelPath(it) }
            ?: throw ParseException("XloveCam: invalid model url", manga.url)
        val requestUrl = "https://$domain$relativePath"
        val doc = fetchHtml(requestUrl)
        val appData = parseAppData(doc, requestUrl)
        val room = parseRoom(appData, requestUrl)
        val performer = room.performer
        val bio = room.bio
        val bioCommon = bio?.optJSONObject("performerCommon")
        val openGraph = bio?.optJSONObject("openGraph")
        val cover = firstHttpUrl(
            performer.getStringOrNull("profileImg"),
            bioCommon?.getStringOrNull("profilePhotoUrl"),
            openGraph?.optJSONObject("image")?.getStringOrNull("source"),
            bio?.optJSONObject("simpleProfilePic")?.getStringOrNull("url"),
            doc.selectFirst("meta[property=og:image]")?.attr("content"),
        ) ?: manga.coverUrl
        val description = bioCommon?.getStringOrNull("description")?.trim()?.takeIf { it.isNotEmpty() }
            ?: doc.selectFirst("#bioProfileData .performer-description")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: doc.selectFirst("#bioProfileData .performer-description-extra")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: manga.description
        val siteRating = listOfNotNull(
            performer.doubleOrNull("ratingNote"),
            performer.doubleOrNull("rating"),
            performer.optJSONObject("streamInfo")?.doubleOrNull("rating"),
        ).firstOrNull { it.isFinite() && it > 0.0 }
        val tags = collectDetailTags(doc, room, appData, requestUrl).ifEmpty { manga.tags }
        val chapterTitle = when {
            !room.isOnline -> "Offline"
            room.isPlayable -> "Live"
            else -> "Private"
        }
        val state = when {
            !room.isOnline -> ContentState.FINISHED
            room.isPlayable -> ContentState.ONGOING
            else -> ContentState.RESTRICTED
        }
        val chapter = ContentChapter(
            id = generateUid("model/${room.performerId}/live"),
            title = chapterTitle,
            number = 1f,
            volume = 0,
            url = relativePath,
            scanlator = null,
            uploadDate = 0L,
            branch = null,
            source = source,
        )
        val base = if (manga.publicUrl.isBlank()) {
            manga.copy(publicUrl = "https://$domain$relativePath")
        } else {
            manga
        }
        return base.copy(
            title = room.nickname,
            rating = normalizeRating(siteRating),
            contentRating = ContentRating.ADULT,
            coverUrl = cover,
            tags = tags,
            state = state,
            authors = setOf(room.nickname),
            largeCoverUrl = cover,
            description = description,
            chapters = listOf(chapter),
        )
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val relativePath = normalizeModelPath(chapter.url)
            ?: throw ParseException("XloveCam: invalid model chapter url", chapter.url)
        val requestUrl = "https://$domain$relativePath"
        val doc = fetchHtml(requestUrl)
        val appData = parseAppData(doc, requestUrl)
        val room = parseRoom(appData, requestUrl)
        if (!room.isOnline) {
            throw ParseException("XloveCam: room is offline, stream unavailable", requestUrl)
        }
        if (room.restricted) {
            throw ParseException("XloveCam: room is not public (private or paid show), playback not allowed", requestUrl)
        }
        val streamUrl = room.streamUrl
            ?: throw ParseException("XloveCam: public live stream URL is missing", requestUrl)
        return listOf(
            ContentPage(
                id = generateUid("model/${room.performerId}/live/stream"),
                url = streamUrl,
                preview = null,
                headers = mapOf(
                    "User-Agent" to config[userAgentKey],
                    "Referer" to "https://$domain/",
                    "Origin" to "https://$domain",
                ),
                source = source,
            ),
        )
    }

    private suspend fun fetchHtml(url: String): Document =
        webClient.httpGet(url.toHttpUrl(), htmlHeaders()).parseHtml()

    private fun parseAppData(doc: Document, url: String): JSONObject {
        val script = doc.selectFirst("script#app-data")
            ?: throw ParseException("XloveCam: response missing app-data", url)
        val raw = script.data().trim()
        if (raw.isEmpty()) {
            throw ParseException("XloveCam: app-data is empty", url)
        }
        return try {
            JSONObject(raw)
        } catch (e: JSONException) {
            throw ParseException(
                shortMessage = "XloveCam: invalid app-data JSON: ${e.message ?: e.javaClass.simpleName}",
                url = url,
                cause = e,
            )
        }
    }

    private fun parseRoom(appData: JSONObject, url: String): RoomInfo {
        val bio = appData.optJSONObject("bioPageData")
        val performer = bio?.optJSONObject("performer") ?: appData.optJSONObject("performer")
            ?: throw ParseException("XloveCam: detail response missing performer", url)
        val performerId = performer.intOrNull("id")?.takeIf { it > 0 }
            ?: throw ParseException("XloveCam: detail response missing performer id", url)
        val nickname = performer.getStringOrNull("nickname")?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw ParseException("XloveCam: detail response missing performer nickname", url)
        val isOnline = performer.boolOrNull("isOnline") ?: false
        val chatPerformer = appData.optJSONObject("chat")
            ?.optJSONObject("performerInfo")
            ?.optJSONObject("performer")
        val streamInfo = performer.optJSONObject("streamInfo")
        val chatLive = chatPerformer?.optJSONObject("liveStreamInfo")
        val bioShowType = streamInfo?.intOrNull("showType")
        val chatShowType = chatLive?.intOrNull("showType")
        val freeShow = performer.boolOrNull("isInFreeShow")
        val restricted = isOnline && (
            freeShow == false ||
                (bioShowType != null && bioShowType != PUBLIC_SHOW_TYPE) ||
                (chatShowType != null && chatShowType != PUBLIC_SHOW_TYPE)
            )
        val streamUrl = if (isOnline && !restricted) {
            val candidates = ArrayList<String?>(3)
            if (chatLive != null && (chatShowType == null || chatShowType == PUBLIC_SHOW_TYPE)) {
                candidates += chatLive.getStringOrNull("hlsPlaylist")
            }
            if (chatPerformer != null && (chatShowType == null || chatShowType == PUBLIC_SHOW_TYPE)) {
                candidates += chatPerformer.getStringOrNull("hlsPlaylistFree")
            }
            if (bioShowType == null || bioShowType == PUBLIC_SHOW_TYPE) {
                candidates += streamInfo?.getStringOrNull("hlsPlaylist")
            }
            candidates.firstNotNullOfOrNull { httpUrlOrNull(it) }
        } else {
            null
        }
        return RoomInfo(
            performerId = performerId,
            nickname = nickname,
            isOnline = isOnline,
            isPlayable = isOnline && streamUrl != null,
            restricted = restricted,
            streamUrl = streamUrl,
            performer = performer,
            bio = bio,
            appData = appData,
        )
    }

    private fun collectDetailTags(
        doc: Document,
        room: RoomInfo,
        appData: JSONObject,
        url: String,
    ): Set<ContentTag> {
        val embeddedCatalog = if (
            appData.optJSONObject("online")
                ?.optJSONObject("filter")
                ?.optJSONArray("data") != null
        ) {
            try {
                buildFilterCatalog(appData, url)
            } catch (e: JSONException) {
                throw ParseException(
                    shortMessage = "XloveCam: invalid detail filter JSON: ${e.message ?: e.javaClass.simpleName}",
                    url = url,
                    cause = e,
                )
            }
        } else {
            null
        }
        val catalog = embeddedCatalog ?: cachedCatalog
        val result = LinkedHashMap<String, ContentTag>()
        fun add(key: String, title: String) {
            val cleanKey = key.trim()
            val cleanTitle = title.trim()
            if (cleanKey.isEmpty() || cleanTitle.isEmpty()) return
            result.putIfAbsent(cleanKey, ContentTag(title = cleanTitle, key = cleanKey, source = source))
        }
        fun addUri(uri: String, anchorTitle: String? = null) {
            if (catalog != null) {
                val selection = catalog.byUri[uri] ?: return
                add(selection.key, selection.title)
            } else {
                val title = anchorTitle?.let { cleanAnchorTitle(it) }?.takeIf { it.isNotEmpty() }
                    ?: humanizeFilterUri(uri)
                add(uri, title)
            }
        }

        val performer = room.performer
        val categoryId = performer.intOrNull("categoryId")
        val categoryTitle = performer.getStringOrNull("categoryTitle")?.trim()?.takeIf { it.isNotEmpty() }
        if (categoryId != null && categoryId > 0) {
            val selection = catalog?.byAlias?.get("$CATEGORY_GROUP_ID:$categoryId")
            if (selection != null) {
                add(selection.key, selection.title)
            } else {
                val uri = CATEGORY_URI_BY_ID[categoryId]
                if (uri != null) {
                    add(uri, categoryTitle ?: humanizeFilterUri(uri))
                } else if (categoryTitle != null) {
                    add("$CATEGORY_GROUP_ID:$categoryId", categoryTitle)
                }
            }
        }

        for (anchor in doc.select(".breadcrumb a[href], #bioProfileData a[href]")) {
            val uri = normalizeFilterUri(anchor.attr("href")) ?: continue
            addUri(uri, anchor.text())
        }

        val detailList = room.bio?.optJSONArray("performerDetailList")
        if (detailList != null) {
            for (index in 0 until detailList.length()) {
                val detail = detailList.optJSONObject(index) ?: continue
                for (field in DETAIL_LINK_FIELDS) {
                    val uri = normalizeFilterUri(detail.getStringOrNull(field)) ?: continue
                    addUri(uri)
                }
            }
        }

        val languageLinks = performer.opt("languageSpokenLinkList")
        when (languageLinks) {
            is JSONObject -> {
                for (code in languageLinks.keys()) {
                    addUriValue(languageLinks, code, ::normalizeFilterUri, ::addUri)
                }
            }
            is JSONArray -> {
                for (index in 0 until languageLinks.length()) {
                    val value = languageLinks.opt(index) as? String ?: continue
                    val uri = normalizeFilterUri(value) ?: continue
                    addUri(uri)
                }
            }
        }
        return result.values.toSet()
    }

    private fun addUriValue(
        obj: JSONObject,
        code: String,
        normalizer: (String?) -> String?,
        adder: (String, String?) -> Unit,
    ) {
        val uri = normalizer(obj.opt(code) as? String) ?: return
        adder(uri, null)
    }

    private fun cleanAnchorTitle(raw: String): String =
        raw.trim().removePrefix("Cam ").trim()

    private fun humanizeFilterUri(uri: String): String {
        val slug = uri.removePrefix("/en/models/").trim('/')
        val base = slug.removePrefix("speak-")
        return base.split('-')
            .filter { it.isNotEmpty() }
            .joinToString(" ") { part ->
                part.replaceFirstChar { char ->
                    if (char.isLowerCase()) char.titlecase(Locale.ROOT) else char.toString()
                }
            }
    }

    private fun normalizeModelPath(raw: String): String? {
        val value = raw.trim()
        if (value.isEmpty()) return null
        val path = if (value.startsWith("http://") || value.startsWith("https://")) {
            value.toHttpUrlOrNull()?.encodedPath ?: return null
        } else {
            value.substringBefore('?').substringBefore('#')
        }
        val normalized = "/" + path.trimStart('/').trimEnd('/') + "/"
        return normalized.takeIf { MODEL_PATH_REGEX.matches(it) }
    }

    private fun normalizeFilterUri(raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return null
        val path = if (value.startsWith("http://") || value.startsWith("https://")) {
            value.toHttpUrlOrNull()?.encodedPath ?: return null
        } else {
            value.substringBefore('?').substringBefore('#')
        }
        if (!path.startsWith("/en/models/")) return null
        val normalized = "/" + path.trimStart('/').trimEnd('/').lowercase(Locale.ROOT) + "/"
        return normalized.takeIf { FILTER_URI_REGEX.matches(it) }
    }

    private fun modelPath(nickname: String): String =
        "/en/model/${nickname.trim().lowercase(Locale.ROOT)}/"

    private fun sortIdFor(order: SortOrder): Int =
        SORT_IDS[order] ?: DEFAULT_SORT_ID

    private fun normalizeRating(raw: Double?): Float {
        if (raw == null || !raw.isFinite() || raw <= 0.0) return RATING_UNKNOWN
        return (raw / 5.0).toFloat().coerceIn(0f, 1f)
    }

    private fun firstHttpUrl(vararg values: String?): String? =
        values.firstNotNullOfOrNull { httpUrlOrNull(it) }

    private fun httpUrlOrNull(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val candidate = if (trimmed.startsWith("//")) "https:$trimmed" else trimmed
        return candidate.takeIf { it.toHttpUrlOrNull() != null }
    }

    private fun JSONObject.intOrNull(name: String): Int? =
        when (val raw = opt(name)) {
            null, JSONObject.NULL -> null
            is Number -> raw.toInt()
            is String -> raw.toIntOrNull()
            else -> null
        }

    private fun JSONObject.boolOrNull(name: String): Boolean? =
        when (val raw = opt(name)) {
            null, JSONObject.NULL -> null
            is Boolean -> raw
            is Number -> raw.toInt() != 0
            is String -> raw.lowercase(Locale.ROOT).toBooleanStrictOrNull()
            else -> null
        }

    private fun JSONObject.doubleOrNull(name: String): Double? =
        when (val raw = opt(name)) {
            null, JSONObject.NULL -> null
            is Number -> raw.toDouble()
            is String -> raw.toDoubleOrNull()
            else -> null
        }

    private data class RawFilterGroup(
        val title: String,
        val items: List<RawFilterItem>,
    )

    private data class RawFilterItem(
        val groupId: Int,
        val id: Int,
        val title: String,
        val uri: String?,
    )

    private data class FilterSelection(
        val groupId: Int,
        val itemId: Int,
        val title: String,
        val key: String,
        val uri: String?,
    )

    private data class TerminalEntry(
        val terminalPage: Int,
        val expiresAt: Long,
    )

    private data class FilterCatalog(
        val options: ContentListFilterOptions,
        val byKey: Map<String, FilterSelection>,
        val byUri: Map<String, FilterSelection>,
        val byAlias: Map<String, FilterSelection>,
    )

    private data class RoomInfo(
        val performerId: Int,
        val nickname: String,
        val isOnline: Boolean,
        val isPlayable: Boolean,
        val restricted: Boolean,
        val streamUrl: String?,
        val performer: JSONObject,
        val bio: JSONObject?,
        val appData: JSONObject,
    )

    companion object {
        private const val PAGE_SIZE = 100
        private const val TERMINAL_TTL_MILLIS = 60_000L
        private const val MAX_TERMINAL_ENTRIES = 128
        private const val PUBLIC_SHOW_TYPE = 1
        private const val DEFAULT_SORT_ID = 35
        private const val CATEGORY_GROUP_ID = 10
        private const val CHAT_TYPE_GROUP_ID = 2
        private const val FREE_CHAT_ITEM_ID = 1

        private val MODEL_PATH_REGEX = Regex("^/en/model/[^/\\s]+/$")
        private val FILTER_URI_REGEX = Regex("^/en/models/[a-z0-9_-]+/$")

        // 站点真实排序 id（来自首页 online.sort.data）；部分站点专属排序没有完全对应的
        // SortOrder 枚举，用最接近的枚举槽位承载，所有 9 种站点排序都会发送各自的真实 id。
        private val SORT_IDS: Map<SortOrder, Int> = mapOf(
            SortOrder.POPULARITY to 35, // Cam Rank（站点默认）
            SortOrder.POPULARITY_WEEK to 22, // Loves
            SortOrder.RATING to 5, // Best rating
            SortOrder.NEWEST to 19, // New models
            SortOrder.UPDATED to 20, // Latest logins
            SortOrder.ALPHABETICAL to 13, // Alphabetical order
            SortOrder.POPULARITY_MONTH to 6, // Votes
            SortOrder.RATING_ASC to 11, // Rates（站点按价格档排序，无更贴近的通用枚举）
            SortOrder.POPULARITY_YEAR to 29, // Number of Fans
        )

        private val DETAIL_LINK_FIELDS = listOf(
            "hairColorLink",
            "femaleBraLink",
            "transBraLink",
            "ethnicGroupLink",
            "sexAppearanceLink",
            "bodyTypeLink",
        )

        // 离线详情没有内嵌筛选项数据时，用站点稳定的分类 id 映射到分类 slug；
        // 正常情况下会优先从详情 HTML 的面包屑或已加载的筛选项解析。
        private val CATEGORY_URI_BY_ID = mapOf(
            1 to "/en/models/girls/",
            2 to "/en/models/couples/",
            3 to "/en/models/lesbians/",
            4 to "/en/models/fetish/",
            5 to "/en/models/trans/",
            6 to "/en/models/matures/",
            7 to "/en/models/gays/",
            13 to "/en/models/ladies/",
        )
    }
}
