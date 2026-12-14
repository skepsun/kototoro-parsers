package org.skepsun.kototoro.parsers.site.zh

import okhttp3.Headers
import okhttp3.Interceptor
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentParserAuthProvider
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.core.PagedContentParser
import org.skepsun.kototoro.parsers.exception.AuthRequiredException
import org.skepsun.kototoro.parsers.exception.NotFoundException
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.*
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.*
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.EnumSet

/**
 * DM5 系漫画站点（动漫屋 dm5.com、极速漫画 1kkk.com、Mangabz mangabz.com）共享基类。
 *
 * 共同协议：
 * - 列表卡片均为 `.mh-item`，封面来自 `img.mh-cover[src]` 或 `p.mh-cover[style]` 的 `background-image`。
 * - 章节目录位于 `#chapterlistload` 内的 `a[href^=/m]`（页面按最新话倒序排列，解析时反转为正序）。
 * - 章节阅读页内联 `{VAR_PREFIX}_CID`、`_MID`、`_VIEWSIGN_DT`、`_VIEWSIGN`、`_IMAGE_COUNT` 等变量，
 *   通过 `{chapterfun|chapterimage}.ashx` 返回 Dean Edwards `eval(function(p,a,c,k,e,d)...)` 脚本，
 *   解包后提取 `pix`、`cid`、`key`、`pvalue` 拼出真实图片地址。
 */
