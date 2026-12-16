package org.skepsun.kototoro.parsers.site.zh

import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentParserAuthProvider
import org.skepsun.kototoro.parsers.ContentParserCredentialsAuthProvider
import org.skepsun.kototoro.parsers.ContentSourceParser
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.core.PagedContentParser
import org.skepsun.kototoro.parsers.exception.AuthRequiredException
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.*
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.*
import java.nio.charset.StandardCharsets
import java.util.EnumSet

/**
 * ESJ Zone（esjzone.cc / esjzone.one）——繁体中文轻小说站（原创 + 日轻整合），服务端渲染。
 *
 * 站点协议（2026-12 实测）：
 * - 列表：`/list-{category}{sort}/`，分页 `/list-{category}{sort}/{page}.html`（page ≥ 2）。
 *   `category=2` 为原创小说（`/list-21/`），`sort` 决定排序，对应 `select#sorting` 的 1..8。
 *   越界页码站点仍返回末页卡片，必须用页面 `bootpag({ total: N ... })` 判定并返回空列表。
 * - 搜索/标签：站内搜索框跳 `/tags/{keyword}/`（按标签名或作者名匹配），排序与分页统一用
 *   `/tags-2{sort}/{keyword}/` 与 `/tags-2{sort}/{keyword}/{page}.html`。查不到时返回空列表
 *   （侧边栏推荐卡不能混入）。
 * - 详情：`/detail/{id}.html`，章节在 `#chapterList`，分卷用 `<details><summary>` 或 `<p class="non">`。
 *   不存在的作品返回 HTTP 200 的 JS alert 跳转页（无目录容器），需抛 [ParseException]。
 * - 正文：`div.forum-content.mt-3`，插图是其中的 `img[src]`。
 * - 未登录访问部分作品会返回 HTTP 200 的「會員登入/註冊」页或「論壇 - ESJ Zone」首页，
 *   需要检测这类软拦截并抛 [AuthRequiredException]。
 * - 登录：`/my/login` 页面 JS 先 POST 当前页 `plxf=getAuthToken` 取 `<JinJing>token</JinJing>`，
 *   再把 token 写入 `authorization` 请求头 POST `/inc/mem_login.php`（`email`/`pwd`/`remember_me`），
 *   JSON 响应 `status == 301` 即成功。匿名访问首页也会下发 `ews_key`/`ews_token` Cookie，
 *   因此登录态不能用 Cookie 判断，而要检查服务端返回的个人页是否带非空 `.user-name`。
 */
