package org.skepsun.kototoro.parsers.site.all

import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONException
import org.json.JSONObject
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
import org.skepsun.kototoro.parsers.util.urlEncoded
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.EnumSet

/**
 * SOOP（原 AfreecaTV）主播录播（VOD `REVIEW`）解析器，范围限定为「性感舞蹈 / 比基尼 / 内衣」类录播。
 *
 * 最后验证: 2026-12-17（直连，无需代理；偶发 TLS/读取超时，重试可恢复）。
 *
 * 站点协议:
 * - 列表与搜索走 `https://sch.sooplive.co.kr/api.php?m=vodSearch`（GET JSON，`Content-Type` 写 `text/html`）。
 *   `szFileType=REVIEW` 只取主播录播；`szOrder` 实测有效值 `view_cnt`（播放）、`reg_date`（最新）、`score`（相关性）；
 *   `isHashSearch=1` 按话题标签搜索，`0` 为标题/全文关键字。`HAS_MORE_LIST` 为 `false` 时无下一页，
 *   越界页返回空 `DATA`；垃圾词返回 `TOTAL_CNT=0`、`DATA=[]`，没有推荐兜底。
 * - 搜索结果混有全站录播，只保留 `vod_category=00130000`（토크/캠방）且带「섹시댄스/비키니/란제리」等标签的条目，
 *   并丢弃 `grade>=19`、非 `OPEN_ALL`、付费(ppv)、粉丝/订阅专享条目。过滤后一页只剩少量条目，
 *   因此每个逻辑页合并读取 [RAW_PAGES_PER_PAGE] 个原站分页，避免出现「空页被当作列表结束」。
 * - 详情 `POST https://api.m.sooplive.co.kr/station/video/a/view`（表单 `nTitleNo` + `nApiLevel=10`，
 *   `Content-Type` 同样是 `text/html`）。`data.files[]` 每段是一个分集（实测最多 4 段），`file` 为
 *   `manifest.m3u8?rp=…&ut=…`，`ut` 是短期签名，所以 [getPages] 每次重新请求详情，不缓存也不在解析器内抓取 m3u8。
 *
 * 登录: 订阅/年龄限制内容需要原站账号与付费，不绕过，因此不实现登录；公开录播匿名可看。
 * 域名: `vod.sooplive.co.kr` 与 `vod.sooplive.com` 实测互相跳转，公开链接与 Referer 使用 [domain]；
 * 搜索/详情 API 主机是固定的站点接口，不属于可配置域名。
 */
@ContentSourceParser("SOOP_RECORDING", "SOOP 录播", "ko", type = ContentType.VIDEO)
internal class SoopRecording(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.SOOP_RECORDING, pageSize = PAGE_SIZE, searchPageSize = PAGE_SIZE) {

