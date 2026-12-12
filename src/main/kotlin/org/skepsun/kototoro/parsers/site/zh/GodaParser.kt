@file:OptIn(org.skepsun.kototoro.parsers.InternalParsersApi::class)

package org.skepsun.kototoro.parsers.site.zh

import okhttp3.Headers
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.skepsun.kototoro.parsers.InternalParsersApi
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentSourceParser
import org.skepsun.kototoro.parsers.core.PagedContentParser
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentListFilterCapabilities
import org.skepsun.kototoro.parsers.model.ContentListFilterOptions
import org.skepsun.kototoro.parsers.model.ContentPage
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentTagGroup
import org.skepsun.kototoro.parsers.model.ContentParserSource
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid
import org.skepsun.kototoro.parsers.util.parseHtml
import org.skepsun.kototoro.parsers.util.parseJsonObject
import org.skepsun.kototoro.parsers.util.json.mapJSONIndexed
import org.skepsun.kototoro.parsers.util.urlEncoded
import java.util.Base64
import java.util.EnumSet

/**
 * GoDa 漫画 / G社漫画（godamh.com / m.g-mh.org）
 * 参考 venera-configs/goda.js
 */
@ContentSourceParser(
    "GODA", "GoDa漫画", "zh",
    siteUrl = "https://godamh.com/",
    iconUrl = "https://godamh.com/favicon.ico",
)
internal class GodaParser(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.GODA, pageSize = 20) {

    override val configKeyDomain = org.skepsun.kototoro.parsers.config.ConfigKey.Domain(
        "godamh.com",
        "m.g-mh.org",
        "g-mh.org",
    )
    override val availableSortOrders: Set<SortOrder> = EnumSet.of(SortOrder.POPULARITY, SortOrder.UPDATED, SortOrder.NEWEST)

    private val apiDomain = org.skepsun.kototoro.parsers.config.ConfigKey.Domain("v2.apikk.top")
    private val imageLine2Domain = org.skepsun.kototoro.parsers.config.ConfigKey.Domain("c-nd2-1.6wm.top")
    private val imageDefaultDomain = org.skepsun.kototoro.parsers.config.ConfigKey.Domain("c-nd3-1.6wm.top")

    private val typeTags: List<ContentTag> = listOf(
        "全部" to "/manga",
        "韩漫" to "/manga-genre/kr",
        "热门漫画" to "/manga-genre/hots",
        "国漫" to "/manga-genre/cn",
        "其他" to "/manga-genre/qita",
        "日漫" to "/manga-genre/jp",
        "欧美" to "/manga-genre/ou-mei",
    ).map { (t, path) -> ContentTag(t, path, source) }

    private val tagTags: List<ContentTag> = listOf(
        "复仇" to "/manga-tag/fuchou",
        "古风" to "/manga-tag/gufeng",
        "奇幻" to "/manga-tag/qihuan",
        "逆袭" to "/manga-tag/nixi",
        "异能" to "/manga-tag/yineng",
        "宅向" to "/manga-tag/zhaixiang",
        "穿越" to "/manga-tag/chuanyue",
        "热血" to "/manga-tag/rexue",
        "纯爱" to "/manga-tag/chunai",
        "系统" to "/manga-tag/xitong",
        "重生" to "/manga-tag/zhongsheng",
        "冒险" to "/manga-tag/maoxian",
        "灵异" to "/manga-tag/lingyi",
        "大女主" to "/manga-tag/danvzhu",
        "剧情" to "/manga-tag/juqing",
        "恋爱" to "/manga-tag/lianai",
        "玄幻" to "/manga-tag/xuanhuan",
        "女神" to "/manga-tag/nvshen",
        "科幻" to "/manga-tag/kehuan",
        "魔幻" to "/manga-tag/mohuan",
        "推理" to "/manga-tag/tuili",
        "猎奇" to "/manga-tag/lieqi",
        "治愈" to "/manga-tag/zhiyu",
        "都市" to "/manga-tag/doushi",
        "异形" to "/manga-tag/yixing",
        "青春" to "/manga-tag/qingchun",
        "末日" to "/manga-tag/mori",
        "悬疑" to "/manga-tag/xuanyi",
        "修仙" to "/manga-tag/xiuxian",
        "战斗" to "/manga-tag/zhandou",
    ).map { (t, path) -> ContentTag(t, path, source) }

    override val filterCapabilities: ContentListFilterCapabilities
        get() = ContentListFilterCapabilities(
            isSearchSupported = true,
            isSearchWithFiltersSupported = true,
            isMultipleTagsSupported = false,
        )

    override suspend fun getFilterOptions(): ContentListFilterOptions =
        ContentListFilterOptions(
            availableTags = (typeTags + tagTags).toSet(),
            tagGroups = listOf(
                ContentTagGroup("类型", typeTags.toSet()),
                ContentTagGroup("标签", tagTags.toSet()),
            ),
            availableContentRating = EnumSet.of(ContentRating.SAFE, ContentRating.SUGGESTIVE, ContentRating.ADULT),
        )

