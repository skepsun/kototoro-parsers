package org.skepsun.kototoro.parsers.site.en

import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import org.jsoup.HttpStatusException
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.json.JSONObject
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentParserAuthProvider
import org.skepsun.kototoro.parsers.ContentSourceParser
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.core.PagedContentParser
import org.skepsun.kototoro.parsers.exception.AuthRequiredException
import org.skepsun.kototoro.parsers.exception.CloudFlareProtectedException
import org.skepsun.kototoro.parsers.exception.NotFoundException
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentListFilterCapabilities
import org.skepsun.kototoro.parsers.model.ContentListFilterOptions
import org.skepsun.kototoro.parsers.model.ContentPage
import org.skepsun.kototoro.parsers.model.ContentParserSource
import org.skepsun.kototoro.parsers.model.ContentSource
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentTagGroup
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.util.attrAsRelativeUrl
import org.skepsun.kototoro.parsers.util.attrOrNull
import org.skepsun.kototoro.parsers.util.await
import org.skepsun.kototoro.parsers.util.generateUid
import org.skepsun.kototoro.parsers.util.getCookies
import org.skepsun.kototoro.parsers.util.parseHtml
import org.skepsun.kototoro.parsers.util.toAbsoluteUrl
import org.skepsun.kototoro.parsers.util.toAbsoluteUrlOrNull
import org.skepsun.kototoro.parsers.util.toRelativeUrl
import org.skepsun.kototoro.parsers.util.urlEncoded
import java.net.HttpURLConnection
import java.util.ArrayDeque
import java.util.EnumSet
import java.util.Locale

@ContentSourceParser("SIMPCITY", "SimpCity", "en", type = ContentType.HENTAI_MANGA)
internal class Simpcity(context: ContentLoaderContext) : SimpcityBaseParser(
    context = context,
    source = ContentParserSource.valueOf("SIMPCITY"),
    videoOnly = false,
)

@ContentSourceParser("SIMPCITY_VIDEO", "SimpCity Video", "en", type = ContentType.HENTAI_VIDEO)
internal class SimpcityVideo(context: ContentLoaderContext) : SimpcityBaseParser(
    context = context,
    source = ContentParserSource.valueOf("SIMPCITY_VIDEO"),
    videoOnly = true,
)

