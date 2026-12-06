package org.skepsun.kototoro.parsers.site.zh

import org.json.JSONObject
import org.jsoup.nodes.Document
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentParserAuthProvider
import org.skepsun.kototoro.parsers.ContentSourceParser
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.core.PagedContentParser
import org.skepsun.kototoro.parsers.exception.AuthRequiredException
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.*
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.*

@ContentSourceParser("DDYS", "低调影视", "zh", type = ContentType.VIDEO)
internal class Ddys(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.DDYS, 24), ContentParserAuthProvider {

    override val configKeyDomain = ConfigKey.Domain("ddys.app")
    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)
    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }
    override val authUrl: String get() = "https://$domain/"
    override suspend fun isAuthorized(): Boolean = !isGate(webClient.httpGet(authUrl).parseHtml())
    override suspend fun getUsername(): String = if (isAuthorized()) "游客" else throw AuthRequiredException(source)
    override val availableSortOrders = setOf(SortOrder.UPDATED)
    override val filterCapabilities = ContentListFilterCapabilities(isSearchSupported = true)

    private fun isGate(doc: Document) = doc.selectFirst("form input[name=ddys_protect_password]") != null
    private suspend fun fetch(url: String): Document {
        val doc = webClient.httpGet(url).parseHtml()
        if (isGate(doc)) {
            context.showToast("请在内置浏览器完成低调影视的访问验证", isLong = true)
            context.requestBrowserAction(this, url)
        }
        return doc
    }

    override suspend fun getFilterOptions(): ContentListFilterOptions {
        val doc = fetch(authUrl)
        val tags = doc.select("nav a[href*=/category/], nav a[href*=/tag/]").mapNotNull {
            val name = it.text().trim()
            val path = it.attrAsRelativeUrl("href")
            if (name.isEmpty() || !path.startsWith('/')) null else ContentTag(name, path, source)
        }.toSet()
        return ContentListFilterOptions(availableTags = tags, availableContentTypes = setOf(ContentType.VIDEO))
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        val path = if (!filter.query.isNullOrBlank()) "/" else filter.tags.firstOrNull()?.key ?: "/"
        val prefix = "https://$domain${path.trimEnd('/')}/"
        val url = prefix + (if (page > 1) "page/$page/" else "") +
            (filter.query?.takeIf { it.isNotBlank() }?.let { "?s=${it.urlEncoded()}" } ?: "")
        return parseCards(fetch(url))
    }

    internal fun parseCards(doc: Document): List<Content> = doc.select("main article.post-box, main article.post").mapNotNull { card ->
        val link = card.selectFirst(".post-box-title a[href], h2.post-title a[href]") ?: return@mapNotNull null
        val url = link.attrAsRelativeUrl("href")
        val style = card.selectFirst(".post-box-image")?.attr("style").orEmpty()
        val cover = Regex("url\\(['\" ]?([^)'\"]+)").find(style)?.groupValues?.get(1)
        Content(id = generateUid(url), title = link.text(), altTitles = emptySet(), url = url,
            publicUrl = url.toAbsoluteUrl(domain), rating = RATING_UNKNOWN, contentRating = null,
            coverUrl = cover, tags = emptySet(), state = null, authors = emptySet(), source = source)
    }

    override suspend fun getDetails(manga: Content): Content {
        val doc = fetch(manga.url.toAbsoluteUrl(domain))
        val chapters = parseChapters(doc, manga.url)
        return manga.copy(title = doc.selectFirst("h1.post-title")?.text() ?: manga.title,
            description = doc.selectFirst("meta[name=description]")?.attr("content"), chapters = chapters)
    }

    internal fun parseChapters(doc: Document, url: String): List<ContentChapter> {
        val script = doc.selectFirst("script.ddys-playlist-data")
            ?: throw ParseException("低调影视：播放列表缺失", url)
        val seasons = JSONObject(script.data()).optJSONArray("seasons")
            ?: throw ParseException("低调影视：播放季数据缺失", url)
        val chapters = mutableListOf<ContentChapter>()
        for (i in 0 until seasons.length()) {
            val season = seasons.getJSONObject(i)
            val tracks = season.optJSONArray("tracks") ?: continue
            for (j in 0 until tracks.length()) {
                val track = tracks.getJSONObject(j)
                val chapterUrl = "$url#ddys-$i-$j"
                chapters.add(ContentChapter(id = generateUid(chapterUrl), title = track.optString("title").ifBlank { null },
                    number = track.optDouble("episode", (j + 1).toDouble()).toFloat(),
                    volume = season.optInt("season", i + 1), url = chapterUrl, scanlator = null,
                    uploadDate = 0L, branch = null, source = source))
            }
        }
        return chapters.reversed()
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val url = chapter.url.substringBefore('#')
        val match = Regex("#ddys-(\\d+)-(\\d+)$").find(chapter.url)
            ?: throw ParseException("低调影视：无效的分集地址", chapter.url)
        val doc = fetch(url.toAbsoluteUrl(domain))
        val data = doc.selectFirst("script.ddys-playlist-data")?.data()
            ?: throw ParseException("低调影视：播放列表缺失", url)
        val track = JSONObject(data).getJSONArray("seasons").getJSONObject(match.groupValues[1].toInt())
            .getJSONArray("tracks").getJSONObject(match.groupValues[2].toInt())
        val video = track.optJSONObject("nodeSources")?.optString("v2").orEmpty().ifBlank { track.optString("src") }
        if (video.isBlank()) throw ParseException("低调影视：公开播放地址缺失", url)
        return listOf(ContentPage(id = generateUid(chapter.url), url = video, preview = null, source = source,
            headers = mapOf("Referer" to "https://$domain/")))
    }
}
