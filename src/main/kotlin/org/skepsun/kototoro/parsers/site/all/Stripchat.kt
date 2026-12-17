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
import org.skepsun.kototoro.parsers.util.json.getStringOrNull
import org.skepsun.kototoro.parsers.util.parseJson
import org.skepsun.kototoro.parsers.util.urlEncoded
import java.util.EnumSet
import java.util.Locale

/**
 * Stripchat 成人直播解析器。
 *
 * 站点: https://stripchat.com/
 * 最后验证: 2026-12-17
 *
 * 协议要点：
 * - 列表走 `/api/front/models`，必须带 `primaryTag=girls|couples|men|trans`，每页最多 60 条；
 *   响应里的 `filteredCount`（或兜底 `totalCount`）用于越界页拦截，避免保留条目的越界页。
 * - 只保留 `isLive && isOnline && status == "public" && groupShowType.isEmpty()` 的房间；
 *   private/groupShow/离线房间一律过滤，播放时同样拒绝，不绕过权限。
 * - 筛选通过 `filterGroupTags` 传递二维 JSON 字符串（外层 AND、内层 OR）。这里每个选中的
 *   标签作为独立 AND 组，多标签为 AND 语义；站点未见排除标签参数，因此不声明排除能力。
 * - 排序映射到站点真实 `sortBy`：默认 `stripRanking`（站点默认榜单）→ `POPULARITY`，
 *   `lessViewers`（观众数升序）→ `POPULARITY_ASC`，`viewersRating` → `RATING`。
 *   站点前端的 `newFaces`/`bestMatch`/`lastAdded` 在列表 API 返回 400，未声明 `NEWEST`。
 * - 搜索走服务端 `/api/front/v5/models/search/group/all`，按 `username`/`topic`/`tipMenu`/
 *   `activity`/`interest` 分组返回；空命中时各组 `models` 均为空，不做推荐兜底。
 *   搜索接口支持 `primaryTag` 与 `filterGroupTags`，但不接受 `sortBy`，因此搜索时忽略排序。
 * - 列表 API 直接返回 `hlsPlaylist`；搜索 API 不返回 `hlsPlaylist`，此时从公开个人页 SSR
 *   状态中的 `hlsStreamUrlTemplate` 还原同一边缘 HLS 地址（`_auto` 自适应主清单），绝不调用
 *   403 的 `/cam` 接口。
 * - 播放地址必须带站点公开协议参数 `pkey`：缺少 `pkey` 时边缘 CDN 会把清晰度清单 302 到
 *   `cpa/v4/stream.m3u8` 的 12 秒静态广告（`#EXT-X-MOUFLON-ADVERT` + `#EXT-X-ENDLIST`），
 *   导致播放器只能播广告且播完即停；带 `pkey` 后主清单会把参数透传到真实直播分片清单。
 * - 公开列表、搜索、个人页和公开直播流匿名即可访问；账号只影响收藏、历史及付费私房等
 *   受限能力，因此不实现 `ContentParserAuthProvider`，也不绕过付费墙。
 */
