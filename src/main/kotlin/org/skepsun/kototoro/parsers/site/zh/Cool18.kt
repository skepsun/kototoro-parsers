package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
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
import org.skepsun.kototoro.parsers.model.ContentSource
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentTagGroup
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.NovelChapterContent
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.addBrowserClientHints
import org.skepsun.kototoro.parsers.util.generateUid
import org.skepsun.kototoro.parsers.util.parseHtml
import org.skepsun.kototoro.parsers.util.parseRaw
import org.skepsun.kototoro.parsers.util.toAbsoluteUrl
import org.skepsun.kototoro.parsers.util.toRelativeUrl
import java.nio.charset.StandardCharsets
import java.util.EnumSet

/**
 * 禁忌书屋（cool18.com）——繁体/简体中文成人小说论坛，服务端渲染 + 内嵌 JSON。
 *
 * 站点协议（2026-12 实测，匿名公开可读）：
 * - 首页 `/bbs4/index.php` 的 HTML 内嵌 `const _PageData = [...]`，节点字段包含
 *   `tid`、`rootid`、`uptid`、`uid`、`username`、`subject`、`size`、`country`、`type`。
 *   只有 `rootid == "0" && uptid == "0"` 是主帖，其余为回帖；`size == 0` 的点赞帖、
 *   公告（`公告/版规/版务/征文/站务/招募版主/书屋有奖` 等）需要过滤。`subject` 中的
 *   `<span class="list-type-show">『都市』</span>` 是类型标记，不能保留在标题里。
 *   侧栏 `ul.post-list` 是「精华热帖」推荐，不能当主列表或搜索结果。
 * - 主列表是光标分页：首页 `_mtid` 是本页最末主帖 tid，下一页为
 *   `/bbs4/index.php?app=forum&act=ajax&mtid={上一页最小主帖 tid}&aifilter=0`，
 *   返回 JSON 数组；空数组或光标不再下降时耗尽，越界页返回空列表。解析器缓存已取
 *   页与光标，乱序/直接翻页时从第 1 页顺序走到目标页，最多缓存/顺序重放
 *   [MAX_MAIN_PAGES] 页，越界抛带 URL 的 [ParseException]；请求第 1 页会强制重新拉取首页并
 *   重置后续页缓存（支持下拉刷新）；domain 改变时重置缓存；缓存状态由互斥锁保护。
 * - 搜索：`/bbs4/index.php?action=search&bbsdr=bbs4&act=threadsearch&app=forum&keywords={q}&submit=查询&p={page}`
 *   （`p` 从 2 起才出现），结果容器是 `ul.post-list.thread-list`，其中没有结果时容器
 *   仍存在但为空；侧栏推荐 `ul.post-list` 必须排除。两个不存在的垃圾词实测返回空容器，
 *   解析为空列表。站点不支持关键词与分类组合（`keywords` + `type` 会被站点忽略 keyword
 *   而返回最新分类列表），因此 `isSearchWithFiltersSupported = false`，查询优先于筛选。
 * - 分类与栏目：`type={类型}` 是服务端分类搜索（12 个类型：都市、校园、乡野、古风、
 *   异国、玄幻、红绿、伦理、独爱、暴虐、摄心、其他），原创区是
 *   `index.php?act=threadsearch&app=forum&keywords=原创&submit=栏目搜索&first=1&p={page}`
 *   （第 1 页 `p=0`，后续页为真实页码）。分类/栏目页结构与搜索结果一致，同样只解析
 *   `ul.post-list.thread-list`，并在结果上附带当前标签；未知标签 key 直接返回空列表，
 *   不回退成全站列表。
 * - 排序映射：`UPDATED` = 主列表（首页 + AJAX 光标分页，站点默认按最新回复/发表倒序）；
 *   `RATING` = 精华导读 `/bbs4/index.php?app=forum&act=gold&p={page}`（`ul.post-list`
 *   非 thread-list，约 200 条/页，条目锚文本带 `. ` 前缀和公告）；`POPULARITY` = 人气热贴榜
 *   `/bbs4/index.php?app=forum&act=hot`（`table.rank-table`，单页无分页，page > 1 直接返回
 *   空列表且不发请求）。搜索/分类/栏目页不接受排序参数，忽略 order。
 * - 详情 `/bbs4/index.php?app=forum&act=threadview&tid={tid}`：标题来自 `h1.main-title`
 *   （回退 `meta[name=description]`、内嵌 `threadInfo` JSON、JSON-LD、列表标题）；正文位于
 *   `#content-section` / `div.post-content`。`meta[name=author]` 实际是发帖账号，标题带
 *   「作者：」时取标题作者（与列表一致），否则回退 meta / JSON-LD / `threadInfo.username`。
 *   页面 `p.warning-info` 提示「已标注本帖为原创内容」时补上原创标签。
 * - 多章：静态详情页不含回帖列表，需请求
 *   `/bbs4/index.php?app=forum&act=achildlist&tid={tid}`。只把同一发帖人（`uid` 相同，
 *   缺失时按 `username`）、正文体积足够（>= [MIN_CHAPTER_SIZE]）、非点赞的回复按 `tid`
 *   升序作为后续章节；其他用户评论、点赞和短回复忽略。根帖始终为第 1 章；缺少发帖人
 *   身份信息时保守地只保留根帖。回复请求的 JSON 解析失败会抛带 URL 的 [ParseException]。
 * - 正文清洗：只保留 `#content-section` 内的安全内容，移除脚本/样式/表单/嵌入元素、
 *   广告 (`view_ad_incontent`)、AI 反馈 (`ai-detection-feedback`)、免责声明
 *   (`warning-info`)、工具条、隐藏元素以及 `on*`/`style`/`srcset` 等危险属性；链接只保留
 *   相对路径与 http(s)，图片只保留 http(s) 或可由 domain 解析的地址并附带 Referer。
 *   文本控制字符会被清理，输出完整 HTML 文档；`getPages` 将其转为
 *   `data:text/html;charset=utf-8;base64,...` 供离线阅读。
 * - 登录：站点有论坛账号体系，但匿名访问主列表、分类、搜索、详情和多章回复均无限制，
 *   登录主要影响收藏/历史等浏览器功能，不会稳定提升可访问的小说内容，因此不实现登录，
 *   也不绕过任何验证码或权限墙。站点对 UA 敏感，使用桌面 Chrome UA 并同步 client hints。
 * - 异常：HTTP 404/401/5xx、IO 与协程取消保持原样向上传播；缺失结构、非法 JSON、
 *   反爬验证页 (`Just a moment...` / `cf-browser-verification` 等) 抛带请求 URL 的
 *   [ParseException]（不绕过验证）。
 */
