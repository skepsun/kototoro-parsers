package org.skepsun.kototoro.parsers.site.all

import okhttp3.Headers
import org.jsoup.nodes.Document
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentSourceParser
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.core.PagedContentParser
import org.skepsun.kototoro.parsers.model.*
import org.skepsun.kototoro.parsers.network.CloudFlareHelper
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.*
import java.util.EnumSet

/**
 * Xanimu - 成人动漫/同人视频网站
 *
 * 网站: https://xanimu.com/
 * 最后验证: 2025-07-24
 *
 * ⚠️ 可用性状态:
 * - HTTP 403 + Cloudflare managed challenge (Just a moment...)
 * - 需要用户在浏览器中完成 CF 验证后才能使用（Cookie 持久化）
 * - 需要代理访问（国内直连被墙）
 * - 所有路径均受 CF 保护，包括 /tag以下、/category以下、robots.txt
 * - sitemap 显示多语言支持 (19种语言)
 *
 * 页面结构 (基于 sitemap/robots.txt 推断):
 * - 视频详情: /{video-slug}/ (WordPress post)
 * - 分类: /category/{name}/
 * - 标签: /tag/{name}/
 * - 搜索: /?s={query}
 * - 多语言: /{lang}/ 前缀
 *
 * 解析器特性:
 * - ✅ CF 保护检测 requestBrowserAction 提示用户验证
 * - ✅ 静态标签过滤器 (34个)
 * - ✅ 搜索支持
 * - ✅ 多策略视频 URL 提取 (og:video / video标签 / iframe / JS变量 / m3u8/mp4正则)
 * - ❓ 翻页需要实际页面验证 (paged=N 或 /page/N/)
 * - ❓ 列表 HTML 选择器需要实际页面确认
 */

