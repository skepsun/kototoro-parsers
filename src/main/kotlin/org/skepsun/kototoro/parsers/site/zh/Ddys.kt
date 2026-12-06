package org.skepsun.kototoro.parsers.site.zh

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.jsoup.Jsoup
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
    private val scoreSourceKey = ConfigKey.Text("ddys_score_source", "评分来源（douban、imdb、tmdb、site）", "douban")
    private val scoreMinKey = ConfigKey.Text("ddys_score_min", "最低评分（0–10，留空不限）")
    private val scoreMaxKey = ConfigKey.Text("ddys_score_max", "最高评分（0–10，留空不限）")
    private val anyTagsKey = ConfigKey.Toggle("ddys_any_tags", "标签任意满足")
    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
        keys.addAll(listOf(scoreSourceKey, scoreMinKey, scoreMaxKey, anyTagsKey))
    }
    override val authUrl: String get() = "https://$domain/"
    override suspend fun isAuthorized(): Boolean = !isGate(webClient.httpGet(authUrl).parseHtml())
    override suspend fun getUsername(): String = if (isAuthorized()) "游客" else throw AuthRequiredException(source)
    override val availableSortOrders = setOf(
        SortOrder.UPDATED, SortOrder.ADDED, SortOrder.NEWEST, SortOrder.RATING,
        SortOrder.POPULARITY_WEEK, SortOrder.POPULARITY,
    )
    override val filterCapabilities = ContentListFilterCapabilities(
        isSearchSupported = true, isMultipleTagsSupported = true,
        isYearSupported = true, isYearRangeSupported = true,
    )

    private fun isGate(doc: Document) = doc.selectFirst("form input[name=ddys_protect_password]") != null
    private suspend fun fetch(url: String): Document {
        val doc = webClient.httpGet(url).parseHtml()
        if (isGate(doc)) {
            context.showToast("请在内置浏览器完成低调影视的访问验证", isLong = true)
            context.requestBrowserAction(this, url)
        }
        return doc
    }

    override suspend fun getFilterOptions(): ContentListFilterOptions = parseFilters(fetch("https://$domain/discover/"))

    internal fun parseFilters(doc: Document): ContentListFilterOptions {
        val groups = listOf(
            "分类" to "categories[]", "地区" to "regions[]", "题材和人物" to "tags[]",
        ).map { (title, name) ->
            val tags = doc.select("#ddys-discover-form input[type=checkbox]").filter { it.attr("name") == name }
                .mapNotNull { input ->
                    val value = input.attr("value")
                    val label = input.parent()?.selectFirst("span")?.text().orEmpty()
                    if (value.isBlank() || label.isBlank()) null else ContentTag(label, "$name:$value", source)
                }.toSet()
            ContentTagGroup(title, tags)
        }
        return ContentListFilterOptions(
            availableTags = groups.flatMap { it.tags }.toSet(), tagGroups = groups,
            availableContentTypes = setOf(ContentType.VIDEO),
        )
    }

    internal fun discoverUrl(page: Int, order: SortOrder, filter: ContentListFilter): String {
        val sort = when (order) {
            SortOrder.UPDATED -> "modified"
            SortOrder.ADDED -> "published"
            SortOrder.NEWEST -> "year"
            SortOrder.RATING -> "score"
            SortOrder.POPULARITY_WEEK -> "heat_desc"
            SortOrder.POPULARITY -> "heat_all_desc"
            else -> throw IllegalArgumentException("低调影视：不支持的排序 $order")
        }
        val scoreSource = config[scoreSourceKey].trim().lowercase()
        require(scoreSource in setOf("douban", "imdb", "tmdb", "site")) { "低调影视：评分来源无效" }
        fun score(key: ConfigKey.Text): String? {
            val value = config[key].trim()
            if (value.isEmpty()) return null
            val number = value.toDoubleOrNull()
            require(number != null && number in 0.0..10.0) { "低调影视：评分须在 0 到 10 之间" }
            return value
        }
        val min = score(scoreMinKey)
        val max = score(scoreMaxKey)
        require(min == null || max == null || min.toDouble() <= max.toDouble()) { "低调影视：最低评分不能高于最高评分" }
        val url = "https://$domain/discover/".toHttpUrl().newBuilder()
            .addQueryParameter("pg", page.toString()).addQueryParameter("source", scoreSource)
            .addQueryParameter("tag_mode", if (config[anyTagsKey]) "any" else "all").addQueryParameter("sort", sort)
        if (min != null) url.addQueryParameter("min", min)
        if (max != null) url.addQueryParameter("max", max)
        filter.tags.forEach { tag ->
            val name = tag.key.substringBefore(':')
            val value = tag.key.substringAfter(':', "")
            if (name in setOf("categories[]", "regions[]", "tags[]") && value.isNotBlank()) {
                url.addQueryParameter(name, value)
            }
        }
        val yearFrom = if (filter.year != YEAR_UNKNOWN) filter.year else filter.yearFrom
        val yearTo = if (filter.year != YEAR_UNKNOWN) filter.year else filter.yearTo
        if (yearFrom != YEAR_UNKNOWN) url.addQueryParameter("year_min", yearFrom.toString())
        if (yearTo != YEAR_UNKNOWN) url.addQueryParameter("year_max", yearTo.toString())
        return url.build().toString()
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        val query = filter.query?.takeIf { it.isNotBlank() }
        if (query != null) {
            val path = if (page > 1) "page/$page/" else ""
            return parseCards(fetch("https://$domain/$path?s=${query.urlEncoded()}"))
        }
        val archive = filter.tags.singleOrNull()?.key?.takeIf {
            it.startsWith("/tag/") || it.startsWith("/category/")
        }
        if (archive != null) {
            return parseCards(fetch(archiveUrl(archive, page)))
        }
        return parseCards(fetch(discoverUrl(page, order, filter)))
    }

    internal fun archiveUrl(path: String, page: Int): String =
        "https://$domain${path.trimEnd('/')}/" + if (page > 1) "page/$page/" else ""

    internal fun parseCards(doc: Document): List<Content> = doc.select("main article.post-box, main article.post, main article.ddys-discover-card").mapNotNull { card ->
        val link = card.selectFirst(".post-box-title a[href], h2.post-title a[href], h2 a[href]") ?: return@mapNotNull null
        val url = link.attrAsRelativeUrl("href")
        val style = card.selectFirst(".post-box-image")?.attr("style").orEmpty()
        val cover = card.selectFirst(".ddys-discover-poster img[src]")?.attrAsAbsoluteUrlOrNull("src")
            ?: Regex("url\\(['\" ]?([^)'\"]+)").find(style)?.groupValues?.get(1)
        Content(id = generateUid(url), title = link.text(), altTitles = emptySet(), url = url,
            publicUrl = url.toAbsoluteUrl(domain), rating = RATING_UNKNOWN, contentRating = null,
            coverUrl = cover, tags = emptySet(), state = null, authors = emptySet(), source = source)
    }

    override suspend fun getDetails(manga: Content): Content {
        val doc = fetch(manga.url.toAbsoluteUrl(domain))
        return parseDetails(doc, manga)
    }

    internal fun parseDetails(doc: Document, manga: Content): Content {
        val subject = doc.selectFirst(".doulist-item .doulist-subject")
        val fields = subject?.selectFirst(".abstract")?.html()?.split(Regex("(?i)<br\\s*/?>"))
            ?.map { Jsoup.parse(it).text().trim() }.orEmpty()
        fun field(name: String): String? = fields.firstOrNull { it.startsWith("$name:") || it.startsWith("$name：") }
            ?.drop(name.length + 1)?.trim()?.takeIf { it.isNotBlank() }
        val aliases = field("又名")?.split('/')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet().orEmpty()
        val directors = field("导演")?.split('/')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet().orEmpty()
        val tags = doc.select(".meta_categories a[href], .meta_tags a[href]").mapNotNull { link ->
            val title = link.text().trim()
            val key = link.attrAsRelativeUrl("href")
            if (title.isBlank() || key.isBlank()) null else ContentTag(title, key, source)
        }.toSet()
        val cover = subject?.selectFirst(".post img[src]")?.attrAsAbsoluteUrlOrNull("src")
        val rating = subject?.selectFirst(".rating:not(.wpd-imdb-rating) .rating_nums")?.text()?.toFloatOrNull()
            ?.takeIf { it in 0f..10f }?.div(10f)
        return manga.copy(title = doc.selectFirst("h1.post-title")?.text() ?: manga.title,
            altTitles = aliases.ifEmpty { manga.altTitles }, authors = directors.ifEmpty { manga.authors },
            tags = tags.ifEmpty { manga.tags }, coverUrl = cover ?: manga.coverUrl,
            largeCoverUrl = cover ?: manga.largeCoverUrl, rating = rating ?: manga.rating,
            description = field("简介") ?: doc.selectFirst("meta[name=description]")?.attr("content") ?: manga.description,
            chapters = parseChapters(doc, manga.url))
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
        return chapters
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
