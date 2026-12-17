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
 * SOOP（原 AfreecaTV）短视频（`CATCH`）解析器，范围限定为「性感舞蹈 / 比基尼 / 内衣」类公开短视频。
 *
 * 最后验证: 2026-12-17（直连，无需代理；偶发 TLS/读取超时，重试可恢复）。
 *
 * 站点协议:
 * - 列表与搜索走 `https://sch.sooplive.co.kr/api.php?m=vodSearch`（GET JSON，`Content-Type` 写 `text/html`）。
 *   `szFileType=CATCH` 只取短视频；`szOrder` 实测有效值 `view_cnt`（播放）、`reg_date`（最新）、
 *   `score`（相关性）。`HAS_MORE_LIST` 为 `false` 时无下一页，越界页返回空 `DATA`；垃圾词返回
 *   `TOTAL_CNT=0`、`DATA=[]`，`RELATED_DATA` / `CATCH_DATA` 等推荐区块为空，不带推荐兜底。
 * - 搜索结果混有全站短视频，只保留 `vod_category=00130000`（토크/캠방）且带「섹시댄스/비키니/란제리」等
 *   标签（或「여캠/남캠…」+「섹시」+「댄스」组合）的条目，并丢弃 `grade>=19`、付费(ppv)、粉丝/订阅专享、
 *   非 `OPEN_ALL` 条目。过滤后一页只剩少量条目，因此每个逻辑页合并读取 [RAW_PAGES_PER_PAGE] 个原站分页，
 *   避免出现「空页被当作列表结束」。
 * - 详情 `POST https://api.m.sooplive.co.kr/station/video/a/view`（表单 `nTitleNo` + `nApiLevel=10`，
 *   `Content-Type` 同样是 `text/html`）。短视频只允许单个 `hide=N` 分片，`file` 为带短期 `rp`/`ut`
 *   签名的 `manifest.m3u8`，所以 [getPages] 每次重新请求详情，不缓存也不在解析器内抓取 m3u8。
 *
 * 登录: 19+/订阅/付费内容需要原站账号与付费，不绕过，因此不实现登录；公开短视频匿名可看。
 * 域名: `vod.sooplive.co.kr` 与 `vod.sooplive.com` 实测互相跳转，公开链接与 Referer 使用 [domain]；
 * 搜索/详情 API 主机是固定的站点接口，不属于可配置域名。
 */
@ContentSourceParser("SOOP_SHORTVIDEO", "SOOP 短视频", "ko", type = ContentType.VIDEO)
internal class SoopShortVideo(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.SOOP_SHORTVIDEO, pageSize = PAGE_SIZE, searchPageSize = PAGE_SIZE) {