internal abstract class Dm5FamilyParser(
    context: ContentLoaderContext,
    source: ContentParserSource,
    pageSize: Int,
) : PagedContentParser(context, source, pageSize), ContentParserAuthProvider, Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val cid = request.url.queryParameter("cid")
        if (cid != null && request.url.host != domain) {
            val newReq = request.newBuilder()
                .header("Referer", imageReferer(cid, request.header("Referer")))
                .build()
            return chain.proceed(newReq)
        }
        return chain.proceed(request)
    }

    private fun imageReferer(cid: String, explicit: String?): String {
        val legacy = "https://$domain/m$cid/"
        if (source != ContentParserSource.JISUMANGA) return legacy
        // Jisu's CDN requires the numbered /chN-CID/ reader, not the /mCID/ alias.
        // Prefer the page header, also for readers that recreate the parser between calls.
        val chapter = explicit?.takeIf { isJisuReader(it, cid) }
            ?: synchronized(sessionCache) { sessionCache[cid]?.chapterUrl }
        return chapter?.takeIf { isJisuReader(it, cid) } ?: legacy
    }

    private fun isJisuReader(url: String, cid: String): Boolean {
        val path = url.removePrefix("https://$domain")
        return path != url && JISU_READER.matchEntire(path)?.groupValues?.get(1) == cid
    }

    override val authUrl: String
        get() = "https://$domain/login/"

    override suspend fun isAuthorized(): Boolean {
        val cookies = context.cookieJar.getCookies(domain)
        return cookies.any { cookie ->
            cookie.name in AUTH_COOKIE_NAMES &&
                cookie.value.isNotBlank() &&
                cookie.value != "0"
        }
    }

    override suspend fun getUsername(): String {
        val cookies = context.cookieJar.getCookies(domain)
        val rawName = cookies.firstOrNull { it.name == "dm5username" || it.name == "username" }?.value
        if (!rawName.isNullOrBlank()) {
            return runCatching { URLDecoder.decode(rawName, StandardCharsets.UTF_8.name()) }
                .getOrDefault(rawName)
        }
        if (!isAuthorized()) {
            throw AuthRequiredException(source)
        }
        val doc = webClient.httpGet("https://$domain/userdata/").parseHtml()
        return doc.selectFirst(".user-name, .nick-name, .user_name")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: throw AuthRequiredException(source)
    }

    protected abstract val varPrefix: String
    protected abstract val chapterEndpoint: String
    protected abstract val includeGtkParam: Boolean

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.POPULARITY,
        SortOrder.UPDATED,
    )

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override fun getRequestHeaders(): Headers = super.getRequestHeaders().newBuilder()
        .add("Referer", "https://$domain/")
        .add("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        .add("Accept-Language", "zh-CN,zh;q=0.9")
        .build()

    internal data class ChapterSession(
        val cid: String,
        val mid: String,
        val dt: String,
        val sign: String,
        val imageCount: Int,
        val chapterUrl: String,
        val pageUrls: MutableMap<Int, String> = linkedMapOf(),
    )

    private val sessionCache = object : LinkedHashMap<String, ChapterSession>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ChapterSession>): Boolean = size > 16
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val chapterUrl = chapter.url.toAbsoluteUrl(domain)
        val headers = Headers.headersOf("Referer", "https://$domain/")
        val html = webClient.httpGet(chapterUrl, headers).parseHtml().html()
        val session = parseChapterSession(html, chapterUrl)
        if (session.imageCount <= 0) {
            throw ParseException(shortMessage = "${source.name}：章节页数为 0（可能需要付费或登录）", url = chapterUrl)
        }
        synchronized(sessionCache) {
            sessionCache[session.cid] = session
        }
        val imageHeaders = if (source == ContentParserSource.JISUMANGA && isJisuReader(chapterUrl, session.cid)) {
            mapOf("Referer" to chapterUrl)
        } else null
        return (1..session.imageCount).map { pageNum ->
            ContentPage(
                id = generateUid("${chapter.url}#p=$pageNum"),
                url = "${chapter.url}#cid=${session.cid}&p=$pageNum",
                preview = if (imageHeaders == null) chapterUrl else null,
                headers = imageHeaders,
                source = source,
            )
        }
    }

    override suspend fun getPageUrl(page: ContentPage): String {
        val fragment = page.url.substringAfter('#', "")
        val cid = Regex("""cid=(\d+)""").find(fragment)?.groupValues?.get(1)
        val pageNum = Regex("""p=(\d+)""").find(fragment)?.groupValues?.get(1)?.toIntOrNull()
        if (cid == null || pageNum == null) {
            return page.url.toAbsoluteUrl(domain)
        }

        val session = synchronized(sessionCache) { sessionCache[cid] }
            ?: run {
                val chapterUrl = page.preview?.toAbsoluteUrl(domain)
                    ?: page.url.substringBefore('#').toAbsoluteUrl(domain)
                val html = webClient.httpGet(chapterUrl, Headers.headersOf("Referer", "https://$domain/")).parseHtml().html()
                parseChapterSession(html, chapterUrl).also {
                    synchronized(sessionCache) { sessionCache[it.cid] = it }
                }
            }

        synchronized(sessionCache) {
            session.pageUrls[pageNum]?.let { return it }
        }

        val ashxUrl = buildChapterApiUrl(session, pageNum)
        val headers = Headers.headersOf(
            "Referer", session.chapterUrl,
            "X-Requested-With", "XMLHttpRequest",
        )
        val rawJs = webClient.httpGet(ashxUrl, headers).parseRaw()
        val urls = parseChapterApiResponse(rawJs, ashxUrl)
        if (urls.isEmpty()) {
            throw ParseException(shortMessage = "${source.name}：章节图片接口返回为空", url = ashxUrl)
        }
        synchronized(sessionCache) {
            urls.forEachIndexed { idx, imgUrl ->
                session.pageUrls[pageNum + idx] = imgUrl
            }
            return session.pageUrls[pageNum] ?: urls.first()
        }
    }

    internal fun parseChapterSession(html: String, chapterUrl: String): ChapterSession {
        val isNeed = Regex("""${varPrefix}_ISNEED\s*=\s*"([^"]*)"""").find(html)?.groupValues?.get(1)
        if (isNeed.equals("True", ignoreCase = true)) {
            throw ParseException(shortMessage = "${source.name}：该章节为付费/VIP 章节，不支持绕过", url = chapterUrl)
        }
        val cid = Regex("""${varPrefix}_CID\s*=\s*(\d+)""").find(html)?.groupValues?.get(1)
            ?: throw ParseException(shortMessage = "${source.name}：章节页缺少 ${varPrefix}_CID", url = chapterUrl)
        val mid = Regex("""${varPrefix}_MID\s*=\s*(\d+)""").find(html)?.groupValues?.get(1).orEmpty()
        val dt = Regex("""${varPrefix}_VIEWSIGN_DT\s*=\s*"([^"]*)"""").find(html)?.groupValues?.get(1).orEmpty()
        val sign = Regex("""${varPrefix}_VIEWSIGN\s*=\s*"([^"]*)"""").find(html)?.groupValues?.get(1).orEmpty()
        val imageCount = Regex("""${varPrefix}_IMAGE_COUNT\s*=\s*(\d+)""").find(html)?.groupValues?.get(1)?.toIntOrNull()
            ?: 0
        return ChapterSession(
            cid = cid,
            mid = mid,
            dt = dt,
            sign = sign,
            imageCount = imageCount,
            chapterUrl = chapterUrl,
        )
    }

    internal fun buildChapterApiUrl(session: ChapterSession, pageNum: Int): String {
        val gtkPart = if (includeGtkParam) "&language=1&gtk=6" else ""
        return "https://$domain/m${session.cid}/$chapterEndpoint" +
            "?cid=${session.cid}&page=$pageNum&key=$gtkPart" +
            "&_cid=${session.cid}&_mid=${session.mid}&_dt=${session.dt.urlEncoded()}&_sign=${session.sign.urlEncoded()}"
    }

    internal fun parseChapterApiResponse(rawJs: String, url: String): List<String> {
        val unpacked = unpackEval(rawJs)
        val pix = PIX_REGEX.find(unpacked)?.groupValues?.get(1).orEmpty()
        val cid = CID_REGEX.find(unpacked)?.groupValues?.get(1).orEmpty()
        val key = KEY_REGEX.find(unpacked)?.groupValues?.get(1).orEmpty()
        val pvalueBlock = PVALUE_REGEX.find(unpacked)?.groupValues?.get(1)
            ?: throw ParseException(shortMessage = "${source.name}：解包后未找到 pvalue", url = url)
        val items = QUOTED_ITEM_REGEX.findAll(pvalueBlock).map { it.groupValues[1] }.toList()
        if (items.isEmpty()) return emptyList()
        val ukPart = if (unpacked.contains("&uk=")) "&uk=" else ""
        return items.map { path ->
            if (path.startsWith("http://") || path.startsWith("https://") || path.startsWith("//")) {
                if (path.startsWith("//")) "https:$path" else path
            } else {
                "$pix$path?cid=$cid&key=$key$ukPart"
            }
        }
    }

    internal fun parseCardList(doc: Document): List<Content> {
        return doc.select(".mh-item").mapNotNull { card ->
            parseCard(card)
        }
    }

    private fun parseCard(card: Element): Content? {
        val titleAnchor = card.selectFirst(".mh-item-detali h2.title a[href]")
            ?: card.selectFirst("a[href]")
            ?: return null
        val relUrl = titleAnchor.attrAsRelativeUrl("href")
        if (relUrl == "#" || relUrl.startsWith("javascript:")) return null
        val title = titleAnchor.attrOrNull("title")?.trim().takeUnless { it.isNullOrEmpty() }
            ?: titleAnchor.text().trim().takeIf { it.isNotEmpty() }
            ?: return null

        val coverUrl = card.selectFirst("img.mh-cover")?.attrAsAbsoluteUrlOrNull("src")
            ?: card.selectFirst("p.mh-cover")?.attrOrNull("style")?.let { style ->
                BG_URL_REGEX.find(style)?.groupValues?.get(1)?.toAbsoluteUrl(domain)
            }

        val stateText = card.selectFirst(".mh-item-detali .chapter span")?.text()?.trim().orEmpty()
        val state = when {
            stateText.contains("完") -> ContentState.FINISHED
            stateText.contains("连") || stateText.contains("連") -> ContentState.ONGOING
            else -> null
        }

        val scoreText = card.selectFirst(".mh-item-detali .zl span:last-child, .mh-star-line span")?.text()?.trim()
        val rating = scoreText?.removeSuffix("分")?.toFloatOrNull()
            ?.let { (it / 10f).coerceIn(0f, 1f) } ?: RATING_UNKNOWN

        return Content(
            id = generateUid(relUrl),
            title = title,
            altTitles = emptySet(),
            url = relUrl,
            publicUrl = relUrl.toAbsoluteUrl(domain),
            rating = rating,
            contentRating = ContentRating.SAFE,
            coverUrl = coverUrl,
            tags = emptySet(),
            state = state,
            authors = emptySet(),
            source = source,
        )
    }

    protected fun parseChaptersFromContainer(doc: Document): List<ContentChapter> {
        val seen = HashSet<String>()
        val links = doc.select("#chapterlistload a[href^=/m], #chapterlistload a[href^=/ch]").mapNotNull { a ->
            val href = a.attrAsRelativeUrlOrNull("href") ?: return@mapNotNull null
            if (!CHAPTER_HREF_REGEX.matches(href) || !seen.add(href)) return@mapNotNull null
            val rawTitle = a.attrOrNull("title")?.trim().takeUnless { it.isNullOrEmpty() }
                ?: a.ownText().trim().takeUnless { it.isNullOrEmpty() }
                ?: a.text().trim()
            href to rawTitle
        }
        // DM5 / Mangabz 目录默认按最新话倒序排列，反转为正序
        return links.asReversed().mapIndexed { index, (href, title) ->
            ContentChapter(
                id = generateUid(href),
                title = title.ifEmpty { "第${index + 1}话" },
                number = (index + 1).toFloat(),
                volume = 0,
                url = href,
                scanlator = null,
                uploadDate = 0L,
                branch = null,
                source = source,
            )
        }
    }

    protected suspend fun fetchSearchHtmlOrNull(url: String): Document? {
        return try {
            webClient.httpGet(url).parseHtml()
        } catch (_: NotFoundException) {
            null
        }
    }

    internal fun unpackEval(js: String): String {
        val match = PACKED_REGEX.find(js) ?: return js
        val payload = match.groupValues[1]
        val radix = match.groupValues[2].toIntOrNull() ?: return js
        val count = match.groupValues[3].toIntOrNull() ?: return js
        val symtab = match.groupValues[4].split('|')
        val dict = HashMap<String, String>(count)
        for (i in (count - 1) downTo 0) {
            val key = encodeBaseN(i, radix)
            val replacement = symtab.getOrNull(i)?.takeIf { it.isNotEmpty() } ?: key
            dict[key] = replacement
        }
        return WORD_REGEX.replace(payload) { m -> dict[m.value] ?: m.value }
            .replace("\\'", "'")
            .replace("\\\"", "\"")
    }

    private fun encodeBaseN(num: Int, radix: Int): String {
        if (num < radix) {
            return if (num < 36) num.toString(36) else (num + 29).toChar().toString()
        }
        return encodeBaseN(num / radix, radix) + encodeBaseN(num % radix, radix)
    }

    protected companion object {
        private val BG_URL_REGEX = Regex("""url\(['"]?([^'")]+)['"]?\)""")
        private val JISU_READER = Regex("""^/ch\d+-(\d+)/?$""")
        private val CHAPTER_HREF_REGEX = Regex("""^/(?:m\d+|ch\d+-\d+)/?$""")
        private val PACKED_REGEX = Regex("""\}\('(.*)',(\d+),(\d+),'(.*)'\.split\('\|'\)""", RegexOption.DOT_MATCHES_ALL)
        private val WORD_REGEX = Regex("""\b\w+\b""")
        private val PIX_REGEX = Regex("""var\s+pix\s*=\s*["']([^"']+)["']""")
        private val CID_REGEX = Regex("""var\s+cid\s*=\s*(\d+)""")
        private val KEY_REGEX = Regex("""var\s+key\s*=\s*\\?["']([^"'\\]+)\\?["']""")
        private val PVALUE_REGEX = Regex("""var\s+pvalue\s*=\s*\[(.*?)]""")
        private val QUOTED_ITEM_REGEX = Regex("""["']([^"']+)["']""")
        private val AUTH_COOKIE_NAMES = setOf("DM5_USERID", "MANGABZ_USERID", "userid", "dm5username", "username")
    }
}