@ContentSourceParser("ESJZONE", "ESJ Zone", "zh", type = ContentType.NOVEL)
internal class EsjZone(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.ESJZONE, pageSize = PAGE_SIZE),
    ContentParserAuthProvider,
    ContentParserCredentialsAuthProvider {

    override val configKeyDomain = ConfigKey.Domain("www.esjzone.cc", "www.esjzone.one")

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override fun getRequestHeaders(): Headers = Headers.Builder()
        .add("User-Agent", config[userAgentKey])
        .add("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        .add("Accept-Language", "zh-TW,zh;q=0.9")
        .addBrowserClientHints(config[userAgentKey])
        .build()

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.UPDATED,
        SortOrder.NEWEST,
        SortOrder.RATING,
        SortOrder.POPULARITY,
    )

    override val defaultSortOrder: SortOrder = SortOrder.UPDATED

    override val filterCapabilities: ContentListFilterCapabilities
        get() = ContentListFilterCapabilities(
            isSearchSupported = true,
            isSearchWithFiltersSupported = false,
            isMultipleTagsSupported = false,
            isTagsExclusionSupported = false,
            isAuthorSearchSupported = true,
        )

    override suspend fun getFilterOptions(): ContentListFilterOptions {
        val tags = TAG_NAMES.mapTo(linkedSetOf()) { name -> ContentTag(name, name, source) }
        return ContentListFilterOptions(
            availableTags = tags,
            tagGroups = listOf(ContentTagGroup(title = "內容標籤", tags = tags)),
        )
    }

    override val authUrl: String
        get() = "https://$domain/my/login"

    /**
     * 匿名访问首页同样会下发非空的 `ews_key`/`ews_token`，Cookie 不能区分登录态；
     * 以服务端个人页是否有非空用户名判定（匿名访问 `/my/` 会跳 `/my/login` 且无用户名）。
     */
    override suspend fun isAuthorized(): Boolean = fetchUsername() != null

    override suspend fun getUsername(): String = fetchUsername() ?: throw AuthRequiredException(source)

    /** 读取 `/my/` 页头用户名；未登录页/跳转页/空用户名返回 null。 */
    private suspend fun fetchUsername(): String? {
        val doc = webClient.httpGet("https://$domain/my/", getRequestHeaders()).parseHtml()
        val html = doc.html()
        if (doc.title().contains("會員登入") ||
            doc.selectFirst("form.login-box") != null ||
            html.contains("window.location.href='/my/login'")
        ) {
            return null
        }
        return doc.selectFirst(".user-name, h6.user-name")
            ?.textOrNull()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    }

    /**
     * 复刻登录页前端流程：JinJing 先 POST `/my/login` `plxf=getAuthToken` 取 token，
     * 再带 `authorization` 头 POST `/inc/mem_login.php` 提交表单。
     * 表单值经 [String.urlEncoded] 预编码，因为 `OkHttpWebClient.httpPost(form)` 使用 `addEncoded`。
     */
    override suspend fun login(username: String, password: String): Boolean {
        if (username.isBlank() || password.isBlank()) {
            return false
        }
        val loginPageUrl = "https://$domain/my/login"
        val token = fetchAuthToken(loginPageUrl)
        val url = "https://$domain/inc/mem_login.php"
        val form = mapOf(
            "email" to username.urlEncoded(),
            "pwd" to password.urlEncoded(),
            "remember_me" to "1",
        )
        val headers = getRequestHeaders().newBuilder()
            .set("Referer", loginPageUrl)
            .set("authorization", token)
            .set("X-Requested-With", "XMLHttpRequest")
            .build()
        val json = webClient.httpPost(url.toHttpUrl(), form, headers).parseJson()
        return parseLoginResponse(json.optInt("status"))
    }

    private suspend fun fetchAuthToken(loginPageUrl: String): String {
        val headers = getRequestHeaders().newBuilder()
            .set("Accept", "text/javascript, text/html, application/xml, text/xml, */*")
            .set("Referer", loginPageUrl)
            .build()
        val raw = webClient.httpPost(
            loginPageUrl.toHttpUrl(),
            mapOf("plxf" to "getAuthToken"),
            headers,
        ).parseRaw()
        val token = parseAuthToken(raw)
            ?: throw ParseException("获取登录 token 失败", loginPageUrl)
        return token
    }

    /** JinJing 响应处理：严格取最后一个 `<JinJing>...</JinJing>` 里的纯 token，未命中返回 null。 */
    internal fun parseAuthToken(raw: String): String? {
        val start = raw.lastIndexOf(AUTH_TOKEN_OPEN)
        if (start < 0) return null
        val rest = raw.substring(start + AUTH_TOKEN_OPEN.length)
        if (!rest.contains(AUTH_TOKEN_CLOSE)) return null
        return rest.substringBefore(AUTH_TOKEN_CLOSE).trim().takeIf { it.isNotEmpty() }
    }

    /** POST `/inc/mem_login.php` 的 JSON 只用 `status` 判断：301 成功，其余（202/203 等）失败。 */
    internal fun parseLoginResponse(status: Int): Boolean = status == 301

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        val url = buildListUrl(page, order, filter)
        val doc = webClient.httpGet(url, getRequestHeaders()).parseHtml()
        val totalPages = parseTotalPages(doc)
        if (totalPages != null && page > totalPages) {
            return emptyList()
        }
        return parseListPage(doc)
    }

    /** 从 `bootpag({ total: N, page: P ... })` 解析总页数；站点越界页仍返回末页卡片。 */
    internal fun parseTotalPages(doc: Document): Int? {
        val match = REGEX_BOOTPAG_TOTAL.find(doc.html()) ?: return null
        return match.groupValues[1].toIntOrNull()
    }

    internal fun buildListUrl(page: Int, order: SortOrder, filter: ContentListFilter): String {
        val sortCode = sortCode(order)
        val keyword = filter.query?.trim().takeIf { !it.isNullOrEmpty() }
            ?: filter.author?.trim().takeIf { !it.isNullOrEmpty() }
            ?: filter.tags.firstOrNull()?.key?.trim()?.takeIf { it.isNotEmpty() }
        return if (keyword != null) {
            val encoded = keyword.urlEncoded()
            if (page <= 1) {
                "https://$domain/tags-2$sortCode/$encoded/"
            } else {
                "https://$domain/tags-2$sortCode/$encoded/$page.html"
            }
        } else if (page <= 1) {
            "https://$domain/list-2$sortCode/"
        } else {
            "https://$domain/list-2$sortCode/$page.html"
        }
    }

    private fun sortCode(order: SortOrder): Int = when (order) {
        SortOrder.UPDATED -> 1
        SortOrder.NEWEST -> 2
        SortOrder.RATING -> 3
        SortOrder.POPULARITY -> 4
        else -> 1
    }

    /** 只解析主列表卡片 `div.card.mb-30`，侧边栏推荐链接不带该 class，必须排除。 */
    internal fun parseListPage(doc: Document): List<Content> {
        return doc.select("div.card.mb-30").mapNotNull { card ->
            val link = card.selectFirst("h5.card-title a[href], a.card-img-tiles[href]") ?: return@mapNotNull null
            val href = normalizeHref(link.attr("href"))
                ?: return@mapNotNull null
            val title = card.selectFirst("h5.card-title a")?.textOrNull()?.trim()?.takeIf { it.isNotEmpty() }
                ?: card.attr("title").trim().takeIf { it.isNotEmpty() }
                ?: return@mapNotNull null
            val cover = card.selectFirst("img[data-src], .lazyload[data-src], img[src]")
                ?.attr("data-src")?.takeIf { it.isNotBlank() }
                ?: card.selectFirst("img[src]")?.attr("src")?.takeIf { it.isNotBlank() }
            val author = card.selectFirst(".card-author a")?.textOrNull()?.trim()?.takeIf { it.isNotEmpty() }
            val isAdult = card.select(".product-badge").any { it.text().contains("18+") }
            Content(
                id = generateUid(href),
                title = title,
                altTitles = emptySet(),
                url = href,
                publicUrl = href.toAbsoluteUrl(domain),
                rating = RATING_UNKNOWN,
                contentRating = if (isAdult) ContentRating.ADULT else ContentRating.SAFE,
                coverUrl = cover?.toAbsoluteUrl(domain),
                tags = emptySet(),
                state = null,
                authors = author?.let(::setOf).orEmpty(),
                source = source,
            )
        }
    }

    override suspend fun getDetails(manga: Content): Content {
        val url = manga.url.toAbsoluteUrl(domain)
        val doc = webClient.httpGet(url, getRequestHeaders()).parseHtml()
        ensureNotAuthBlocked(doc)
        val chapterList = doc.selectFirst("#chapterList")
        if (chapterList == null) {
            val reason = if (doc.html().contains(NOT_FOUND_MARKER)) {
                "作品不存在或已下架"
            } else {
                "页面缺少章节目录"
            }
            throw ParseException(reason, url)
        }
        val title = doc.selectFirst("h2.text-normal, h2.p-t-10")
            ?.textOrNull()?.trim()?.takeIf { it.isNotEmpty() }
            ?: manga.title
        val cover = doc.selectFirst("div.product-gallery a img[src], div.product-gallery img[src]")
            ?.attr("src")?.takeIf { it.isNotBlank() && !it.contains("nophoto") && !it.contains("empty.jpg") }
            ?.toAbsoluteUrl(domain)
            ?: manga.coverUrl
        val detailItems = doc.select("ul.book-detail li").associate { li ->
            val label = li.selectFirst("strong")?.textOrNull()?.trim()?.trimEnd(':')?.trimEnd('：').orEmpty()
            val value = li.clone().also { it.selectFirst("strong")?.remove() }?.text()?.trim().orEmpty()
            label to value
        }
        val author = detailItems["作者"]?.takeIf { it.isNotEmpty() }
        val altTitle = detailItems["其他書名"]?.takeIf { it.isNotEmpty() }
        val description = extractDescription(doc.selectFirst("#details .description"))
            ?.takeIf { it.isNotEmpty() }
            ?: manga.description
        val tags = doc.select("section.widget.widget-tags a.tag[href^=/tags/]")
            .mapNotNull { it.textOrNull()?.trim()?.takeIf { name -> name.isNotEmpty() } }
            .distinct()
            .mapTo(linkedSetOf()) { name -> ContentTag(name, name, source) }
            .ifEmpty { manga.tags }
        val isAdult = tags.any { it.title.equals("R18", ignoreCase = true) || it.title.contains("18+") } ||
            manga.contentRating == ContentRating.ADULT
        val chapters = parseChapters(doc)
        return manga.copy(
            title = title,
            altTitles = altTitle?.let { manga.altTitles + it } ?: manga.altTitles,
            url = manga.url,
            publicUrl = manga.publicUrl,
            coverUrl = cover,
            description = description,
            tags = tags,
            contentRating = if (isAdult) ContentRating.ADULT else ContentRating.SAFE,
            authors = author?.let { manga.authors + it } ?: manga.authors,
            chapters = chapters,
        )
    }

    /** 保留简介段落与 `<br>` 换行，转成纯文本（每段/每行一条）。 */
    private fun extractDescription(container: Element?): String? {
        if (container == null) return null
        val clone = container.clone()
        clone.select("br").forEach { it.replaceWith(TextNode("\n")) }
        clone.select("p").forEach { it.appendText("\n") }
        val text = clone.wholeText()
            .trim()
            .lineSequence()
            .joinToString("\n") { it.trim() }
            .trim()
        return text.ifEmpty { null }
    }

    /**
     * 解析 `#chapterList`，按文档顺序展平 `<details><summary>` 与 `<p class="non">` 两种分卷。
     * - 链接在 `<details>` 内：取该块 `summary` 作为卷；
     * - 链接在 `<details>` 外：只沿用最近的顶层 `<p class="non">`，没有则无卷（volume = 0, scanlator = null）；
     * - 非站内 `/forum/{bookId}/{chapterId}.html` 的外链章节仅接受 http/https，保留绝对地址。
     */
    internal fun parseChapters(doc: Document): List<ContentChapter> {
        val container = doc.selectFirst("#chapterList") ?: return emptyList()
        val chapters = ArrayList<ContentChapter>()
        var pNonVolume: String? = null
        var pNonVolumeIndex = 0
        var volumeCounter = 0
        var lastDetails: Element? = null
        var lastDetailsVolume: String? = null
        var lastDetailsVolumeIndex = 0
        for (el in container.select("p.non, a[href]")) {
            when (el.tagName()) {
                "p" -> {
                    if (el.closest("details") != null) continue
                    val name = el.textOrNull()?.trim().orEmpty()
                    if (name.isNotEmpty()) {
                        pNonVolume = name
                        volumeCounter++
                        pNonVolumeIndex = volumeCounter
                    }
                }
                "a" -> {
                    val rawHref = el.attr("href").trim()
                    if (rawHref.isEmpty()) continue
                    val title = el.attr("data-title").trim().takeIf { it.isNotEmpty() }
                        ?: el.textOrNull()?.trim()?.takeIf { it.isNotEmpty() }
                        ?: continue
                    val url = resolveChapterUrl(rawHref) ?: continue
                    val details = el.closest("details")
                    val volumeName: String?
                    val volumeIndex: Int
                    if (details != null) {
                        if (details !== lastDetails) {
                            lastDetails = details
                            lastDetailsVolume = details.selectFirst("summary")
                                ?.textOrNull()?.trim()?.takeIf { it.isNotEmpty() }
                            if (lastDetailsVolume != null) {
                                volumeCounter++
                                lastDetailsVolumeIndex = volumeCounter
                            } else {
                                lastDetailsVolumeIndex = 0
                            }
                        }
                        volumeName = lastDetailsVolume
                        volumeIndex = lastDetailsVolumeIndex
                    } else {
                        volumeName = pNonVolume
                        volumeIndex = pNonVolumeIndex
                    }
                    chapters += ContentChapter(
                        id = generateUid(url),
                        title = title,
                        number = (chapters.size + 1).toFloat(),
                        volume = volumeIndex,
                        url = url,
                        scanlator = volumeName,
                        uploadDate = 0L,
                        branch = null,
                        source = source,
                    )
                }
            }
        }
        return chapters
    }

    /** 站内章节返回相对路径；外链章节只接受 http/https，过滤 `#`、`javascript:` 等无效链接。 */
    private fun resolveChapterUrl(raw: String): String? {
        val href = raw.trim()
        if (href.isEmpty() || href.startsWith("#")) return null
        if (isInternalChapterUrl(href)) {
            return normalizeHref(href)
        }
        if (REGEX_SCHEME.containsMatchIn(href) && !REGEX_HTTP_SCHEME.containsMatchIn(href)) {
            return null
        }
        if (href.startsWith("mailto:", ignoreCase = true) || href.startsWith("tel:", ignoreCase = true)) {
            return null
        }
        return href.toAbsoluteUrl(domain)
    }

    override suspend fun getChapterContent(chapter: ContentChapter): NovelChapterContent? {
        val rawUrl = chapter.url
        if (!isInternalChapterUrl(rawUrl)) {
            return NovelChapterContent(
                html = buildMessageHtml("该章节是外部链接，请在浏览器中打开", rawUrl.toAbsoluteUrl(domain)),
                images = emptyList(),
            )
        }
        val url = rawUrl.toAbsoluteUrl(domain)
        val doc = webClient.httpGet(url, getRequestHeaders()).parseHtml()
        ensureNotAuthBlocked(doc)
        val container = doc.selectFirst("div.forum-content")
            ?: run {
                if (doc.html().contains(NOT_FOUND_MARKER)) {
                    throw ParseException("作品不存在或已下架", url)
                }
                return NovelChapterContent(
                    html = buildMessageHtml("该章节暂无可读正文", url),
                    images = emptyList(),
                )
            }
        container.select("script,style,iframe,object,embed,form,svg,meta").remove()
        for (el in container.select("*")) {
            val eventAttrs = el.attributes().asList()
                .map { it.key }
                .filter { it.startsWith("on", ignoreCase = true) }
            for (attr in eventAttrs) {
                el.removeAttr(attr)
            }
        }
        for (anchor in container.select("a[href]")) {
            // 先去掉所有 <= 0x20 控制字符（拦截 jav\tascript: / jav\nascript: 等），
            // 再只放行相对路径与 http/https 绝对链接，拦掉 javascript: / data: 等伪协议。
            val cleaned = anchor.attr("href").filter { it.code > 0x20 }
            val isRelative = cleaned.isNotEmpty() &&
                !cleaned.startsWith("//") &&
                !REGEX_SCHEME.containsMatchIn(cleaned)
            val isHttp = cleaned.startsWith("http://", ignoreCase = true) ||
                cleaned.startsWith("https://", ignoreCase = true)
            if (!isRelative && !isHttp) {
                anchor.removeAttr("href")
            } else {
                anchor.attr("href", cleaned)
            }
        }
        val images = mutableListOf<NovelChapterContent.NovelImage>()
        for (img in container.select("img[src]")) {
            val abs = img.absUrl("src").ifBlank { img.attr("src") }
            if (abs.isBlank() || abs.startsWith("data:")) {
                img.remove()
                continue
            }
            img.attr("src", abs)
            img.attr("referrerpolicy", "no-referrer")
            images.add(
                NovelChapterContent.NovelImage(
                    url = abs,
                    headers = mapOf("Referer" to "https://$domain/"),
                ),
            )
        }
        val sanitized = container.html()
            .replace(Regex("(\\s*<br[^>]*>\\s*){3,}", RegexOption.IGNORE_CASE), "<br><br>")
        val html = buildString {
            append("<!DOCTYPE html><html><head><meta charset=\"utf-8\"/>")
            append("<style>")
            append(
                "body{font-family:\"Noto Serif SC\",\"PingFang SC\",sans-serif;padding:16px;margin:0;" +
                    "line-height:1.9;font-size:1.05rem;}" +
                    "img{max-width:100%;height:auto;}p{margin:0 0 1rem;}h1{font-size:1.3rem;margin-bottom:1rem;}",
            )
            append("</style></head><body>")
            if (!chapter.title.isNullOrBlank()) {
                append("<h1>").append(chapter.title.escapeHtml()).append("</h1>")
            }
            append(sanitized)
            append("</body></html>")
        }
        return NovelChapterContent(html = html, images = images)
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val content = requireNotNull(getChapterContent(chapter)) { "Chapter content is null: ${chapter.url}" }
        return listOf(
            ContentPage(
                id = generateUid(chapter.url),
                url = content.html.toDataUrl(),
                preview = null,
                source = source,
            ),
        )
    }

    override suspend fun getPageUrl(page: ContentPage): String = page.url

    /**
     * 未登录访问部分作品时，站点返回 HTTP 200 的「會員登入/註冊」页或「論壇 - ESJ Zone」首页。
     * 页头正常章节页也带 `<h1>論壇</h1>`，所以只有同时缺少正文/目录容器时才判为软拦截。
     */
    internal fun ensureNotAuthBlocked(doc: Document) {
        if (doc.selectFirst("#chapterList") != null || doc.selectFirst("div.forum-content") != null) {
            return
        }
        val title = doc.title().trim()
        val blocked = title.contains("會員登入") ||
            title.contains("論壇 - ESJ Zone") ||
            doc.selectFirst("form.login-box") != null
        if (blocked) {
            throw AuthRequiredException(source)
        }
    }

    /** 规范化站内链接为相对路径；兼容已知 ESJ 域名与用户自定义的当前 [domain]。 */
    internal fun normalizeHref(raw: String): String? {
        val href = raw.trim()
        if (href.isEmpty() || href.startsWith("#") || href.startsWith("javascript:", ignoreCase = true)) {
            return null
        }
        if (href.startsWith("/") && !href.startsWith("//")) {
            val path = href.substringBefore('?').substringBefore('#')
            return if (REGEX_CHAPTER_PATH.matches(path)) path else href
        }
        val absolute = if (href.startsWith("//")) "https:$href" else href
        val url = absolute.toHttpUrlOrNull() ?: return null
        if (url.scheme != "http" && url.scheme != "https") return null
        if (!isSiteHost(url.host)) return null
        if (REGEX_CHAPTER_PATH.matches(url.encodedPath)) return url.encodedPath
        val query = url.encodedQuery?.let { "?$it" }.orEmpty()
        return url.encodedPath + query
    }

    /** 站内章节链接：相对 `/forum/{bookId}/{chapterId}.html` 或本站（含自定义域名）绝对链接。 */
    internal fun isInternalChapterUrl(raw: String): Boolean {
        val href = raw.trim()
        if (href.isEmpty() || href.startsWith("#")) return false
        if (href.startsWith("/") && !href.startsWith("//")) {
            val path = href.substringBefore('?').substringBefore('#')
            return REGEX_CHAPTER_PATH.matches(path)
        }
        val absolute = if (href.startsWith("//")) "https:$href" else href
        val url = absolute.toHttpUrlOrNull() ?: return false
        if (url.scheme != "http" && url.scheme != "https") return false
        return isSiteHost(url.host) && REGEX_CHAPTER_PATH.matches(url.encodedPath)
    }

    private fun isSiteHost(host: String): Boolean {
        val normalized = host.lowercase().removePrefix("www.")
        val current = domain.lowercase().removePrefix("www.")
        return normalized == current || normalized == "esjzone.cc" || normalized == "esjzone.one"
    }

    private fun buildMessageHtml(message: String, link: String?): String = buildString {
        append("<!DOCTYPE html><html><head><meta charset=\"utf-8\"/></head><body>")
        append("<p>").append(message.escapeHtml()).append("</p>")
        if (!link.isNullOrBlank()) {
            append("<p><a href=\"").append(link.escapeHtml()).append("\">")
                .append(link.escapeHtml()).append("</a></p>")
        }
        append("</body></html>")
    }

    private fun String.escapeHtml(): String = this
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")

    private fun String.toDataUrl(): String {
        val encoded = context.encodeBase64(toByteArray(StandardCharsets.UTF_8))
        return "data:text/html;charset=utf-8;base64,$encoded"
    }

    private companion object {
        const val PAGE_SIZE = 40
        const val AUTH_TOKEN_OPEN = "<JinJing>"
        const val AUTH_TOKEN_CLOSE = "</JinJing>"
        const val NOT_FOUND_MARKER = "此小說可能已被下架或刪除"

        val REGEX_BOOTPAG_TOTAL = Regex("""bootpag\s*\(\s*\{[^}]*?total\s*:\s*(\d+)""")
        val REGEX_CHAPTER_PATH = Regex("""^/forum/\d+/\d+\.html$""")
        val REGEX_SCHEME = Regex("""^\w[\w+.-]*:""")
        val REGEX_HTTP_SCHEME = Regex("""^https?://""", RegexOption.IGNORE_CASE)

        /** 站点热门搜索与详情页实测到的稳定内容标签（`/tags/{name}/`）。 */
        val TAG_NAMES = listOf(
            "R18", "R15+3", "TS", "奇幻", "魔法", "冒險", "日常", "现代", "現代",
            "異世界", "异世界", "百合", "變百", "都市傳說", "靈異", "怪談", "異能",
            "怪異", "性转", "变嫁", "纯爱", "欢乐向",
        )
    }
}