    override val configKeyDomain = ConfigKey.Domain("vod.sooplive.co.kr", "vod.sooplive.com")

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.POPULARITY,
        SortOrder.NEWEST,
        SortOrder.RELEVANCE,
    )

    override val defaultSortOrder: SortOrder = SortOrder.POPULARITY

    // 关键字（标题搜索）与话题标签是两种互斥的查询，不能叠加。
    override val filterCapabilities: ContentListFilterCapabilities = ContentListFilterCapabilities(
        isMultipleTagsSupported = false,
        isTagsExclusionSupported = false,
        isSearchSupported = true,
        isSearchWithFiltersSupported = false,
        isYearSupported = false,
        isYearRangeSupported = false,
        isOriginalLocaleSupported = false,
        isAuthorSearchSupported = false,
    )

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override fun getRequestHeaders(): Headers = Headers.Builder()
        .add("User-Agent", config[userAgentKey])
        .add("Accept", "application/json, text/plain, */*")
        .add("Accept-Language", "ko-KR,ko;q=0.9,en;q=0.8")
        .add("Referer", "https://$domain/")
        .build()

    // 筛选项是站点范围内固定的三个话题，没有动态请求，也就不需要缓存。
    override suspend fun getFilterOptions(): ContentListFilterOptions {
        val tags = FEEDS.map { (title, keyword) -> ContentTag(title, keyword, source) }
        return ContentListFilterOptions(
            availableTags = tags.toCollection(LinkedHashSet()),
            tagGroups = listOf(ContentTagGroup(title = "话题", tags = tags.toCollection(LinkedHashSet()), isExclusive = true)),
            availableContentTypes = EnumSet.of(ContentType.VIDEO),
            availableContentRating = EnumSet.of(ContentRating.SUGGESTIVE),
        )
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        if (page < 1 || page > MAX_PAGE) {
            return emptyList()
        }
        if (filter.tagsExclude.isNotEmpty()) {
            throw ParseException("SOOP 录播：不支持排除标签", "https://$domain/")
        }
        val query = filter.query?.trim().orEmpty()
        return when {
            query.isNotEmpty() -> search(query.take(MAX_KEYWORD_LENGTH), hashTag = false, page, order)
            filter.tags.isEmpty() -> search(FEEDS.first().second, hashTag = true, page, order)
            filter.tags.size == 1 -> search(parseTagKey(filter.tags.first()), hashTag = true, page, order)
            else -> throw ParseException(
                "SOOP 录播：只支持单个话题：${filter.tags.joinToString { it.key }}",
                "https://$domain/",
            )
        }
    }

    private fun parseTagKey(tag: ContentTag): String {
        val key = tag.key
        if (!TAG_KEY_REGEX.matches(key)) {
            throw ParseException("SOOP 录播：无效的标签 key：$key", "https://$domain/")
        }
        return key
    }

    private fun apiOrder(order: SortOrder): String = when (order) {
        SortOrder.NEWEST -> "reg_date"
        SortOrder.RELEVANCE -> "score"
        else -> "view_cnt"
    }

    private suspend fun search(keyword: String, hashTag: Boolean, page: Int, order: SortOrder): List<Content> {
        val result = ArrayList<Content>()
        val seen = HashSet<String>()
        val firstRaw = (page - 1) * RAW_PAGES_PER_PAGE + 1
        for (rawPage in firstRaw until firstRaw + RAW_PAGES_PER_PAGE) {
            val url = searchUrl(keyword, hashTag, rawPage, order)
            val json = fetchJson(url, post = null)
            if (json.optInt("RESULT", -1) != 1) {
                throw ParseException("SOOP 录播：搜索响应 RESULT 异常", url)
            }
            val data = json.optJSONArray("DATA")
                ?: throw ParseException("SOOP 录播：搜索响应缺少 DATA", url)
            for (i in 0 until data.length()) {
                val row = data.optJSONObject(i) ?: continue
                val item = parseRow(row) ?: continue
                if (seen.add(item.url)) {
                    result += item
                }
            }
            if (data.length() == 0 || !json.optBoolean("HAS_MORE_LIST", false)) {
                break
            }
        }
        return result
    }

    private fun searchUrl(keyword: String, hashTag: Boolean, rawPage: Int, order: SortOrder): String =
        "https://$SEARCH_HOST/api.php?l=DF&m=vodSearch&w=webk&isMobile=0&szType=json&c=UTF-8&v=5.0&tab=vod" +
            "&isHashSearch=${if (hashTag) 1 else 0}&szKeyword=${keyword.urlEncoded()}&szFileType=$FILE_TYPE" +
            "&szTerm=1year&nPageNo=$rawPage&nListCnt=$RAW_LIST_COUNT&location=total_search&szOrder=${apiOrder(order)}"

    private fun parseRow(row: JSONObject): Content? {
        if (!isInScope(row.optString("file_type"), row.optString("vod_category"), tagsOf(row))) {
            return null
        }
        val id = row.optString("title_no").trim()
        val title = row.optString("title").trim()
        if (!TITLE_NO_REGEX.matches(id) || title.isEmpty()) {
            return null
        }
        if (row.optInt("grade", 0) >= ADULT_GRADE ||
            row.optBoolean("ppv", false) || row.optString("ppv_yn") == "Y" ||
            row.optInt("fan_flag", 0) > 0 || row.optInt("subs_flag", 0) > 0 ||
            row.optString("auth", AUTH_OPEN) != AUTH_OPEN
        ) {
            return null
        }
        val cover = coverUrl(row.optString("thumbnail_path"))
        val author = row.optString("user_nick").trim().ifEmpty { row.optString("station_name").trim() }
        return Content(
            id = generateUid("soop_recording:$id"),
            title = title,
            altTitles = emptySet(),
            url = playerPath(id),
            publicUrl = playerPath(id).toAbsoluteUrlOnDomain(),
            rating = RATING_UNKNOWN,
            contentRating = ContentRating.SUGGESTIVE,
            coverUrl = cover,
            tags = emptySet(),
            state = null,
            authors = if (author.isEmpty()) emptySet() else setOf(author),
            description = describe(row.optString("duration").trim().ifEmpty { null }, row.optString("view_cnt").toLongOrNull()),
            chapters = null,
            source = source,
        )
    }

    /** 原站录播的内容范围：焦点分类 + 舞蹈/比基尼/内衣类标签，不用标题或年龄分级替代。 */
    private fun isInScope(fileType: String, category: String, tags: List<String>): Boolean {
        if (fileType != FILE_TYPE || category != FOCUS_CATEGORY) {
            return false
        }
        if (tags.any { it in FOCUS_TAGS }) {
            return true
        }
        return tags.any { it in STREAMER_TAGS } && "섹시" in tags && "댄스" in tags
    }

    private fun tagsOf(json: JSONObject): List<String> {
        val array = json.optJSONArray("hash_tags") ?: return emptyList()
        val result = ArrayList<String>(array.length())
        for (i in 0 until array.length()) {
            val value = array.optString(i).trim()
            if (value.isNotEmpty()) {
                result += value
            }
        }
        return result
    }

    private fun coverUrl(raw: String): String? {
        val value = raw.trim()
        if (value.isEmpty()) {
            return null
        }
        // 历史数据仍给 http 图片，统一升级为 https。
        val upgraded = if (value.startsWith("http://")) "https://" + value.removePrefix("http://") else value
        return upgraded.takeIf { it.startsWith("https://") && it.toHttpUrlOrNull() != null }
    }

    private fun describe(duration: String?, views: Long?): String? =
        listOfNotNull(duration?.let { "时长: $it" }, views?.takeIf { it >= 0 }?.let { "播放: $it" })
            .joinToString("\n")
            .ifEmpty { null }

    override suspend fun getDetails(manga: Content): Content {
        val id = titleNoOf(manga.url)
        val data = loadVideo(id)
        val parts = partsOf(id, data)
        val tagNames = tagsOf(data)
        val tags = LinkedHashSet<ContentTag>()
        for (name in tagNames) {
            // 只暴露能被列表接口回查且落在内容范围内的话题；泛标签（如「여캠」）单独搜索会被范围过滤为空。
            if (name in FOCUS_TAGS && TAG_KEY_REGEX.matches(name)) {
                tags += ContentTag(name, name, source)
            }
        }
        val cover = coverUrl(data.optString("thumb")) ?: manga.coverUrl
        val uploaded = parseUploadTime(data.optString("write_tm"))
        val author = data.optString("writer_nick").trim()
        val durationMs = data.optLong("total_file_duration", -1L)
        val description = describe(
            durationMs.takeIf { it > 0 }?.let { formatDuration(it) },
            data.optLong("view_cnt", -1L),
        )
        val chapters = parts.mapIndexed { index, part ->
            ContentChapter(
                id = generateUid("soop_recording:$id/${part.key}"),
                title = if (parts.size == 1) "正片" else "Part ${index + 1}",
                number = (index + 1).toFloat(),
                volume = 0,
                url = "$id/${part.key}",
                scanlator = null,
                uploadDate = uploaded,
                branch = null,
                source = source,
            )
        }
        return manga.copy(
            title = data.optString("title").trim().ifEmpty { manga.title },
            contentRating = ContentRating.SUGGESTIVE,
            coverUrl = cover,
            largeCoverUrl = cover,
            tags = tags,
            authors = if (author.isEmpty()) manga.authors else setOf(author),
            description = description ?: manga.description,
            chapters = chapters,
        )
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val id = chapter.url.substringBefore('/')
        val key = chapter.url.substringAfter('/', "")
        if (!TITLE_NO_REGEX.matches(id) || !PART_KEY_REGEX.matches(key)) {
            throw ParseException("SOOP 录播：无法解析分集地址", chapter.url)
        }
        // 签名 ut 短期有效：每次取播放地址都重新请求详情，不复用旧链接。
        val part = partsOf(id, loadVideo(id)).firstOrNull { it.key == key }
            ?: throw NotFoundException("SOOP 录播：分集 $key 不存在", chapter.url)
        val headers = mapOf(
            "User-Agent" to config[userAgentKey],
            "Referer" to "https://$domain/player/$id",
        )
        return listOf(
            ContentPage(
                id = generateUid("soop_recording:$id/$key"),
                url = part.url,
                preview = null,
                headers = headers,
                source = source,
            ),
        )
    }

    private class Part(val key: String, val order: Int, val url: String)

    private suspend fun loadVideo(id: String): JSONObject {
        val url = "https://$API_HOST/station/video/a/view"
        val headers = getRequestHeaders().newBuilder()
            .set("Referer", "https://$domain/player/$id")
            .build()
        val json = fetchJson(url, post = mapOf("nTitleNo" to id, "nApiLevel" to "10"), headers = headers)
        val data = json.optJSONObject("data")
        val code = data?.optInt("code", 0) ?: 0
        if (code == CODE_NOT_FOUND) {
            throw NotFoundException("SOOP 录播：视频 $id 不存在", url)
        }
        if (code == CODE_UNAVAILABLE) {
            throw ParseException("SOOP 录播：视频 $id 暂不可播放", url)
        }
        if (json.optInt("result", -1) != 1 || data == null) {
            throw ParseException("SOOP 录播：视频 $id 详情响应无效", url)
        }
        if (code < 0) {
            throw ParseException("SOOP 录播：视频 $id 暂不可播放（code=$code）", url)
        }
        if (data.optString("title_no") != id) {
            throw NotFoundException("SOOP 录播：视频 $id 不存在", url)
        }
        if (!isInScope(data.optString("file_type"), data.optString("vod_category"), tagsOf(data))) {
            throw ParseException("SOOP 录播：视频 $id 不在本来源内容范围内", url)
        }
        if (data.optString("adult_status") == "notLogin" || data.optInt("grade", 0) >= ADULT_GRADE ||
            data.optString("sub_upload_type").isNotEmpty() || data.optBoolean("is_paid", false) ||
            data.optBoolean("is_ppv", false)
        ) {
            throw ParseException("SOOP 录播：视频 $id 需要原站认证、订阅或付费", url)
        }
        if (data.optString("flag") != "SUCCEED" || data.optInt("is_public", 0) != 1) {
            throw ParseException("SOOP 录播：视频 $id 暂不可播放", url)
        }
        return data
    }

    private fun partsOf(id: String, data: JSONObject): List<Part> {
        val url = "https://$API_HOST/station/video/a/view"
        val files = data.optJSONArray("files")
            ?: throw ParseException("SOOP 录播：视频 $id 缺少 files", url)
        val parts = ArrayList<Part>(files.length())
        for (i in 0 until files.length()) {
            val file = files.optJSONObject(i) ?: continue
            if (file.optString("hide") != "N") {
                continue
            }
            val key = file.optString("file_info_key").trim()
                .ifEmpty { file.optLong("idx", 0L).takeIf { it > 0 }?.toString().orEmpty() }
            if (!PART_KEY_REGEX.matches(key)) {
                throw ParseException("SOOP 录播：视频 $id 的分段标识无效", url)
            }
            val media = file.optString("file").trim().toHttpUrlOrNull()
            if (media == null || media.scheme != "https" || !media.encodedPath.endsWith(".m3u8")) {
                throw ParseException("SOOP 录播：视频 $id 的播放地址无效", url)
            }
            parts += Part(key, file.optInt("file_order", i + 1), media.toString())
        }
        val sorted = parts.sortedBy { it.order }.distinctBy { it.key }
        if (sorted.isEmpty()) {
            throw ParseException("SOOP 录播：视频 $id 没有可播放分段", url)
        }
        return sorted
    }

    private suspend fun fetchJson(
        url: String,
        post: Map<String, String>?,
        headers: Headers = getRequestHeaders(),
    ): JSONObject {
        val response = if (post == null) webClient.httpGet(url, headers) else webClient.httpPost(url.toHttpUrl(), post, headers)
        // 站点把 JSON 标成 text/html，所以不依赖 Content-Type，直接按文本解析。
        val body = response.use { it.body.string() }
        return try {
            JSONObject(body)
        } catch (e: JSONException) {
            throw ParseException("SOOP 录播：响应不是有效 JSON：${e.message}", url)
        }
    }

    private fun titleNoOf(url: String): String =
        PLAYER_PATH_REGEX.find(url)?.groupValues?.get(1)
            ?: throw ParseException("SOOP 录播：无法从地址解析视频编号", url)

    private fun playerPath(id: String) = "/player/$id"

    private fun String.toAbsoluteUrlOnDomain() = "https://$domain$this"

    private fun parseUploadTime(raw: String): Long {
        // 形如 "2026-11-23 00:07:27 ~ 2026-11-23 00:14:39"，取开始时间，站点时区为 KST。
        val start = raw.trim().take(TIME_LENGTH)
        return try {
            LocalDateTime.parse(start, TIME_FORMAT).atZone(KST).toInstant().toEpochMilli()
        } catch (_: DateTimeParseException) {
            0L
        }
    }

    private fun formatDuration(ms: Long): String {
        val total = ms / 1000
        val hours = total / 3600
        val minutes = total % 3600 / 60
        val seconds = total % 60
        return if (hours > 0) "%d:%02d:%02d".format(hours, minutes, seconds) else "%d:%02d".format(minutes, seconds)
    }

    private companion object {
        const val PAGE_SIZE = 30
        const val RAW_LIST_COUNT = 30
        const val RAW_PAGES_PER_PAGE = 3
        const val MAX_PAGE = 1000
        const val MAX_KEYWORD_LENGTH = 100
        const val SEARCH_HOST = "sch.sooplive.co.kr"
        const val API_HOST = "api.m.sooplive.co.kr"
        const val FILE_TYPE = "REVIEW"
        const val FOCUS_CATEGORY = "00130000"
        const val AUTH_OPEN = "OPEN_ALL"
        const val ADULT_GRADE = 19
        const val CODE_NOT_FOUND = -6221
        const val CODE_UNAVAILABLE = -6205
        const val TIME_LENGTH = 19

        val FEEDS = listOf("性感舞蹈" to "섹시댄스", "比基尼" to "비키니", "内衣" to "란제리")
        val FOCUS_TAGS = setOf("섹시댄스", "섹시여캠", "섹시남캠", "비키니", "란제리")
        val STREAMER_TAGS = setOf("여캠", "남캠", "신입여캠", "신입남캠")

        val TITLE_NO_REGEX = Regex("""[1-9][0-9]{0,11}""")
        val PLAYER_PATH_REGEX = Regex("""/player/([1-9][0-9]{0,11})""")
        val PART_KEY_REGEX = Regex("""[A-Za-z0-9_-]{1,128}""")
        val TAG_KEY_REGEX = Regex("""[\p{L}\p{N}_ -]{1,40}""")
        val TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
        val KST: ZoneId = ZoneId.of("Asia/Seoul")
    }
}