    private fun headers(): Headers = Headers.Builder()
        .add("User-Agent", UserAgents.CHROME_DESKTOP)
        .add("Referer", "https://${domain}/")
        .build()

    private fun apiBase(): String = "https://${config[apiDomain]}/api/v2"

    private fun imageBase(line: Int): String = when (line) {
        2 -> "https://${config[imageLine2Domain]}"
        else -> "https://${config[imageDefaultDomain]}"
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        // Prefer search if query present
        if (!filter.query.isNullOrEmpty()) {
            return search(filter.query!!, page)
        }
        val selectedPath = filter.tags.firstOrNull()?.key?.takeUnless { it == "/manga" } ?: when (order) {
            SortOrder.UPDATED -> "/dayup"
            SortOrder.NEWEST -> "/newss"
            else -> "/hots"
        }
        val path = if (selectedPath.startsWith("/")) selectedPath else "/$selectedPath"
        val url = "https://${domain}${path}/page/$page"
        val resp = webClient.httpGet(url, headers())
        if (!resp.isSuccessful) return emptyList()
        val doc = resp.parseHtml()
        return parseComicCards(doc)
    }

    private suspend fun search(keyword: String, page: Int): List<Content> {
        val url = "https://${domain}/s/${keyword.urlEncoded()}?page=$page"
        val resp = webClient.httpGet(url, headers())
        if (!resp.isSuccessful) return emptyList()
        val doc = resp.parseHtml()
        // 无匹配时站点仍返回 200：正文是「暫無漫畫」空态 + 「您可能喜歡」推荐卡片。
        // 直接解析会把推荐内容当成搜索结果（任意关键字都返回同一批作品），因此显式识别空态。
        return if (isEmptySearchPage(doc)) emptyList() else parseComicCards(doc)
    }

    internal fun isEmptySearchPage(doc: Document): Boolean {
        return doc.select("h1, h2, h3").any {
            val text = it.text()
            text.contains("暫無漫畫") || text.contains("暂无漫画")
        }
    }

    private fun parseComicCards(doc: Document): List<Content> {
        val cards = doc.select("div.pb-2")
        return cards.mapNotNull { card ->
            val anchor = card.selectFirst("a") ?: return@mapNotNull null
            val href = anchor.attr("href")
            val title = card.selectFirst("h3")?.text()?.trim().orEmpty()
            val cover = card.selectFirst("img")?.attr("src")
            if (href.isEmpty() || title.isEmpty()) return@mapNotNull null
            Content(
                id = generateUid(href),
                url = href,
                publicUrl = "https://${domain}$href",
                coverUrl = cover,
                title = title,
                altTitles = emptySet(),
                rating = org.skepsun.kototoro.parsers.model.RATING_UNKNOWN,
                tags = emptySet(),
                authors = emptySet(),
                state = null,
                source = source,
                contentRating = ContentRating.SAFE,
            )
        }
    }

    override suspend fun getDetails(manga: Content): Content {
        val resp = webClient.httpGet("https://${domain}${manga.url}", headers())
        if (!resp.isSuccessful) return manga
        val doc = resp.parseHtml()
        val title = doc.selectFirst(".text-xl")?.text()?.trim()?.split("   ")?.firstOrNull().orEmpty()
        val cover = doc.selectFirst(".object-cover")?.attr("src") ?: manga.coverUrl
        val description = doc.selectFirst("p.text-medium")?.text()?.trim().orEmpty()
        val infos = doc.select("div.py-1")
        val tagsMap = LinkedHashMap<String, MutableList<String>>()
        tagsMap["作者"] = mutableListOf()
        tagsMap["类型"] = mutableListOf()
        tagsMap["标签"] = mutableListOf()

        infos.getOrNull(0)?.select("a > span")?.forEach {
            val name = it.text().trim().trimEnd(',')
            if (name.isNotEmpty()) tagsMap["作者"]?.add(name)
        }
        infos.getOrNull(1)?.select("a > span")?.forEach {
            val name = it.text().trim().trimEnd(',')
            if (name.isNotEmpty()) tagsMap["类型"]?.add(name)
        }
        infos.getOrNull(2)?.select("a")?.forEach {
            val name = it.text().replace("\n", "").replace(" ", "").replace("#", "")
            if (name.isNotEmpty()) tagsMap["标签"]?.add(name)
        }

        val mangaId = doc.selectFirst("#mangachapters")?.attr("data-mid") ?: ""
        val chapters = if (mangaId.isNotEmpty()) {
            fetchChapters(mangaId)
        } else emptyList()

        val tagsCombined = tagsMap.values.flatten().map { ContentTag(it, it, source) }.toSet()

        return manga.copy(
            title = if (title.isNotEmpty()) title else manga.title,
            coverUrl = cover,
            description = description.ifEmpty { manga.description },
            tags = if (tagsCombined.isNotEmpty()) tagsCombined else manga.tags,
            chapters = chapters,
            contentRating = manga.contentRating ?: ContentRating.SAFE,
        )
    }