// 2025-07-24 验证: HTTP 403 CF managed challenge，需浏览器完成验证后才能正常解析
@ContentSourceParser("XANIMU", "Xanimu", type = ContentType.HENTAI_VIDEO)
internal class Xanimu(context: ContentLoaderContext) :
    // 站点搜索/列表页实测每页 48 张卡片（div.video-block）。pageSize 必须不小于真实每页条数：
    // 返回条数多于 pageSize 时 Paginator 的 offset→page 换算会跳页，少时会白白多请求。
    PagedContentParser(context, ContentParserSource.XANIMU, pageSize = 48) {

    override val configKeyDomain = ConfigKey.Domain("xanimu.com")

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.UPDATED,
        SortOrder.NEWEST,
        SortOrder.POPULARITY,
    )

    override val filterCapabilities: ContentListFilterCapabilities
        get() = ContentListFilterCapabilities(
            isSearchSupported = true,
            isMultipleTagsSupported = true,
        )

    /**
     * 静态分类标签 - 基于成人动漫视频常见分类
     */
    private val BUILTIN_TAGS: Set<ContentTag> = linkedSetOf(
        // 内容类型
        ContentTag("Censored", "censored", source),
        ContentTag("Uncensored", "uncensored", source),
        // 制作类型
        ContentTag("3D", "3d", source),
        ContentTag("2D", "2d", source),
        ContentTag("Motion Anime", "motion-anime", source),
        ContentTag("MMD", "mmd", source),
        ContentTag("Cosplay", "cosplay", source),
        ContentTag("Doujin", "doujin", source),
        ContentTag("Games", "games", source),
        // 内容标签
        ContentTag("Ahegao", "ahegao", source),
        ContentTag("Anal", "anal", source),
        ContentTag("BDSM", "bdsm", source),
        ContentTag("Big Boobs", "big-boobs", source),
        ContentTag("Blowjob", "blowjob", source),
        ContentTag("Bondage", "bondage", source),
        ContentTag("Creampie", "creampie", source),
        ContentTag("Futanari", "futanari", source),
        ContentTag("Gangbang", "gangbang", source),
        ContentTag("Harem", "harem", source),
        ContentTag("Incest", "incest", source),
        ContentTag("Loli", "loli", source),
        ContentTag("MILF", "milf", source),
        ContentTag("Monster", "monster", source),
        ContentTag("NTR", "ntr", source),
        ContentTag("School Girl", "school-girl", source),
        ContentTag("Tentacle", "tentacle", source),
        ContentTag("Threesome", "threesome", source),
        ContentTag("Yuri", "yuri", source),
        ContentTag("Yaoi", "yaoi", source),
        ContentTag("Mind Control", "mind-control", source),
        ContentTag("POV", "pov", source),
        // 时长
        ContentTag("Short (<10 min)", "short", source),
        ContentTag("Medium (10-30 min)", "medium", source),
        ContentTag("Long (>30 min)", "long", source),
    )

    override suspend fun getFilterOptions(): ContentListFilterOptions {
        return ContentListFilterOptions(
            availableContentTypes = EnumSet.of(ContentType.HENTAI_VIDEO),
            availableTags = BUILTIN_TAGS,
        )
    }

    override fun getRequestHeaders(): Headers = super.getRequestHeaders().newBuilder()
        .add("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8")
        .add("Accept-Language", "en-US,en;q=0.9")
        .add("Sec-CH-UA", "\"Chromium\";v=\"131\", \"Not_A Brand\";v=\"24\"")
        .add("Sec-CH-UA-Mobile", "?0")
        .add("Sec-CH-UA-Platform", "\"Windows\"")
        .add("Sec-Fetch-Dest", "document")
        .add("Sec-Fetch-Mode", "navigate")
        .add("Sec-Fetch-Site", "none")
        .add("Sec-Fetch-User", "?1")
        .add("Upgrade-Insecure-Requests", "1")
        .build()

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        val url = buildListUrl(page, order, filter)
        val response = webClient.httpGet(url, getRequestHeaders())

        // 检查 Cloudflare 保护
        val protection = CloudFlareHelper.checkResponseForProtection(response)
        if (protection != CloudFlareHelper.PROTECTION_NOT_DETECTED) {
            context.requestBrowserAction(this, url)
        }

        return parseList(response.parseHtml(), filter)
    }

    override suspend fun getDetails(manga: Content): Content {
        val response = webClient.httpGet(manga.publicUrl, getRequestHeaders())

        val protection = CloudFlareHelper.checkResponseForProtection(response)
        if (protection != CloudFlareHelper.PROTECTION_NOT_DETECTED) {
            context.requestBrowserAction(this, manga.publicUrl)
        }

        val doc = response.parseHtml()

        // 提取标题 - Xanimu 使用 itemprop 而非 og: 标签
        val title = doc.selectFirst("meta[itemprop=name]")?.attr("content")
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")
            ?: doc.selectFirst("h1.entry-title, h1.post-title, h1")?.text()?.trim()
            ?: manga.title

        // 提取描述
        val description = doc.selectFirst("meta[name=description]")?.attr("content")
            ?: doc.selectFirst("meta[property=og:description]")?.attr("content")
            ?: doc.selectFirst("div.entry-content p, div.post-content p")?.text()?.trim()

        // 提取封面 - Xanimu 使用 itemprop
        val coverUrl = doc.selectFirst("meta[itemprop=thumbnailUrl]")?.attr("content")
            ?: doc.selectFirst("meta[property=og:image]")?.attr("content")
            ?: doc.selectFirst("div.entry-thumbnail img, div.post-thumbnail img, article img.wp-post-image")?.let {
                it.attr("data-src").ifBlank { it.attr("src") }
            }
            ?: manga.coverUrl

        // 提取标签
        val tags = doc.select("a[rel=tag], a[href*=/tag/], a[href*=/category/]")
            .mapNotNullToSet { elem ->
                val tagName = elem.text().trim()
                if (tagName.isNotEmpty()) {
                    ContentTag(
                        key = elem.attr("href").substringAfterLast('/').substringBefore('?'),
                        title = tagName,
                        source = source,
                    )
                } else null
            }

        // 创建单个章节
        val chapter = ContentChapter(
            id = generateUid("${manga.url}|video"),
            url = manga.url,
            title = "Watch",
            number = 1f,
            uploadDate = 0L,
            volume = 0,
            branch = null,
            scanlator = null,
            source = source,
        )

        return manga.copy(
            title = title,
            description = description?.takeIf { it.isNotBlank() },
            coverUrl = coverUrl,
            tags = if (tags.isNotEmpty()) tags else manga.tags,
            chapters = listOf(chapter),
        )
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        if (chapter.url.contains(".m3u8") || chapter.url.contains(".mp4")) {
            return listOf(
                ContentPage(
                    id = generateUid(chapter.url),
                    url = chapter.url,
                    preview = null,
                    source = source,
                ),
            )
        }

        val fullUrl = chapter.url.toAbsoluteUrl(domain)
        val response = webClient.httpGet(fullUrl, getRequestHeaders())

        val protection = CloudFlareHelper.checkResponseForProtection(response)
        if (protection != CloudFlareHelper.PROTECTION_NOT_DETECTED) {
            context.requestBrowserAction(this, fullUrl)
        }

        val doc = response.parseHtml()
        val videoUrl = extractVideoUrl(doc) ?: return emptyList()

        val poster = doc.selectFirst("meta[itemprop=thumbnailUrl]")?.attr("content")
            ?: doc.selectFirst("meta[property=og:image]")?.attr("content")

        return listOf(
            ContentPage(
                id = generateUid(videoUrl),
                url = videoUrl,
                preview = poster,
                source = source,
            ),
        )
    }

    internal fun buildListUrl(page: Int, order: SortOrder, filter: ContentListFilter): String {
        val base = StringBuilder("https://").append(domain)

        if (!filter.query.isNullOrBlank()) {
            // WordPress 搜索；分页沿用站点自身翻页链接的 /page/N/?s=<q> 形态，
            // 旧的 &paged=N 不生效，第 2 页起会重复第 1 页
            if (page > 1) base.append("/page/").append(page)
            base.append("/?s=").append(filter.query.urlEncoded())
        } else if (filter.tags.isNotEmpty()) {
            // 多标签过滤
            val tagSlugs = filter.tags.joinToString("+") { it.key }
            base.append("/tag/").append(tagSlugs).append("/")
            if (page > 1) base.append("page/").append(page).append("/")
        } else {
            // 主页
            base.append("/")
            if (page > 1) base.append("page/").append(page).append("/")
        }

        return base.toString()
    }

    /**
     * 0 命中与正常搜索的页面结构相同（同一套 `div.video-block`，区别只在
     * `<body class="search-no-results">` 与标题里的 `(0 Videos)`），网格里换成了推荐作品。
     */
    internal fun parseList(doc: Document, filter: ContentListFilter = ContentListFilter.EMPTY): List<Content> {
        if (!filter.query.isNullOrBlank() && doc.wpScriptSearchHasNoHits()) {
            return emptyList()
        }

        val items = ArrayList<Content>(pageSize)
        val seen = LinkedHashSet<String>()

        // Xanimu 实际页面结构: 每个视频在 <div class="video-block"> 中
        // Archive: https://web.archive.org/web/2024/https://xanimu.com/
        val videoBlocks = doc.select("div.video-block")

        for (block in videoBlocks) {
            // 取链接: a.thumb 或 a.infos
            val link = block.selectFirst("a.thumb[href], a.infos[href]")
                ?: block.selectFirst("a[href]")
            if (link == null) continue

            val href = link.attr("href").takeIf { it.isNotBlank() } ?: continue
            // 过滤非视频链接
            if (href.contains("/category/") || href.contains("/tag/") ||
                href.contains("/page/") || href.contains("/cdn-cgi/") ||
                href == "/" || href == domain
            ) continue

            val absoluteUrl = href.toAbsoluteUrl(domain)
            if (!seen.add(absoluteUrl)) continue

            // 封面: img.video-img, 优先 data-src (懒加载), 再 data-original, 最后 src
            val img = block.selectFirst("img.video-img")
            val coverUrl = img?.let {
                it.attr("data-src").ifBlank { it.attr("data-original").ifBlank { it.attr("src") } }
            }

            // 标题: span.title
            val title = block.selectFirst("span.title")
                ?.text()?.trim()
                ?: img?.attr("alt")?.trim()
                ?: link.attr("aria-label")?.trim()
                ?: link.attr("title")?.trim()
                ?: "Untitled"

            // 时长: span.duration
            val duration = block.selectFirst("span.duration")
                ?.text()?.trim()

            items.add(
                Content(
                    id = generateUid(absoluteUrl),
                    url = absoluteUrl.removePrefix("https://$domain")
                        .removePrefix("http://$domain"),
                    publicUrl = absoluteUrl,
                    title = title,
                    altTitles = emptySet(),
                    coverUrl = coverUrl ?: "",
                    largeCoverUrl = coverUrl,
                    authors = emptySet(),
                    tags = emptySet(),
                    state = null,
                    description = if (duration.isNullOrBlank()) null else "时长: $duration",
                    contentRating = ContentRating.ADULT,
                    source = source,
                    rating = RATING_UNKNOWN,
                )
            )

            if (items.size >= pageSize) break
        }

        return items
    }

    private fun extractVideoUrl(doc: Document): String? {
        val html = doc.outerHtml()

        // 策略 1: itemprop 标签 (Xanimu 实际使用的格式)
        val itempropVideo = doc.selectFirst("meta[itemprop=contentURL]")?.attr("content")
        if (!itempropVideo.isNullOrBlank()) return itempropVideo

        // 策略 2: og:video meta 标签
        val ogVideo = doc.selectFirst("meta[property=og:video]")?.attr("content")
            ?: doc.selectFirst("meta[property=og:video:secure_url]")?.attr("content")
        if (!ogVideo.isNullOrBlank()) return ogVideo

        // 策略 3: video 标签 source
        val videoSource = doc.selectFirst("video source[src]")?.attr("src")
        if (!videoSource.isNullOrBlank() && !videoSource.startsWith("blob:")) return videoSource

        val videoSrc = doc.selectFirst("video[src]")?.attr("src")
        if (!videoSrc.isNullOrBlank() && !videoSrc.startsWith("blob:")) return videoSrc

        // 策略 4: iframe 嵌入
        val iframe = doc.selectFirst("iframe[src]")
        if (iframe != null) {
            val iframeSrc = iframe.attr("src")
            if (iframeSrc.isNotBlank() && !iframeSrc.startsWith("about:blank")) {
                if (iframeSrc.contains(".m3u8") || iframeSrc.contains(".mp4")) {
                    return iframeSrc
                }
                return iframeSrc.toAbsoluteUrl(domain)
            }
        }

        // 策略 5: JavaScript 中的视频 URL
        val jsVideoPatterns = listOf(
            Regex(
                """(?:videoUrl|video_url|videoSrc|video_src|file|source|src)\s*[:=]\s*['\"]([^'\"]+\.(?:m3u8|mp4)[^'\"]*)['\"]""",
                RegexOption.IGNORE_CASE,
            ),
            Regex("""['\"](https?://[^'\"]+\.(?:m3u8|mp4)[^'\"]*)['\"]"""),
        )

        for (pattern in jsVideoPatterns) {
            val match = pattern.find(html)
            if (match != null) {
                return match.groupValues[1]
            }
        }

        // 策略 6: 通用 m3u8/mp4 正则
        val m3u8Pattern = Regex(
            """https?://[^\s"'<>]+\.m3u8[^\s"'<>]*""",
            RegexOption.IGNORE_CASE,
        )
        val m3u8Match = m3u8Pattern.find(html)
        if (m3u8Match != null) return m3u8Match.value

        val mp4Pattern = Regex(
            """https?://[^\s"'<>]+\.mp4[^\s"'<>]*""",
            RegexOption.IGNORE_CASE,
        )
        val mp4Match = mp4Pattern.find(html)
        return mp4Match?.value
    }
}
