package org.skepsun.kototoro.parsers.site.zh

import org.json.JSONObject
import org.jsoup.Jsoup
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
import org.skepsun.kototoro.parsers.util.json.getStringOrNull
import org.skepsun.kototoro.parsers.util.parseJson
import org.skepsun.kototoro.parsers.util.urlEncoded
import java.util.EnumSet

/**
 * giriGiriLove（爱动漫）视频解析器。
 *
 * 站点协议（JSON API，直连 `m3u8.girigirilove.com/api.php/Vod/`）：
 * - 列表/筛选/搜索：`get_list?offset={offset}&limit={limit}&type_id=...&vod_class=...&vod_area=...&vod_year=...&vod_name=...`
 *   - `type_id=1` 无数据（total=0），默认使用有数据的 `type_id=2`（日漫）；`type_id=3` 为欧美，`type_id=21` 为动画电影。
 *   - `vod_area` 对应季度筛选（一月/四月/七月/十月），实测有效；`vod_year` 对应年份筛选（`year` 参数会被服务端忽略）。
 *   - `by=time|hits|score` 与 `vod_lang` 被服务端忽略，仅支持默认更新时间顺序。
 * - 分类：`get_class?type_id=2` 返回 24 个中文分类。
 * - 详情：`get_detail?vod_id={id}` 返回元数据与 `vod_play_from` / `vod_play_url`（`$$$` 分线路、`#` 分集、`$` 分集名与直链）。
 */
@ContentSourceParser("GIRIGIRILOVE", "giriGiriLove", "zh", type = ContentType.VIDEO)
internal class GiriGiriLove(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.GIRIGIRILOVE, pageSize = PAGE_SIZE) {

    override val configKeyDomain = ConfigKey.Domain("m3u8.girigirilove.com")

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(SortOrder.UPDATED)

    override val filterCapabilities: ContentListFilterCapabilities
        get() = ContentListFilterCapabilities(
            isSearchSupported = true,
            isSearchWithFiltersSupported = true,
            isMultipleTagsSupported = true,
            isYearSupported = true,
        )

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override suspend fun getFilterOptions(): ContentListFilterOptions {
        val channelTags = CHANNELS.map { (id, title) ->
            ContentTag(title, "$TAG_PREFIX_TYPE$id", source)
        }.toSet()
        val seasonTags = SEASONS.map { name ->
            ContentTag(name, "$TAG_PREFIX_SEASON$name", source)
        }.toSet()
        val classTags = CLASSES.map { name ->
            ContentTag(name, "$TAG_PREFIX_CLASS$name", source)
        }.toSet()
        return ContentListFilterOptions(
            availableTags = classTags + seasonTags + channelTags,
            tagGroups = listOf(
                ContentTagGroup("分类", classTags),
                ContentTagGroup("季度", seasonTags),
                ContentTagGroup("分区", channelTags),
            ),
            availableContentTypes = EnumSet.of(ContentType.VIDEO),
        )
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        val url = listUrl(page, filter)
        val json = webClient.httpGet(url).parseJson()
        return parseListResponse(json, url)
    }

    override suspend fun getDetails(manga: Content): Content {
        val vodId = extractVodId(manga.url)
        val url = detailUrl(vodId)
        val json = webClient.httpGet(url).parseJson()
        return parseDetailResponse(json, manga, url)
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val streamUrl = chapter.url.trim()
        if (!isHttpUrl(streamUrl)) {
            throw ParseException("giriGiriLove: 章节播放地址无效", chapter.url)
        }
        return listOf(
            ContentPage(
                id = generateUid(streamUrl),
                url = streamUrl,
                preview = null,
                source = source,
            ),
        )
    }