@ContentSourceParser("COOL18", "禁忌书屋", "zh", type = ContentType.HENTAI_NOVEL)
internal class Cool18(context: ContentLoaderContext) :
    PagedContentParser(
        context,
        ContentParserSource.COOL18,
        pageSize = PAGE_SIZE,
        searchPageSize = SEARCH_PAGE_SIZE,
    ) {

    override val configKeyDomain = ConfigKey.Domain("www.cool18.com", "cool18.com")

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override fun getRequestHeaders(): Headers = Headers.Builder()
        .add("User-Agent", config[userAgentKey])
        .add("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        .add("Accept-Language", "zh-CN,zh;q=0.9")
        .addBrowserClientHints(config[userAgentKey])
        .build()

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.UPDATED,
        SortOrder.POPULARITY,
        SortOrder.RATING,
    )

    override val defaultSortOrder: SortOrder = SortOrder.UPDATED

    override val filterCapabilities: ContentListFilterCapabilities
        get() = ContentListFilterCapabilities(
            isMultipleTagsSupported = false,
            isTagsExclusionSupported = false,
            isSearchSupported = true,
            isSearchWithFiltersSupported = false,
            isYearSupported = false,
            isYearRangeSupported = false,
            isOriginalLocaleSupported = false,
            isAuthorSearchSupported = false,
        )

    private val mainCacheMutex = Mutex()
    private var cachedDomain: String? = null
    private val mainPages = HashMap<Int, List<Content>>()
    private var mainFetchedPage = 0
    private var mainNextCursor: Long? = null
    private var mainExhausted = false

    override suspend fun getFilterOptions(): ContentListFilterOptions {
        val typeTags = TYPES.mapTo(linkedSetOf()) { title ->
            typeTag(title)
        }
        val columnTags = linkedSetOf(originalTag())
        return ContentListFilterOptions(
            availableTags = linkedSetOf<ContentTag>().apply {
                addAll(typeTags)
                addAll(columnTags)
            },
            tagGroups = listOf(
                ContentTagGroup(title = "分类", tags = typeTags, isExclusive = true),
                ContentTagGroup(title = "栏目", tags = columnTags, isExclusive = true),
            ),
        )
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        if (page < 1) {
            return emptyList()
        }
        val query = filter.query?.trim()?.takeIf { it.isNotEmpty() }
        if (query != null) {
            // 站点会把 keywords 与 type 组合解释为“最新分类列表”，不真正过滤关键词，
            // 因此搜索优先并忽略标签，避免返回被站点静默忽略参数的伪组合结果。
            val url = buildSearchUrl(page, query)
            val doc = fetchDocument(url)
            return parseSearchPage(doc, url, emptySet())
        }
        val tag = filter.tags.firstOrNull()
        if (tag != null) {
            return when {
                tag.key == COLUMN_ORIGINAL_KEY -> {
                    val url = buildOriginalColumnUrl(page)
                    val doc = fetchDocument(url)
                    parseSearchPage(doc, url, setOf(originalTag()))
                }

                tag.key.startsWith(TYPE_PREFIX) -> {
                    val type = tag.key.removePrefix(TYPE_PREFIX).trim()
                    if (type.isEmpty()) {
                        return emptyList()
                    }
                    val url = buildTypeUrl(page, type)
                    val doc = fetchDocument(url)
                    parseSearchPage(doc, url, setOf(typeTag(type)))
                }

                else -> emptyList()
            }
        }
        return when (order) {
            SortOrder.RATING -> getGoldPage(page)
            SortOrder.POPULARITY -> getHotPage(page)
            else -> getMainPage(page)
        }
    }

    override suspend fun getDetails(manga: Content): Content {
        val canonicalPath = canonicalThreadPath(manga.url)
        val url = canonicalPath.toAbsoluteUrl(domain)
        val doc = fetchDocument(url)
        val contentElement = findContentElement(doc)
            ?: throw ParseException("帖子页缺少正文区域", url)
        val threadInfo = parseThreadInfo(doc.html())
        val jsonLd = parseJsonLd(doc)
        val rawTitle = doc.selectFirst("h1.main-title")?.html()
            ?: doc.selectFirst("h1")?.html()
            ?: doc.selectFirst("meta[name=description]")?.attr("content")?.takeIf { it.isNotBlank() }
            ?: threadInfo?.optString("subject")?.takeIf { it.isNotBlank() }
            ?: jsonLd?.optString("headline")?.takeIf { it.isNotBlank() }
            ?: manga.title
        val title = cleanTitle(rawTitle).ifEmpty { manga.title }
        val titleAuthor = parseAuthorFromText(rawTitle)
        val metaAuthor = cleanAuthor(doc.selectFirst("meta[name=author]")?.attr("content"))
        val jsonLdAuthor = cleanAuthor(
            (jsonLd?.opt("author") as? JSONObject)?.optString("name"),
        )
        val threadUsername = cleanAuthor(threadInfo?.optString("username"))
        val authors = setOfNotNull(
            titleAuthor ?: metaAuthor ?: jsonLdAuthor ?: threadUsername,
        ).ifEmpty { manga.authors }

        val tags = LinkedHashSet<ContentTag>()
        for (tag in manga.tags) {
            if (tag.key == COLUMN_ORIGINAL_KEY || tag.key.startsWith(TYPE_PREFIX)) {
                tags += ContentTag(title = tag.title, key = tag.key, source = source)
            }
        }
        if (isOriginalPost(doc) && tags.none { it.key == COLUMN_ORIGINAL_KEY }) {
            tags += originalTag()
        }

        val rootTid = tidFromUrl(canonicalPath) ?: tidFromUrl(manga.url)
            ?: threadInfo?.optString("tid")?.trim()?.takeIf { it.isNotEmpty() }
        val rootUid = threadInfo?.optString("uid")?.trim()?.takeIf { it.isNotEmpty() }
        val rootUsername = threadInfo?.optString("username")?.trim()?.takeIf { it.isNotEmpty() }

        val chapters = ArrayList<ContentChapter>()
        chapters += ContentChapter(
            id = generateUid(canonicalPath),
            title = title,
            number = 1f,
            volume = 0,
            url = canonicalPath,
            scanlator = null,
            uploadDate = 0L,
            branch = null,
            source = source,
        )
        if (rootTid != null && (rootUid != null || rootUsername != null)) {
            val replies = fetchReplyChapters(rootTid, rootUid, rootUsername)
            for (reply in replies) {
                val chapterPath = threadPath(reply.tid)
                chapters += ContentChapter(
                    id = generateUid(chapterPath),
                    title = reply.title,
                    number = (chapters.size + 1).toFloat(),
                    volume = 0,
                    url = chapterPath,
                    scanlator = null,
                    uploadDate = 0L,
                    branch = null,
                    source = source,
                )
            }
        }

        return manga.copy(
            id = generateUid(canonicalPath),
            title = title,
            url = canonicalPath,
            publicUrl = url,
            contentRating = ContentRating.ADULT,
            tags = tags,
            authors = authors,
            chapters = chapters,
            description = manga.description ?: doc.selectFirst("meta[name=description]")
                ?.attr("content")
                ?.replace(REGEX_WHITESPACE, " ")
                ?.trim()
                ?.take(MAX_DESCRIPTION_LENGTH)
                ?.takeIf { it.isNotEmpty() },
            source = source,
        )
    }

    override suspend fun getChapterContent(chapter: ContentChapter): NovelChapterContent? {
        val canonicalPath = canonicalThreadPath(chapter.url)
        val url = canonicalPath.toAbsoluteUrl(domain)
        val doc = fetchDocument(url)
        doc.outputSettings().prettyPrint(false)
        val container = findContentElement(doc)
            ?: throw ParseException("章节页缺少正文区域", url)
        if (container.text().isBlank() && container.select("img").isEmpty()) {
            throw ParseException("章节正文为空", url)
        }
        sanitizeContainer(container)
        val images = collectImages(container)
        sanitizeTextNodes(container)
        val html = buildChapterHtml(chapter.title, container.html())
        return NovelChapterContent(html = html, images = images)
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val canonicalPath = canonicalThreadPath(chapter.url)
        val content = getChapterContent(chapter)
            ?: throw ParseException("章节正文为空", canonicalPath.toAbsoluteUrl(domain))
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

    internal fun buildHomeUrl(): String = buildBbsUrl()

    internal fun buildAjaxUrl(mtid: Long): String = buildBbsUrl {
        addQueryParameter("app", "forum")
        addQueryParameter("act", "ajax")
        addQueryParameter("mtid", mtid.toString())
        addQueryParameter("aifilter", "0")
    }

    internal fun buildSearchUrl(page: Int, query: String): String = buildBbsUrl {
        addQueryParameter("action", "search")
        addQueryParameter("bbsdr", "bbs4")
        addQueryParameter("act", "threadsearch")
        addQueryParameter("app", "forum")
        addQueryParameter("keywords", query)
        addQueryParameter("submit", "查询")
        if (page > 1) {
            addQueryParameter("p", page.toString())
        }
    }

    internal fun buildTypeUrl(page: Int, type: String): String = buildBbsUrl {
        addQueryParameter("action", "search")
        addQueryParameter("bbsdr", "bbs4")
        addQueryParameter("act", "threadsearch")
        addQueryParameter("app", "forum")
        addQueryParameter("type", type)
        addQueryParameter("submit", "查询")
        if (page > 1) {
            addQueryParameter("p", page.toString())
        }
    }

    internal fun buildOriginalColumnUrl(page: Int): String = buildBbsUrl {
        addQueryParameter("act", "threadsearch")
        addQueryParameter("app", "forum")
        addQueryParameter("keywords", "原创")
        addQueryParameter("submit", "栏目搜索")
        addQueryParameter("first", "1")
        addQueryParameter("p", if (page <= 1) "0" else page.toString())
    }

    internal fun buildGoldUrl(page: Int): String = buildBbsUrl {
        addQueryParameter("app", "forum")
        addQueryParameter("act", "gold")
        addQueryParameter("p", page.toString())
    }

    internal fun buildHotUrl(): String = buildBbsUrl {
        addQueryParameter("app", "forum")
        addQueryParameter("act", "hot")
    }

    internal fun buildAChildListUrl(tid: String): String = buildBbsUrl {
        addQueryParameter("app", "forum")
        addQueryParameter("act", "achildlist")
        addQueryParameter("tid", tid)
    }

    private fun buildBbsUrl(block: HttpUrl.Builder.() -> Unit = {}): String =
        "https://$domain/bbs4/index.php".toHttpUrl().newBuilder().apply(block).build().toString()

    private suspend fun getMainPage(page: Int): List<Content> = mainCacheMutex.withLock {
        if (page > MAX_MAIN_PAGES) {
            val url = mainNextCursor?.let(::buildAjaxUrl) ?: buildHomeUrl()
            throw ParseException("主列表分页超出上限（最多 $MAX_MAIN_PAGES 页）", url)
        }
        if (page == 1 || cachedDomain != domain) {
            resetMainCache()
            cachedDomain = domain
        } else {
            mainPages[page]?.let { return@withLock it }
            if (mainExhausted && page > mainFetchedPage) {
                return@withLock emptyList()
            }
        }
        while (mainFetchedPage < page) {
            val targetPage = mainFetchedPage + 1
            val contents: List<Content>
            var nextCursor: Long?
            if (targetPage == 1) {
                val url = buildHomeUrl()
                val raw = fetchRaw(url)
                ensureNotChallenge(raw, url)
                val roots = parsePageData(raw, url).filter { it.isTopLevel }
                nextCursor = roots.mapNotNull { it.tid.toLongOrNull() }.minOrNull()
                contents = roots.filter { !it.isAnnouncement }
                    .mapNotNull { it.toContent(domain, source) }
                mainPages[1] = contents
                mainFetchedPage = 1
                if (nextCursor == null) {
                    mainExhausted = true
                    break
                }
                mainNextCursor = nextCursor
            } else {
                val cursor = mainNextCursor ?: run {
                    mainExhausted = true
                    break
                }
                val url = buildAjaxUrl(cursor)
                val raw = fetchRaw(url)
                val array = parseJsonArray(raw, url)
                val roots = parseThreadEntries(array)
                    .filter { it.isTopLevel }
                mainFetchedPage = targetPage
                if (roots.isEmpty()) {
                    mainPages[targetPage] = emptyList()
                    mainExhausted = true
                    break
                }
                nextCursor = roots.mapNotNull { it.tid.toLongOrNull() }.minOrNull()
                contents = roots.filter { !it.isAnnouncement }
                    .mapNotNull { it.toContent(domain, source) }
                mainPages[targetPage] = contents
                if (nextCursor == null || nextCursor >= cursor) {
                    mainExhausted = true
                    break
                }
                mainNextCursor = nextCursor
            }
        }
        mainPages[page] ?: emptyList()
    }

    private fun resetMainCache() {
        mainPages.clear()
        mainFetchedPage = 0
        mainNextCursor = null
        mainExhausted = false
    }

    private suspend fun getGoldPage(page: Int): List<Content> {
        val url = buildGoldUrl(page)
        val doc = fetchDocument(url)
        val list = doc.select("ul.post-list").firstOrNull { !it.hasClass("thread-list") }
            ?: throw ParseException("精华页缺少列表容器", url)
        val result = ArrayList<Content>()
        val seen = HashSet<String>()
        for (li in list.children().filter { it.tagName().equals("li", ignoreCase = true) }) {
            val anchor = li.selectFirst("a[href]") ?: continue
            val tid = tidFromUrl(anchor.attr("href")) ?: continue
            if (!seen.add(tid)) {
                continue
            }
            val rawHtml = anchor.html()
            val rawTitle = anchor.clone().apply {
                select(".list-type-show").remove()
            }.text()
            val title = cleanTitle(rawTitle, stripLeadingDot = true)
            if (title.isEmpty() || isAnnouncementTitle(title)) {
                continue
            }
            val tags = detectedTags(rawHtml)
            val author = parseAuthorFromText(title)
            buildContent(tid, title, author, tags, alreadyClean = true)?.let(result::add)
        }
        return result
    }

    private suspend fun getHotPage(page: Int): List<Content> {
        if (page > 1) {
            return emptyList()
        }
        val url = buildHotUrl()
        val doc = fetchDocument(url)
        val table = doc.selectFirst("table.rank-table")
            ?: throw ParseException("人气榜缺少排行榜容器", url)
        val result = ArrayList<Content>()
        val seen = HashSet<String>()
        for (row in table.select("tr")) {
            val anchor = row.selectFirst("td.title-col a[href]")
                ?: row.selectFirst("a[href]")
                ?: continue
            val tid = tidFromUrl(anchor.attr("href")) ?: continue
            if (!seen.add(tid)) {
                continue
            }
            val rawHtml = anchor.html()
            val rawText = anchor.clone().apply {
                select("i, .rank-meta").remove()
            }.text()
            val poster = REGEX_HOT_POSTER.find(rawText)?.groupValues?.get(1)?.let(::cleanAuthor)
            val rawTitle = rawText.replace(REGEX_HOT_META_SUFFIX, "").trim()
            val title = cleanTitle(rawTitle, stripLeadingDot = true)
            if (title.isEmpty() || isAnnouncementTitle(title)) {
                continue
            }
            val tags = detectedTags(rawHtml)
            val author = parseAuthorFromText(title) ?: poster
            buildContent(tid, title, author, tags, alreadyClean = true)?.let(result::add)
        }
        return result
    }

    private suspend fun parseSearchPage(
        doc: Document,
        url: String,
        appliedTags: Set<ContentTag>,
    ): List<Content> {
        val container = doc.selectFirst("ul.post-list.thread-list")
            ?: throw ParseException("搜索/分类页缺少结果列表", url)
        val result = ArrayList<Content>()
        val seen = HashSet<String>()
        for (li in container.children().filter { it.tagName().equals("li", ignoreCase = true) }) {
            val anchor = li.selectFirst("a[href]") ?: continue
            val tid = tidFromUrl(anchor.attr("href")) ?: continue
            if (!seen.add(tid)) {
                continue
            }
            val rawHtml = anchor.html()
            val tags = LinkedHashSet<ContentTag>()
            tags += appliedTags
            tags += detectedTags(rawHtml)
            val author = cleanAuthor(li.selectFirst("font")?.text())
            buildContent(tid, anchor.text(), author, tags)?.let(result::add)
        }
        return result
    }

    private suspend fun fetchReplyChapters(
        rootTid: String,
        rootUid: String?,
        rootUsername: String?,
    ): List<ReplyEntry> {
        val url = buildAChildListUrl(rootTid)
        val raw = fetchRaw(url)
        val array = parseJsonArray(raw, url)
        val replies = ArrayList<ReplyEntry>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val tid = obj.optString("tid").trim()
            if (tid.isEmpty() || tid == rootTid) {
                continue
            }
            val tidNumber = tid.toLongOrNull() ?: continue
            val sameAuthor = if (rootUid != null) {
                obj.optString("uid").trim() == rootUid
            } else if (rootUsername != null) {
                obj.optString("username").trim() == rootUsername
            } else {
                false
            }
            if (!sameAuthor) {
                continue
            }
            val size = obj.optString("size").replace(",", "").trim().toIntOrNull() ?: 0
            if (size < MIN_CHAPTER_SIZE) {
                continue
            }
            val rawSubject = obj.optString("subject")
            if (isLikeSubject(rawSubject)) {
                continue
            }
            val title = cleanTitle(rawSubject)
            if (title.isEmpty() || isAnnouncementTitle(title)) {
                continue
            }
            replies += ReplyEntry(tid = tid, tidNumber = tidNumber, title = title)
        }
        return replies.distinctBy { it.tid }.sortedBy { it.tidNumber }
    }

    private fun parsePageData(raw: String, url: String): List<ThreadEntry> {
        val arrayText = extractPageDataArray(raw, url)
        return parseThreadEntries(parseJsonArray(arrayText, url))
    }

    private fun extractPageDataArray(raw: String, url: String): String {
        val marker = REGEX_PAGE_DATA_START.find(raw)
            ?: throw ParseException("首页缺少 _PageData 数据", url)
        var start = marker.range.last + 1
        while (start < raw.length && raw[start].isWhitespace()) {
            start++
        }
        if (start >= raw.length || raw[start] != '[') {
            throw ParseException("首页 _PageData 不是有效数组", url)
        }
        var depth = 0
        var inString = false
        var quote = '\u0000'
        var escaped = false
        for (i in start until raw.length) {
            val ch = raw[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == quote) {
                    inString = false
                    quote = '\u0000'
                }
                continue
            }
            when (ch) {
                '"', '\'' -> {
                    inString = true
                    quote = ch
                }
                '[' -> depth++
                ']' -> {
                    depth--
                    if (depth == 0) {
                        return raw.substring(start, i + 1)
                    }
                }
            }
        }
        throw ParseException("首页 _PageData 数组未闭合", url)
    }

    private fun parseThreadEntries(array: JSONArray): List<ThreadEntry> {
        val result = ArrayList<ThreadEntry>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val tid = obj.optString("tid").trim()
            if (tid.isEmpty() || tid.toLongOrNull() == null) {
                continue
            }
            val rootId = obj.optString("rootid").trim()
            val upTid = obj.optString("uptid").trim()
            val rawSubject = obj.optString("subject")
            val subject = cleanTitle(rawSubject)
            if (subject.isEmpty()) {
                continue
            }
            val size = obj.optString("size").replace(",", "").trim().toIntOrNull() ?: 0
            val isTopLevel = rootId == "0" && upTid == "0" &&
                size > 0 && !isLikeSubject(rawSubject)
            val explicitType = obj.optString("type").trim()
                .takeIf { it.isNotEmpty() && it != "未知" }
            val type = explicitType ?: extractType(rawSubject)
            val country = obj.optString("country").trim()
            val isOriginal = country == "原创" || detectOriginal(rawSubject)
            val author = parseAuthorFromText(rawSubject)
                ?: cleanAuthor(obj.optString("username"))
            result += ThreadEntry(
                tid = tid,
                isTopLevel = isTopLevel,
                subject = subject,
                author = author,
                type = type,
                isOriginal = isOriginal,
                isAnnouncement = isAnnouncementTitle(subject),
            )
        }
        return result
    }

    private fun parseJsonArray(raw: String, url: String): JSONArray {
        val text = raw.trim().removePrefix("\uFEFF")
        return try {
            JSONArray(text)
        } catch (e: JSONException) {
            throw ParseException("接口返回内容不是有效 JSON 数组", url, e)
        }
    }

    private fun parseThreadInfo(html: String): JSONObject? {
        val match = REGEX_THREAD_INFO.find(html) ?: return null
        return try {
            JSONObject(match.groupValues[1])
        } catch (_: JSONException) {
            null
        }
    }

    private fun parseJsonLd(doc: Document): JSONObject? {
        val raw = doc.selectFirst("script[type=application/ld+json]")?.data() ?: return null
        return try {
            JSONObject(raw)
        } catch (_: JSONException) {
            null
        }
    }

    private suspend fun fetchDocument(url: String): Document {
        val response = webClient.httpGet(url, getRequestHeaders())
        val doc = response.parseHtml()
        ensureNotChallenge(doc, url)
        return doc
    }

    private suspend fun fetchRaw(url: String): String {
        val response = webClient.httpGet(url, getRequestHeaders())
        return response.parseRaw()
    }

    private fun ensureNotChallenge(raw: String, url: String) {
        if (REGEX_CHALLENGE_HTML.containsMatchIn(raw)) {
            throw ParseException("访问被站点验证页面拦截（未绕过验证）", url)
        }
    }

    private fun ensureNotChallenge(doc: Document, url: String) {
        val title = doc.title()
        if (title.contains("Just a moment", ignoreCase = true) ||
            doc.selectFirst("form#challenge-form, #challenge-running, .cf-browser-verification") != null
        ) {
            throw ParseException("访问被站点验证页面拦截（未绕过验证）", url)
        }
    }

    private fun findContentElement(doc: Document): Element? =
        doc.selectFirst("#content-section")
            ?: doc.selectFirst("div.post-content #content-section")
            ?: doc.selectFirst("div.post-content")

    private fun isOriginalPost(doc: Document): Boolean =
        doc.select(".warning-info").any { it.text().contains("原创内容") } ||
            doc.selectFirst("meta[name=description]")?.attr("content")?.contains("已标注本帖为原创内容") == true

    private fun canonicalThreadPath(rawUrl: String): String {
        val tid = tidFromUrl(rawUrl)
        if (tid != null) {
            return threadPath(tid)
        }
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) {
            return trimmed
        }
        if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            val relative = trimmed.toRelativeUrl(domain)
            return if (relative.startsWith("/")) relative else "/$relative"
        }
        return if (trimmed.startsWith("/")) trimmed else "/$trimmed"
    }

    private fun threadPath(tid: String): String =
        "/bbs4/index.php?app=forum&act=threadview&tid=$tid"

    private fun tidFromUrl(rawUrl: String): String? =
        REGEX_TID.find(rawUrl)?.groupValues?.get(1)

    private fun buildContent(
        tid: String,
        rawTitle: String,
        author: String?,
        extraTags: Collection<ContentTag> = emptyList(),
        stripLeadingDot: Boolean = false,
        alreadyClean: Boolean = false,
    ): Content? {
        val title = if (alreadyClean) rawTitle else cleanTitle(rawTitle, stripLeadingDot)
        if (title.isEmpty() || isAnnouncementTitle(title)) {
            return null
        }
        val path = threadPath(tid)
        val tags = LinkedHashSet<ContentTag>()
        tags += extraTags
        return Content(
            id = generateUid(path),
            title = title,
            altTitles = emptySet(),
            url = path,
            publicUrl = path.toAbsoluteUrl(domain),
            rating = RATING_UNKNOWN,
            contentRating = ContentRating.ADULT,
            coverUrl = null,
            tags = tags,
            state = null,
            authors = author?.let(::setOf).orEmpty(),
            source = source,
        )
    }

    private fun ThreadEntry.toContent(domain: String, source: ContentSource): Content? {
        val tags = LinkedHashSet<ContentTag>()
        type?.let { tags += ContentTag(title = it, key = "$TYPE_PREFIX$it", source = source) }
        if (isOriginal) {
            tags += ContentTag(title = ORIGINAL_TITLE, key = COLUMN_ORIGINAL_KEY, source = source)
        }
        return buildContent(tid = tid, rawTitle = subject, author = author, extraTags = tags, alreadyClean = true)
    }

    private fun typeTag(type: String): ContentTag = ContentTag(
        title = type,
        key = "$TYPE_PREFIX$type",
        source = source,
    )

    private fun originalTag(): ContentTag = ContentTag(
        title = ORIGINAL_TITLE,
        key = COLUMN_ORIGINAL_KEY,
        source = source,
    )

    private fun detectedTags(rawHtml: String): Set<ContentTag> {
        val tags = LinkedHashSet<ContentTag>()
        extractType(rawHtml)?.let { tags += typeTag(it) }
        if (detectOriginal(rawHtml)) {
            tags += originalTag()
        }
        return tags
    }

    private fun extractType(rawHtml: String): String? {
        val fragment = Jsoup.parseBodyFragment(rawHtml)
        val span = fragment.selectFirst(".list-type-show") ?: return null
        return span.text().trim().trim('『', '』', '【', '】', '[', ']', '「', '」')
            .takeIf { it.isNotEmpty() && it != "未知" }
    }

    private fun detectOriginal(rawHtml: String): Boolean =
        rawHtml.contains("[原创]") || rawHtml.contains("［原创］") ||
            rawHtml.contains("【原创】") || rawHtml.contains("[原創]")

    private fun isAnnouncementTitle(title: String): Boolean =
        REGEX_ANNOUNCEMENT.containsMatchIn(title)

    private fun isLikeSubject(rawHtml: String): Boolean =
        REGEX_LIKE_SUBJECT.containsMatchIn(Jsoup.parseBodyFragment(rawHtml).text())

    private fun cleanTitle(raw: String, stripLeadingDot: Boolean = false): String {
        val fragment = Jsoup.parseBodyFragment(raw)
        fragment.select(".list-type-show").remove()
        var title = fragment.text().replace(REGEX_WHITESPACE, " ").trim()
        if (stripLeadingDot) {
            title = title.replace(REGEX_GOLD_PREFIX, "")
        }
        title = title.replace(REGEX_ORIGINAL_SUFFIX, "").trim()
        return title
    }

    private fun cleanAuthor(raw: String?): String? {
        if (raw.isNullOrBlank()) {
            return null
        }
        val text = Jsoup.parseBodyFragment(raw).text().replace(REGEX_WHITESPACE, " ").trim()
        val cleaned = text.replace(REGEX_AUTHOR_PREFIX, "").trim()
        return cleaned.takeIf { it.isNotEmpty() }
    }

    private fun parseAuthorFromText(raw: String): String? {
        val fragment = Jsoup.parseBodyFragment(raw)
        fragment.select(".list-type-show").remove()
        val text = fragment.text().replace(REGEX_WHITESPACE, " ")
        val match = REGEX_AUTHOR.find(text) ?: return null
        return cleanAuthor(match.groupValues[1])
    }

    private fun sanitizeContainer(container: Element) {
        container.select(
            "script,style,iframe,object,embed,form,input,button,select,textarea,svg,canvas,noscript," +
                "link,meta,base,video,audio,source,track," +
                ".view_ad_incontent,.ai-detection-feedback,.warning-info,.author-ext,.view_tools_box," +
                ".post-tools,.ad-container,.advertisement,.adsbygoogle,[hidden]",
        ).remove()
        for (el in container.select("[style]").toList()) {
            val style = el.attr("style").replace(REGEX_WHITESPACE, "").lowercase()
            if (style.contains("display:none") || style.contains("visibility:hidden")) {
                el.remove()
            }
        }
        for (el in container.select("[aria-hidden]").toList()) {
            if (el.attr("aria-hidden").trim().equals("true", ignoreCase = true)) {
                el.remove()
            }
        }
        for (el in listOf(container) + container.select("*")) {
            for (key in el.attributes().asList().map { it.key }) {
                if (key.startsWith("on", ignoreCase = true) ||
                    key.equals("srcset", ignoreCase = true) ||
                    key.equals("srcdoc", ignoreCase = true) ||
                    key.equals("formaction", ignoreCase = true) ||
                    key.equals("background", ignoreCase = true) ||
                    key.equals("poster", ignoreCase = true)
                ) {
                    el.removeAttr(key)
                } else {
                    val value = el.attr(key)
                    val cleaned = value.sanitizeControlChars()
                    if (cleaned != value) {
                        el.attr(key, cleaned)
                    }
                }
            }
        }
        for (el in listOf(container) + container.select("*")) {
            if (el.hasAttr("style")) {
                el.removeAttr("style")
            }
        }
        for (anchor in container.select("a[href]").toList()) {
            val cleaned = anchor.attr("href").filter { !it.isForbiddenControl() && it != ' ' }
            val isRelative = cleaned.isNotEmpty() &&
                !cleaned.startsWith("//") &&
                !REGEX_SCHEME.containsMatchIn(cleaned)
            val isHttp = cleaned.startsWith("http://", ignoreCase = true) ||
                cleaned.startsWith("https://", ignoreCase = true)
            if (isRelative || isHttp) {
                anchor.attr("href", cleaned)
            } else {
                anchor.removeAttr("href")
            }
        }
        for (p in container.select("p").toList()) {
            val text = p.text().replace(REGEX_WHITESPACE, " ").trim()
            if (text.length <= MAX_DISCLAIMER_LENGTH && REGEX_DISCLAIMER.containsMatchIn(text)) {
                p.remove()
            }
        }
    }

    private fun collectImages(container: Element): List<NovelChapterContent.NovelImage> {
        val images = ArrayList<NovelChapterContent.NovelImage>()
        for (img in container.select("img").toList()) {
            val rawSrc = img.attr("src").trim()
            val cleaned = rawSrc.filter { !it.isForbiddenControl() && it != ' ' }
            val resolved = when {
                cleaned.isEmpty() -> null
                cleaned.startsWith("//") -> "https:$cleaned"
                cleaned.startsWith("/") -> "https://$domain$cleaned"
                cleaned.startsWith("http://", ignoreCase = true) ||
                    cleaned.startsWith("https://", ignoreCase = true) -> cleaned
                else -> null
            }
            if (resolved == null || !isValidImageUrl(resolved)) {
                img.remove()
                continue
            }
            img.attr("src", resolved)
            img.attr("referrerpolicy", "no-referrer")
            img.removeAttr("srcset")
            images += NovelChapterContent.NovelImage(
                url = resolved,
                headers = mapOf("Referer" to "https://$domain/"),
            )
        }
        return images
    }

    private fun isValidImageUrl(url: String): Boolean {
        if (!url.startsWith("http://", ignoreCase = true) &&
            !url.startsWith("https://", ignoreCase = true)
        ) {
            return false
        }
        val parsed = url.toHttpUrlOrNull() ?: return false
        return parsed.host.isNotBlank()
    }

    private fun sanitizeTextNodes(node: Node) {
        for (child in node.childNodes().toList()) {
            if (child is TextNode) {
                val original = child.wholeText
                val cleaned = original.sanitizeControlChars()
                if (cleaned != original) {
                    child.text(cleaned)
                }
            } else {
                sanitizeTextNodes(child)
            }
        }
    }

    private fun buildChapterHtml(title: String?, contentHtml: String): String = buildString {
        append("<!DOCTYPE html><html><head><meta charset=\"utf-8\"/>")
        append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"/>")
        append("<title>").append(title.orEmpty().sanitizeControlChars().escapeHtml()).append("</title>")
        append("<style>")
        append(
            "body{font-family:\"Noto Serif SC\",\"PingFang SC\",sans-serif;padding:16px;margin:0;" +
                "line-height:1.9;font-size:1.05rem;}img{max-width:100%;height:auto;}" +
                "pre{white-space:pre-wrap;word-wrap:break-word;font-family:inherit;}" +
                "p{margin:0 0 1rem;}h1{font-size:1.3rem;margin-bottom:1rem;}",
        )
        append("</style></head><body>")
        val pageTitle = title?.sanitizeControlChars()?.trim().orEmpty()
        if (pageTitle.isNotEmpty()) {
            append("<h1>").append(pageTitle.escapeHtml()).append("</h1>")
        }
        append(contentHtml.sanitizeControlChars())
        append("</body></html>")
    }

    private fun String.toDataUrl(): String =
        "data:text/html;charset=utf-8;base64," +
            context.encodeBase64(toByteArray(StandardCharsets.UTF_8))

    private fun String.escapeHtml(): String = buildString(length) {
        for (ch in this@escapeHtml) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                else -> append(ch)
            }
        }
    }

    private fun String.sanitizeControlChars(): String {
        if (none { it.isForbiddenControl() }) {
            return this
        }
        return buildString(length) {
            for (ch in this@sanitizeControlChars) {
                when {
                    !ch.isForbiddenControl() -> append(ch)
                    ch == '\n' || ch == '\r' || ch == '\t' -> append(' ')
                }
            }
        }
    }

    private fun Char.isForbiddenControl(): Boolean =
        code < 0x20 || code == 0x7F || code in 0x80..0x9F

    private data class ThreadEntry(
        val tid: String,
        val isTopLevel: Boolean,
        val subject: String,
        val author: String?,
        val type: String?,
        val isOriginal: Boolean,
        val isAnnouncement: Boolean,
    )

    private data class ReplyEntry(
        val tid: String,
        val tidNumber: Long,
        val title: String,
    )

    companion object {
        private const val PAGE_SIZE = 65
        private const val SEARCH_PAGE_SIZE = 100
        private const val MAX_MAIN_PAGES = 20
        private const val MIN_CHAPTER_SIZE = 1000
        private const val MAX_DESCRIPTION_LENGTH = 300
        private const val MAX_DISCLAIMER_LENGTH = 300
        private const val TYPE_PREFIX = "type:"
        private const val COLUMN_ORIGINAL_KEY = "column:original"
        private const val ORIGINAL_TITLE = "原创"

        private val TYPES = listOf(
            "都市", "校园", "乡野", "古风", "异国", "玄幻",
            "红绿", "伦理", "独爱", "暴虐", "摄心", "其他",
        )
        private val REGEX_WHITESPACE = Regex("""\s+""")
        private val REGEX_PAGE_DATA_START = Regex("""(?:const|let|var)\s+_PageData\s*=\s*""")
        private val REGEX_THREAD_INFO = Regex(
            """(?:const|let|var)\s+threadInfo\s*=\s*(\{.*?})\s*;""",
            RegexOption.DOT_MATCHES_ALL,
        )
        private val REGEX_TID = Regex("""(?:[?&]|&amp;)tid=(\d+)""")
        private val REGEX_AUTHOR = Regex("""(?:作者|作)\s*[:：]\s*([^\s\[［(（【]+)""")
        private val REGEX_AUTHOR_PREFIX = Regex("""^(?:作者|作)\s*[:：]\s*""")
        private val REGEX_ORIGINAL_SUFFIX = Regex("""\s*[\[［【]原创[\]］】]\s*$""")
        private val REGEX_GOLD_PREFIX = Regex("""^\.\s+""")
        private val REGEX_ANNOUNCEMENT = Regex(
            """公告|版规|版务|征文|站务|招募版主|书屋有奖|活动通知""",
        )
        private val REGEX_LIKE_SUBJECT = Regex("""点[“"']?赞""")
        private val REGEX_HOT_META_SUFFIX = Regex(
            """\s+-\s+.*?\(\d+\s*bytes\).*$""",
            RegexOption.IGNORE_CASE,
        )
        private val REGEX_HOT_POSTER = Regex(
            """\s+-\s*([^()]+?)\s*\(\d+\s*bytes\)""",
            RegexOption.IGNORE_CASE,
        )
        private val REGEX_SCHEME = Regex("""^\w[\w+.-]*:""")
        private val REGEX_DISCLAIMER = Regex(
            """已标注本帖为原创内容|内容由网友自行发布分享|若发现本帖涉嫌未成年|转载授权请联系网友本人""",
        )
        private val REGEX_CHALLENGE_HTML = Regex(
            """Just a moment\.\.\.|cf-browser-verification|cf-chl-|id=["']challenge-form["']""",
            RegexOption.IGNORE_CASE,
        )
    }
}
