package org.skepsun.kototoro.parsers.site.zh

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.HttpStatusException
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentSourceParser
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.core.PagedContentParser
import org.skepsun.kototoro.parsers.exception.AuthRequiredException
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.*
import org.skepsun.kototoro.parsers.util.*
import java.io.IOException
import java.util.EnumSet

/**
 * 探花视频（thdh.cc）——MacCMS「mxprocms」皮肤，成人视频站，2026-12 实测。
 *
 * 站点协议：
 * - 列表：`/index.php/vod/show[/by/{time|hits|score}][/id/{分类}][/year/{年|起-止}][/letter/{A-Z|0-9}]/page/N.html`，
 *   40 部/页，`page/1.html` 与不带 page 等价；没有「全站列表」入口（`show.html`、`type/id/1.html` 都是 0 条），
 *   必须带分类 id，默认 `34`（精品国产）。分类 id 不能猜，只能取导航与筛选块里真实存在的那些。
 * - 搜索：`/index.php/vod/search/wd/{关键字}[/year/…][/letter/…]/page/N.html`，24 条/页，空关键字会返回
 *   24 条无关推荐，查不到时返回 0 张卡片，必须分别兜底。
 * - 详情：`/index.php/vod/detail/id/{id}.html`，主封面 `.module-info-poster img[data-original]`，
 *   播放列表 `.module-play-list a`，每部实际只有 1 集（`/vod/play/id/{id}/sid/{线路}/nid/{集}.html`）。
 *
 * 播放（关键）：播放页对游客一律是「您没有权限访问此数据，请升级会员」的拦截页（200 + `.mx-mac_msg_jump`），
 * 但视频文件本身在公开 CDN 上。CDN 目录与主封面同目录：
 *   封面 `https://{cdn}/{日期}/{目录}/1.jpg` → `https://{cdn}/{日期}/{目录}/index.m3u8`（master，指向
 *   `2000kb/hls/index.m3u8`），分片在 `2000kb/hls/` 下，无需 Referer。
 * 所以 `getPages` 不碰播放页，而是取详情页**主封面**的目录去探测 m3u8；主封面主机不可用时换同一目录的镜像主机
 * （镜像主机只从详情页图片里收集域名，绝不用别的作品的目录，否则会静默播出另一部片）。
 */
@ContentSourceParser("THDH", "THDH", "zh", type = ContentType.HENTAI_VIDEO)
internal class Thdh(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.THDH, pageSize = LIST_PAGE_SIZE, searchPageSize = SEARCH_PAGE_SIZE) {