    override val configKeyDomain = ConfigKey.Domain("vod.sooplive.co.kr", "vod.sooplive.com")

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.POPULARITY,
        SortOrder.NEWEST,
        SortOrder.RELEVANCE,
    )

    override val defaultSortOrder: SortOrder = SortOrder.POPULARITY

    // 关键字搜索与单个话题 feed 不能叠加，站点没有排除标签或多标签组合。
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
            tagGroups = listOf(
                ContentTagGroup(title = "话题", tags = tags.toCollection(LinkedHashSet()), isExclusive = true),
            ),
            availableContentTypes = EnumSet.of(ContentType.VIDEO),
            availableContentRating = EnumSet.of(ContentRating.SUGGESTIVE),
        )
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        if (page < 1 || page > MAX_PAGE) {
            return emptyList()
        }
        if (filter.tagsExclude.isNotEmpty()) {
            throw ParseException("SOOP 短视频：不支持排除标签", "https://$domain/")
        }
        if (filter.tags.size > 1) {
            throw ParseException(
                "SOOP 短视频：只支持单个话题：${filter.tags.joinToString { it.key }}",
                "https://$domain/",
            )
        }
        val tagKey = filter.tags.singleOrNull()?.let(::parseTagKey)
        val query = filter.query?.trim().orEmpty()
        return when {
            query.isNotEmpty() && tagKey != null -> throw ParseException(
                "SOOP 短视频：搜索不支持同时按话题筛选",
                "https://$domain/",
            )
            query.isNotEmpty() -> search(query.take(MAX_KEYWORD_LENGTH), page, order)
            tagKey != null -> search(tagKey, page, order)
            else -> search(FEEDS.first().second, page, order)
        }
    }

    private fun parseTagKey(tag: ContentTag): String {
        val key = tag.key
        if (!TAG_KEY_REGEX.matches(key) || key !in FEED_KEYS) {
            throw ParseException("SOOP 短视频：无效的标签 key：$key", "https://$domain/")
        }
        return key
    }

    private fun apiOrder(order: SortOrder): String = when (order) {
        SortOrder.NEWEST -> "reg_date"
        SortOrder.RELEVANCE -> "score"
        else -> "view_cnt"
    }

    private suspend fun search(keyword: String, page: Int, order: SortOrder): List<Content> {
        val result = ArrayList<Content>()
        val seen = HashSet<String>()
        val firstRaw = (page - 1) * RAW_PAGES_PER_PAGE + 1
        for (rawPage in firstRaw until firstRaw + RAW_PAGES_PER_PAGE) {
            val url = searchUrl(keyword, rawPage, order)
            val json = fetchJson(url, post = null)
            if (json.optInt("RESULT", -1) != 1) {
                throw ParseException("SOOP 短视频：搜索响应 RESULT 异常", url)
            }
            if (json.opt("HAS_MORE_LIST") !is Boolean) {
                throw ParseException("SOOP 短视频：搜索响应缺少 HAS_MORE_LIST", url)
            }
            val data = json.optJSONArray("DATA")
                ?: throw ParseException("SOOP 短视频：搜索响应缺少 DATA", url)
            for (i in 0 until data.length()) {
                val row = data.optJSONObject(i)
                    ?: throw ParseException("SOOP 短视频：搜索响应包含无效条目", url)
                val rawId = row.rawString("title_no")
                val rawTitle = row.rawString("title")
                if (rawId.isNullOrEmpty() || rawTitle.isNullOrEmpty() || row.opt("file_type") !is String) {
                    throw ParseException("SOOP 短视频：搜索响应条目字段无效", url)
                }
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

    private fun searchUrl(keyword: String, rawPage: Int, order: SortOrder): String =
        "https://$SEARCH_HOST/api.php?l=DF&m=vodSearch&w=webk&isMobile=0&szType=json&c=UTF-8&v=5.0&tab=vod" +
            "&isHashSearch=0&szKeyword=${keyword.urlEncoded()}&szFileType=$FILE_TYPE" +
            "&szTerm=1year&nPageNo=$rawPage&nListCnt=$RAW_LIST_COUNT&location=total_search&szOrder=${apiOrder(order)}"

    private fun parseRow(row: JSONObject): Content? {
        if (!isInScope(row.optString("file_type"), row.optString("vod_category"), tagsOf(row))) {
            return null
        }
        val id = row.rawString("title_no").orEmpty()
        val title = row.rawString("title").orEmpty().trim()
        if (!TITLE_NO_REGEX.matches(id) || title.isEmpty()) {
            return null
        }
        if ((numberOf(row.opt("grade")) ?: 0.0) >= ADULT_GRADE ||
            rawTruthy(row.opt("ppv")) || row.optString("ppv_yn") == "Y" ||
            (numberOf(row.opt("fan_flag")) ?: 0.0) > 0.0 ||
            (numberOf(row.opt("subs_flag")) ?: 0.0) > 0.0 ||
            !isAuthAllowed(row.opt("auth"))
        ) {
            return null
        }
        val cover = searchCover(row)
        val author = row.rawString("user_nick").orEmpty().trim()
        return Content(
            id = generateUid("soop_shortvideo:$id"),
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
            description = describe(durationOf(row), viewsOf(row)),
            chapters = null,
            source = source,
        )
    }

    /** 原站短视频的内容范围：焦点分类 + 舞蹈/比基尼/内衣类标签，不用标题或年龄分级替代。 */
    private fun isInScope(fileType: String, category: String, tags: List<String>): Boolean {
        if (fileType != FILE_TYPE || category != FOCUS_CATEGORY) {
            return false
        }
        if (tags.any { it in FOCUS_TAGS }) {
            return true
        }
        return tags.any { it in STREAMER_TAGS } && "섹시" in tags && "댄스" in tags
    }

    private fun isAuthAllowed(value: Any?): Boolean = when (value) {
        null, JSONObject.NULL -> true
        is String -> value.isEmpty() || value == AUTH_OPEN
        else -> !rawTruthy(value)
    }

    private fun tagsOf(json: JSONObject): List<String> {
        val array = json.optJSONArray("hash_tags") ?: return emptyList()
        val result = ArrayList<String>(array.length())
        for (i in 0 until array.length()) {
            val value = array.opt(i)
            if (value is String) {
                val tag = value.trim()
                if (tag.isNotEmpty()) {
                    result += tag
                }
            }
        }
        return result
    }

    private fun searchCover(row: JSONObject): String? {
        val vertical = row.rawString("v_thumb").orEmpty().trim().ifEmpty {
            if (rawTruthy(row.opt("use_vertical_thumbnail"))) {
                row.rawString("vertical_thumbnail_path").orEmpty().trim()
            } else {
                ""
            }
        }
        val raw = vertical.ifEmpty { row.rawString("thumbnail_path").orEmpty().trim() }
            .ifEmpty { row.rawString("thumbnail").orEmpty().trim() }
        return coverUrl(raw)
    }

    private fun coverUrl(raw: String): String? {
        val value = raw.trim()
        if (value.isEmpty()) {
            return null
        }
        // 原站历史数据仍给 http 图片，统一升级为 https；不按固定图片主机限制。
        val url = value.toHttpUrlOrNull() ?: return null
        if (url.scheme != "http" && url.scheme != "https") {
            return null
        }
        return url.newBuilder().scheme("https").build().toString()
    }

    private fun durationOf(row: JSONObject): Long? {
        val milliseconds = numberOf(row.opt("total_file_duration"))?.takeIf { it.isFinite() && it > 0.0 }
            ?: numberOf(row.opt("vod_duration"))?.takeIf { it.isFinite() && it > 0.0 }
        if (milliseconds != null) {
            return milliseconds.toLong().takeIf { it > 0L }
        }
        val parts = row.rawString("duration").orEmpty().split(':')
        if (parts.size < 2 || parts.any { part -> part.isEmpty() || part.any { !it.isDigit() } }) {
            return null
        }
        var seconds = 0L
        for (part in parts) {
            val value = part.toLongOrNull() ?: return null
            if (seconds > (Long.MAX_VALUE - value) / 60) {
                return null
            }
            seconds = seconds * 60 + value
        }
        if (seconds > Long.MAX_VALUE / 1000) {
            return null
        }
        return seconds * 1000
    }

    private fun viewsOf(row: JSONObject): Long? =
        numberOf(row.opt("view_cnt"))?.takeIf { it.isFinite() && it >= 0.0 }?.toLong()

    private fun describe(durationMs: Long?, views: Long?): String? =
        listOfNotNull(
            durationMs?.takeIf { it > 0 }?.let { "时长: ${formatDuration(it)}" },
            views?.takeIf { it >= 0 }?.let { "播放: $it" },
        ).joinToString("\n").ifEmpty { null }

    override suspend fun getDetails(manga: Content): Content {
        val id = titleNoOf(manga.url)
        val data = loadVideo(id)
        val parts = partsOf(id, data)
        val tagNames = tagsOf(data)
        val tags = LinkedHashSet<ContentTag>()
        for (name in tagNames) {
            // 只暴露可被列表接口回查的 feed 话题；泛标签（如「여캠」）单独搜索会被范围过滤为空。
            if (name in FEED_KEYS) {
                tags += ContentTag(name, name, source)
            }
        }
        val cover = coverUrl(data.optString("thumb")) ?: manga.coverUrl
        val uploaded = parseUploadTime(data.optString("write_tm"))
        val author = data.optString("writer_nick").trim()
        val description = describe(durationOf(data), viewsOf(data))
        val chapters = parts.mapIndexed { index, part ->
            ContentChapter(
                id = generateUid("soop_shortvideo:$id/${part.key}"),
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
            throw ParseException("SOOP 短视频：无法解析分片地址", chapter.url)
        }
        // 签名 rp/ut 短期有效：每次取播放地址都重新请求详情，不复用旧链接。
        val part = partsOf(id, loadVideo(id)).firstOrNull { it.key == key }
            ?: throw NotFoundException("SOOP 短视频：分片 $key 不存在", chapter.url)
        val headers = mapOf(
            "User-Agent" to config[userAgentKey],
            "Referer" to "https://$domain/player/$id",
        )
        return listOf(
            ContentPage(
                id = generateUid("soop_shortvideo:$id/$key"),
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
        val code = numberOf(data?.opt("code"))?.toInt() ?: 0
        if (code == CODE_NOT_FOUND) {
            throw NotFoundException("SOOP 短视频：视频 $id 不存在", url)
        }
        if (code == CODE_UNAVAILABLE) {
            throw ParseException("SOOP 短视频：视频 $id 暂不可播放", url)
        }
        if (numberOf(json.opt("result")) != 1.0 || data == null) {
            throw ParseException("SOOP 短视频：视频 $id 详情响应无效", url)
        }
        if (code < 0) {
            throw ParseException("SOOP 短视频：视频 $id 暂不可播放（code=$code）", url)
        }
        if (data.rawString("title_no") != id) {
            throw NotFoundException("SOOP 短视频：视频 $id 不存在", url)
        }
        if (!isInScope(data.optString("file_type"), data.optString("vod_category"), tagsOf(data))) {
            throw ParseException("SOOP 短视频：视频 $id 不在本来源内容范围内", url)
        }
        if (data.opt("adult_status") == "notLogin" ||
            (numberOf(data.opt("grade")) ?: 0.0) >= ADULT_GRADE ||
            rawTruthy(data.opt("sub_upload_type")) ||
            rawTruthy(data.opt("is_paid")) ||
            rawTruthy(data.opt("is_ppv"))
        ) {
            throw ParseException("SOOP 短视频：视频 $id 需要原站认证、订阅或付费", url)
        }
        if (data.opt("flag") != "SUCCEED" || numberOf(data.opt("is_public")) != 1.0) {
            throw ParseException("SOOP 短视频：视频 $id 暂不可播放", url)
        }
        if (data.rawString("title").orEmpty().isEmpty() || data.optJSONArray("files") == null) {
            throw ParseException("SOOP 短视频：视频 $id 缺少标题或分片信息", url)
        }
        return data
    }

    private fun partsOf(id: String, data: JSONObject): List<Part> {
        val url = "https://$API_HOST/station/video/a/view"
        val files = data.optJSONArray("files")
            ?: throw ParseException("SOOP 短视频：视频 $id 缺少 files", url)
        if (files.length() == 0) {
            throw ParseException("SOOP 短视频：视频 $id 没有可播放分片", url)
        }
        val parts = ArrayList<Part>(files.length())
        for (i in 0 until files.length()) {
            val file = files.optJSONObject(i)
                ?: throw ParseException("SOOP 短视频：视频 $id 的分片信息无效", url)
            if (file.optString("hide") != "N") {
                throw ParseException("SOOP 短视频：视频 $id 暂不可播放", url)
            }
            val key = file.rawString("file_info_key").orEmpty().ifEmpty {
                val idx = strictInt(file.opt("idx"))
                if (idx != null && idx > 0) idx.toString() else ""
            }
            if (!PART_KEY_REGEX.matches(key)) {
                throw ParseException("SOOP 短视频：视频 $id 的分片标识无效", url)
            }
            val order = strictInt(file.opt("file_order"))
                ?: throw ParseException("SOOP 短视频：视频 $id 的分片序号无效", url)
            if (order < 1) {
                throw ParseException("SOOP 短视频：视频 $id 的分片序号无效", url)
            }
            val media = mediaUrl(file.optString("file"))
                ?: throw ParseException("SOOP 短视频：视频 $id 的播放地址无效", url)
            parts += Part(key, order, media)
        }
        parts.sortBy { it.order }
        if (parts.map { it.key }.toSet().size != parts.size || parts.map { it.order }.toSet().size != parts.size) {
            throw ParseException("SOOP 短视频：视频 $id 的分片标识或序号重复", url)
        }
        if (parts.size != 1) {
            throw ParseException("SOOP 短视频：视频 $id 不是单个分片的短视频", url)
        }
        return parts
    }

    private fun mediaUrl(raw: String): String? {
        val value = raw.trim()
        if (value.isEmpty()) {
            return null
        }
        val resolved = "https://$domain/".toHttpUrl().resolve(value) ?: return null
        if (resolved.scheme != "https") {
            return null
        }
        if (!resolved.encodedPath.endsWith(".m3u8", ignoreCase = true)) {
            return null
        }
        return resolved.toString()
    }

    private suspend fun fetchJson(
        url: String,
        post: Map<String, String>?,
        headers: Headers = getRequestHeaders(),
    ): JSONObject {
        val response = if (post == null) {
            webClient.httpGet(url, headers)
        } else {
            webClient.httpPost(url.toHttpUrl(), post, headers)
        }
        // 站点把 JSON 标成 text/html，所以不依赖 Content-Type，直接按文本解析。
        val body = response.use { it.body.string() }
        return try {
            JSONObject(body)
        } catch (e: JSONException) {
            throw ParseException("SOOP 短视频：响应不是有效 JSON：${e.message}", url)
        }
    }

    private fun titleNoOf(url: String): String =
        PLAYER_PATH_REGEX.find(url)?.groupValues?.get(1)
            ?: throw ParseException("SOOP 短视频：无法从地址解析视频编号", url)

    private fun playerPath(id: String) = "/player/$id"

    private fun String.toAbsoluteUrlOnDomain() = "https://$domain$this"

    private fun JSONObject.rawString(name: String): String? {
        val value = opt(name) ?: return null
        if (value == JSONObject.NULL) {
            return null
        }
        return value.toString()
    }

    private fun rawTruthy(value: Any?): Boolean = when (value) {
        null, JSONObject.NULL -> false
        is Boolean -> value
        is Number -> value.toDouble() != 0.0
        is String -> value.isNotEmpty()
        else -> true
    }

    private fun numberOf(value: Any?): Double? = when (value) {
        null, JSONObject.NULL -> null
        is Number -> value.toDouble()
        is String -> value.trim().toDoubleOrNull()
        is Boolean -> if (value) 1.0 else 0.0
        else -> null
    }

    private fun strictInt(value: Any?): Int? {
        val number = when (value) {
            is Int -> return value
            is Long -> return value.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()
            is Number -> value.toDouble()
            is String -> value.trim().toDoubleOrNull()
            else -> return null
        } ?: return null
        if (!number.isFinite() || number != Math.floor(number)) {
            return null
        }
        if (number < Int.MIN_VALUE || number > Int.MAX_VALUE) {
            return null
        }
        return number.toInt()
    }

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
        const val FILE_TYPE = "CATCH"
        const val FOCUS_CATEGORY = "00130000"
        const val AUTH_OPEN = "OPEN_ALL"
        const val ADULT_GRADE = 19.0
        const val CODE_NOT_FOUND = -6221
        const val CODE_UNAVAILABLE = -6205
        const val TIME_LENGTH = 19

        val FEEDS = listOf("性感舞蹈" to "섹시댄스", "比基尼" to "비키니", "内衣" to "란제리")
        val FEED_KEYS = FEEDS.map { it.second }.toSet()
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