    internal fun listUrl(page: Int, filter: ContentListFilter): String {
        val safePage = page.coerceAtLeast(1)
        val offset = (safePage - 1) * pageSize
        val query = filter.query?.trim().orEmpty()
        val explicitTypeId = filter.tags
            .firstOrNull { it.key.startsWith(TAG_PREFIX_TYPE) }
            ?.key
            ?.removePrefix(TAG_PREFIX_TYPE)
            ?.takeIf { it.isNotBlank() }
        // 搜索且未显式选分区时不传 type_id，避免把结果限制在日漫分区
        val typeId = explicitTypeId ?: if (query.isEmpty()) DEFAULT_TYPE_ID else null
        val vodArea = filter.tags
            .firstOrNull { it.key.startsWith(TAG_PREFIX_SEASON) }
            ?.key
            ?.removePrefix(TAG_PREFIX_SEASON)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            .orEmpty()
        val vodClasses = filter.tags
            .filter { it.key.startsWith(TAG_PREFIX_CLASS) }
            .mapNotNull { it.key.removePrefix(TAG_PREFIX_CLASS).trim().takeIf(String::isNotEmpty) }
            .joinToString(",")
        val year = filter.year.takeIf { it in 1980..2100 }?.toString().orEmpty()

        return buildString {
            append("https://").append(domain).append(API_PREFIX).append("/get_list")
            append("?offset=").append(offset)
            append("&limit=").append(pageSize)
            if (typeId != null) {
                append("&type_id=").append(typeId.urlEncoded())
            }
            if (vodClasses.isNotEmpty()) {
                append("&vod_class=").append(vodClasses.urlEncoded())
            }
            if (vodArea.isNotEmpty()) {
                append("&vod_area=").append(vodArea.urlEncoded())
            }
            if (year.isNotEmpty()) {
                append("&vod_year=").append(year)
            }
            if (query.isNotEmpty()) {
                append("&vod_name=").append(query.urlEncoded())
            }
        }
    }

    internal fun detailUrl(vodId: String): String {
        return "https://$domain$API_PREFIX/get_detail?vod_id=${vodId.urlEncoded()}"
    }

    internal fun parseListResponse(json: JSONObject, requestUrl: String = ""): List<Content> {
        if (json.optInt("code", -1) != 1) {
            val msg = json.optString("msg", "unknown error")
            throw ParseException("giriGiriLove: 列表接口异常 ($msg)", requestUrl)
        }
        val info = json.optJSONObject("info")
            ?: throw ParseException("giriGiriLove: 列表响应缺少 info 字段", requestUrl)
        if (!info.has("total") || info.isNull("total")) {
            throw ParseException("giriGiriLove: 列表响应缺少 total 字段", requestUrl)
        }
        val rows = info.optJSONArray("rows")
            ?: throw ParseException("giriGiriLove: 列表响应缺少 rows 字段", requestUrl)

        val total = info.optInt("total", 0)
        val offset = info.optInt("offset", 0)
        val limit = info.optInt("limit", pageSize).coerceAtLeast(1)
        if (total <= 0 || offset >= total) {
            return emptyList()
        }
        val totalPages = (total + limit - 1) / limit
        val currentPage = (offset / limit) + 1
        if (currentPage > totalPages) {
            return emptyList()
        }

        return buildList(rows.length()) {
            for (i in 0 until rows.length()) {
                val item = rows.optJSONObject(i) ?: continue
                parseListItem(item)?.let(::add)
            }
        }
    }

