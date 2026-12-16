package org.skepsun.kototoro.parsers.site.en

import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentSourceParser
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.core.PagedContentParser
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentListFilterCapabilities
import org.skepsun.kototoro.parsers.model.ContentListFilterOptions
import org.skepsun.kototoro.parsers.model.ContentPage
import org.skepsun.kototoro.parsers.model.ContentParserSource
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.util.generateUid
import org.skepsun.kototoro.parsers.util.parseHtml
import org.skepsun.kototoro.parsers.util.toAbsoluteUrl
import org.skepsun.kototoro.parsers.util.toAbsoluteUrlOrNull
import org.skepsun.kototoro.parsers.util.urlEncoded
import java.util.EnumSet
import okhttp3.Headers

@ContentSourceParser("ANIWORLD", "AniWorld", "en", type = ContentType.VIDEO)
internal class AniWorld(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.ANIWORLD, pageSize = 30) {

    override val configKeyDomain = ConfigKey.Domain("aniworld.to")

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.UPDATED, SortOrder.POPULARITY, SortOrder.ALPHABETICAL,
    )

    override val filterCapabilities: ContentListFilterCapabilities
        get() = ContentListFilterCapabilities(
            isSearchSupported = true, isMultipleTagsSupported = true,
        )

    override suspend fun getFilterOptions(): ContentListFilterOptions {
        try {
            val doc = webClient.httpGet("https://$domain/", getRequestHeaders()).parseHtml()
            val genres = doc.select("a[href*=/genre/]").mapNotNull { a ->
                val text = a.text().trim()
                val key = a.attr("href").substringAfter("/genre/").trimEnd('/')
                if (text.isNotBlank() && key.isNotBlank()) ContentTag(text, key, source) else null
            }.toSet()
            return ContentListFilterOptions(
                availableContentTypes = EnumSet.of(ContentType.VIDEO),
                availableTags = genres,
            )
        } catch (e: Exception) {
            return ContentListFilterOptions(
                availableContentTypes = EnumSet.of(ContentType.VIDEO),
            )
        }
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        val query = filter.query
        val serverPaged = query.isNullOrBlank() && !filter.tags.firstOrNull()?.key.isNullOrBlank()
        val url = buildListUrl(page, order, filter)
        val response = webClient.httpGet(url, getRequestHeaders())
        val doc = response.parseHtml()
        if (!query.isNullOrBlank()) {
            // 搜索结果页同时包含「Animes」「Episoden」等区块，只取动画区块，避免把剧集标题混进作品列表。
            val shows = doc.selectFirst("section[aria-labelledby=search-block-shows]") ?: return emptyList()
            return parseList(shows)
        }
        val all = parseList(doc)
        return if (serverPaged) all else all.drop((page - 1).coerceAtLeast(0) * pageSize).take(pageSize)
    }

    override suspend fun getDetails(manga: Content): Content {
        val doc = webClient.httpGet(manga.publicUrl, getRequestHeaders()).parseHtml()
        val title = doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?: manga.title
        val cover = doc.selectFirst("meta[property=og:image]")?.attr("content")?.toAbsoluteUrlOrNull(domain)
        val description = doc.selectFirst("meta[property=og:description]")?.attr("content")

        val episodeUrls = LinkedHashSet<String>()
        val episodeLinks = doc.select("a[href*=/episode-]").filter { el ->
            val href = el.attr("href")
            href.contains("/staffel-") && href.contains("/episode-")
        }.filter { episodeUrls.add(it.attr("abs:href").takeIf { u -> u.isNotBlank() } ?: it.attr("href").toAbsoluteUrl(domain)) }
        val chapters = if (episodeLinks.isNotEmpty()) {
            episodeLinks.mapIndexed { index, el ->
                val epUrl = el.attr("abs:href").takeIf { it.isNotBlank() }
                    ?: el.attr("href").toAbsoluteUrl(domain)
                val epText = el.text().trim()
                val epNum = epText.filter { it.isDigit() }.ifEmpty { (index + 1).toString() }
                ContentChapter(
                    id = generateUid(epUrl),
                    url = epUrl.removePrefix("https://$domain"),
                    title = epText.ifBlank { "Episode $epNum" },
                    number = index + 1f,
                    uploadDate = 0L, volume = 0, branch = null, scanlator = null, source = source,
                )
            }.toList()
        } else {
            listOf(ContentChapter(
                id = generateUid(manga.url), url = manga.url, title = "Watch",
                number = 1f, uploadDate = 0L, volume = 0,
                branch = null, scanlator = null, source = source,
            ))
        }

        return manga.copy(
            title = title, description = description ?: manga.description,
            coverUrl = cover ?: manga.coverUrl, largeCoverUrl = cover,
            contentRating = ContentRating.SAFE,
            chapters = chapters.ifEmpty {
                listOf(ContentChapter(
                    id = generateUid(manga.url), url = manga.url, title = "Watch",
                    number = 1f, uploadDate = 0L, volume = 0,
                    branch = null, scanlator = null, source = source,
                ))
            },
        )
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val chapterUrl = chapter.url.toAbsoluteUrl(domain)
        val doc = webClient.httpGet(chapterUrl, getRequestHeaders()).parseHtml()

        val pages = mutableListOf<ContentPage>()

        // 2026-12 起服务器入口从 data-link-target 改为 data-play-url，并附带 provider/语言标签。
        val serverLinks = doc.select("[data-play-url], [data-link-target]")
        serverLinks.forEachIndexed { index, li ->
            val redirectPath = li.attr("data-play-url").ifBlank { li.attr("data-link-target") }
            val langKey = li.attr("data-lang-key")
            val langName = li.attr("data-language-label").ifBlank {
                when (langKey) {
                    "1" -> "GerSub"
                    "2" -> "EngSub"
                    "3" -> "Dub"
                    else -> "Source"
                }
            }.let { label ->
                val provider = li.attr("data-provider-name").trim()
                if (provider.isBlank()) label else "$provider · $label"
            }
            if (redirectPath.isNotBlank()) {
                val redirectUrl = redirectPath.toAbsoluteUrl(domain)
                try {
                    val redirectResponse = webClient.httpGet(redirectUrl, getRequestHeaders())
                    val redirectDoc = redirectResponse.parseHtml()
                    val sources = extractVideoSources(redirectDoc)
                    if (sources.isNotEmpty()) {
                        sources.forEach { src ->
                            pages.add(ContentPage(
                                id = generateUid("${chapter.id}|$index|${src.hashCode()}"),
                                url = src,
                                preview = langName,
                                source = source,
                            ))
                        }
                    } else {
                        pages.add(ContentPage(
                            id = generateUid("${chapter.id}|$index"),
                            url = redirectResponse.request.url.toString(),
                            preview = langName,
                            source = source,
                        ))
                    }
                } catch (_: Exception) {
                    pages.add(ContentPage(
                        id = generateUid("${chapter.id}|$index"),
                        url = redirectUrl,
                        preview = langName,
                        source = source,
                    ))
                }
            }
        }

        if (pages.isNotEmpty()) return pages

        val iframeSrc = doc.selectFirst("iframe[src]")?.attr("src")
        if (!iframeSrc.isNullOrBlank()) {
            return listOf(ContentPage(
                id = generateUid(chapter.id), url = iframeSrc.toAbsoluteUrl(domain),
                preview = null, source = source,
            ))
        }

        context.requestBrowserAction(this, chapterUrl)
        return emptyList()
    }

    private fun extractVideoSources(doc: Document): List<String> {
        val sources = LinkedHashSet<String>()

        doc.select("iframe[src]").forEach { src ->
            src.attr("src").takeIf { it.isNotBlank() }?.let { sources.add(it.toAbsoluteUrl(domain)) }
        }
        doc.select("source[src]").forEach { src ->
            src.attr("src").takeIf { it.isNotBlank() }?.let { sources.add(it.toAbsoluteUrl(domain)) }
        }
        doc.select("video source[src]").forEach { src ->
            src.attr("src").takeIf { it.isNotBlank() }?.let { sources.add(it.toAbsoluteUrl(domain)) }
        }
        doc.select("video[src]").forEach { v ->
            v.attr("src").takeIf { it.isNotBlank() }?.let { sources.add(it.toAbsoluteUrl(domain)) }
        }

        val html = doc.outerHtml()
        Regex("""https?://[^"'\\\s<>]+?\.(?:m3u8|mp4)(?:\?[^"'\\\s<>]*)?""", RegexOption.IGNORE_CASE)
            .findAll(html).forEach { m ->
            sources.add(m.value)
        }

        return sources.toList()
    }

    override fun getRequestHeaders() = Headers.Builder()
        .add("Referer", "https://$domain/")
        .add("User-Agent", context.getDefaultUserAgent()).build()

    private fun buildListUrl(page: Int, order: SortOrder, filter: ContentListFilter): String {
        return if (!filter.query.isNullOrBlank()) {
            val q = filter.query.urlEncoded()
            "https://$domain/suche?term=$q"
        } else {
            val tag = filter.tags.firstOrNull()?.key ?: ""
            if (tag.isNotEmpty()) {
                "https://$domain/genre/$tag?page=$page"
            } else {
                val path = when (order) {
                    SortOrder.POPULARITY -> "beliebte-animes"
                    SortOrder.ALPHABETICAL -> "animes"
                    else -> "neue-episoden"
                }
                "https://$domain/$path"
            }
        }
    }

    private fun parseList(root: Element): List<Content> {
        val items = ArrayList<Content>()
        val seen = LinkedHashSet<String>()
        for (link in root.select("a[href^=/anime/]")) {
            val href = link.attr("href").takeIf { it.isNotBlank() } ?: continue
            val slug = href.removePrefix("/anime/").substringBefore('/').substringBefore('?').substringBefore('#')
            if (slug.isBlank() || slug == "stream") continue
            val absoluteUrl = "https://$domain/anime/$slug"
            if (!seen.add(absoluteUrl)) continue
            val title = link.selectFirst("img[alt]")?.attr("alt")?.trim()
                ?: link.selectFirst("h3, h2, .title, .name")?.text()?.trim()
                ?: link.text().trim().ifEmpty { continue }
            val thumb = link.selectFirst("img[src], img[data-src]")?.let {
                (it.attr("data-src").ifBlank { it.attr("src") }).toAbsoluteUrlOrNull(domain)
            }
            items.add(Content(
                id = generateUid(absoluteUrl),
                url = absoluteUrl.removePrefix("https://$domain"),
                publicUrl = absoluteUrl, title = title, altTitles = emptySet(),
                coverUrl = thumb, largeCoverUrl = thumb,
                authors = emptySet(), tags = emptySet(), state = null, description = null,
                contentRating = ContentRating.ADULT, source = source, rating = RATING_UNKNOWN,
            ))
        }
        return items
    }
}
