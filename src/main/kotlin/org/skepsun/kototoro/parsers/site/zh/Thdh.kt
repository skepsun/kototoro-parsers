package org.skepsun.kototoro.parsers.site.zh

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.HttpStatusException
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentSourceParser
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.core.SinglePageContentParser
import org.skepsun.kototoro.parsers.exception.AuthRequiredException
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.*
import org.skepsun.kototoro.parsers.util.attrOrNull
import org.skepsun.kototoro.parsers.util.generateUid
import org.skepsun.kototoro.parsers.util.json.getStringOrNull
import org.skepsun.kototoro.parsers.util.json.toJSONObjectOrNull
import org.skepsun.kototoro.parsers.util.parseHtml
import org.skepsun.kototoro.parsers.util.toAbsoluteUrl

@ContentSourceParser("THDH", "THDH", "zh", type = ContentType.HENTAI_VIDEO)
internal class Thdh(context: ContentLoaderContext) : SinglePageContentParser(context, ContentParserSource.THDH) {

    override val configKeyDomain = ConfigKey.Domain("thdh.cc", "thdh.net")
    override val availableSortOrders = setOf(SortOrder.RELEVANCE)
    override val filterCapabilities = ContentListFilterCapabilities()

    override suspend fun getFilterOptions() = ContentListFilterOptions()

    override suspend fun getList(order: SortOrder, filter: ContentListFilter): List<Content> {
        val doc = fetchDocument("https://$domain/index.php/index/home/home.html")
        val origin = doc.location().toHttpUrl()
        return doc.select("a.module-item[href]").mapNotNull { link ->
            val url = origin.resolve(link.attr("href"))?.takeIf { it.host == origin.host } ?: return@mapNotNull null
            val match = PLAY_PATH.matchEntire(url.encodedPath) ?: return@mapNotNull null
            val image = link.selectFirst("img")
            val title = link.attrOrNull("title") ?: image?.attrOrNull("alt")
                ?: link.selectFirst(".module-poster-item-title")?.text()?.takeIf(String::isNotBlank)
                ?: link.text().takeIf(String::isNotBlank) ?: return@mapNotNull null
            Content(
                id = generateUid(match.groupValues[1]),
                title = title,
                altTitles = emptySet(),
                url = url.encodedPath + url.encodedQuery?.let { "?$it" }.orEmpty(),
                publicUrl = url.toString(),
                rating = RATING_UNKNOWN,
                contentRating = sourceContentRating,
                coverUrl = image?.imageUrl(origin),
                tags = emptySet(),
                state = null,
                authors = emptySet(),
                source = source,
            )
        }.distinctBy { it.id }
    }

    override suspend fun getDetails(manga: Content): Content {
        val url = manga.url.toAbsoluteUrl(domain)
        val path = url.toHttpUrl().encodedPath
        PLAY_PATH.matchEntire(path)?.let { match ->
            return manga.copy(chapters = listOf(createChapter(match, manga.url)))
        }

        val id = DETAIL_PATH.matchEntire(path)?.groupValues?.get(1)
            ?: throw ParseException(shortMessage = "THDH：详情页地址缺少视频 ID", url = url)
        val doc = fetchDocument(url)
        val origin = doc.location().toHttpUrl()
        val heading = doc.selectFirst(".module-info-heading h1")
            ?: throw ParseException(shortMessage = "THDH：详情页缺少主标题", url = url)
        val cover = POSTER_SELECTORS.firstNotNullOfOrNull { selector ->
            doc.select(selector).firstNotNullOfOrNull { it.imageUrl(origin) }
        }
        val playLinks = doc.select(".module-play-list a[href]") + doc.select(".module-info-play a[href]")
        val chapters = playLinks.mapNotNull { link ->
            val playUrl = origin.resolve(link.attr("href"))?.takeIf { it.host == origin.host }
                ?: return@mapNotNull null
            val match = PLAY_PATH.matchEntire(playUrl.encodedPath) ?: return@mapNotNull null
            if (match.groupValues[1] != id) return@mapNotNull null
            createChapter(match, playUrl.encodedPath, link.text().takeIf(String::isNotBlank))
        }.distinctBy { it.id }
        return manga.copy(
            title = heading.text().ifBlank { manga.title },
            description = doc.selectFirst(".module-info-introduction-content")?.text()?.takeIf(String::isNotBlank)
                ?: manga.description,
            coverUrl = cover ?: manga.coverUrl,
            largeCoverUrl = cover ?: manga.largeCoverUrl,
            chapters = chapters,
        )
    }

    private fun createChapter(match: MatchResult, url: String, title: String? = null): ContentChapter {
        val (videoId, line, episode) = match.destructured
        return ContentChapter(
            id = generateUid("$videoId/$line/$episode"),
            title = title,
            number = episode.toFloat(),
            volume = 0,
            url = url,
            scanlator = null,
            uploadDate = 0L,
            branch = "线路 $line",
            source = source,
        )
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val pageUrl = chapter.url.toAbsoluteUrl(domain)
        val doc = fetchDocument(pageUrl)
        val origin = doc.location().toHttpUrl()
        val videoUrl = doc.select("video[src], video source[src]").firstNotNullOfOrNull {
            origin.mediaUrl(it.attrOrNull("src"))
        } ?: doc.select("script").firstNotNullOfOrNull { script ->
            val config = PLAYER_JSON.find(script.data())?.groupValues?.get(1)?.toJSONObjectOrNull()
            origin.mediaUrl(config?.getStringOrNull("url"))
        } ?: throw ParseException(shortMessage = "THDH：播放页缺少 HLS 或 MP4 地址", url = pageUrl)
        return listOf(ContentPage(id = chapter.id, url = videoUrl, preview = pageUrl, source = source))
    }

    private suspend fun fetchDocument(url: String): Document {
        val doc = try {
            webClient.httpGet(url).parseHtml()
        } catch (e: HttpStatusException) {
            if (e.statusCode == 403) throw AuthRequiredException(source, e)
            throw e
        }
        if (doc.selectFirst(".mx-mac_msg_jump") != null || doc.body().text().contains("您没有权限访问")) {
            throw AuthRequiredException(source)
        }
        return doc
    }

    private fun Element.imageUrl(origin: HttpUrl): String? = IMAGE_ATTRIBUTES.firstNotNullOfOrNull { attribute ->
        attrOrNull(attribute)?.let(origin::resolve)?.toString()
    }

    private fun HttpUrl.mediaUrl(value: String?): String? {
        val url = value?.toHttpUrlOrNull()
            ?: value?.takeIf { it.startsWith("/") }?.let(::resolve)
            ?: return null
        val path = url.encodedPath
        return url.toString().takeIf {
            path.endsWith(".m3u8", ignoreCase = true) || path.endsWith(".mp4", ignoreCase = true)
        }
    }

    private companion object {
        val DETAIL_PATH = Regex("""(?:/index\.php)?/vod/detail/id/(\d+)(?:\.html|/?)""")
        val PLAY_PATH = Regex("""(?:/index\.php)?/vod/(?:play|free)/id/(\d+)/sid/(\d+)/nid/(\d+)(?:\.html|/?)""")
        val PLAYER_JSON = Regex("""\bplayer_aaaa\s*=\s*(\{[\s\S]*?\})\s*(?:;|$)""")
        val IMAGE_ATTRIBUTES = listOf("data-original", "data-src", "data-echo", "src")
        val POSTER_SELECTORS = listOf(
            ".module-info-poster img",
            ".module-poster-bg img",
            ".module-info .module-item-pic img",
            ".module-poster .module-item-pic img",
        )
    }
}