    internal fun parseDetailResponse(json: JSONObject, base: Content, requestUrl: String = ""): Content {
        if (json.optInt("code", -1) != 1) {
            val msg = json.optString("msg", "unknown error")
            throw ParseException("giriGiriLove: 详情接口异常 ($msg)", requestUrl)
        }
        val info = json.optJSONObject("info")
            ?: throw ParseException("giriGiriLove: 详情响应缺少 info 字段", requestUrl)

        val vodId = info.optInt("vod_id", 0).takeIf { it > 0 }?.toString()
            ?: extractVodId(base.url)
        val title = info.getStringOrNull("vod_name")?.trim()?.takeIf { it.isNotEmpty() } ?: base.title
        val altTitles = info.getStringOrNull("vod_sub")
            ?.split("/", "、", ",")
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() && it != title }
            ?.toSet()
            ?: base.altTitles
        val coverUrl = normalizeCoverUrl(info.getStringOrNull("vod_pic")) ?: base.coverUrl
        val description = cleanHtmlText(info.getStringOrNull("vod_content"))
            ?: info.getStringOrNull("vod_blurb")?.trim()?.takeIf { it.isNotEmpty() }
            ?: base.description
        val tags = parseClassTags(info.getStringOrNull("vod_class")).ifEmpty { base.tags }
        val authors = buildSet {
            splitPeople(info.getStringOrNull("vod_director")).forEach(::add)
            splitPeople(info.getStringOrNull("vod_writer")).forEach(::add)
        }.ifEmpty { base.authors }
        val state = when {
            info.has("vod_isend") && info.optInt("vod_isend", 0) == 1 -> ContentState.FINISHED
            info.has("vod_isend") -> ContentState.ONGOING
            else -> base.state
        }
        val rating = parseRating(info.getStringOrNull("vod_score")).let {
            if (it != RATING_UNKNOWN) it else base.rating
        }
        val chapters = parseChapters(
            vodId = vodId,
            playFromRaw = info.getStringOrNull("vod_play_from").orEmpty(),
            playUrlRaw = info.getStringOrNull("vod_play_url").orEmpty(),
        )