@ContentSourceParser("STRIPCHAT", "Stripchat", "", type = ContentType.HENTAI_VIDEO)
internal class Stripchat(context: ContentLoaderContext) : PagedContentParser(
    context = context,
    source = ContentParserSource.STRIPCHAT,
    pageSize = PAGE_SIZE,
) {

    override val configKeyDomain = ConfigKey.Domain(
        "stripchat.com",
        "www.stripchat.com",
        "xhamsterlive.com",
        "www.xhamsterlive.com",
    )

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override fun getRequestHeaders(): Headers = Headers.Builder()
        .add("User-Agent", config[userAgentKey])
        .add("Referer", "https://$domain/")
        .add("Accept", "application/json, text/plain, */*")
        .add("Accept-Language", "en-US,en;q=0.9")
        .build()

    override val defaultSortOrder: SortOrder = SortOrder.POPULARITY

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.POPULARITY,
        SortOrder.POPULARITY_ASC,
        SortOrder.RATING,
    )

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

    /** 公开列表/搜索/个人页共享的房间快照，key 为小写用户名或模型 id。 */
    private val modelCache = LinkedHashMap<String, CachedModel>()
    private val cacheLock = Any()

    /** 测试可通过替换时钟验证缓存过期，不需要真实等待。 */
    internal var cacheClock: () -> Long = System::currentTimeMillis

    override suspend fun getFilterOptions(): ContentListFilterOptions {
        cachedFilterOptions?.let { return it }
        val url = tagsConfigUrl()
        val json = fetchJson(url)
        val options = buildFilterOptions(json, url)
        cachedFilterOptions = options
        return options
    }

    internal fun tagsConfigUrl(): String = "https://$domain$TAGS_CONFIG_PATH"

    internal fun buildListUrl(page: Int, order: SortOrder, filter: ContentListFilter): String {
        require(page >= 1) { "Stripchat: page must be >= 1" }
        val parts = ArrayList<String>()
        parts += "primaryTag=${primaryTagFor(filter).urlEncoded()}"
        parts += "limit=$pageSize"
        parts += "offset=${pageOffset(page)}"
        parts += "sortBy=${sortByFor(order).urlEncoded()}"
        filterGroupsJson(filter)?.let { parts += "filterGroupTags=${it.urlEncoded()}" }
        return "https://$domain$LIST_PATH?${parts.joinToString("&")}"
    }

    internal fun buildSearchUrl(page: Int, filter: ContentListFilter): String {
        require(page >= 1) { "Stripchat: page must be >= 1" }
        val query = filter.query?.trim().orEmpty()
        val parts = ArrayList<String>()
        parts += "query=${query.urlEncoded()}"
        parts += "limit=$pageSize"
        parts += "offset=${pageOffset(page)}"
        parts += "primaryTag=${primaryTagFor(filter).urlEncoded()}"
        filterGroupsJson(filter)?.let { parts += "filterGroupTags=${it.urlEncoded()}" }
        return "https://$domain$SEARCH_PATH?${parts.joinToString("&")}"
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        if (page < 1) return emptyList()
        if (!supportsRequestedFilters(filter)) return emptyList()
        val query = filter.query?.trim().orEmpty()
        if (query.isNotEmpty()) {
            return loadSearch(page, filter)
        }
        val url = buildListUrl(page, order, filter)
        val json = fetchJson(url)
        val filteredCount = readCount(json, "filteredCount", url)
            ?: readCount(json, "totalCount", url)
            ?: throw ParseException("Stripchat: 列表响应缺少 filteredCount/totalCount", url)
        val offset = pageOffset(page)
        if (offset >= filteredCount) return emptyList()
        val models = json.optJSONArray("models")
            ?: throw ParseException("Stripchat: 列表响应缺少 models 字段", url)
        val result = ArrayList<Content>(models.length())
        for (index in 0 until models.length()) {
            val item = models.optJSONObject(index)
                ?: throw ParseException("Stripchat: 列表第 ${index + 1} 项不是 JSON 对象", url)
            val content = parseListModel(item, url) ?: continue
            result += content
        }
        return result
    }

    override suspend fun getDetails(manga: Content): Content {
        val username = extractUsername(manga.url)
            ?: extractUsername(manga.publicUrl)
            ?: throw ParseException("Stripchat: 无法从内容地址解析主播用户名", manga.url)
        val snapshot = fetchProfileSnapshot(username, manga.publicUrl)
        val cover = snapshot.previewUrlThumbSmall
            ?: snapshot.previewUrl
            ?: snapshot.avatarUrl
            ?: manga.coverUrl
        val largeCover = snapshot.previewUrlThumbBig
            ?: snapshot.previewUrl
            ?: snapshot.avatarUrl
            ?: manga.largeCoverUrl
            ?: cover
        val description = snapshot.topic ?: snapshot.description ?: manga.description
        val primaryTag = snapshot.primaryTag ?: DEFAULT_PRIMARY_TAG
        val tags = LinkedHashSet<ContentTag>()
        tags += ContentTag(primaryTagTitle(primaryTag), "$PRIMARY_TAG_PREFIX:$primaryTag", source)
        for (tagId in snapshot.tags) {
            val normalized = tagId.trim()
            if (!TAG_KEY_REGEX.matches(normalized)) continue
            tags += ContentTag(tagTitle(normalized), normalized, source)
        }
        val isPublic = snapshot.isPublic
        val isPlayable = snapshot.isPublicLive
        val state = when {
            isPlayable -> ContentState.ONGOING
            !isPublic -> ContentState.RESTRICTED
            else -> ContentState.FINISHED
        }
        val chapterTitle = when {
            isPlayable -> "Live"
            !isPublic -> "Restricted"
            else -> "Offline"
        }
        val chapter = ContentChapter(
            id = generateUid("${snapshot.username}/live"),
            title = chapterTitle,
            number = 1f,
            volume = 0,
            url = manga.url.ifBlank { "/${snapshot.username}" },
            scanlator = null,
            uploadDate = 0L,
            branch = null,
            source = source,
        )
        return manga.copy(
            title = snapshot.username,
            url = manga.url,
            publicUrl = "https://$domain/${snapshot.username}",
            rating = RATING_UNKNOWN,
            contentRating = ContentRating.ADULT,
            coverUrl = cover,
            largeCoverUrl = largeCover,
            description = description,
            tags = if (tags.isNotEmpty()) tags else manga.tags,
            state = state,
            chapters = listOf(chapter),
            source = source,
        )
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val username = extractUsername(chapter.url)
            ?: throw ParseException("Stripchat: 无法从章节地址解析主播用户名", chapter.url)
        var snapshot = findSnapshot(username)
        if (snapshot == null || snapshot.hlsPlaylist == null) {
            snapshot = fetchProfileSnapshot(username, chapter.url)
        }
        if (!snapshot.isPublicLive) {
            throw ParseException(
                "Stripchat: 房间不可公开播放（status=${snapshot.status}, live=${snapshot.isLive}, " +
                    "online=${snapshot.isOnline}, groupShowType=${snapshot.groupShowType.ifEmpty { "-" }}）",
                profileUrl(snapshot.username),
            )
        }
        val rawHls = snapshot.hlsPlaylist
            ?: throw ParseException("Stripchat: 房间缺少可用的 hlsPlaylist", profileUrl(snapshot.username))
        val hls = validatePlaybackUrl(rawHls, profileUrl(snapshot.username))
        val preview = snapshot.previewUrlThumbSmall ?: snapshot.previewUrl ?: snapshot.avatarUrl
        return listOf(
            ContentPage(
                id = generateUid(hls),
                url = hls,
                preview = preview,
                headers = mapOf(
                    "User-Agent" to config[userAgentKey],
                    "Referer" to "https://$domain/",
                ),
                source = source,
            ),
        )
    }

    private suspend fun loadSearch(page: Int, filter: ContentListFilter): List<Content> {
        val url = buildSearchUrl(page, filter)
        val json = fetchJson(url)
        val groups = json.optJSONObject("groups")
            ?: throw ParseException("Stripchat: 搜索响应缺少 groups 字段", url)
        val orderedKeys = LinkedHashSet<String>()
        for (key in SEARCH_GROUP_ORDER) {
            if (groups.has(key)) orderedKeys += key
        }
        val iterator = groups.keys()
        while (iterator.hasNext()) {
            orderedKeys += iterator.next()
        }
        val groupModels = LinkedHashMap<String, JSONArray>()
        var maxTotal = 0L
        for (name in orderedKeys) {
            if (!groups.has(name) || groups.isNull(name)) continue
            val group = groups.optJSONObject(name)
                ?: throw ParseException("Stripchat: 搜索分组 $name 不是 JSON 对象", url)
            val total = readCount(group, "totalCount", url)
                ?: throw ParseException("Stripchat: 搜索分组 $name 缺少 totalCount", url)
            if (total > maxTotal) maxTotal = total
            val models = group.optJSONArray("models")
                ?: throw ParseException("Stripchat: 搜索分组 $name 缺少 models", url)
            groupModels[name] = models
        }
        if (groupModels.isEmpty()) return emptyList()
        if (maxTotal <= 0 || pageOffset(page) >= maxTotal) return emptyList()
        val result = ArrayList<Content>()
        val seenIds = HashSet<String>()
        val seenUsernames = HashSet<String>()
        for ((name, models) in groupModels) {
            for (index in 0 until models.length()) {
                val item = models.optJSONObject(index)
                    ?: throw ParseException("Stripchat: 搜索分组 $name 第 ${index + 1} 项不是 JSON 对象", url)
                val snapshot = parseSearchModel(item, url) ?: continue
                val usernameKey = snapshot.username.lowercase(Locale.ROOT)
                if (snapshot.id in seenIds || usernameKey in seenUsernames) continue
                seenIds += snapshot.id
                seenUsernames += usernameKey
                cacheSnapshot(snapshot)
                result += snapshot.toContent()
            }
        }
        return result
    }

    private fun buildFilterOptions(json: JSONObject, url: String): ContentListFilterOptions {
        val categories = json.optJSONArray("tagCategories")
            ?: throw ParseException("Stripchat: 标签配置响应缺少 tagCategories", url)
        val groups = ArrayList<ContentTagGroup>()
        val allTags = LinkedHashMap<String, ContentTag>()
        val primaryTags = LinkedHashSet<ContentTag>()
        for ((key, title) in PRIMARY_TAGS) {
            val tag = ContentTag(title, "$PRIMARY_TAG_PREFIX:$key", source)
            primaryTags += tag
            allTags[tag.key] = tag
        }
        groups += ContentTagGroup(
            title = "Category",
            tags = primaryTags,
            isExclusive = true,
        )
        for (index in 0 until categories.length()) {
            val category = categories.optJSONObject(index)
                ?: throw ParseException("Stripchat: tagCategories 第 ${index + 1} 项不是 JSON 对象", url)
            val name = category.getStringOrNull("category")?.trim()?.takeIf { it.isNotEmpty() }
                ?: throw ParseException("Stripchat: tagCategories 第 ${index + 1} 项缺少 category", url)
            val ids = category.optJSONArray("tags")
                ?: throw ParseException("Stripchat: tagCategories $name 缺少 tags", url)
            val tags = LinkedHashSet<ContentTag>()
            for (tagIndex in 0 until ids.length()) {
                val tagId = ids.optString(tagIndex).trim()
                if (tagId.isEmpty()) continue
                val tag = ContentTag(tagTitle(tagId), tagId, source)
                tags += tag
                allTags.putIfAbsent(tagId, tag)
            }
            if (tags.isNotEmpty()) {
                groups += ContentTagGroup(title = categoryTitle(name), tags = tags)
            }
        }
        return ContentListFilterOptions(
            availableTags = LinkedHashSet(allTags.values),
            tagGroups = groups,
            availableStates = EnumSet.of(ContentState.ONGOING),
            availableContentRating = EnumSet.of(ContentRating.ADULT),
            availableContentTypes = EnumSet.of(ContentType.HENTAI_VIDEO),
            availableDemographics = emptySet(),
            availableLocales = emptySet(),
        )
    }

    private fun parseListModel(item: JSONObject, url: String): Content? {
        val id = item.requiredString("id", url, "列表模型")
        val username = item.requiredString("username", url, "列表模型 id=$id")
        val context = "列表模型 $username"
        val status = item.requiredString("status", url, context)
        val isLive = item.requiredBoolean("isLive", url, context)
        val isOnline = item.requiredBoolean("isOnline", url, context)
        val groupShowType = item.getStringOrNull("groupShowType")?.trim().orEmpty()
        if (!isLive || !isOnline || !status.equals("public", ignoreCase = true) || groupShowType.isNotEmpty()) {
            return null
        }
        val rawHls = item.getStringOrNull("hlsPlaylist")?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw ParseException("Stripchat: $context 缺少 hlsPlaylist", url)
        val hls = validatePlaybackUrl(rawHls, url)
        val snapshot = ModelSnapshot(
            id = id,
            username = username,
            status = status,
            isLive = isLive,
            isOnline = isOnline,
            groupShowType = groupShowType,
            hlsPlaylist = hls,
            avatarUrl = httpUrlOrNull(item.getStringOrNull("avatarUrl")),
            previewUrl = httpUrlOrNull(item.getStringOrNull("previewUrl")),
            previewUrlThumbSmall = httpUrlOrNull(item.getStringOrNull("previewUrlThumbSmall")),
            previewUrlThumbBig = httpUrlOrNull(item.getStringOrNull("previewUrlThumbBig")),
            topic = item.getStringOrNull("topic")?.trim()?.takeIf { it.isNotEmpty() },
            description = item.getStringOrNull("description")?.trim()?.takeIf { it.isNotEmpty() },
            primaryTag = primaryTagForModel(item),
        )
        cacheSnapshot(snapshot)
        return snapshot.toContent()
    }

    private fun parseSearchModel(item: JSONObject, url: String): ModelSnapshot? {
        val id = item.requiredString("id", url, "搜索结果")
        val username = item.requiredString("username", url, "搜索结果 id=$id")
        val context = "搜索结果 $username"
        val status = item.requiredString("status", url, context)
        val isLive = item.requiredBoolean("isLive", url, context)
        val isOnline = item.requiredBoolean("isOnline", url, context)
        val groupShowType = item.getStringOrNull("groupShowType")?.trim().orEmpty()
        if (!isLive || !isOnline || !status.equals("public", ignoreCase = true) || groupShowType.isNotEmpty()) {
            return null
        }
        val rawHls = item.getStringOrNull("hlsPlaylist")?.trim()?.takeIf { it.isNotEmpty() }
        val hls = rawHls?.let { validatePlaybackUrl(it, url) }
        val avatar = httpUrlOrNull(item.getStringOrNull("avatarUrl"))
        val preview = httpUrlOrNull(item.getStringOrNull("previewUrl"))
            ?: httpUrlOrNull(item.getStringOrNull("previewUrlThumbSmall"))
            ?: avatar
        return ModelSnapshot(
            id = id,
            username = username,
            status = status,
            isLive = isLive,
            isOnline = isOnline,
            groupShowType = groupShowType,
            hlsPlaylist = hls,
            avatarUrl = avatar,
            previewUrl = preview,
            previewUrlThumbSmall = httpUrlOrNull(item.getStringOrNull("previewUrlThumbSmall")) ?: preview,
            previewUrlThumbBig = httpUrlOrNull(item.getStringOrNull("previewUrlThumbBig")) ?: preview,
            topic = item.getStringOrNull("topic")?.trim()?.takeIf { it.isNotEmpty() },
            description = item.getStringOrNull("description")?.trim()?.takeIf { it.isNotEmpty() },
            primaryTag = primaryTagForModel(item),
        )
    }

    private suspend fun fetchProfileSnapshot(username: String, urlForError: String): ModelSnapshot {
        val url = profileUrl(username)
        val response = webClient.httpGet(url, profileRequestHeaders())
        val html = response.use { it.body?.string().orEmpty() }
        val snapshot = parseProfileHtml(html, url, urlForError)
        cacheSnapshot(snapshot)
        return findSnapshot(snapshot.username) ?: snapshot
    }

    private fun profileRequestHeaders(): Headers = Headers.Builder()
        .add("User-Agent", config[userAgentKey])
        .add(
            "Accept",
            "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
        )
        .add("Accept-Language", "en-US,en;q=0.9")
        .add("Referer", "https://$domain/")
        .add("Sec-Fetch-Dest", "document")
        .add("Sec-Fetch-Mode", "navigate")
        .add("Sec-Fetch-Site", "none")
        .add("Sec-Fetch-User", "?1")
        .add("Upgrade-Insecure-Requests", "1")
        .build()

    private fun parseProfileHtml(html: String, url: String, urlForError: String): ModelSnapshot {
        val marker = PRELOADED_STATE_ASSIGNMENT.find(html)
        if (marker == null) {
            throw ParseException("Stripchat: 个人页缺少 $PRELOADED_STATE_NAME", url)
        }
        val start = html.indexOf('{', marker.range.last + 1)
        val end = if (start >= 0) html.indexOf("</script>", start) else -1
        if (start < 0 || end <= start) {
            throw ParseException("Stripchat: 个人页 $PRELOADED_STATE_NAME 结构无效", url)
        }
        val rawJson = html.substring(start, end).trim().removeSuffix(";").trim()
        val state = try {
            JSONObject(rawJson)
        } catch (e: JSONException) {
            throw ParseException("Stripchat: 个人页 $PRELOADED_STATE_NAME 不是有效 JSON", url, e)
        }
        val viewCam = state.optJSONObject("viewCam")
            ?: throw ParseException("Stripchat: 个人页状态缺少 viewCam", url)
        val viewCamBase = state.optJSONObject("viewCamBase")
            ?: throw ParseException("Stripchat: 个人页状态缺少 viewCamBase", url)
        val baseModel = viewCamBase.optJSONObject("model")
            ?: throw ParseException("Stripchat: 个人页状态缺少 viewCamBase.model", url)
        val camModel = viewCam.optJSONObject("model")
        val model = camModel ?: baseModel
        val id = baseModel.getStringOrNull("id")?.trim()?.takeIf { it.isNotEmpty() }
            ?: model.getStringOrNull("id")?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw ParseException("Stripchat: 个人页状态缺少 model.id", url)
        val username = baseModel.getStringOrNull("username")?.trim()?.takeIf { it.isNotEmpty() }
            ?: model.getStringOrNull("username")?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw ParseException("Stripchat: 个人页状态缺少 model.username", url)
        val camStatus = camModel?.getStringOrNull("status")?.trim()?.takeIf { it.isNotEmpty() }
        val baseStatus = baseModel.getStringOrNull("status")?.trim()?.takeIf { it.isNotEmpty() }
        // viewCam 与 viewCamBase 的瞬时状态可能不一致；任一非 public 都按受限处理。
        val status = listOfNotNull(camStatus, baseStatus)
            .firstOrNull { !it.equals("public", ignoreCase = true) }
            ?: camStatus
            ?: baseStatus
            ?: throw ParseException("Stripchat: 个人页状态缺少 model.status", url)
        val liveFlags = listOfNotNull(
            optionalBoolean(camModel, "isLive"),
            optionalBoolean(baseModel, "isLive"),
        )
        if (liveFlags.isEmpty()) {
            throw ParseException("Stripchat: 个人页状态缺少 model.isLive", url)
        }
        val isLive = liveFlags.all { it }
        val onlineFlags = listOfNotNull(
            optionalBoolean(camModel, "isOnline"),
            optionalBoolean(baseModel, "isOnline"),
        )
        val isOnline = if (onlineFlags.isEmpty()) isLive else onlineFlags.all { it }
        val groupShowType = listOfNotNull(
            camModel?.getStringOrNull("groupShowType")?.trim()?.takeIf { it.isNotEmpty() },
            baseModel.getStringOrNull("groupShowType")?.trim()?.takeIf { it.isNotEmpty() },
        ).firstOrNull().orEmpty()
        val streamName = baseModel.getStringOrNull("streamName")?.trim()?.takeIf { it.isNotEmpty() }
            ?: camModel?.getStringOrNull("streamName")?.trim()?.takeIf { it.isNotEmpty() }
        val hls = buildProfileHlsUrl(state, streamName)
        val tags = LinkedHashSet<String>()
        viewCam.optJSONArray("tags")?.let { array ->
            for (index in 0 until array.length()) {
                val tagId = array.optString(index).trim()
                if (TAG_KEY_REGEX.matches(tagId)) tags += tagId
            }
        }
        val topic = viewCam.getStringOrNull("topic")?.trim()?.takeIf { it.isNotEmpty() }
            ?: model.getStringOrNull("description")?.trim()?.takeIf { it.isNotEmpty() }
        val description = model.getStringOrNull("description")?.trim()?.takeIf { it.isNotEmpty() }
            ?: topic
        val avatar = httpUrlOrNull(camModel?.getStringOrNull("avatarUrl"))
            ?: httpUrlOrNull(baseModel.getStringOrNull("avatarUrl"))
        val previewSmall = httpUrlOrNull(camModel?.getStringOrNull("previewUrlThumbSmall"))
            ?: httpUrlOrNull(baseModel.getStringOrNull("previewUrlThumbSmall"))
        val previewBig = httpUrlOrNull(camModel?.getStringOrNull("previewUrlThumbBig"))
            ?: httpUrlOrNull(baseModel.getStringOrNull("previewUrlThumbBig"))
        val preview = httpUrlOrNull(camModel?.getStringOrNull("previewUrl"))
            ?: httpUrlOrNull(baseModel.getStringOrNull("previewUrl"))
            ?: previewSmall
            ?: avatar
        return ModelSnapshot(
            id = id,
            username = username,
            status = status,
            isLive = isLive,
            isOnline = isOnline,
            groupShowType = groupShowType,
            hlsPlaylist = hls,
            avatarUrl = avatar,
            previewUrl = preview,
            previewUrlThumbSmall = previewSmall ?: preview,
            previewUrlThumbBig = previewBig ?: preview,
            topic = topic,
            description = description,
            tags = tags.toList(),
            streamName = streamName,
            profileUrl = urlForError,
            primaryTag = primaryTagForModel(camModel, baseModel),
        )
    }

    private fun buildProfileHlsUrl(state: JSONObject, streamName: String?): String? {
        if (streamName.isNullOrEmpty()) return null
        val initialCommon = state.optJSONObject("configV3")?.optJSONObject("initialCommon") ?: return null
        val template = initialCommon.getStringOrNull("hlsStreamUrlTemplate")?.trim().orEmpty()
        if (template.isEmpty()) return null
        val host = initialCommon.getStringOrNull("defaultHlsStreamHost")?.trim()?.takeIf { it.isNotEmpty() }
            ?: initialCommon.getStringOrNull("hlsStreamHost")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null
        val candidate = template
            .replace("{cdnHost}", host)
            .replace("{streamName}", streamName)
            .replace("{suffix}", HLS_DEFAULT_SUFFIX)
        if (candidate.contains('{') || candidate.contains('}')) return null
        return validHlsUrlOrNull(candidate)?.let(::withPlaybackPkey)
    }

    private fun primaryTagFor(filter: ContentListFilter): String {
        val selected = LinkedHashSet<String>()
        for (tag in filter.tags) {
            val key = tag.key.trim()
            if (!key.startsWith("$PRIMARY_TAG_PREFIX:")) continue
            val value = key.substringAfter(':').trim()
            if (PRIMARY_TAGS.none { it.first == value }) {
                throw ParseException("Stripchat: 不支持的分类标签 $key", publicSiteUrl())
            }
            selected += value
        }
        if (selected.size > 1) {
            throw ParseException(
                "Stripchat: 一次只能选择一个分类标签（收到 ${selected.joinToString()}）",
                publicSiteUrl(),
            )
        }
        return selected.firstOrNull() ?: DEFAULT_PRIMARY_TAG
    }

    private fun primaryTagForModel(vararg models: JSONObject?): String? {
        val gender = models.firstNotNullOfOrNull { model ->
            model?.getStringOrNull("gender")?.trim()?.takeIf { it.isNotEmpty() }
        }?.lowercase(Locale.ROOT)
        val broadcastGender = models.firstNotNullOfOrNull { model ->
            model?.getStringOrNull("broadcastGender")?.trim()?.takeIf { it.isNotEmpty() }
        }?.lowercase(Locale.ROOT)
        if (gender == null && broadcastGender == null) return null
        return when {
            gender in TRANS_GENDERS || broadcastGender == "tranny" -> "trans"
            gender in MALE_GENDERS || broadcastGender == "male" -> "men"
            gender in COUPLE_GENDERS || broadcastGender == "group" -> "couples"
            gender in FEMALE_GENDERS || broadcastGender == "female" -> "girls"
            else -> DEFAULT_PRIMARY_TAG
        }
    }

    private fun primaryTagTitle(primaryTag: String): String {
        return PRIMARY_TAGS.firstOrNull { it.first == primaryTag }?.second
            ?: throw ParseException("Stripchat: 不支持的分类标签 $primaryTag", publicSiteUrl())
    }

    private fun filterGroupsJson(filter: ContentListFilter): String? {
        val tagIds = filter.tags.mapNotNull { tag ->
            val key = tag.key.trim()
            if (key.startsWith("$PRIMARY_TAG_PREFIX:")) {
                val value = key.substringAfter(':').trim()
                if (PRIMARY_TAGS.none { it.first == value }) {
                    throw ParseException("Stripchat: 不支持的分类标签 $key", publicSiteUrl())
                }
                return@mapNotNull null
            }
            if (!TAG_KEY_REGEX.matches(key)) {
                throw ParseException("Stripchat: 不支持的标签 key $key", publicSiteUrl())
            }
            key
        }.distinct().sorted()
        if (tagIds.isEmpty()) return null
        val array = JSONArray()
        for (tagId in tagIds) {
            array.put(JSONArray().put(tagId))
        }
        return array.toString()
    }

    private fun supportsRequestedFilters(filter: ContentListFilter): Boolean {
        if (filter.states.isNotEmpty() && ContentState.ONGOING !in filter.states) return false
        if (filter.types.isNotEmpty() && ContentType.HENTAI_VIDEO !in filter.types) return false
        if (filter.contentRating.isNotEmpty() && ContentRating.ADULT !in filter.contentRating) return false
        if (filter.demographics.isNotEmpty()) return false
        return true
    }

    private fun sortByFor(order: SortOrder): String = when (order) {
        SortOrder.POPULARITY -> "stripRanking"
        SortOrder.POPULARITY_ASC -> "lessViewers"
        SortOrder.RATING -> "viewersRating"
        else -> throw ParseException("Stripchat: 不支持的排序方式 $order", publicSiteUrl())
    }

    private fun pageOffset(page: Int): Long = (page - 1).toLong() * pageSize

    private fun readCount(json: JSONObject, field: String, url: String): Long? {
        if (!json.has(field) || json.isNull(field)) return null
        return when (val raw = json.opt(field)) {
            is Number -> raw.toLong()
            is String -> raw.trim().toLongOrNull()
            else -> null
        } ?: throw ParseException("Stripchat: $field 字段无效", url)
    }

    private fun cacheSnapshot(snapshot: ModelSnapshot) {
        val keys = arrayOf(snapshotKeyUsername(snapshot.username), snapshotKeyId(snapshot.id))
        val now = cacheClock()
        synchronized(cacheLock) {
            for (key in keys) {
                val existing = modelCache.remove(key)
                val merged = if (existing != null && !isCacheExpired(existing, now)) {
                    mergeSnapshots(existing.snapshot, snapshot)
                } else {
                    snapshot
                }
                modelCache[key] = CachedModel(merged, now)
                while (modelCache.size > CACHE_MAX_ENTRIES) {
                    val iterator = modelCache.entries.iterator()
                    if (!iterator.hasNext()) break
                    iterator.next()
                    iterator.remove()
                }
            }
        }
    }

    private fun findSnapshot(username: String): ModelSnapshot? {
        val key = snapshotKeyUsername(username)
        synchronized(cacheLock) {
            val entry = modelCache.remove(key) ?: return null
            if (isCacheExpired(entry)) return null
            modelCache[key] = entry
            return entry.snapshot
        }
    }

    private fun isCacheExpired(entry: CachedModel, now: Long = cacheClock()): Boolean {
        return now - entry.timestamp >= CACHE_TTL_MILLIS
    }

    private fun mergeSnapshots(old: ModelSnapshot, new: ModelSnapshot): ModelSnapshot = new.copy(
        hlsPlaylist = new.hlsPlaylist ?: old.hlsPlaylist,
        avatarUrl = new.avatarUrl ?: old.avatarUrl,
        previewUrl = new.previewUrl ?: old.previewUrl,
        previewUrlThumbSmall = new.previewUrlThumbSmall ?: old.previewUrlThumbSmall,
        previewUrlThumbBig = new.previewUrlThumbBig ?: old.previewUrlThumbBig,
        topic = new.topic ?: old.topic,
        description = new.description ?: old.description,
        tags = if (new.tags.isNotEmpty()) new.tags else old.tags,
        streamName = new.streamName ?: old.streamName,
        profileUrl = new.profileUrl ?: old.profileUrl,
        primaryTag = new.primaryTag ?: old.primaryTag,
    )

    private fun snapshotKeyUsername(username: String): String = "u:${username.lowercase(Locale.ROOT)}"

    private fun snapshotKeyId(id: String): String = "id:$id"

    private fun validatePlaybackUrl(raw: String, url: String): String =
        validHlsUrlOrNull(raw)?.let(::withPlaybackPkey)
            ?: throw ParseException("Stripchat: 无效的 HLS 播放地址：$raw", url)

    private fun withPlaybackPkey(url: String): String {
        val parsed = url.toHttpUrlOrNull() ?: return url
        return parsed.newBuilder()
            .setQueryParameter("pkey", HLS_PKEY)
            .build()
            .toString()
    }

    private fun validHlsUrlOrNull(raw: String?): String? {
        val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val parsed = value.toHttpUrlOrNull() ?: return null
        if (parsed.scheme != "http" && parsed.scheme != "https") return null
        if (!parsed.encodedPath.lowercase(Locale.ROOT).endsWith(".m3u8")) return null
        return parsed.toString()
    }

    private fun httpUrlOrNull(value: String?): String? {
        val parsed = value?.trim()?.takeIf { it.isNotEmpty() }?.toHttpUrlOrNull() ?: return null
        if (parsed.scheme != "http" && parsed.scheme != "https") return null
        return parsed.toString()
    }

    internal fun extractUsername(url: String): String? {
        val value = url.trim()
        if (value.isEmpty()) return null
        val withoutQuery = value.substringBefore('#').substringBefore('?')
        val path = when {
            withoutQuery.startsWith("http://", ignoreCase = true) ||
                withoutQuery.startsWith("https://", ignoreCase = true) -> {
                withoutQuery.toHttpUrlOrNull()?.encodedPath ?: return null
            }
            withoutQuery.startsWith("//") -> {
                "https:$withoutQuery".toHttpUrlOrNull()?.encodedPath ?: return null
            }
            else -> withoutQuery
        }
        val candidate = path.split('/').lastOrNull { it.isNotBlank() }?.trim() ?: return null
        return candidate.takeIf { USERNAME_REGEX.matches(it) }
    }

    private fun profileUrl(username: String): String = "https://$domain/${username.urlEncoded()}"

    private fun publicSiteUrl(): String = "https://$domain/"

    private fun tagTitle(tagId: String): String = TAG_TITLES[tagId] ?: humanizeId(tagId)

    private fun categoryTitle(category: String): String = CATEGORY_TITLES[category] ?: humanizeId(category)

    private fun humanizeId(value: String): String = value
        .replace(Regex("([a-z0-9])([A-Z])"), "$1 $2")
        .replace('_', ' ')
        .replace('-', ' ')
        .split(' ')
        .filter { it.isNotEmpty() }
        .joinToString(" ") { word ->
            if (word.length <= 3 && word.all { it.isUpperCase() }) word
            else word.replaceFirstChar { it.uppercase(Locale.ROOT) }
        }

    private fun JSONObject.requiredString(field: String, url: String, context: String): String {
        return getStringOrNull(field)?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw ParseException("Stripchat: $context 缺少 $field", url)
    }

    private fun JSONObject.requiredBoolean(field: String, url: String, context: String): Boolean {
        if (!has(field) || opt(field) === JSONObject.NULL) {
            throw ParseException("Stripchat: $context 缺少 $field", url)
        }
        return when (val raw = opt(field)) {
            is Boolean -> raw
            is Number -> raw.toInt() != 0
            is String -> raw.lowercase(Locale.ROOT).toBooleanStrictOrNull()
            else -> null
        } ?: throw ParseException("Stripchat: $context 的 $field 不是布尔值", url)
    }

    private fun optionalBoolean(json: JSONObject?, field: String): Boolean? {
        if (json == null || !json.has(field) || json.opt(field) === JSONObject.NULL) return null
        return when (val raw = json.opt(field)) {
            is Boolean -> raw
            is Number -> raw.toInt() != 0
            is String -> raw.lowercase(Locale.ROOT).toBooleanStrictOrNull()
            else -> null
        }
    }

    private suspend fun fetchJson(url: String): JSONObject {
        val response = webClient.httpGet(url, getRequestHeaders())
        return try {
            response.parseJson()
        } catch (e: JSONException) {
            throw ParseException(
                shortMessage = "Stripchat: 响应不是有效 JSON：${e.message ?: e.javaClass.simpleName}",
                url = url,
                cause = e,
            )
        }
    }

    private fun ModelSnapshot.toContent(): Content {
        val cover = previewUrlThumbSmall ?: previewUrl ?: avatarUrl
        return Content(
            id = generateUid(username),
            title = username,
            altTitles = emptySet(),
            url = "/$username",
            publicUrl = "https://$domain/$username",
            rating = RATING_UNKNOWN,
            contentRating = ContentRating.ADULT,
            coverUrl = cover,
            tags = emptySet(),
            state = ContentState.ONGOING,
            authors = emptySet(),
            largeCoverUrl = previewUrlThumbBig ?: previewUrl ?: avatarUrl ?: cover,
            description = topic ?: description,
            source = source,
        )
    }

    private data class ModelSnapshot(
        val id: String,
        val username: String,
        val status: String,
        val isLive: Boolean,
        val isOnline: Boolean,
        val groupShowType: String,
        val hlsPlaylist: String?,
        val avatarUrl: String?,
        val previewUrl: String?,
        val previewUrlThumbSmall: String?,
        val previewUrlThumbBig: String?,
        val topic: String? = null,
        val description: String? = null,
        val tags: List<String> = emptyList(),
        val streamName: String? = null,
        val profileUrl: String? = null,
        val primaryTag: String? = null,
    ) {
        val isPublic: Boolean
            get() = status.equals("public", ignoreCase = true)

        val isPublicLive: Boolean
            get() = isLive && isOnline && isPublic && groupShowType.isEmpty()
    }

    private data class CachedModel(
        val snapshot: ModelSnapshot,
        val timestamp: Long,
    )

    private companion object {
        const val PAGE_SIZE = 60
        const val CACHE_TTL_MILLIS = 60_000L
        const val CACHE_MAX_ENTRIES = 512
        const val LIST_PATH = "/api/front/models"
        const val SEARCH_PATH = "/api/front/v5/models/search/group/all"
        const val TAGS_CONFIG_PATH = "/api/front/tags/config/static"
        const val PRIMARY_TAG_PREFIX = "primaryTag"
        const val DEFAULT_PRIMARY_TAG = "girls"
        const val HLS_DEFAULT_SUFFIX = "_auto"
        const val HLS_PKEY = "B0p93vi8Uj6AYyZb"
        const val PRELOADED_STATE_NAME = "__PRELOADED_STATE__"

        val PRELOADED_STATE_ASSIGNMENT = Regex("window\\.$PRELOADED_STATE_NAME\\s*=")

        val PRIMARY_TAGS = listOf(
            "girls" to "Girls",
            "couples" to "Couples",
            "men" to "Men",
            "trans" to "Trans",
        )

        val MALE_GENDERS = setOf("male", "males")
        val FEMALE_GENDERS = setOf("female", "females", "malefemale", "femalemale")
        val TRANS_GENDERS = setOf("tranny", "trannies", "femaletranny", "maletranny", "trans", "transgender")
        val COUPLE_GENDERS = setOf("couple", "couples")

        val SEARCH_GROUP_ORDER = listOf("username", "topic", "tipMenu", "activity", "interest")

        val TAG_KEY_REGEX = Regex("^[A-Za-z][A-Za-z0-9_]*$")

        val USERNAME_REGEX = Regex("^[A-Za-z0-9._-]+$")

        val CATEGORY_TITLES = mapOf(
            "age" to "Age",
            "ethnicity" to "Ethnicity",
            "bodyType" to "Body Type",
            "hairColor" to "Hair Color",
            "trait" to "Traits",
            "privateShows" to "Private Shows",
            "availableActivities" to "Activities",
            "device" to "Interactive Toys",
            "subculture" to "Subculture",
            "broadcast" to "Broadcast",
            "performShowType" to "Show Type",
            "genderIdentity" to "Gender Identity",
            "sexRole" to "Sex Role",
            "orientation" to "Orientation",
            "northAmerica" to "North America",
            "centralAmerica" to "Central America",
            "caribbean" to "Caribbean",
            "southAmerica" to "South America",
            "europe" to "Europe",
            "eastAsia" to "East Asia",
            "southeastAsia" to "Southeast Asia",
            "southAsia" to "South Asia",
            "oceania" to "Oceania",
            "africa" to "Africa",
            "middleEast" to "Middle East",
            "languages" to "Languages",
            "fetishes" to "Fetishes",
            "pricing" to "Private Price",
            "showType" to "Show Type",
        )

        val TAG_TITLES = mapOf(
            "ageDaddies" to "Daddy",
            "ageGrandpas" to "Grandpa",
            "ageMature" to "Mature",
            "ageMilf" to "MILF",
            "ageOld" to "Granny",
            "ageTeen" to "Teen 18+",
            "ageYoung" to "Young 22+",
            "asmr" to "ASMR",
            "autoTagBestPrivates" to "Best Privates",
            "autoTagHandy" to "Handy",
            "autoTagHd" to "HD",
            "autoTagInteractiveToy" to "Interactive Toys",
            "autoTagKiiroo" to "Kiiroo",
            "autoTagLesbian" to "Lesbians",
            "autoTagLovense" to "Lovense",
            "autoTagNew" to "New",
            "autoTagNonNude" to "Flirting / Non-Nude",
            "autoTagOldYoung" to "Old Young",
            "autoTagP2P" to "Cam2cam",
            "autoTagRecordablePrivate" to "Recordable Privates",
            "autoTagRecordablePublic" to "Recordable Publics",
            "autoTagSpy" to "Spy",
            "autoTagVr" to "VR",
            "blackFriday" to "Black Friday",
            "bodyTypeAthletic" to "Athletic",
            "bodyTypeBBW" to "BBW",
            "bodyTypeBig" to "Big",
            "bodyTypeChunky" to "Chunky",
            "bodyTypeCurvy" to "Curvy",
            "bodyTypeMedium" to "Medium",
            "bodyTypeMuscular" to "Muscular",
            "bodyTypePetite" to "Petite",
            "bodyTypeSkinny" to "Skinny",
            "cherryBlossom" to "Cherry Blossom",
            "christmas" to "Christmas",
            "cockRating" to "Cock Rating",
            "corset" to "Corset",
            "cosplayCon" to "Cosplay Con",
            "do69Position" to "69 Position",
            "doAhegao" to "Ahegao",
            "doAnal" to "Anal",
            "doAnalToys" to "Anal Toys",
            "doAssToMouth" to "Ass to Mouth",
            "doBlowjob" to "Blowjob",
            "doBukkake" to "Bukkake",
            "doCamelToe" to "Camel Toe",
            "doCei" to "CEI",
            "doChastity" to "Chastity",
            "doCooking" to "Cooking",
            "doCosplay" to "Cosplay",
            "doCowgirl" to "Cowgirl",
            "doCreamPie" to "Creampie",
            "doCumPlay" to "Cum Play",
            "doCumshot" to "Cumshot",
            "doDeepThroat" to "Deepthroat",
            "doDildoOrVibrator" to "Dildo or Vibrator",
            "doDoggyStyle" to "Doggy Style",
            "doDoublePenetration" to "Double Penetration",
            "doEjaculation" to "Ejaculation",
            "doEroticDance" to "Erotic Dance",
            "doFacesitting" to "Facesitting",
            "doFacial" to "Facial",
            "doFingering" to "Fingering",
            "doFisting" to "Fisting",
            "doFlashing" to "Flashing",
            "doFlexing" to "Flexing",
            "doFootFetish" to "Foot Fetish",
            "doFootjob" to "Footjob",
            "doFoursome" to "Foursome",
            "doGagging" to "Gagging",
            "doGangbang" to "Gangbang",
            "doGape" to "Gape",
            "doGloryHole" to "Glory Hole",
            "doHandjob" to "Handjob",
            "doHardcore" to "Hardcore",
            "doHumiliation" to "Humiliation",
            "doKissing" to "Kissing",
            "doMassage" to "Massage",
            "doMasturbation" to "Masturbation",
            "doNippleToys" to "Nipple Toys",
            "doOffice" to "Office",
            "doOilShow" to "Oil Show",
            "doOrgasm" to "Orgasm",
            "doPegging" to "Pegging",
            "doPenisRing" to "Cock Ring",
            "doPrecum" to "Precum",
            "doPublicPlace" to "Outdoor",
            "doPump" to "Pump",
            "doPussyLicking" to "Pussy Licking",
            "doRimming" to "Rimming",
            "doRolePlay" to "Role Play",
            "doRubbing" to "Rubbing",
            "doSelfsucking" to "Selfsucking",
            "doSexToys" to "Sex Toys",
            "doShower" to "Shower",
            "doSmoking" to "Smoking",
            "doSpanking" to "Spanking",
            "doSph" to "SPH",
            "doSquirt" to "Squirt",
            "doStrapon" to "Strapon",
            "doStriptease" to "Striptease",
            "doSwallow" to "Swallow",
            "doTalk" to "Dirty Talk",
            "doThreesome" to "Threesome",
            "doTittyFuck" to "Tittyfuck",
            "doTopless" to "Topless",
            "doTwerk" to "Twerk",
            "doUpskirt" to "Upskirt",
            "doYoga" to "Yoga",
            "easter" to "Easter",
            "endlessSummer" to "Endless Summer",
            "ethnicityAsian" to "Asian",
            "ethnicityEbony" to "Ebony",
            "ethnicityIndian" to "Indian",
            "ethnicityLatino" to "Latina",
            "ethnicityMiddleEastern" to "Arab",
            "ethnicityMultiracial" to "Mixed",
            "ethnicityWhite" to "White",
            "european" to "European",
            "fuckMachine" to "Fuck Machine",
            "groupShow" to "Ticket & Group Shows",
            "hairColorBlack" to "Brunette",
            "hairColorBlonde" to "Blonde",
            "hairColorBrown" to "Black",
            "hairColorColorful" to "Colorful",
            "hairColorHairless" to "Bald",
            "hairColorRed" to "Red",
            "halloween" to "Halloween",
            "heels" to "Heels",
            "jerkOffInstruction" to "Jerk Off Instruction",
            "july4th" to "July 4th",
            "latex" to "Latex",
            "leather" to "Leather",
            "lingerie" to "Lingerie",
            "mobile" to "Mobile",
            "nylon" to "Nylon",
            "oktoberfest" to "Oktoberfest Party",
            "orientationBisexual" to "Bisexuals",
            "orientationGay" to "Gays",
            "orientationStraight" to "Straight",
            "pornStar" to "Pornstars",
            "privatePriceEight" to "Cheapest Privates",
            "privatePriceNinetyPlus" to "Luxurious Privates",
            "privatePriceSixteenToTwentyFour" to "Cheap Privates",
            "privatePriceThirtyTwoSixty" to "Middle Priced Privates",
            "sexGayCouples" to "Gay Couples",
            "sexting" to "Sexting",
            "specificBBC" to "BBC",
            "specificBeardy" to "Beardy",
            "specificBigBalls" to "Big Balls",
            "specificBigClit" to "Big Clit",
            "specificBigNipples" to "Big Nipples",
            "specificBoots" to "Boots",
            "specificBubblebutt" to "Bubblebutt",
            "specificCD" to "Crossdress",
            "specificCut" to "Cut",
            "specificFemboy" to "Femboys",
            "specificFtM" to "FTM",
            "specificHairyArmpits" to "Hairy armpits",
            "specificHairyMan" to "Hairy",
            "specificInterracial" to "Interracial",
            "specificJeans" to "Jeans",
            "specificLesbians" to "Lesbians",
            "specificMtF" to "MTF",
            "specificMustache" to "Mustache",
            "specificNonBinary" to "Non-binary",
            "specificPOV" to "POV",
            "specificPowerBottom" to "Power Bottom",
            "specificPowerTop" to "Power Top",
            "specificPregnant" to "Pregnant",
            "specificQueer" to "Queers",
            "specificShaven" to "Shaven",
            "specificShemale" to "Shemale",
            "specificSide" to "Side",
            "specificSissy" to "Sissy",
            "specificSmallCock" to "Small Cock",
            "specificSmallTits" to "Small Tits",
            "specificSneakersSocks" to "Sneakers & Socks",
            "specificSportGear" to "Sport Gear",
            "specificTG" to "Transgenders",
            "specificTS" to "Transsexuals",
            "specificTV" to "Transvestites",
            "specificTomboy" to "Tomboys",
            "specificTrimmed" to "Trimmed",
            "specificUncut" to "Uncut",
            "specificUniform" to "Uniform",
            "specificVers" to "Vers",
            "specificsBigAss" to "Big Ass",
            "specificsBigCock" to "Big Cock",
            "specificsBigTits" to "Big Tits",
            "specificsHairy" to "Hairy Pussy",
            "specificsPiercing" to "Piercing",
            "specificsTattoos" to "Tattoos",
            "subcultureAnime" to "Anime",
            "subcultureBdsm" to "BDSM",
            "subcultureBears" to "Bears",
            "subcultureBottom" to "Bottom",
            "subcultureChubbies" to "Chubbies",
            "subcultureClubber" to "Clubber",
            "subcultureCubs" to "Cubs",
            "subcultureCuckold" to "Cuckold",
            "subcultureDragQueens" to "Drag Queens",
            "subcultureEboy" to "E-boy",
            "subcultureEgirl" to "E-girl",
            "subcultureEmo" to "Emo",
            "subcultureGamers" to "Gamers",
            "subcultureGlamour" to "Glamour",
            "subcultureGoth" to "Goth",
            "subcultureGymBabe" to "Gym Babe",
            "subcultureGymRats" to "Gym Rats",
            "subcultureHousewives" to "Housewives",
            "subcultureHunks" to "Hunks",
            "subcultureJocks" to "Jocks",
            "subcultureKpop" to "K-pop",
            "subcultureMistresses" to "Mistresses",
            "subcultureNerds" to "Nerds",
            "subcultureOtters" to "Otters",
            "subculturePunks" to "Punks",
            "subcultureRomantic" to "Romantic",
            "subcultureStudent" to "Student",
            "subcultureStuds" to "Studs",
            "subcultureSwingers" to "Swingers",
            "subcultureTop" to "Top",
            "tagGroupSex" to "Group Sex",
            "tagLanguageAfrican" to "African",
            "tagLanguageAlgerian" to "Algerian",
            "tagLanguageArgentinian" to "Argentinian",
            "tagLanguageAssamese" to "Assamese",
            "tagLanguageAustralian" to "Australian",
            "tagLanguageAustrian" to "Austrian",
            "tagLanguageAzerbaijani" to "Azerbaijani",
            "tagLanguageBangladeshi" to "Bangladeshi",
            "tagLanguageBelgian" to "Belgian",
            "tagLanguageBengali" to "Bengali",
            "tagLanguageBolivian" to "Bolivian",
            "tagLanguageBrazilian" to "Brazilian",
            "tagLanguageBulgarian" to "Bulgarian",
            "tagLanguageCanadian" to "Canadian",
            "tagLanguageCaribbean" to "Caribbean",
            "tagLanguageCentralAmerican" to "Central American",
            "tagLanguageChilean" to "Chilean",
            "tagLanguageChinese" to "Chinese",
            "tagLanguageColombian" to "Colombian",
            "tagLanguageCroatian" to "Croatian",
            "tagLanguageCzech" to "Czech",
            "tagLanguageDanish" to "Danish",
            "tagLanguageDominican" to "Dominican",
            "tagLanguageDutch" to "Dutch",
            "tagLanguageEcuadorian" to "Ecuadorian",
            "tagLanguageEgyptian" to "Egyptian",
            "tagLanguageEstonian" to "Estonian",
            "tagLanguageFilipino" to "Filipino",
            "tagLanguageFinnish" to "Finnish",
            "tagLanguageFrench" to "French",
            "tagLanguageGeorgian" to "Georgian",
            "tagLanguageGermanSpeaking" to "German Speaking",
            "tagLanguageGhanaian" to "Ghanaian",
            "tagLanguageGreek" to "Greek",
            "tagLanguageGuatemalan" to "Guatemalan",
            "tagLanguageGujarati" to "Gujarati",
            "tagLanguageHindi" to "Hindi",
            "tagLanguageHonduran" to "Honduran",
            "tagLanguageHungarian" to "Hungarian",
            "tagLanguageIndonesian" to "Indonesian",
            "tagLanguageIrish" to "Irish",
            "tagLanguageIsraeli" to "Israeli",
            "tagLanguageItalian" to "Italian",
            "tagLanguageJamaican" to "Jamaican",
            "tagLanguageJapanese" to "Japanese",
            "tagLanguageKannada" to "Kannada",
            "tagLanguageKenyan" to "Kenyan",
            "tagLanguageKiwi" to "New Zealand",
            "tagLanguageKorean" to "Korean",
            "tagLanguageLatvian" to "Latvian",
            "tagLanguageLithuanian" to "Lithuanian",
            "tagLanguageMalagasy" to "Malagasy",
            "tagLanguageMalayalam" to "Malayalam",
            "tagLanguageMalaysian" to "Malaysian",
            "tagLanguageMarathi" to "Marathi",
            "tagLanguageMexican" to "Mexican",
            "tagLanguageMoroccan" to "Moroccan",
            "tagLanguageNepali" to "Nepali",
            "tagLanguageNicaraguan" to "Nicaraguan",
            "tagLanguageNigerian" to "Nigerian",
            "tagLanguageNordic" to "Nordic",
            "tagLanguageNorwegian" to "Norwegian",
            "tagLanguageOdia" to "Odia",
            "tagLanguagePanamanian" to "Panamanian",
            "tagLanguageParaguayan" to "Paraguayan",
            "tagLanguagePeruvian" to "Peruvian",
            "tagLanguagePolish" to "Polish",
            "tagLanguagePortuguese" to "Portuguese",
            "tagLanguagePortugueseSpeaking" to "Portuguese Speaking",
            "tagLanguagePuertoRican" to "Puerto Rican",
            "tagLanguagePunjabi" to "Punjabi",
            "tagLanguageRomanian" to "Romanian",
            "tagLanguageRussianSpeaking" to "Russian Speaking",
            "tagLanguageSalvadoran" to "Salvadoran",
            "tagLanguageSerbian" to "Serbian",
            "tagLanguageSlovakian" to "Slovakian",
            "tagLanguageSlovenian" to "Slovenian",
            "tagLanguageSouthAfrican" to "South African",
            "tagLanguageSpanish" to "Spanish",
            "tagLanguageSpanishSpeaking" to "Spanish Speaking",
            "tagLanguageSriLankan" to "Sri Lankan",
            "tagLanguageSwedish" to "Swedish",
            "tagLanguageSwiss" to "Swiss",
            "tagLanguageTamil" to "Tamil",
            "tagLanguageTelugu" to "Telugu",
            "tagLanguageThai" to "Thai",
            "tagLanguageTurkish" to "Turkish",
            "tagLanguageUKModels" to "British Models",
            "tagLanguageUSModels" to "American",
            "tagLanguageUgandan" to "Ugandan",
            "tagLanguageUkrainian" to "Ukrainian",
            "tagLanguageUruguayan" to "Uruguayan",
            "tagLanguageVenezuelan" to "Venezuelan",
            "tagLanguageVietnamese" to "Vietnamese",
            "tagLanguageZimbabwean" to "Zimbabwean",
            "tagMenTwinks" to "Twink",
            "vTubers" to "VTubers",
            "valentines" to "Valentines",
            "videoGames" to "Video Games",
            "worldTournament" to "World Tournament",
        )
    }
}