internal abstract class SimpcityBaseParser(
    context: ContentLoaderContext,
    source: ContentParserSource,
    private val videoOnly: Boolean,
) : PagedContentParser(context, source, pageSize = 24), ContentParserAuthProvider {

    override val configKeyDomain = ConfigKey.Domain("simpcity.cr", "simpcity.su")
    private val replyChaptersKey = ConfigKey.Toggle("reply_chapters", "Reply Chapters (media posts)", false)
    override val authUrl: String
        get() = "https://$domain/login/"

    // 标签携带 source，而 SIMPCITY 与 SIMPCITY_VIDEO 是两个不同来源，缓存不能跨实例共享。
    private var cachedForumTags: Set<ContentTag>? = null
    private var cachedHomeLabelTags: Set<ContentTag>? = null
    private val cachedPrefixTags = HashMap<String, Set<ContentTag>>()
    private var lastCacheTime = 0L
    private var whatsNewPostsBaseUrl: String? = null

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        if (!videoOnly) keys.add(replyChaptersKey)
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

    override suspend fun getFilterOptions(): ContentListFilterOptions {
        val now = System.currentTimeMillis()
        if (cachedForumTags != null && cachedHomeLabelTags != null && (now - lastCacheTime) < CACHE_TTL) {
            logDebug("getFilterOptions: using cached tags")
            return buildFilterOptions(cachedForumTags!!, cachedHomeLabelTags!!)
        }

        logDebug("getFilterOptions: fetching from network")
        val homeDoc = fetchDocument("https://$domain/")
        val forumTags = parseForumTags(homeDoc)
        val homeLabelTags = parseHomeLabelTags(homeDoc)
        
        cachedForumTags = forumTags
        cachedHomeLabelTags = homeLabelTags
        lastCacheTime = now
        
        return buildFilterOptions(forumTags, homeLabelTags)
    }

    private suspend fun buildFilterOptions(forumTags: Set<ContentTag>, homeLabelTags: Set<ContentTag>): ContentListFilterOptions {
        val forumPath = forumTags.firstOrNull { it.title.contains("onlyfans", ignoreCase = true) }
            ?.key
            ?.substringAfter(FORUM_KEY_PREFIX)
            ?: DEFAULT_FORUM_PATH
            
        val prefixTags = fetchPrefixTags(forumPath)
        
        val groups = buildList {
            if (forumTags.isNotEmpty()) add(ContentTagGroup("Forums", forumTags))
            if (prefixTags.isNotEmpty()) add(ContentTagGroup("Prefixes", prefixTags))
            if (homeLabelTags.isNotEmpty()) add(ContentTagGroup("Home Labels", homeLabelTags))
        }
        val allTags = LinkedHashSet<ContentTag>(forumTags.size + prefixTags.size + homeLabelTags.size).apply {
            addAll(forumTags)
            addAll(prefixTags)
            addAll(homeLabelTags)
        }
        return ContentListFilterOptions(
            availableTags = allTags,
            tagGroups = groups,
            availableContentTypes = if (videoOnly) {
                EnumSet.of(ContentType.HENTAI_VIDEO)
            } else {
                EnumSet.of(ContentType.HENTAI_MANGA, ContentType.HENTAI_VIDEO)
            },
        )
    }

    override suspend fun isAuthorized(): Boolean {
        val cookies = context.cookieJar.getCookies(domain)
        return cookies.any { it.name.equals("xf_user", ignoreCase = true) }
    }

    override suspend fun getUsername(): String {
        if (!isAuthorized()) throw AuthRequiredException(source)
        val doc = fetchDocument("https://$domain/account/")
        if (isLoginPage(doc)) throw AuthRequiredException(source)
        return doc.selectFirst("a.p-navgroup-link--user, .menu-userDetails a.username, h1.memberHeader-name span")
            ?.text()
            ?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: "SimpCity User"
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        if (!filter.query.isNullOrBlank()) {
            return searchThreads(page, filter.query)
        }

        val hasForumFilter = filter.tags.any {
            it.key.startsWith(FORUM_KEY_PREFIX) ||
                it.key.startsWith(PREFIX_KEY_PREFIX) ||
                it.key.startsWith(LABEL_KEY_PREFIX)
        }
        val isWhatsNewOrder = order == SortOrder.UPDATED || order == SortOrder.NEWEST ||
            order == SortOrder.UPDATED_ASC || order == SortOrder.NEWEST_ASC
        if (isWhatsNewOrder && !hasForumFilter && page > 1 && whatsNewPostsBaseUrl == null) {
            primeWhatsNewPostsBaseUrl()
        }
        val url = when {
            hasForumFilter -> {
                val forumPath = selectedForumPath(filter) ?: DEFAULT_FORUM_PATH
                val prefixIds = resolveSelectedPrefixIds(filter, forumPath)
                buildForumListUrl(forumPath, page, order, prefixIds)
            }
            isWhatsNewOrder -> buildWhatsNewPostsUrl(page)
            else -> {
                buildTrendingUrl(page)
            }
        }
        logDebug("getListPage: page=$page order=$order url=$url tags=${filter.tags.size}")
        val fetched = fetchPage(url)
        val doc = fetched.document
        if (isWhatsNewOrder && !hasForumFilter) {
            rememberWhatsNewPostsBaseUrl(fetched.url, doc)
        }
        logDocShape("getListPage.primary", doc)
        logPaginationState("getListPage.primary", doc, page)
        if (isLoginPage(doc)) {
            logDebug("getListPage: login page detected for $url")
            throw AuthRequiredException(source)
        }
        if (page > 1 && !isRequestedPageLikelyValid(doc, page, url)) {
            logDebug("getListPage: requested page-$page not found in primary document, return empty")
            return emptyList()
        }
        val list = parseThreadCards(doc)
        logDebug("getListPage: structItems=${list.size}")
        if (list.isNotEmpty()) return list
        val flatThreads = parseThreadLinksFlat(doc)
        logDebug("getListPage: flatThreadLinks=${flatThreads.size}")
        if (flatThreads.isNotEmpty()) return flatThreads
        val fallback = parseWhatsNewRows(doc)
        logDebug("getListPage: whatsNewRows=${fallback.size}")
        if (fallback.isNotEmpty()) return fallback
        val nodeExtraRows = parseNodeExtraRows(doc)
        logDebug("getListPage: nodeExtraRows=${nodeExtraRows.size}")
        if (nodeExtraRows.isNotEmpty()) return nodeExtraRows

        if (page <= 1) {
            val homeUrl = "https://$domain/"
            logDebug("getListPage: fallback to home url=$homeUrl")
            val homeDoc = fetchDocument(homeUrl)
            logDocShape("getListPage.homeFallback", homeDoc)
            logPaginationState("getListPage.homeFallback", homeDoc, page)
            if (isLoginPage(homeDoc)) throw AuthRequiredException(source)
            val homeList = parseNodeExtraRows(homeDoc)
            logDebug("getListPage: homeNodeExtraRows=${homeList.size}")
            if (homeList.isNotEmpty()) return homeList
        }

        if (page > 1) {
            logDebug("getListPage: page-$page has no items after primary parse, return empty")
            return emptyList()
        }

        // Final fallback: some first-page endpoints may return anti-bot/minimal shell.
        // Fall back to a known forum thread list to avoid empty home on page 1.
        val safeForumUrl = buildForumListUrl(
            forumPath = DEFAULT_FORUM_PATH,
            page = page,
            order = order,
            prefixIds = emptyList(),
        )
        logDebug("getListPage: fallback to safe forum url=$safeForumUrl")
        val safeDoc = fetchDocument(safeForumUrl)
        logDocShape("getListPage.safeForumFallback", safeDoc)
        logPaginationState("getListPage.safeForumFallback", safeDoc, page)
        if (isLoginPage(safeDoc)) throw AuthRequiredException(source)
        val safeList = parseThreadCards(safeDoc)
        logDebug("getListPage: safeForumItems=${safeList.size}")
        if (safeList.isNotEmpty()) return safeList
        val safeFlat = parseThreadLinksFlat(safeDoc)
        logDebug("getListPage: safeForumFlatLinks=${safeFlat.size}")
        if (safeFlat.isNotEmpty()) return safeFlat
        val safeRows = parseWhatsNewRows(safeDoc)
        logDebug("getListPage: safeForumRows=${safeRows.size}")
        if (safeRows.isNotEmpty()) return safeRows
        val safeNodeRows = parseNodeExtraRows(safeDoc)
        logDebug("getListPage: safeForumNodeRows=${safeNodeRows.size}")
        return safeNodeRows
    }

    override suspend fun getDetails(manga: Content): Content {
        val threadUrl = manga.url.toAbsoluteUrl(domain)
        val doc = fetchDocument(threadUrl)
        if (isLoginPage(doc)) throw AuthRequiredException(source)
        val titleElement = doc.selectFirst("h1.p-title-value")
        titleElement?.select(".label")?.remove()
        val title = titleElement?.text()?.trim().orEmpty().ifBlank { manga.title }
        val tags = LinkedHashSet<ContentTag>().apply {
            addAll(manga.tags)
            addAll(parseTags(doc))
        }
        val author = doc.selectFirst(".message-attribution-main a.username, a.username")?.text()?.trim()
        val firstPost = doc.selectFirst("article.message-body, .message-userContent .bbWrapper, .bbWrapper")
        val description = firstPost?.html()?.trim().takeUnless { it.isNullOrBlank() }
        val allMedia = extractMedia(doc)
        // Prefer the first non-GIF image as cover, or the very first media found
        val bestCover = allMedia.firstOrNull { it.kind == MediaKind.IMAGE && !it.url.lowercase(Locale.ROOT).endsWith(".gif") }
            ?: allMedia.firstOrNull()
        
        val basePath = normalizeThreadPath(manga.url).orEmpty().ifBlank { manga.url.toRelativeUrl(domain) }
        val chapters = buildChapters(doc, basePath)

        return manga.copy(
            title = title,
            tags = tags,
            authors = setOfNotNull(author),
            description = description,
            contentRating = ContentRating.ADULT,
            coverUrl = bestCover?.preview ?: bestCover?.url ?: manga.coverUrl,
            largeCoverUrl = bestCover?.preview ?: bestCover?.url ?: manga.largeCoverUrl,
            chapters = chapters,
        )
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val isVideoUrl = chapter.url.startsWith(VIDEO_TOKEN_PREFIX)
        val replyPostId = chapter.url.substringAfter(REPLY_CHAPTER_MARKER, "")
            .trim()
            .takeIf { it.isNotBlank() }
        val isReplyChapter = !isVideoUrl && replyPostId != null
        
        if (isVideoUrl) {
            val token = chapter.url.removePrefix(VIDEO_TOKEN_PREFIX)
            val threadPath = token.substringBefore("|", "")
            val rawUrl = token.substringAfter("|", token)
            val firstPageUrl = threadPath.takeIf { it.isNotBlank() }?.toAbsoluteUrl(domain)
            
            val media = if (isExternalVideoHostUrl(rawUrl)) {
                resolveExternalVideoLinks(rawUrl).map { MediaItem(it, null, MediaKind.VIDEO) }
            } else {
                listOf(MediaItem(rawUrl, null, MediaKind.VIDEO))
            }
            
            return media.mapIndexed { index, item ->
                val videoHeaders = getPlayHeaders(item.url, firstPageUrl)
                ContentPage(
                    id = generateUid("${chapter.id}#$index:${item.url}"),
                    url = item.url,
                    preview = item.preview,
                    headers = videoHeaders,
                    source = source,
                ).also {
                    println("Simpcity: Extracted Video URL: ${item.url}")
                }
            }
        }

        val chapterPath = chapter.url.substringBefore(REPLY_CHAPTER_MARKER)
            .ifBlank { chapter.url }
        val firstPageUrl = chapterPath.toAbsoluteUrl(domain)
        val firstDoc = fetchDocument(firstPageUrl)
        if (isLoginPage(firstDoc)) throw AuthRequiredException(source)

        val pageUrls = when {
            isReplyChapter -> listOf(chapterPath.toRelativeUrl(domain))
            videoOnly -> listOf(chapterPath.toRelativeUrl(domain))
            else -> listOf(chapterPath.toRelativeUrl(domain))
        }
        logDebug("getPages: chapter=${chapter.title} isVideoUrl=$isVideoUrl isReply=$isReplyChapter videoOnly=$videoOnly pageUrls=${pageUrls.size}")

        val media = ArrayList<MediaItem>()
        pageUrls.forEachIndexed { index, path ->
            val url = path.toAbsoluteUrl(domain)
            // Add a small delay between page requests to avoid rate limiting
            if (index > 0) kotlinx.coroutines.delay(400)
            
            val doc = if (index == 0 && normalizeThreadPath(path) == normalizeThreadPath(chapterPath)) {
                firstDoc
            } else {
                fetchDocument(url)
            }
            if (isLoginPage(doc)) throw AuthRequiredException(source)
            if (isReplyChapter) {
                val post = findPostById(doc, replyPostId!!)
                if (post != null) media += extractMediaFromBlock(post)
            } else {
                media += extractMedia(doc)
            }
        }

        val mediaAfterResolve = if (videoOnly) {
            resolveExternalVideoMedia(media)
        } else {
            media
        }
        val filteredMedia = selectMediaByMode(mediaAfterResolve)
        logDebug("getPages: mediaRaw=${media.size} mediaAfterResolve=${mediaAfterResolve.size} mediaFiltered=${filteredMedia.size}")
        if (filteredMedia.isEmpty()) {
            // 页面已正常取回（挑战页在 fetchPage 里就会被拦下），这里只是没解析到媒体，不是验证问题。
            // 不再要求宿主打开验证页：iOS 会把它折叠成 CHALLENGE_REQUIRED，登录后重试也永远过不去。
            if (!isAuthorized()) throw AuthRequiredException(source)
            throw ParseException("SimpCity: no images or videos found in this thread", firstPageUrl)
        }

        return filteredMedia.mapIndexed { index, item ->
            ContentPage(
                id = generateUid("${chapter.id}#${index}:${item.url}"),
                url = item.url,
                preview = item.preview,
                source = source,
            )
        }
    }

    override fun getRequestHeaders(): Headers = Headers.Builder()
        .add("Referer", "https://$domain/")
        .add("User-Agent", context.getDefaultUserAgent())
        .add("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8")
        .add("Accept-Language", "en-US,en;q=0.9,zh-CN;q=0.8,zh;q=0.7")
        .add("Sec-Fetch-Dest", "document")
        .add("Sec-Fetch-Mode", "navigate")
        .add("Sec-Fetch-Site", "none")
        .add("Sec-Fetch-User", "?1")
        .add("Upgrade-Insecure-Requests", "1")
        .build()

    /**
     * SimpCity 全站由 DDoS-Guard 的 JS 挑战保护：普通 HTTP 客户端拿到 403 + 挑战页，
     * 放行与否取决于浏览器验证。所有站内页面请求都走这里，统一识别挑战页并转交宿主浏览器验证。
     */
    private suspend fun fetchDocument(url: String): Document = fetchPage(url).document

    private suspend fun primeWhatsNewPostsBaseUrl() {
        val firstUrl = buildWhatsNewPostsUrl(1)
        logDebug("getListPage: prime New Posts search id via $firstUrl")
        val firstPage = fetchPage(firstUrl)
        if (isLoginPage(firstPage.document)) throw AuthRequiredException(source)
        rememberWhatsNewPostsBaseUrl(firstPage.url, firstPage.document)
    }

    private fun rememberWhatsNewPostsBaseUrl(finalUrl: String, doc: Document) {
        val canonical = doc.selectFirst("link[rel='canonical'][href*='/whats-new/posts/']")?.absUrl("href")
        val pagination = doc.selectFirst("a[href*='/whats-new/posts/'][href*='/page-']")?.absUrl("href")
        val base = listOfNotNull(finalUrl, canonical, pagination)
            .firstNotNullOfOrNull { WHATS_NEW_POSTS_BASE_REGEX.find(it)?.value }
            ?: return
        whatsNewPostsBaseUrl = base
    }

    private suspend fun fetchPage(url: String): FetchedPage {
        val request = Request.Builder()
            .url(url)
            .get()
            .headers(getRequestHeaders())
            .tag(ContentSource::class.java, source)
            .build()
        val response = context.httpClient.newCall(request).await()
        val code = response.code
        val server = response.header("server")
        val finalUrl = response.request.url.toString()
        val doc = response.parseHtml()
        if (isDDoSGuardChallenge(code, server, doc)) {
            requestBrowserVerification(url)
        }
        if (code !in 200..299) {
            if (code == HttpURLConnection.HTTP_NOT_FOUND) {
                throw NotFoundException("Not Found", url)
            }
            throw HttpStatusException("HTTP $code", code, url)
        }
        return FetchedPage(doc, finalUrl)
    }

    /**
     * DDoS-Guard 挑战页特征：标题为 DDoS-Guard，或带有其专属脚本 / data-ddg-origin 标记。
     * 挑战页没有 XenForo 页面骨架；只要骨架在，说明站点已经放行，标题里提到 DDoS-Guard 的帖子、
     * 正常页面里注入的 DDoS-Guard 脚本、站点自己的 403 权限错误页都不能当挑战页，否则已登录用户也会被要求验证。
     * 仅凭 `server: ddos-guard` 也不够——正常放行的页面同样带这个头。
     */
    internal fun isDDoSGuardChallenge(code: Int, server: String?, doc: Document): Boolean {
        if (doc.selectFirst(XENFORO_PAGE_SELECTOR) != null) return false
        if (doc.title().contains("ddos-guard", ignoreCase = true)) return true
        if (doc.selectFirst(DDOS_GUARD_CHALLENGE_SELECTOR) != null) return true
        val challengeStatus = code == HttpURLConnection.HTTP_FORBIDDEN ||
            code == HttpURLConnection.HTTP_UNAVAILABLE
        val servedByDDoSGuard = server?.contains("ddos-guard", ignoreCase = true) == true
        return challengeStatus && servedByDDoSGuard
    }

    /**
     * 将宿主的浏览器验证请求转成双端可识别的异常。
     * Android 保留原始 InteractiveActionRequiredException；parser-host 则包装成
     * CloudFlareProtectedException，供 iOS / 桌面折叠为 CHALLENGE_REQUIRED。
     */
    private fun requestHostBrowserAction(url: String): Nothing {
        try {
            context.requestBrowserAction(this, url)
        } catch (e: Exception) {
            if (e is UnsupportedOperationException ||
                e.javaClass.name.contains("InteractiveActionRequired", ignoreCase = true)
            ) {
                throw e
            }
            throw CloudFlareProtectedException(url, e)
        }
    }

    /**
     * 交给宿主浏览器完成 DDoS-Guard 验证。没有浏览器能力的环境（CLI、测试）里
     * requestBrowserAction 会抛 UnsupportedOperationException，这里退化成可读的解析错误。
     */
    private fun requestBrowserVerification(url: String): Nothing {
        try {
            requestHostBrowserAction(url)
        } catch (e: UnsupportedOperationException) {
            throw ParseException(
                "SimpCity 被 DDoS-Guard 浏览器验证拦截：请在应用内打开本源，完成验证后再试",
                url,
                e,
            )
        }
    }

    private fun getPlayHeaders(videoUrl: String, threadUrl: String? = null): Map<String, String> {
        val headers = mutableMapOf<String, String>()
        val videoDomain = domainOf(videoUrl)
        
        // 核心：模拟最新的 Edge/Chrome 145 User-Agent
        headers["User-Agent"] = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/145.0.0.0 Safari/537.36 Edg/145.0.0.0"
        
        // 针对 Bunkr/Turbo 站群的特殊 Referer 策略
        val referer = when {
            videoDomain.contains("turbo") -> "https://turbo.cr/"
            videoUrl.contains("gigachad-cdn") || videoDomain.contains("cyberdrop") -> "https://cyberdrop.cr/"
            videoDomain.contains("bunkr") -> "https://bunkr.cr/"
            else -> threadUrl ?: "https://$videoDomain/"
        }
        headers["Referer"] = referer
        
        headers["Accept"] = "*/*"
        headers["Accept-Language"] = "en-US,en;q=0.9,zh-CN;q=0.8,zh;q=0.7"
        headers["Range"] = "bytes=0-"
        
        // 注入 Client Hints (Cloudflare/Bunkr 强校验项)
        headers["sec-ch-ua"] = "\"Not:A-Brand\";v=\"99\", \"Microsoft Edge\";v=\"145\", \"Chromium\";v=\"145\""
        headers["sec-ch-ua-mobile"] = "?0"
        headers["sec-ch-ua-platform"] = "\"Windows\""
        
        headers["Sec-Fetch-Dest"] = "video"
        headers["Sec-Fetch-Mode"] = "no-cors"
        headers["Sec-Fetch-Site"] = "cross-site"
        
        return headers
    }

    private suspend fun searchThreads(page: Int, query: String): List<Content> {
        val searchUrl = buildString {
            append("https://").append(domain)
            append("/search/search?keywords=").append(query.urlEncoded())
            append("&o=date")
        }
        val firstPage = fetchPage(searchUrl)
        val firstDoc = firstPage.document
        val resolvedSearchUrl = firstDoc.selectFirst("link[rel='canonical']")
            ?.attr("href")
            ?.takeIf { it.isNotBlank() }
            ?.let { if (it.startsWith("/")) "https://$domain$it" else it }
            ?: firstPage.url
        val targetUrl = if (page <= 1) {
            resolvedSearchUrl
        } else {
            buildSearchPageUrl(resolvedSearchUrl, query, page)
        }
        logDebug("searchThreads: page=$page query=$query resolved=$resolvedSearchUrl target=$targetUrl")
        val doc = if (targetUrl == resolvedSearchUrl) firstDoc else fetchDocument(targetUrl)
        logDocShape("searchThreads", doc)
        logPaginationState("searchThreads", doc, page)
        if (isLoginPage(doc)) {
            logDebug("searchThreads: login page detected for $targetUrl")
            throw AuthRequiredException(source)
        }
        val fromStruct = parseThreadCards(doc)
        logDebug("searchThreads: structItems=${fromStruct.size}")
        if (fromStruct.isNotEmpty()) return fromStruct
        val fromFlat = parseThreadLinksFlat(doc)
        logDebug("searchThreads: flatThreadLinks=${fromFlat.size}")
        if (fromFlat.isNotEmpty()) return fromFlat

        val fallback = doc.select(".contentRow-title a[href*='/threads/'], h3.contentRow-title a[href*='/threads/']")
            .mapNotNull { parseSearchLink(it) }
            .distinctBy { it.url }
        logDebug("searchThreads: fallbackRows=${fallback.size}")
        return fallback
    }

    private fun buildSearchPageUrl(resolvedUrl: String, query: String, page: Int): String {
        val absolute = resolvedUrl.toAbsoluteUrl(domain)
        val base = absolute.substringBefore('?').trimEnd('/')
        val queryPart = absolute.substringAfter('?', "")
        val idMatch = SEARCH_RESULT_ID_REGEX.find(base)
        val withPage = if (idMatch != null) "$base/page-$page" else "$base"
        val params = ArrayList<String>(4)
        params += "q=${query.urlEncoded()}"
        params += "o=date"
        if (idMatch == null) params += "page=$page"
        if (queryPart.isNotBlank()) {
            queryPart.split('&').forEach { part ->
                if (part.isBlank()) return@forEach
                val key = part.substringBefore('=')
                if (key == "q" || key == "o" || key == "page" || key == "keywords") return@forEach
                params += part
            }
        }
        return if (params.isEmpty()) withPage else "$withPage?${params.joinToString("&")}"
    }

    private fun parseSearchLink(link: Element): Content? {
        val path = normalizeThreadPath(link.attr("href")) ?: return null
        val title = link.text().trim().ifBlank { return null }
        return Content(
            id = generateUid(path),
            title = title,
            altTitles = emptySet(),
            url = path,
            publicUrl = path.toAbsoluteUrl(domain),
            rating = RATING_UNKNOWN,
            contentRating = ContentRating.ADULT,
            coverUrl = null,
            tags = emptySet(),
            state = null,
            authors = emptySet(),
            source = source,
        )
    }

    private fun parseThreadCards(doc: Document): List<Content> {
        val cards = doc.select(".structItem--thread, li.structItem")
        if (cards.isEmpty()) {
            return emptyList()
        }
        val result = ArrayList<Content>(cards.size)
        val seen = HashSet<String>(cards.size)
        for (card in cards) {
            val link = card.selectFirst(".structItem-title a[href*='/threads/'], a[data-tp-primary='on'][href*='/threads/'], a[href*='/threads/']")
            val href = link?.attr("href")
                ?: card.selectFirst(".structItem-title[uix-href]")?.attr("uix-href")
                ?: continue
            val path = normalizeThreadPath(href) ?: continue
            if (!seen.add(path)) continue
            val title = (link?.text() ?: card.selectFirst(".structItem-title")?.text().orEmpty()).trim().ifBlank { continue }
            val finalTitle = title.ifBlank {
                card.selectFirst("a[href*='/threads/'][title]")?.attrOrNull("title")?.trim().orEmpty()
            }.ifBlank { continue }
            val cover = extractCoverFromContainer(card)
            val tags = card.select(".label--prefix, .labelLink, a[href*='prefix_id']").mapNotNull { item ->
                val t = item.text().trim()
                if (t.isBlank()) null else ContentTag(title = t, key = t.lowercase(Locale.ROOT), source = source)
            }.toSet()
            val author = card.selectFirst("a.username")?.text()?.trim()

            result += Content(
                id = generateUid(path),
                title = finalTitle,
                altTitles = emptySet(),
                url = path,
                publicUrl = path.toAbsoluteUrl(domain),
                rating = RATING_UNKNOWN,
                contentRating = ContentRating.ADULT,
                coverUrl = cover,
                tags = tags,
                state = null,
                authors = setOfNotNull(author),
                source = source,
            )
        }
        return result
    }

    private fun parseThreadLinksFlat(doc: Document): List<Content> {
        val links = doc.select(
            ".structItem-title a[href*='/threads/'], " +
                "a[data-tp-primary='on'][href*='/threads/'], " +
                "a.node-extra-title[href*='/threads/'], " +
                ".contentRow-title a[href*='/threads/'], " +
                "a[href*='/threads/'][title]"
        )
        if (links.isEmpty()) return emptyList()
        val result = ArrayList<Content>(links.size)
        val seen = HashSet<String>(links.size)
        for (link in links) {
            val base = parseSearchLink(link) ?: continue
            if (!seen.add(base.url)) continue
            val row = link.closest(".structItem, li.block-row, .contentRow, .node-extra-row")
            val cover = extractCoverFromContainer(row)
            val tags = parseTagsFromContainer(row, link)
            val author = row?.selectFirst("a.username")?.text()?.trim()
            result += base.copy(
                coverUrl = cover,
                tags = tags,
                authors = setOfNotNull(author),
            )
        }
        return result
    }

    private fun extractCoverFromContainer(container: Element?): String? {
        if (container == null) return null

        // 1. Prefer background-image from any element that looks like a cover holder (accurate for XenForo)
        val styleEls = container.select(".dcThumbnail, [style*='background-image'], .structItem-cell--icon, .avatar")
        for (el in styleEls) {
            val styleUrl = extractUrlFromStyle(el.attr("style"))
            if (styleUrl != null && !styleUrl.contains("no_image.jpg")) {
                return normalizeSimpcityUrl(styleUrl)
            }
        }

        // 2. Check for real image tags (excluding placeholders)
        val imgEls = container.select("img")
        for (el in imgEls) {
            val src = el.attrOrNull("data-url", "data-src", "src")
            if (src != null && src.isNotBlank() && !src.startsWith("data:") && !src.contains("no_image.jpg")) {
                return normalizeSimpcityUrl(src.toAbsoluteUrl(domain))
            }
        }

        // 3. Final resort: style from any element if it contains a URL
        container.select("[style*='url(']").forEach { el ->
            val url = extractUrlFromStyle(el.attr("style"))
            if (url != null && !url.contains("no_image.jpg")) return normalizeSimpcityUrl(url)
        }

        return null
    }

    private fun normalizeSimpcityUrl(url: String): String {
        if (url.startsWith("data:")) return url
        val absUrl = if (url.startsWith("http")) url else url.toAbsoluteUrl(domain)
        val host = DOMAIN_FROM_URL_REGEX.find(absUrl)?.groupValues?.getOrNull(1) ?: return absUrl
        if (host.contains("simpcity.") && host != domain) {
            return absUrl.replace(host, domain)
        }
        return absUrl
    }

    private fun parseTagsFromContainer(container: Element?, link: Element): Set<ContentTag> {
        val scope = container ?: link
        return scope.select(".label--prefix, .labelLink .label, .label, a[href*='prefix_id']")
            .mapNotNull { item ->
                val t = item.text().trim()
                if (t.isBlank()) null else ContentTag(title = t, key = t.lowercase(Locale.ROOT), source = source)
            }
            .toSet()
    }

    private fun findPostById(doc: Document, postId: String): Element? {
        return doc.selectFirst(
            "article#js-post-$postId, " +
                "article[data-content='post-$postId'], " +
                "li#js-post-$postId, " +
                "li[data-content='post-$postId']"
        )
    }

    private fun extractPostId(post: Element): String? {
        val id = post.attrOrNull("id").orEmpty()
        POST_ID_REGEX.find(id)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }?.let { return it }
        val content = post.attrOrNull("data-content").orEmpty()
        POST_ID_REGEX.find(content)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }?.let { return it }
        val href = post.selectFirst("a[href*='/post-'], a[href*='/posts/']")?.attrOrNull("href").orEmpty()
        return POST_ID_REGEX.find(href)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
    }

    private fun postContainsMedia(post: Element): Boolean {
        if (post.selectFirst("img[data-url], img[data-src], img[src], video[src], video source[src], iframe[src]") != null) {
            return true
        }
        return post.selectFirst(
            "a[href*='bunkr'], a[href*='turbo'], a[href*='cyberdrop'], a[href*='saint'], " +
                "a[href$='.mp4'], a[href$='.m3u8'], a[href$='.webm']"
        ) != null
    }

    private fun extractMediaFromBlock(block: Element): List<MediaItem> {
        val result = LinkedHashSet<MediaItem>()

        // New: Prioritize a[href] over img tags to get high-res images directly
        block.select("a[href]").forEach { a ->
            val href = a.attrOrNull("href") ?: return@forEach
            val abs = href.toAbsoluteUrlOrNull(domain) ?: return@forEach
            if (isIgnoredImage(abs)) return@forEach
            when {
                IMAGE_URL_REGEX.containsMatchIn(abs) -> {
                    if (!videoOnly) result += MediaItem(abs, abs, MediaKind.IMAGE)
                }
                VIDEO_URL_REGEX.containsMatchIn(abs) -> result += MediaItem(abs, null, MediaKind.VIDEO)
                isExternalVideoHostUrl(abs) -> result += MediaItem(abs, null, MediaKind.EMBED)
            }
        }

        if (!videoOnly) {
            block.select("img[data-url], img[data-src], img[src]").forEach { img ->
                val raw = img.attrOrNull("data-url", "data-src", "src") ?: return@forEach
                if (isIgnoredMediaUrl(raw)) return@forEach
                val src = raw.toAbsoluteUrlOrNull(domain) ?: return@forEach
                if (isIgnoredImage(src)) return@forEach
                result += MediaItem(url = src, preview = src, kind = MediaKind.IMAGE)
            }
        }

        block.select("video[src], video source[src]").forEach { v ->
            val raw = v.attrOrNull("src") ?: return@forEach
            val src = raw.toAbsoluteUrlOrNull(domain) ?: return@forEach
            val poster = (if (v.tagName() == "source") v.parent() else v)?.attrOrNull("poster")?.toAbsoluteUrlOrNull(domain)
            result += MediaItem(src, poster, MediaKind.VIDEO)
        }

        block.select("iframe[src]").forEach { iframe ->
            val raw = iframe.attrOrNull("src") ?: return@forEach
            if (isIgnoredMediaUrl(raw)) return@forEach
            val src = raw.toAbsoluteUrlOrNull(domain) ?: return@forEach
            result += MediaItem(src, null, MediaKind.EMBED)
        }

        URL_IN_SCRIPT_REGEX.findAll(block.html()).forEach { m ->
            val url = m.value.replace("\\/", "/")
            val kind = when {
                VIDEO_URL_REGEX.containsMatchIn(url) -> MediaKind.VIDEO
                IMAGE_URL_REGEX.containsMatchIn(url) -> MediaKind.IMAGE
                else -> null
            } ?: return@forEach
            if (!videoOnly && kind != MediaKind.IMAGE) return@forEach
            if (videoOnly && kind == MediaKind.IMAGE) return@forEach
            result += MediaItem(url.toAbsoluteUrl(domain), null, kind)
        }

        return result.toList()
    }

    private fun parseWhatsNewRows(doc: Document): List<Content> {
        val rows = doc.select("li.block-row .contentRow, .contentRow")
        if (rows.isEmpty()) return emptyList()
        val result = ArrayList<Content>(rows.size)
        val seen = HashSet<String>(rows.size)
        for (row in rows) {
            val link = row.selectFirst(".contentRow-title a[href*='/threads/'], .contentRow-main > a[href*='/threads/'], .contentRow-main a[href*='/threads/']") ?: continue
            val path = normalizeThreadPath(link.attr("href")) ?: continue
            if (!seen.add(path)) continue
            val title = link.ownText().trim().ifBlank {
                link.text().trim()
            }.ifBlank { continue }
            val cover = extractCoverFromContainer(row)
            val tags = row.select(".label").mapNotNull { item ->
                val t = item.text().trim()
                if (t.isBlank()) null else ContentTag(title = t, key = t.lowercase(Locale.ROOT), source = source)
            }.toSet()
            val author = row.selectFirst("a.username")?.text()?.trim()
            result += Content(
                id = generateUid(path),
                title = title,
                altTitles = emptySet(),
                url = path,
                publicUrl = path.toAbsoluteUrl(domain),
                rating = RATING_UNKNOWN,
                contentRating = ContentRating.ADULT,
                coverUrl = cover,
                tags = tags,
                state = null,
                authors = setOfNotNull(author),
                source = source,
            )
        }
        return result
    }

    private fun parseNodeExtraRows(doc: Document): List<Content> {
        val links = doc.select(".node-extra-title[href*='/threads/'], a.node-extra-title[href*='/threads/']")
        if (links.isEmpty()) return emptyList()
        val result = ArrayList<Content>(links.size)
        val seen = HashSet<String>(links.size)
        for (link in links) {
            val path = normalizeThreadPath(link.attr("href")) ?: continue
            if (!seen.add(path)) continue
            val title = link.ownText().trim().ifBlank { link.text().trim() }.ifBlank { continue }
            val cover = extractCoverFromContainer(link.closest(".node-extra-row"))
            val tags = link.select(".label").mapNotNull { item ->
                val t = item.text().trim()
                if (t.isBlank()) null else ContentTag(title = t, key = t.lowercase(Locale.ROOT), source = source)
            }.toSet()
            result += Content(
                id = generateUid(path),
                title = title,
                altTitles = emptySet(),
                url = path,
                publicUrl = path.toAbsoluteUrl(domain),
                rating = RATING_UNKNOWN,
                contentRating = ContentRating.ADULT,
                coverUrl = cover,
                tags = tags,
                state = null,
                authors = emptySet(),
                source = source,
            )
        }
        return result
    }

    private fun parseTags(doc: Document): Set<ContentTag> {
        val tags = LinkedHashSet<ContentTag>()
        doc.select("a.tagItem, a.labelLink, a[href*='/tags/'], .label--prefix, h1.p-title-value .label").forEach { a ->
            val title = a.text().trim()
            if (title.isBlank()) return@forEach
            val rawKey = a.attr("href").substringAfterLast('/').substringBefore('?').ifBlank {
                title.lowercase(Locale.ROOT)
            }
            tags += ContentTag(title = title, key = rawKey, source = source)
        }
        return tags
    }

    private suspend fun buildChapters(doc: Document, threadPath: String): List<ContentChapter> {
        if (videoOnly) {
            return buildVideoChapters(doc, threadPath)
        }
        
        if (config[replyChaptersKey]) {
            val replyChapters = buildReplyChapters(doc, threadPath)
            if (replyChapters.isNotEmpty()) return replyChapters
        }
        
        val pagePaths = collectThreadPageUrls(doc, threadPath)
        return pagePaths.mapIndexed { index, path ->
            ContentChapter(
                id = generateUid("${threadPath}#p${index + 1}"),
                title = if (pagePaths.size > 1) "Page ${index + 1}" else "Thread",
                number = (index + 1).toFloat(),
                volume = 0,
                url = path,
                scanlator = null,
                uploadDate = 0L,
                branch = null,
                source = source,
            )
        }
    }

    private suspend fun buildVideoChapters(firstDoc: Document, threadPath: String): List<ContentChapter> {
        val pagePaths = collectThreadPageUrls(
            doc = firstDoc,
            threadPath = threadPath,
        ).take(MAX_VIDEO_AUTO_SCAN_PAGES)
        
        val chapters = ArrayList<ContentChapter>()
        var videoOrdinal = 1
        
        pagePaths.forEachIndexed { pageIndex, path ->
            val doc = if (pageIndex == 0) firstDoc else {
                kotlinx.coroutines.delay(400)
                fetchDocument(path.toAbsoluteUrl(domain))
            }
            if (isLoginPage(doc)) throw AuthRequiredException(source)
            
            val posts = doc.select("article.message--post, article[data-content^='post-'], li.message")
            posts.forEach { post ->
                val author = post.selectFirst("a.username")?.text()?.trim() ?: "Unknown"
                val date = post.selectFirst("time[data-timestamp]")?.text()?.trim() ?: ""
                
                // Extract videos from this specific post only (no recursive extractMedia which scans whole doc)
                val media = extractMediaFromBlock(post).filter { it.kind == MediaKind.VIDEO || it.kind == MediaKind.EMBED }
                
                media.forEach { item ->
                    chapters += ContentChapter(
                        id = generateUid("${threadPath}#video:${item.url}"),
                        title = "Video $videoOrdinal - $author ($date)".trim(),
                        number = videoOrdinal.toFloat(),
                        volume = 0,
                        url = "$VIDEO_TOKEN_PREFIX$path|${item.url}",
                        scanlator = null,
                        uploadDate = post.selectFirst("time[data-timestamp]")?.attrOrNull("data-timestamp")?.toLongOrNull()?.times(1000L) ?: 0L,
                        branch = null,
                        source = source,
                    )
                    videoOrdinal++
                }
            }
        }
        return chapters
    }

    private suspend fun buildReplyChapters(firstDoc: Document, threadPath: String): List<ContentChapter> {
        val pagePaths = collectThreadPageUrls(
            doc = firstDoc,
            threadPath = threadPath,
        ).take(MAX_REPLY_CHAPTER_SCAN_PAGES)
        val chapters = ArrayList<ContentChapter>()
        var ordinal = 1
        pagePaths.forEachIndexed { pageIndex, path ->
            val doc = if (pageIndex == 0) firstDoc else fetchDocument(path.toAbsoluteUrl(domain))
            if (isLoginPage(doc)) throw AuthRequiredException(source)
            val posts = doc.select("article.message--post, article[data-content^='post-'], li.message")
            posts.forEach { post ->
                val postId = extractPostId(post) ?: return@forEach
                if (!postContainsMedia(post)) return@forEach
                val author = post.selectFirst("a.username")?.text()?.trim().orEmpty()
                val title = if (author.isBlank()) "Reply $ordinal" else "Reply $ordinal - $author"
                chapters += ContentChapter(
                    id = generateUid("${threadPath}#reply:$postId"),
                    title = title,
                    number = ordinal.toFloat(),
                    volume = 0,
                    url = "${path}${REPLY_CHAPTER_MARKER}${postId}",
                    scanlator = null,
                    uploadDate = post.selectFirst("time[data-timestamp]")?.attrOrNull("data-timestamp")?.toLongOrNull()?.times(1000L)
                        ?: 0L,
                    branch = null,
                    source = source,
                )
                ordinal += 1
                if (chapters.size >= MAX_REPLY_CHAPTER_COUNT) {
                    logDebug("buildReplyChapters: hit chapter limit=$MAX_REPLY_CHAPTER_COUNT")
                    return chapters
                }
            }
        }
        logDebug("buildReplyChapters: pages=${pagePaths.size} chapters=${chapters.size}")
        return chapters
    }

    private fun collectThreadPageUrls(doc: Document, threadPath: String): List<String> {
        val normalizedBase = normalizeThreadPath(threadPath) ?: threadPath.toRelativeUrl(domain)
        val baseRoot = normalizedBase.substringBefore("/page-").trimEnd('/')
        
        val pageIndices = mutableSetOf<Int>()
        pageIndices += pageIndex(normalizedBase)
        
        doc.select("a[href*='/threads/'][href*='/page-'], nav.pageNav-main a[href], a.pageNav-jump[href]").forEach { a ->
            val path = normalizeThreadPath(a.attr("href")) ?: return@forEach
            if (path.substringBefore("/page-").trimEnd('/') == baseRoot) {
                pageIndices += pageIndex(path)
            }
        }
        
        val maxPage = pageIndices.maxOrNull() ?: 1
        // Cap the max page to avoid scanning too many pages if it's a huge thread
        val cappedMax = maxPage.coerceAtMost(MAX_ALL_PAGES_SCAN)
        
        val finalPaths = ArrayList<String>()
        for (i in 1..cappedMax) {
            finalPaths += if (i == 1) "$baseRoot/" else "$baseRoot/page-$i/"
        }
        return finalPaths
    }

    private suspend fun fetchPrefixTags(forumPath: String): Set<ContentTag> {
        val now = System.currentTimeMillis()
        cachedPrefixTags[forumPath]?.takeIf { (now - lastCacheTime) < CACHE_TTL }?.let { return it }

        val url = forumPath.toAbsoluteUrl(domain)
        val doc = fetchDocument(url)
        logDocShape("fetchPrefixTags", doc)
        if (isLoginPage(doc)) throw AuthRequiredException(source)
        val tags = LinkedHashSet<ContentTag>()
        doc.select("a[href*='prefix_id'], input[name*='prefix_id'], select[name*='prefix_id'] option[value]").forEach { el ->
            val pair = parsePrefixIdAndTitle(el) ?: return@forEach
            tags += ContentTag(
                title = pair.second,
                key = "$PREFIX_KEY_PREFIX${pair.first}",
                source = source,
            )
        }
        cachedPrefixTags[forumPath] = tags
        return tags
    }

    private fun parseForumTags(doc: Document): Set<ContentTag> {
        val tags = LinkedHashSet<ContentTag>()
        doc.select("a[href*='/forums/'], .node-title a[href*='/forums/']").forEach { a ->
            val path = normalizeForumPath(a.attr("href")) ?: return@forEach
            val title = a.text().trim().ifBlank { return@forEach }
            tags += ContentTag(
                title = title,
                key = "$FORUM_KEY_PREFIX$path",
                source = source,
            )
        }
        return tags
    }

    private fun parseHomeLabelTags(doc: Document): Set<ContentTag> {
        val tags = LinkedHashSet<ContentTag>()
        doc.select(".node-extra-title .label, .structItem-title .label, .label").forEach { el ->
            val title = el.text().trim()
            if (title.isBlank()) return@forEach
            tags += ContentTag(
                title = title,
                key = "$LABEL_KEY_PREFIX$title",
                source = source,
            )
        }
        return tags
    }

    private fun parsePrefixIdAndTitle(el: Element): Pair<String, String>? {
        if (el.tagName().equals("option", ignoreCase = true)) {
            val id = el.attrOrNull("value")?.trim()?.takeIf { it.all(Char::isDigit) } ?: return null
            val title = el.text().trim().ifBlank { "Prefix $id" }
            return id to title
        }
        if (el.tagName().equals("input", ignoreCase = true)) {
            val id = el.attrOrNull("value")?.trim()?.takeIf { it.all(Char::isDigit) } ?: return null
            val label = el.parent()?.text()?.trim().orEmpty().ifBlank { "Prefix $id" }
            return id to label
        }
        val href = el.attr("href")
        val id = PREFIX_ID_REGEX.find(href)?.groupValues?.getOrNull(1) ?: return null
        val title = el.text().trim().ifBlank { "Prefix $id" }
        return id to title
    }

    private fun selectedForumPath(filter: ContentListFilter): String? {
        return filter.tags.firstOrNull { it.key.startsWith(FORUM_KEY_PREFIX) }?.key?.substringAfter(FORUM_KEY_PREFIX)
    }

    private fun selectedPrefixIds(filter: ContentListFilter): List<String> {
        return filter.tags
            .asSequence()
            .mapNotNull { tag ->
                if (tag.key.startsWith(PREFIX_KEY_PREFIX)) tag.key.substringAfter(PREFIX_KEY_PREFIX) else null
            }
            .filter { it.isNotBlank() }
            .distinct()
            .toList()
    }

    private fun selectedLabelTitles(filter: ContentListFilter): List<String> {
        return filter.tags
            .asSequence()
            .mapNotNull { tag ->
                if (tag.key.startsWith(LABEL_KEY_PREFIX)) tag.key.substringAfter(LABEL_KEY_PREFIX) else null
            }
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
            .toList()
    }

    private suspend fun resolveSelectedPrefixIds(filter: ContentListFilter, forumPath: String): List<String> {
        val explicit = selectedPrefixIds(filter).toMutableSet()
        val labelTitles = selectedLabelTitles(filter)
        if (labelTitles.isEmpty()) return explicit.toList()

        val prefixTags = fetchPrefixTags(forumPath)
        val normalizedMap = prefixTags.associateBy { normalizeLabelForMatch(it.title) }
        labelTitles.forEach { title ->
            val matched = normalizedMap[normalizeLabelForMatch(title)]
                ?: prefixTags.firstOrNull { it.title.equals(title, ignoreCase = true) }
                ?: return@forEach
            val id = matched.key.substringAfter(PREFIX_KEY_PREFIX).takeIf { it.isNotBlank() } ?: return@forEach
            explicit += id
        }
        return explicit.toList()
    }

    private fun buildTrendingUrl(page: Int): String {
        return if (page <= 1) {
            "https://$domain/search-forums/trending/"
        } else {
            "https://$domain/search-forums/trending/page-$page/"
        }
    }

    private fun buildWhatsNewPostsUrl(page: Int): String {
        if (page <= 1) return "https://$domain/whats-new/posts/"
        val base = whatsNewPostsBaseUrl ?: return "https://$domain/whats-new/posts/"
        return base.trimEnd('/') + "/page-$page"
    }

    private fun buildForumListUrl(forumPath: String, page: Int, order: SortOrder, prefixIds: List<String>): String {
        val path = normalizeForumPath(forumPath) ?: DEFAULT_FORUM_PATH
        val pagedPath = if (page > 1) {
            path.trimEnd('/') + "/page-$page/"
        } else {
            path
        }
        val params = ArrayList<String>(prefixIds.size + 2)
        when (order) {
            SortOrder.POPULARITY -> params += "order=reply_count"
            SortOrder.NEWEST -> params += "order=post_date"
            else -> params += "order=last_post_date"
        }
        prefixIds.forEachIndexed { index, id ->
            params += "prefix_id%5B$index%5D=${id.urlEncoded()}"
        }
        return buildString {
            append(pagedPath.toAbsoluteUrl(domain))
            if (params.isNotEmpty()) append('?').append(params.joinToString("&"))
        }
    }

    private fun normalizeForumPath(rawHref: String): String? {
        if (rawHref.isBlank()) return null
        var path = rawHref.toAbsoluteUrl(domain).toRelativeUrl(domain)
        path = path.substringBefore('#').substringBefore('?')
        if (!path.contains("/forums/")) return null
        path = path.replace(FORUM_PAGE_REGEX, "/")
        if (!FORUM_ID_REGEX.containsMatchIn(path)) return null
        if (!path.endsWith('/')) path += "/"
        return path
    }

    private fun normalizeThreadPath(rawHref: String): String? {
        if (rawHref.isBlank()) return null
        var path = rawHref.toAbsoluteUrl(domain).toRelativeUrl(domain)
        path = path.substringBefore('#').substringBefore('?')
        if (!path.contains("/threads/")) return null
        path = path.replace(THREAD_SUFFIX_REGEX, "/")
        if (!path.endsWith('/')) path += "/"
        return path
    }

    private fun extractMedia(doc: Document): List<MediaItem> {
        val result = LinkedHashSet<MediaItem>()
        val containers = doc.select("article.message-body, .message-userContent .bbWrapper, .bbWrapper")
        val scope = if (containers.isEmpty()) listOf(doc.body()) else containers

        scope.forEach { block ->
            result += extractMediaFromBlock(block)
        }

        // Note: Global script scan removed as it's too noisy for covers.
        // Script scan is still performed within individual post blocks in extractMediaFromBlock.

        return result.toList()
    }

    private fun selectMediaByMode(all: List<MediaItem>): List<MediaItem> {
        if (!videoOnly) {
            // Content mode: strictly only images to prevent errors in reader
            return all.filter { it.kind == MediaKind.IMAGE }
        }
        val hostDirect = all.filter { it.kind == MediaKind.VIDEO && isExternalVideoHostUrl(it.url) }
        if (hostDirect.isNotEmpty()) return hostDirect
        val videoLike = all.filter { it.kind == MediaKind.VIDEO || it.kind == MediaKind.EMBED }
        return if (videoLike.isNotEmpty()) videoLike else all
    }

    private suspend fun resolveExternalVideoMedia(all: List<MediaItem>): List<MediaItem> {
        if (all.isEmpty()) return all
        val out = LinkedHashSet<MediaItem>(all.size)
        all.forEach { item ->
            if (!isExternalVideoHostUrl(item.url)) {
                out += item
                return@forEach
            }
            val resolved = resolveExternalVideoLinks(item.url)
            if (resolved.isEmpty()) {
                out += item
            } else {
                resolved.forEach { videoUrl ->
                    out += MediaItem(
                        url = videoUrl,
                        preview = item.preview,
                        kind = MediaKind.VIDEO,
                    )
                }
            }
        }
        return out.toList()
    }

    private suspend fun resolveExternalVideoLinks(url: String): List<String> {
        return runCatching {
            // No premature return for .mp4, because Bunkr uses .mp4 URLs that redirect to landing pages
            val host = domainOf(url)
            val visited = LinkedHashSet<String>()
            val pending = ArrayDeque<String>()
            fun enqueue(value: String) {
                if (value.isBlank()) return
                if (visited.add(value)) pending.addLast(value)
            }
            fun enqueueVariants(base: String) {
                enqueue(base)
                if (isCyberdropHost(base)) {
                    // CyberDrop 只有 /f/（以及会改写的 /e/），其它变体只会 404。
                    if (base.contains("/e/")) enqueue(base.replace("/e/", "/f/"))
                    return
                }
                if (base.contains("/embed/")) {
                    enqueue(base.replace("/embed/", "/v/"))
                    enqueue(base.replace("/embed/", "/d/"))
                }
                if (base.contains("/v/")) {
                    enqueue(base.replace("/v/", "/embed/"))
                    enqueue(base.replace("/v/", "/d/"))
                }
                if (base.contains("/f/")) {
                    enqueue(base.replace("/f/", "/v/"))
                    enqueue(base.replace("/f/", "/d/"))
                    enqueue(base.replace("/f/", "/embed/"))
                }
            }
            enqueueVariants(url)
            val links = LinkedHashSet<String>()
        while (pending.isNotEmpty()) {
            val candidate = pending.removeFirst()
            val currentHost = domainOf(candidate)
            logDebug("Visiting candidate: $candidate (host: $currentHost)")

            // CyberDrop 文件页的视频地址只由 API 下发，并且 URL 没有扩展名。
            if (isCyberdropHost(candidate)) {
                val fileId = CYBERDROP_FILE_REGEX.find(candidate)?.groupValues?.getOrNull(1)
                if (fileId != null) {
                    resolveCyberdropDirectLink(fileId)?.let { direct ->
                        logDebug("Found direct link via CyberDrop file API: $direct")
                        links += direct
                    }
                    continue
                }
            }

            // 旧版 Bunkr 跳转页不执行脚本，直接按文件 id 走新版 API 解析。
            if (isBunkrHost(candidate)) {
                val fileId = BUNKR_FILE_ID_REGEX.find(candidate)?.groupValues?.getOrNull(1)
                if (fileId != null) {
                    resolveBunkrFileById(fileId)?.let { direct ->
                        logDebug("Found direct link via Bunkr file API: $direct")
                        links += direct
                    }
                    continue
                }
            }
            
            if (isTrueVideoUrl(candidate)) {
                logDebug("Candidate is already a direct link: $candidate")
                links += candidate
                // Bunkr/Turbo 主域名上的 .mp4 可能仍是落地页，继续解析；CDN 直链无需再 GET 整段视频。
                if (!isLikelyLandingPageUrl(candidate)) {
                    continue
                }
            }
            
            // Turbo 的旧入口（turbovid.cr / saint.to）共用 turbo.cr 的签名 API。
            if (isTurboHost(candidate)) {
                val videoId = Regex("/(?:v|embed|f|d|i)/([^/?#.]+)").find(candidate)?.groupValues?.getOrNull(1)
                if (videoId != null && videoId.length > 5) {
                    runCatching {
                        val signUrl = "https://turbo.cr/api/sign?v=$videoId"
                        logDebug("Attempting API sign: $signUrl")
                        val json = webClient.httpGet(signUrl, getRequestHeaders().newBuilder().set("Referer", candidate).build()).body?.string().orEmpty()
                        val payload = JSONObject(json)
                        if (payload.optBoolean("success") && (payload.has("url") || payload.has("link"))) {
                            val direct = payload.optString("url").ifBlank { payload.optString("link") }
                            if (direct.isNotBlank() && isTrueVideoUrl(direct)) {
                                logDebug("Found direct link via API: $direct")
                                links += direct
                            }
                        }
                    }.onFailure { logDebug("API sign failed for $candidate: ${it.message}") }
                }
            }

            // CyberDrop 专辑页默认由 JS 渲染，加 ?nojs 让服务端输出可解析的 /f/ 链接。
            val fetchUrl = if (isCyberdropHost(candidate) && candidate.contains("/a/") && !candidate.contains("nojs")) {
                if (candidate.contains('?')) "$candidate&nojs" else "$candidate?nojs"
            } else {
                candidate
            }
            val resp = try {
                webClient.httpGet(fetchUrl, getRequestHeaders())
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // 某些 Bunkr 镜像不提供 /embed/ 等变体；单个变体失败不能丢掉其它变体已发现的结果。
                logDebug("Candidate $candidate failed: ${e.message}")
                continue
            }
            if (!resp.isSuccessful) {
                logDebug("Candidate $candidate failed with status: ${resp.code}")
                continue
            }
            val doc = resp.parseHtml()
            logDebug("Candidate $candidate returned doc with title: ${doc.title()}")
            val isKnownHostFilePage = !candidate.contains("/a/") &&
                (isBunkrHost(candidate) || isTurboHost(candidate) || isCyberdropHost(candidate))
            
            // Album handling: capture all items in an album
            doc.select("a[href*='/f/'], a[href*='/i/'], a[href*='/v/']").forEach { a ->
                val href = a.attrOrNull("href")?.toAbsoluteUrlOrNull(host) ?: return@forEach
                if ((!isKnownHostFilePage && href.contains("/a/")) || candidate.contains("/a/")) {
                     enqueueVariants(href)
                }
            }
            doc.select("video source[src], video[src], video").forEach { el ->
                val src = el.attrOrNull("src")?.toAbsoluteUrlOrNull(currentHost) ?: return@forEach
                logDebug("Found video tag src: $src")
                if (isTrueVideoUrl(src)) links += src
            }

            doc.select("meta[property='og:video'], meta[property='og:video:url'], meta[property='og:video:secure_url']").forEach { m ->
                val src = m.attrOrNull("content")?.toAbsoluteUrlOrNull(currentHost) ?: return@forEach
                logDebug("Found og:video: $src")
                if (isTrueVideoUrl(src)) links += src
            }

            doc.select("a[href], a[data-url]").forEach { a ->
                val href = a.attrOrNull("href", "data-url")?.toAbsoluteUrlOrNull(currentHost) ?: return@forEach
                if (isTrueVideoUrl(href)) {
                    logDebug("Found likely direct link in anchor: $href")
                    links += href
                }
            }
            
            // Scan scripts for more links (absolute and relative)
            val html = doc.html()
            URL_IN_SCRIPT_REGEX.findAll(html).forEach { m ->
                val scriptUrl = m.value.replace("\\/", "/").toAbsoluteUrlOrNull(currentHost) ?: return@forEach
                if (isTrueVideoUrl(scriptUrl)) {
                    logDebug("Found likely direct link in script (abs): $scriptUrl")
                    links += scriptUrl
                }
            }
            
            // New: Scan for relative video paths in scripts (e.g. VIDEO_DIRECT = "/xxx.mp4")
            RELATIVE_VIDEO_IN_SCRIPT_REGEX.findAll(html).forEach { m ->
                val raw = m.groupValues[1].replace("\\/", "/")
                val scriptUrl = raw.toAbsoluteUrlOrNull(currentHost) ?: "https://cdn.$currentHost/$raw".toAbsoluteUrlOrNull(currentHost) ?: return@forEach
                if (isTrueVideoUrl(scriptUrl)) {
                    logDebug("Found likely direct link in script (rel): $scriptUrl")
                    links += scriptUrl
                }
            }
            if (!isKnownHostFilePage) {
                doc.select("a[href*='/v/'], a[href*='/f/'], a[href*='/d/'], a[href*='/embed/'], a[href*='/a/'], a[href*='/i/']").forEach { a ->
                    val href = a.attrOrNull("href")?.toAbsoluteUrlOrNull(currentHost) ?: return@forEach
                    if (isExternalVideoHostUrl(href)) {
                        enqueueVariants(href)
                    }
                }
            }
            
            // Bunkr specific: page 里没有 jsCDN 时，用 data-file-id 走新版 API 兜底。
            if (links.isEmpty()) {
                val fileId = doc.selectFirst("[data-file-id]")?.attr("data-file-id")
                if (fileId != null && fileId.isNotBlank() && fileId.all { it.isDigit() }) {
                    resolveBunkrFileById(fileId)?.let { direct ->
                        links += direct
                        logDebug("Found Bunkr direct link via file API: $direct")
                    }
                }
            }
        }
        val resolved = links.toList()
        if (isBunkrHost(url)) {
            // Bunkr 新版 CDN 必须附带 glb-apisign 签发的 token/ex，否则播放器会收到 403。
            resolved.map { signBunkrDirectLink(it) }
        } else {
            resolved
        }
        }.getOrElse { emptyList() }
    }

    private suspend fun resolveBunkrFileById(fileId: String): String? {
        val headers = getRequestHeaders().newBuilder()
            .set("Accept", "application/json")
            .set("Referer", "https://dl.bunkr.cr/")
            .set("Origin", "https://dl.bunkr.cr")
            .build()
        return runCatching {
            val response = webClient.httpPost(
                "https://dl.bunkr.cr/api/_001_v2".toHttpUrl(),
                JSONObject().put("id", fileId),
                headers,
            )
            val json = JSONObject(response.body?.string().orEmpty())
            val mediaHost = json.optString("mediafiles").trimEnd('/')
            val path = json.optString("path")
            if (mediaHost.isBlank() || path.isBlank()) return@runCatching null
            "$mediaHost/${path.trimStart('/')}"
        }.onFailure {
            logDebug("Bunkr file API failed for $fileId: ${it.message}")
        }.getOrNull()
    }

    private suspend fun signBunkrDirectLink(url: String): String {
        val httpUrl = url.toHttpUrlOrNull() ?: return url
        if (httpUrl.queryParameter("token") != null) return url
        val signUrl = "https://glb-apisign.cdn.cr/sign?path=${httpUrl.encodedPath.urlEncoded()}"
        val headers = getRequestHeaders().newBuilder()
            .set("Accept", "application/json")
            .set("Referer", "https://dl.bunkr.cr/")
            .set("Origin", "https://dl.bunkr.cr")
            .build()
        return runCatching {
            val response = webClient.httpGet(signUrl, headers)
            val json = JSONObject(response.body?.string().orEmpty())
            val token = json.optString("token")
            if (token.isBlank()) return@runCatching url
            httpUrl.newBuilder()
                .addQueryParameter("token", token)
                .also { builder ->
                    val ex = json.optLong("ex")
                    if (ex > 0L) builder.addQueryParameter("ex", ex.toString())
                }
                .build()
                .toString()
        }.onFailure {
            logDebug("Bunkr sign failed for $url: ${it.message}")
        }.getOrDefault(url)
    }

    private suspend fun resolveCyberdropDirectLink(fileId: String): String? {
        val headers = getRequestHeaders().newBuilder()
            .set("Accept", "application/json")
            .set("Referer", "https://cyberdrop.cr/f/$fileId")
            .build()
        return runCatching {
            val response = webClient.httpGet("https://api.cyberdrop.cr/api/file/auth/$fileId", headers)
            val direct = JSONObject(response.body?.string().orEmpty()).optString("url")
            direct.takeIf { it.isNotBlank() }
        }.onFailure {
            logDebug("CyberDrop file API failed for $fileId: ${it.message}")
        }.getOrNull()
    }

    private fun isBunkrHost(url: String): Boolean {
        val host = domainOf(url).lowercase(Locale.ROOT)
        return host.contains("bunkr") || host == "cdn.cr" || host.endsWith(".cdn.cr")
    }

    private fun isCyberdropHost(url: String): Boolean {
        val host = domainOf(url)
        return host.contains("cyberdrop", ignoreCase = true) || host.contains("gigachad-cdn", ignoreCase = true)
    }

    private fun isTurboHost(url: String): Boolean {
        val host = domainOf(url)
        return host.contains("turbo", ignoreCase = true) || host.contains("saint", ignoreCase = true)
    }

    private fun pageIndex(path: String): Int {
        return PAGE_NUMBER_REGEX.find(path)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1
    }

    private fun isIgnoredImage(url: String): Boolean {
        val lower = url.lowercase(Locale.ROOT)
        return lower.contains("/avatar/") ||
            lower.contains("/avatars/") ||
            lower.contains("emoji") ||
            lower.contains("smilies") ||
            lower.endsWith(".svg") ||
            lower.contains("logo") ||
            lower.contains("banner") ||
            lower.contains("no_image") ||
            lower.contains("ads.simpcity") ||
            lower.contains("pixel.gif") ||
            lower.contains("clear.gif") ||
            lower.contains("icon") ||
            lower.contains("button") ||
            lower.contains("social") ||
            lower.contains("onlyfans") ||
            lower.contains("twitter") ||
            lower.contains("instagram") ||
            lower.contains("facebook") ||
            lower.contains("bunkr.cr/assets") ||
            lower.contains("dash.bunkr") ||
            lower.contains("selti-delivery.ru") && (lower.contains("icons") || lower.contains("staff"))
    }

    private fun isIgnoredMediaUrl(raw: String): Boolean {
        val v = raw.trim().lowercase(Locale.ROOT)
        return v.isBlank() || v.startsWith("data:") || v.startsWith("javascript:") || v.startsWith("about:")
    }

    private fun isExternalVideoHostUrl(url: String): Boolean {
        val lower = url.lowercase(Locale.ROOT)
        return VIDEO_HOST_REGEX.containsMatchIn(lower) ||
            lower.contains("gigachad-cdn") ||
            (lower.contains(".cdn.cr/") && VIDEO_URL_REGEX.containsMatchIn(lower))
    }

    private fun isTrueVideoUrl(url: String): Boolean {
        if (!VIDEO_URL_REGEX.containsMatchIn(url)) return false
        val lower = url.lowercase(Locale.ROOT)
        // Known landing page patterns that should be followed, not played directly
        // But some CDNs might actually use these patterns. 
        // We only reject them if they are on the "main" domain (bunkr.cr, turbo.cr, etc.)
        if (isLikelyLandingPageUrl(lower)) {
            logDebug("isTrueVideoUrl: Rejected likely landing page URL: $url")
            return false
        }
        return true
    }

    private fun isLikelyLandingPageUrl(url: String): Boolean {
        val lower = url.lowercase(Locale.ROOT)
        // If it's on a known CDN, it's NOT a landing page
        if (lower.contains("cdn") || lower.contains("gigachad") || lower.contains("selti") || lower.contains("burger")) return false
        
        // If it's the main domain (no subdomains or just 'www'), it's likely a landing page if it has these patterns
        val isMainDomain = lower.contains("://bunkr.") || lower.contains("://turbo.cr") || lower.contains("://cyberdrop.") || lower.contains("://saint.to")
        
        if (isMainDomain) {
            if (lower.contains("/v/") || lower.contains("/f/") || lower.contains("/i/") || lower.contains("/d/") || lower.contains("/embed/") || lower.contains("/a/")) return true
            // Bunkr/Cyberdrop even uses just filename.mp4 as landing page URL
            if (lower.endsWith(".mp4") || lower.endsWith(".webm") || lower.endsWith(".m4v") || lower.endsWith(".mov")) {
                // However, check if it has a direct-link pattern (usually longer and randomized)
                if (lower.contains("_source")) return false // some sources are actually direct but on main domain
                return true
            }
        }

        return false
    }

    private fun domainOf(url: String): String {
        return DOMAIN_FROM_URL_REGEX.find(url)?.groupValues?.getOrNull(1) ?: domain
    }

    private fun extractUrlFromStyle(style: String): String? {
        if (style.isBlank()) return null
        val raw = STYLE_URL_REGEX.find(style)?.groupValues?.getOrNull(1)?.trim('"', '\'') ?: return null
        return raw.toAbsoluteUrlOrNull(domain)
    }

    private fun normalizeLabelForMatch(raw: String): String {
        return raw.lowercase(Locale.ROOT)
            .replace(NON_ALNUM_REGEX, "")
    }

    private fun logDocShape(stage: String, doc: Document) {
        val template = doc.selectFirst("html")?.attr("data-template").orEmpty()
        val title = doc.selectFirst("title")?.text().orEmpty()
        val threadCards = doc.select(".structItem--thread, li.structItem").size
        val whatsNewRows = doc.select("li.block-row .contentRow, .contentRow").size
        val nodeRows = doc.select(".node-extra-title[href*='/threads/']").size
        logDebug("$stage: template=$template title=$title threadCards=$threadCards whatsNewRows=$whatsNewRows nodeRows=$nodeRows")
    }

    private fun logPaginationState(stage: String, doc: Document, requestedPage: Int) {
        val currentPages = doc.select(".pageNav-page--current a, .pageNav-page--current, .pageNavSimple-el--current")
            .mapNotNull { PAGE_NUMERIC_TEXT_REGEX.find(it.text())?.value?.toIntOrNull() }
            .distinct()
        val maxPage = doc.select(".pageNav-page a, .pageNav-page")
            .mapNotNull { PAGE_NUMERIC_TEXT_REGEX.find(it.text())?.value?.toIntOrNull() }
            .maxOrNull()
        val hasRelNext = doc.selectFirst("link[rel='next']") != null
        val hasPageNext = doc.selectFirst("a.pageNav-jump--next, .pageNavSimple-el--next") != null
        val hasRequestedRef = doc.select(
            "a[href*='/page-$requestedPage'], " +
                "link[rel='canonical'][href*='/page-$requestedPage'], " +
                ".menu-row[data-page-url*='/page-$requestedPage']"
        ).isNotEmpty()
        logDebug(
            "$stage: requestedPage=$requestedPage currentPages=${currentPages.joinToString(",")} " +
                "maxPage=${maxPage ?: 1} hasRelNext=$hasRelNext hasPageNext=$hasPageNext hasRequestedRef=$hasRequestedRef"
        )
    }

    private fun isRequestedPageLikelyValid(doc: Document, page: Int, requestUrl: String): Boolean {
        if (page <= 1) return true

        val pageSegment = "/page-$page"
        if (requestUrl.contains(pageSegment, ignoreCase = true)) {
            val canonical = doc.selectFirst("link[rel='canonical']")?.attr("href").orEmpty()
            if (canonical.isNotBlank() && !canonical.contains(pageSegment, ignoreCase = true)) {
                return false
            }
        }

        val currentNumbers = doc.select(".pageNav-page--current a, .pageNav-page--current, .pageNavSimple-el--current")
            .mapNotNull { PAGE_NUMERIC_TEXT_REGEX.find(it.text())?.value?.toIntOrNull() }
        if (currentNumbers.isNotEmpty() && page !in currentNumbers) {
            return false
        }

        val hasPageReference = doc.select(
            "a[href*='/page-$page'], " +
                "link[rel='canonical'][href*='/page-$page'], " +
                "link[rel='next'][href*='/page-$page'], " +
                "link[rel='prev'][href*='/page-$page'], " +
                ".menu-row[data-page-url*='/page-$page']"
        ).isNotEmpty()
        if (hasPageReference) return true

        val maxKnownPage = doc.select(".pageNav-page a, .pageNav-page")
            .mapNotNull { PAGE_NUMERIC_TEXT_REGEX.find(it.text())?.value?.toIntOrNull() }
            .maxOrNull()
        if (maxKnownPage != null && page > maxKnownPage) {
            return false
        }

        return false
    }

    private fun isLoginPage(doc: Document): Boolean {
        val html = doc.selectFirst("html")
        val template = html?.attr("data-template")?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (template == "login") return true
        val title = doc.selectFirst("title")?.text()?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (title.startsWith("log in")) return true
        return doc.selectFirst("form[action*='/login/login']") != null
    }

    private fun logDebug(message: String) {
        runCatching { println("[Simpcity] $message") }
    }

    private data class MediaItem(
        val url: String,
        val preview: String?,
        val kind: MediaKind,
    )

    private data class FetchedPage(
        val document: Document,
        val url: String,
    )

    private enum class MediaKind { IMAGE, VIDEO, EMBED }

    private companion object {
        private const val DEFAULT_FORUM_PATH = "/forums/onlyfans.8/"
        private const val FORUM_KEY_PREFIX = "forum:"
        private const val PREFIX_KEY_PREFIX = "prefix:"
        private const val LABEL_KEY_PREFIX = "label:"
        private const val ALL_PAGES_SUFFIX = "#all-pages"
        private const val REPLY_CHAPTER_MARKER = "#reply:"
        private const val VIDEO_TOKEN_PREFIX = "video_url:"

        private val FORUM_ID_REGEX = Regex("/forums/[^/]+\\.\\d+/", RegexOption.IGNORE_CASE)
        private val FORUM_PAGE_REGEX = Regex("/page-\\d+/?$", RegexOption.IGNORE_CASE)
        private val WHATS_NEW_POSTS_BASE_REGEX = Regex("""^https?://[^/]+/whats-new/posts/\d+/""", RegexOption.IGNORE_CASE)
        private val THREAD_SUFFIX_REGEX = Regex("/(unread|latest)/?$", RegexOption.IGNORE_CASE)
        private val PAGE_NUMBER_REGEX = Regex("/page-(\\d+)/", RegexOption.IGNORE_CASE)
        private val PREFIX_ID_REGEX = Regex("prefix_id(?:\\[[^\\]]*]|%5B\\d+%5D)?=(\\d+)", RegexOption.IGNORE_CASE)
        private val IMAGE_URL_REGEX = Regex("\\.(jpg|jpeg|png|webp|gif|avif)(\\?|$)", RegexOption.IGNORE_CASE)
        private val VIDEO_URL_REGEX = Regex("\\.(mp4|m3u8|webm|mov)(\\?|$)", RegexOption.IGNORE_CASE)
        private val URL_IN_SCRIPT_REGEX =
            Regex("""https?:\\?/\\?/[^"'<>\\s]+\.(?:jpg|jpeg|png|webp|gif|avif|mp4|m3u8|webm|mov)[^"'<>\\s]*""", RegexOption.IGNORE_CASE)
        private val RELATIVE_VIDEO_IN_SCRIPT_REGEX =
            Regex("""["']([^"'\'\s<>]+?\.(?:mp4|m3u8|webm|mov))["']""", RegexOption.IGNORE_CASE)
        private val STYLE_URL_REGEX = Regex("""background-image\s*:\s*url\(([^)]+)\)""", RegexOption.IGNORE_CASE)
        private val VIDEO_HOST_REGEX =
            Regex("""https?://(?:www\.)?[^/\s]*(?:bunkr|turbo|cyberdrop|saint)[^/\s]*/""", RegexOption.IGNORE_CASE)
        private val BUNKR_FILE_ID_REGEX = Regex("""/file/(\d+)(?:$|[/?#])""", RegexOption.IGNORE_CASE)
        private val CYBERDROP_FILE_REGEX =
            Regex("""(?:/f/|/e/|/api/file/d/)([A-Za-z0-9_-]+)""", RegexOption.IGNORE_CASE)
        private val DOMAIN_FROM_URL_REGEX = Regex("""^https?://([^/]+)""", RegexOption.IGNORE_CASE)
        private val SEARCH_RESULT_ID_REGEX = Regex("""/search/(\d+)$""", RegexOption.IGNORE_CASE)
        private val NON_ALNUM_REGEX = Regex("""[^a-z0-9]+""", RegexOption.IGNORE_CASE)
        private val PAGE_NUMERIC_TEXT_REGEX = Regex("""\d+""")
        private val POST_ID_REGEX = Regex("""(?:js-post-|post-|posts/)(\d+)""", RegexOption.IGNORE_CASE)
        private const val MAX_VIDEO_AUTO_SCAN_PAGES = 10
        private const val MAX_ALL_PAGES_SCAN = 20
        private const val MAX_REPLY_CHAPTER_SCAN_PAGES = 20
        private const val MAX_REPLY_CHAPTER_COUNT = 500
        private const val XENFORO_PAGE_SELECTOR = "html[data-template], .p-body, .p-nav"
        private const val DDOS_GUARD_CHALLENGE_SELECTOR =
            "body[data-ddg-origin], " +
                "script[src*='check.ddos-guard.net'], " +
                "script[src*='/.well-known/ddos-guard/'], " +
                "link[href*='/.well-known/ddos-guard/']"

        private const val CACHE_TTL = 3600_000L // 1 hour
    }
}