        return base.copy(
            title = title,
            altTitles = altTitles,
            coverUrl = coverUrl,
            description = description,
            tags = tags,
            authors = authors,
            state = state,
            rating = rating,
            chapters = chapters,
            contentRating = ContentRating.SAFE,
        )
    }

    private fun parseListItem(item: JSONObject): Content? {
        val vodId = item.optInt("vod_id", 0)
        if (vodId <= 0) return null
        val title = item.getStringOrNull("vod_name")?.trim().orEmpty()
        if (title.isEmpty()) return null

        val relUrl = "/GV$vodId/"
        val coverUrl = normalizeCoverUrl(item.getStringOrNull("vod_pic"))
        val description = item.getStringOrNull("vod_blurb")?.trim()?.takeIf { it.isNotEmpty() }
        val rating = parseRating(item.getStringOrNull("vod_score"))
        val tags = parseClassTags(item.getStringOrNull("vod_class"))
        val remarks = item.getStringOrNull("vod_remarks")?.trim().orEmpty()
        val state = when {
            remarks.contains("全") || remarks.contains("完结") -> ContentState.FINISHED
            remarks.contains("更新") -> ContentState.ONGOING
            else -> null
        }

        return Content(
            id = generateUid(relUrl),
            url = relUrl,
            publicUrl = "https://$WEB_HOST$relUrl",
            title = title,
            altTitles = emptySet(),
            coverUrl = coverUrl,
            largeCoverUrl = null,
            authors = emptySet(),
            tags = tags,
            state = state,
            description = description,
            contentRating = ContentRating.SAFE,
            source = source,
            rating = rating,
        )
    }

    private data class BranchGroup(
        val priority: Int,
        val originalIndex: Int,
        val chapters: List<ContentChapter>,
    )

    private fun parseChapters(vodId: String, playFromRaw: String, playUrlRaw: String): List<ContentChapter> {
        if (playUrlRaw.isBlank()) return emptyList()
        val fromList = playFromRaw.split("$$$")
        val urlGroups = playUrlRaw.split("$$$")
        val branchGroups = ArrayList<BranchGroup>(urlGroups.size)

        for (groupIdx in urlGroups.indices) {
            val rawCode = fromList.getOrNull(groupIdx)?.trim().orEmpty()
            val lineCode = rawCode.ifEmpty { "line$groupIdx" }
            val branchName = mapBranchName(rawCode)
            val entries = urlGroups[groupIdx].split('#')
            val branchChapters = ArrayList<ContentChapter>(entries.size)
            var epNumber = 0
            for (entry in entries) {
                val trimmed = entry.trim()
                if (trimmed.isEmpty()) continue
                val parts = trimmed.split('$', limit = 2)
                val (epTitle, epUrl) = if (parts.size == 2) {
                    parts[0].trim() to parts[1].trim()
                } else {
                    "" to parts[0].trim()
                }
                if (!isHttpUrl(epUrl)) continue
                epNumber++
                val chapterTitle = epTitle.ifEmpty { "第${epNumber}集" }
                branchChapters.add(
                    ContentChapter(
                        id = generateUid("$vodId:$lineCode:$epNumber"),
                        title = chapterTitle,
                        number = epNumber.toFloat(),
                        volume = 0,
                        url = epUrl,
                        scanlator = null,
                        uploadDate = 0L,
                        branch = branchName,
                        source = source,
                    ),
                )
            }
            if (branchChapters.isNotEmpty()) {
                branchGroups.add(
                    BranchGroup(
                        priority = branchPriority(rawCode, branchChapters),
                        originalIndex = groupIdx,
                        chapters = branchChapters,
                    ),
                )
            }
        }
        return branchGroups
            .sortedWith(compareBy<BranchGroup> { it.priority }.thenBy { it.originalIndex })
            .flatMap { it.chapters }
    }

    private fun branchPriority(rawCode: String, chapters: List<ContentChapter>): Int {
        val code = rawCode.lowercase()
        val firstUrl = chapters.firstOrNull()?.url?.lowercase().orEmpty()
        return when {
            code == "chs" -> 0
            code == "cht" -> 1
            code.contains("ana") || firstUrl.contains("://ana.") -> 2
            code.contains("akua") || firstUrl.contains("://akua.") -> 3
            else -> 10
        }
    }

    private fun isHttpUrl(url: String): Boolean {
        return url.startsWith("http://") || url.startsWith("https://")
    }

    private fun mapBranchName(code: String): String = when (code.lowercase()) {
        "cht" -> "繁中"
        "chs" -> "简中"
        "" -> "默认"
        else -> code
    }

    private fun parseClassTags(raw: String?): Set<ContentTag> {
        if (raw.isNullOrBlank()) return emptySet()
        return raw.split(',', '，', '/', ' ')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { ContentTag(it, "$TAG_PREFIX_CLASS$it", source) }
            .toSet()
    }

    private fun splitPeople(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split('/', ',', '、')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    }

    private fun cleanHtmlText(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val text = Jsoup.parse(raw).text().trim()
        return text.takeIf { it.isNotEmpty() }
    }

    private fun parseRating(raw: String?): Float {
        val score = raw?.trim()?.toFloatOrNull() ?: return RATING_UNKNOWN
        return if (score > 0f) (score / 10f).coerceIn(0f, 1f) else RATING_UNKNOWN
    }

    private fun normalizeCoverUrl(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return when {
            isHttpUrl(trimmed) -> trimmed
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("/") -> "https://$IMAGE_HOST$trimmed"
            else -> "https://$IMAGE_HOST/$trimmed"
        }
    }

    private fun extractVodId(url: String): String {
        val digits = Regex("""(\d+)""").find(url)?.groupValues?.getOrNull(1)
        return digits ?: throw ParseException("giriGiriLove: 无法解析作品 ID", url)
    }

    private companion object {
        const val PAGE_SIZE = 20
        const val API_PREFIX = "/api.php/Vod"
        const val DEFAULT_TYPE_ID = "2"
        const val WEB_HOST = "bg.girigirilove.com"
        const val IMAGE_HOST = "jpg.girigirilove.com"
        const val TAG_PREFIX_CLASS = "class:"
        const val TAG_PREFIX_SEASON = "area:"
        const val TAG_PREFIX_TYPE = "type:"

        val CHANNELS = listOf(
            "2" to "日漫",
            "3" to "欧美",
            "21" to "动画电影",
        )

        val SEASONS = listOf("一月", "四月", "七月", "十月")

        val CLASSES = listOf(
            "喜剧", "爱情", "恐怖", "动作", "科幻", "剧情",
            "战争", "奇幻", "冒险", "悬疑", "校园", "后宫",
            "热血", "运动", "职场", "百合", "乙女", "机甲",
            "日常", "魔法少女", "异世界", "爱抖露", "音乐", "萌",
        )
    }
}