    private suspend fun fetchChapters(mid: String): List<ContentChapter> {
        val url = "${apiBase()}/manga/get?mid=$mid&mode=all&t=${System.currentTimeMillis()}"
        val res = webClient.httpGet(url, headers())
        if (!res.isSuccessful) return emptyList()
        val data = res.parseJsonObject().optJSONObject("data") ?: return emptyList()
        val chaptersArr = data.optJSONArray("chapters") ?: return emptyList()
        return chaptersArr.mapJSONIndexed { index, obj ->
            val ch = obj as? JSONObject ?: return@mapJSONIndexed null
            val id = ch.optString("id")
            val title = ch.optJSONObject("attributes")?.optString("title").orEmpty()
            val urlId = "$mid@$id"
            ContentChapter(
                id = generateUid(urlId),
                url = urlId,
                title = title.ifEmpty { "Ch ${index + 1}" },
                number = (index + 1).toFloat(),
                volume = 0,
                scanlator = null,
                uploadDate = 0,
                branch = null,
                source = source,
            )
        }.filterNotNull()
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val ids = chapter.url.split("@")
        if (ids.size < 2) return emptyList()
        val mid = ids[0]
        val cid = ids[1]
        val url = "${apiBase()}/chapter/getinfo?m=$mid&c=$cid"
        val res = webClient.httpGet(url, headers())
        if (!res.isSuccessful) return emptyList()
        val data = res.parseJsonObject()
        val images = data.optJSONObject("data")
            ?.optJSONObject("info")
            ?.optJSONObject("images") ?: return emptyList()
        val imagesArr = when (val value = images.opt("images")) {
            is JSONArray -> value
            is String -> GodaImageDecoder.decode(value) ?: return emptyList()
            else -> return emptyList()
        }
        val imageBase = imageBase(images.optInt("line", 3))
        return imagesArr.mapJSONIndexed { index, any ->
            val obj = any as? JSONObject ?: return@mapJSONIndexed null
            val path = obj.optString("url")
            if (path.isEmpty()) return@mapJSONIndexed null
            val full = imageBase + path
            ContentPage(
                id = generateUid("$full-$index"),
                url = full,
                preview = full,
                source = source,
            )
        }.filterNotNull()
    }

    override suspend fun getPageUrl(page: ContentPage): String = page.url
}

/** 解码 GoDa 当前章节接口返回的混淆图片列表。 */
internal object GodaImageDecoder {

    private const val PREFIX = "J7r"
    private const val MARKER = "kD"
    private const val SIGNATURE = "W4s"
    private const val SUFFIX = "nQ"
    private const val SOURCE_ALPHABET = "_-9876543210abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
    private const val BASE64_URL_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
    private const val CHUNK_SIZE = 7

    fun decode(encoded: String): JSONArray? = runCatching {
        require(encoded.startsWith(PREFIX) && encoded.endsWith(SUFFIX))

        val payload = encoded.substring(PREFIX.length, encoded.length - SUFFIX.length)
        val contentLength = payload.length - MARKER.length - SIGNATURE.length
        require(contentLength >= 0)

        val tailLength = contentLength / 3
        val headLength = (contentLength - tailLength) / 2
        val middleLength = contentLength - headLength - tailLength

        val head = payload.substring(0, headLength)
        val markerStart = headLength
        require(payload.substring(markerStart, markerStart + MARKER.length) == MARKER)

        val middleStart = markerStart + MARKER.length
        val middle = payload.substring(middleStart, middleStart + middleLength)
        val signatureStart = middleStart + middleLength
        require(payload.substring(signatureStart, signatureStart + SIGNATURE.length) == SIGNATURE)
        val tail = payload.substring(signatureStart + SIGNATURE.length)
        require(tail.length == tailLength)

        val shuffled = tail + head + middle
        val substituted = buildString(shuffled.length) {
            shuffled.chunked(CHUNK_SIZE).forEachIndexed { index, chunk ->
                append(if (index % 2 == 1) chunk.reversed() else chunk)
            }
        }
        val base64Url = buildString(substituted.length) {
            substituted.forEach { char ->
                val index = SOURCE_ALPHABET.indexOf(char)
                require(index >= 0)
                append(BASE64_URL_ALPHABET[index])
            }
        }
        JSONArray(String(Base64.getUrlDecoder().decode(base64Url), Charsets.UTF_8))
    }.getOrNull()
}