    override val configKeyDomain = ConfigKey.Domain("thdh.cc", "www.thdh.cc")

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.UPDATED,
        SortOrder.POPULARITY,
        SortOrder.RATING,
    )

    override val filterCapabilities: ContentListFilterCapabilities
        get() = ContentListFilterCapabilities(
            isSearchSupported = true,
            // 关键字可以与年份、首字母组合，结果是服务端过滤
            isSearchWithFiltersSupported = true,
            isYearSupported = true,
            isYearRangeSupported = true,
        )

    override suspend fun getFilterOptions(): ContentListFilterOptions {
        val categories = CATEGORIES.map { (id, title) -> ContentTag(title, CATEGORY_PREFIX + id, source) }.toSet()
        val letters = LETTERS.map { ContentTag(it, LETTER_PREFIX + it, source) }.toSet()
        return ContentListFilterOptions(
            availableTags = categories + letters,
            tagGroups = listOf(
                ContentTagGroup("分类", categories),
                ContentTagGroup("首字母", letters),
            ),
        )
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        val query = filter.query?.trim().orEmpty()
        val category = selectedCategory(filter)
        val document = fetchDocument(buildListUrl(page, order, filter, query))
        return parseCards(document, category)
    }

    override suspend fun getDetails(manga: Content): Content {
        val videoId = playId(manga.url) ?: detailId(manga.url)
            ?: throw ParseException(shortMessage = "THDH：链接里缺少视频 ID", url = manga.url)
        val url = detailUrl(videoId)
        val document = fetchDocument(url)
        val heading = document.selectFirst(".module-info-heading h1")
            ?: throw ParseException(shortMessage = "THDH：详情页缺少主标题", url = url)
        val poster = posterCover(document)
        return manga.copy(
            title = heading.text().trim().ifEmpty { manga.title },
            description = document.selectFirst(".module-info-introduction-content")
                ?.text()?.trim()?.takeIf(String::isNotEmpty) ?: manga.description,
            coverUrl = poster ?: manga.coverUrl,
            largeCoverUrl = poster ?: manga.largeCoverUrl,
            tags = parseTags(document).ifEmpty { manga.tags },
            authors = parseAuthors(document).ifEmpty { manga.authors },
            chapters = parseChapters(document, videoId, manga.url),
        )
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val playUrl = chapter.url.toAbsoluteUrl(domain)
        val videoId = playId(chapter.url)
            ?: throw ParseException(shortMessage = "THDH：剧集链接里缺少视频 ID", url = playUrl)
        val poster = posterSource(videoId)
        val streamUrl = resolveM3u8(poster)
        return listOf(
            ContentPage(
                id = generateUid(streamUrl),
                url = streamUrl,
                preview = playUrl,
                source = source,
            ),
        )
    }

    /* ============ 列表 ============ */

    private fun buildListUrl(page: Int, order: SortOrder, filter: ContentListFilter, query: String): String {
        val category = selectedCategory(filter)?.key?.removePrefix(CATEGORY_PREFIX) ?: DEFAULT_CATEGORY
        val categoryTitle = CATEGORIES[category]
        return buildString {
            append("https://").append(domain)
            if (query.isNotEmpty()) {
                append("/index.php/vod/search/wd/").append(query.urlEncoded())
                sortSlug(order)?.let { append("/by/").append(it) }
                // 搜索页的分类过滤是 /class/{显示名}/id/{id}，与列表页不同
                if (hasExplicitCategory(filter)) {
                    append("/class/").append(categoryTitle.orEmpty().urlEncoded()).append("/id/").append(category)
                }
            } else {
                append("/index.php/vod/show")
                sortSlug(order)?.let { append("/by/").append(it) }
                append("/id/").append(category)
            }
            yearRange(filter)?.let { append("/year/").append(it) }
            letterOf(filter)?.let { append("/letter/").append(it) }
            append("/page/").append(page).append(".html")
        }
    }

    private fun sortSlug(order: SortOrder): String? = when (order) {
        // UPDATED 就是站点默认的时间排序，URL 里不需要 /by/time
        SortOrder.UPDATED, SortOrder.NEWEST, SortOrder.ADDED -> null
        SortOrder.POPULARITY -> "hits"
        SortOrder.RATING -> "score"
        else -> null
    }

    private fun yearRange(filter: ContentListFilter): String? = when {
        filter.year != YEAR_UNKNOWN -> filter.year.toString()
        filter.yearFrom != YEAR_UNKNOWN && filter.yearTo != YEAR_UNKNOWN -> "${filter.yearFrom}-${filter.yearTo}"
        filter.yearFrom != YEAR_UNKNOWN -> "${filter.yearFrom}-"
        filter.yearTo != YEAR_UNKNOWN -> "-${filter.yearTo}"
        else -> null
    }

    private fun letterOf(filter: ContentListFilter): String? = filter.tags
        .firstOrNull { it.key.startsWith(LETTER_PREFIX) }
        ?.key
        ?.removePrefix(LETTER_PREFIX)
        ?.takeIf { it in LETTERS }

    private fun selectedCategory(filter: ContentListFilter): ContentTag? = filter.tags
        .firstOrNull { it.key.startsWith(CATEGORY_PREFIX) && it.key.removePrefix(CATEGORY_PREFIX) in CATEGORIES.keys }

    /** 用户是否真的选了分类（而不是回落到默认分类） */
    private fun hasExplicitCategory(filter: ContentListFilter): Boolean = filter.tags.any {
        it.key.startsWith(CATEGORY_PREFIX) && it.key.removePrefix(CATEGORY_PREFIX) in CATEGORIES.keys
    }

    internal fun parseCards(document: Document, tag: ContentTag?): List<Content> {
        return document.select("a.module-poster-item.module-item[href]").mapNotNull { link ->
            val href = link.attrOrNull("href") ?: return@mapNotNull null
            // 卡片里的广告条会指向外站，同站链接一律是站点相对路径
            if (!href.startsWith("/")) {
                return@mapNotNull null
            }
            val videoId = playId(href) ?: return@mapNotNull null
            val image = link.selectFirst("img")
            val title = link.attrOrNull("title")
                ?: link.selectFirst(".module-poster-item-title")?.text()?.trim()?.takeIf(String::isNotEmpty)
                ?: image?.attrOrNull("alt")?.trim()?.takeIf(String::isNotEmpty)
                ?: return@mapNotNull null
            Content(
                id = generateUid(videoId),
                title = title,
                altTitles = emptySet(),
                url = playPath(videoId),
                publicUrl = "https://$domain" + playPath(videoId),
                rating = RATING_UNKNOWN,
                contentRating = sourceContentRating,
                coverUrl = image?.let(::imageUrl),
                tags = tag?.let { setOf(it) } ?: emptySet(),
                state = null,
                authors = emptySet(),
                source = source,
            )
        }.distinctBy { it.id }
    }

    /* ============ 详情 ============ */

    internal fun posterCover(document: Document): String? = POSTER_SELECTORS.firstNotNullOfOrNull { selector ->
        document.select(selector).firstNotNullOfOrNull(::imageUrl)
    }

    internal fun parseTags(document: Document): Set<ContentTag> {
        val result = LinkedHashSet<ContentTag>()
        for (link in document.select(".module-info-tag-link a")) {
            val title = link.text().trim()
            val id = CATEGORIES.entries.firstOrNull { it.value == title }?.key ?: continue
            result += ContentTag(title, CATEGORY_PREFIX + id, source)
        }
        return result
    }

    /** 详情页信息块里的「主演」，站点没有可用的作者搜索，只用于展示 */
    internal fun parseAuthors(document: Document): Set<String> {
        val result = LinkedHashSet<String>()
        for (item in document.select(".module-info-item")) {
            val label = item.selectFirst(".module-info-item-title")?.text()?.trim().orEmpty()
            if (!label.startsWith("主演")) {
                continue
            }
            for (link in item.select(".module-info-item-content a")) {
                val name = link.text().trim()
                if (name.isNotEmpty() && name != UNKNOWN_NAME) {
                    result += name
                }
            }
        }
        return result
    }

    internal fun parseChapters(document: Document, videoId: String, fallbackUrl: String): List<ContentChapter> {
        val candidates: List<Element> = document.select(".module-play-list a[href]")
            .ifEmpty { document.select(".module-info-play a[href]") }
        val chapters = candidates.mapNotNull { link ->
            val href = link.attrOrNull("href") ?: return@mapNotNull null
            val match = PLAY_PATH.find(href) ?: return@mapNotNull null
            if (match.groupValues[1] != videoId) {
                return@mapNotNull null
            }
            val episode = match.groupValues[3].toIntOrNull() ?: return@mapNotNull null
            ContentChapter(
                id = generateUid("$videoId/${match.groupValues[2]}/$episode"),
                title = link.text().trim().takeIf(String::isNotEmpty) ?: "第${episode}集",
                number = episode.toFloat(),
                volume = 0,
                url = href,
                scanlator = null,
                uploadDate = 0L,
                branch = "线路 ${match.groupValues[2]}",
                source = source,
            )
        }.distinctBy { it.id }
        return chapters.ifEmpty { listOf(singleChapter(videoId, fallbackUrl)) }
    }

    private fun singleChapter(videoId: String, url: String): ContentChapter = ContentChapter(
        id = generateUid("$videoId/1/1"),
        title = null,
        number = 1f,
        volume = 0,
        url = url,
        scanlator = null,
        uploadDate = 0L,
        branch = null,
        source = source,
    )

    /* ============ 播放 ============ */

    private class PosterSource(
        val cover: String,
        val scheme: String,
        /** 目录，形如 `/20261204/zJatR0di/`，决定是哪一部片 */
        val path: String,
        val hosts: List<String>,
    )

    /** 主封面目录 → m3u8 的解析结果，按视频 ID 缓存，避免重复探测 */
    private val streamCache = HashMap<String, String>()
    private val posterCache = HashMap<String, PosterSource>()

    private suspend fun posterSource(videoId: String): PosterSource {
        posterCache[videoId]?.let { return it }
        val url = detailUrl(videoId)
        val document = fetchDocument(url)
        val cover = posterCover(document)
            ?: throw ParseException(
                shortMessage = "THDH：详情页没找到主贴封面，无法推导视频目录",
                url = url,
            )
        val httpUrl = cover.toHttpUrlOrNull()
            ?: throw ParseException(shortMessage = "THDH：主封面地址无效", url = cover)
        val path = httpUrl.encodedPath.substringBeforeLast('/', missingDelimiterValue = "") + "/"
        val hosts = LinkedHashSet<String>()
        hosts += httpUrl.host
        for (image in document.select("img")) {
            val host = imageUrl(image)?.toHttpUrlOrNull()?.host ?: continue
            hosts += host
            if (hosts.size >= MAX_MIRROR_HOSTS) {
                break
            }
        }
        return PosterSource(cover = cover, scheme = httpUrl.scheme + "://", path = path, hosts = hosts.toList())
            .also { posterCache[videoId] = it }
    }

    private suspend fun resolveM3u8(poster: PosterSource): String {
        streamCache[poster.cover]?.let { return it }
        // 先在所有镜像主机上横扫 index.m3u8（最便宜，一主机一次请求），再试子码率路径
        for (relative in M3U8_PATHS) {
            for (host in poster.hosts) {
                val candidate = poster.scheme + host + poster.path + relative
                if (probePlaylist(candidate)) {
                    streamCache[poster.cover] = candidate
                    return candidate
                }
            }
        }
        throw ParseException(
            shortMessage = "THDH：主封面目录 ${poster.path} 在 ${poster.hosts.size} 个镜像主机上都没找到 m3u8",
            url = poster.cover,
        )
    }

    private suspend fun probePlaylist(url: String): Boolean {
        val body = try {
            webClient.httpGet(url).parseRaw()
        } catch (_: IOException) {
            // 404 / 连接失败都表示这台主机上没有这份目录
            return false
        }
        return body.trimStart().startsWith("#EXTM3U")
    }

    /* ============ 工具 ============ */

    private suspend fun fetchDocument(url: String): Document {
        val document = try {
            webClient.httpGet(url).parseHtml()
        } catch (e: HttpStatusException) {
            if (e.statusCode == 403) {
                throw AuthRequiredException(source, e)
            }
            throw e
        }
        if (document.selectFirst(".mx-mac_msg_jump") != null || document.body().text().contains(GATE_TEXT)) {
            throw AuthRequiredException(source)
        }
        return document
    }

    /** 取图片地址，跳过站内占位图（`/upload/…gif`）与非图片资源 */
    private fun imageUrl(image: Element): String? = IMAGE_ATTRIBUTES.firstNotNullOfOrNull { attribute ->
        val raw = image.attrOrNull(attribute) ?: return@firstNotNullOfOrNull null
        if (LOCAL_ASSET.containsMatchIn(raw) || !IMAGE_EXTENSION.containsMatchIn(raw)) {
            return@firstNotNullOfOrNull null
        }
        raw.toHttpUrlOrNull()?.toString()
            ?: raw.takeIf { it.startsWith("//") }?.let { "https:$it" }
    }

    private fun playPath(videoId: String): String = "/index.php/vod/play/id/$videoId/sid/1/nid/1.html"

    private fun detailUrl(videoId: String): String = "https://$domain/index.php/vod/detail/id/$videoId.html"

    private fun playId(url: String): String? = PLAY_PATH.find(url)?.groupValues?.get(1)

    private fun detailId(url: String): String? = DETAIL_PATH.find(url)?.groupValues?.get(1)

    private companion object {
        const val LIST_PAGE_SIZE = 40
        const val SEARCH_PAGE_SIZE = 24
        const val MAX_MIRROR_HOSTS = 8
        const val DEFAULT_CATEGORY = "34"
        const val UNKNOWN_NAME = "未知"
        const val GATE_TEXT = "您没有权限访问"
        const val CATEGORY_PREFIX = "cat:"
        const val LETTER_PREFIX = "letter:"

        val PLAY_PATH = Regex("""/vod/(?:play|free)/id/(\d+)/sid/(\d+)/nid/(\d+)""")
        val DETAIL_PATH = Regex("""/vod/detail/id/(\d+)""")
        val IMAGE_ATTRIBUTES = listOf("data-original", "data-src", "data-echo", "src")
        val IMAGE_EXTENSION = Regex("""\.(?:jpe?g|png|webp|avif)(?:\?|$)""", RegexOption.IGNORE_CASE)
        val LOCAL_ASSET = Regex("""/(?:upload|mxtheme|static)/""", RegexOption.IGNORE_CASE)

        /** CDN 上 index.m3u8 是 master，子码率在 2000kb 下；两者都试一遍 */
        val M3U8_PATHS = listOf("index.m3u8", "2000kb/hls/index.m3u8")

        val POSTER_SELECTORS = listOf(
            ".module-info-poster img",
            ".module-poster-bg img",
            ".module-info .module-item-pic img",
            ".module-poster .module-item-pic img",
        )

        val LETTERS = ('A'..'Z').map { it.toString() } + "0-9"

        /** 站点导航与筛选块里真实存在的分类 id（其余 id 都是 0 条） */
        val CATEGORIES = linkedMapOf(
            "34" to "精品国产",
            "35" to "精品日韩",
            "36" to "精品综合",
            "38" to "中文字幕",
            "39" to "国产传媒",
            "40" to "日本有码",
            "41" to "日本无码",
            "42" to "欧美无码",
            "43" to "强奸乱伦",
            "44" to "制服诱惑",
            "45" to "国产视频",
            "46" to "激情动漫",
            "47" to "明星换脸",
            "48" to "抖阴视频",
            "49" to "女优明星",
            "50" to "网曝黑料",
            "51" to "人妖系列",
            "52" to "伦理三级",
            "53" to "AV解说",
            "54" to "SM调教",
            "55" to "萝莉少女",
            "56" to "极品媚黑",
            "57" to "女同性恋",
            "58" to "网红头条",
            "59" to "国产主播",
            "60" to "韩国主播",
            "61" to "VR视角",
        )
    }
}
