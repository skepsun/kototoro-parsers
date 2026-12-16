package org.skepsun.kototoro.parsers.site.all

import okhttp3.Headers
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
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
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentTagGroup
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid
import org.skepsun.kototoro.parsers.util.parseHtml
import org.skepsun.kototoro.parsers.util.src
import org.skepsun.kototoro.parsers.util.toAbsoluteUrl
import org.skepsun.kototoro.parsers.util.toAbsoluteUrlOrNull
import org.skepsun.kototoro.parsers.util.json.toJSONObjectOrNull
import org.skepsun.kototoro.parsers.util.json.unescapeJson
import org.skepsun.kototoro.parsers.util.urlEncoded
import java.util.EnumSet

@ContentSourceParser("HENTAIFOX", "HentaiFox", "", type = ContentType.HENTAI_MANGA)
internal class HentaiFox(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.HENTAIFOX, 20) {

    override val configKeyDomain = ConfigKey.Domain("hentaifox.com")

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.NEWEST,
    )

    override val defaultSortOrder: SortOrder = SortOrder.NEWEST

    override val filterCapabilities: ContentListFilterCapabilities
        get() = ContentListFilterCapabilities(
            isSearchSupported = true,
            isMultipleTagsSupported = false,
            isTagsExclusionSupported = false,
            isSearchWithFiltersSupported = false,
            isYearSupported = false,
            isYearRangeSupported = false,
            isAuthorSearchSupported = false,
            isOriginalLocaleSupported = false,
        )

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override fun getRequestHeaders(): Headers = super.getRequestHeaders().newBuilder()
        .add("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8")
        .add("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
        .build()

    override suspend fun getFilterOptions(): ContentListFilterOptions {
        // Static curated lists keep getFilterOptions deterministic and offline-safe; the site taxonomy lives
        // at /categories/, /languages/ and /tags/ (with 50 tags per page).
        val tags = TAGS.mapTo(LinkedHashSet()) { (slug, title) -> ContentTag(title, slug, source) }
        val categories = CATEGORIES.mapTo(LinkedHashSet()) { (slug, title) ->
            ContentTag(title, "category:$slug", source)
        }
        val languages = LANGUAGES.mapTo(LinkedHashSet()) { (slug, title) ->
            ContentTag(title, "language:$slug", source)
        }
        val allTags = LinkedHashSet<ContentTag>(tags.size + categories.size + languages.size).apply {
            addAll(tags)
            addAll(categories)
            addAll(languages)
        }
        return ContentListFilterOptions(
            availableTags = allTags,
            tagGroups = listOf(
                ContentTagGroup("Tags", tags),
                ContentTagGroup("Categories", categories),
                ContentTagGroup("Languages", languages),
            ),
            availableContentRating = EnumSet.of(ContentRating.ADULT),
            availableContentTypes = EnumSet.of(ContentType.HENTAI_MANGA),
        )
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        val url = buildListUrl(page, filter)
        val doc = webClient.httpGet(url, getRequestHeaders()).parseHtml()
        return parseListDocument(doc, page, url)
    }

    override suspend fun getDetails(manga: Content): Content {
        val url = manga.url.toAbsoluteUrl(domain)
        val doc = webClient.httpGet(url, getRequestHeaders()).parseHtml()
        val detail = parseGalleryDetail(doc, url)
        val galleryPath = "/gallery/${detail.galleryId}/"
        val chapter = ContentChapter(
            id = generateUid("$galleryPath#pages"),
            title = null,
            number = 0f,
            volume = 0,
            url = galleryPath,
            scanlator = null,
            uploadDate = 0L,
            branch = null,
            source = source,
        )
        return manga.copy(
            title = detail.title,
            altTitles = emptySet(),
            coverUrl = detail.coverUrl,
            largeCoverUrl = detail.coverUrl,
            tags = detail.tags.ifEmpty { manga.tags },
            authors = detail.authors.ifEmpty { manga.authors },
            chapters = listOf(chapter),
            contentRating = ContentRating.ADULT,
        )
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val url = chapter.url.toAbsoluteUrl(domain)
        val doc = webClient.httpGet(url, getRequestHeaders()).parseHtml()
        val detail = parseGalleryDetail(doc, url)
        val galleryPath = "/gallery/${detail.galleryId}/"
        return detail.pages.map { page ->
            ContentPage(
                id = generateUid("$galleryPath#page:${page.number}"),
                url = "https://${detail.imageHost}/${detail.loadDir}/${detail.loadId}/${page.number}.${page.ext}",
                preview = null,
                headers = null,
                source = source,
            )
        }
    }

    private fun buildListUrl(page: Int, filter: ContentListFilter): String {
        val query = filter.query?.trim().orEmpty()
        if (query.isNotEmpty()) {
            return buildSearchUrl(query, page)
        }
        val tag = filter.tags.firstOrNull()
        if (tag != null) {
            return buildTagUrl(tag, page)
        }
        return buildHomeUrl(page)
    }

    private fun buildHomeUrl(page: Int): String {
        val path = when {
            page <= 1 -> "/"
            page == 2 -> "/page/2/"
            else -> "/pag/$page/"
        }
        return "https://$domain$path"
    }

    private fun buildSearchUrl(query: String, page: Int): String {
        val encoded = query.urlEncoded()
        return "https://$domain/search/?q=$encoded&page=$page"
    }

    private fun buildTagUrl(tag: ContentTag, page: Int): String {
        val (section, slug) = parseTagKey(tag.key)
        return buildString {
            append("https://").append(domain).append('/').append(section).append('/')
            append(slug.urlEncoded()).append('/')
            if (page > 1) {
                append("pag/").append(page).append('/')
            }
        }
    }

    private fun parseTagKey(key: String): Pair<String, String> {
        val raw = key.trim()
        val (section, slug) = when {
            raw.startsWith("category:") -> "category" to raw.removePrefix("category:")
            raw.startsWith("language:") -> "language" to raw.removePrefix("language:")
            raw.startsWith("tag:") -> "tag" to raw.removePrefix("tag:")
            raw.startsWith("parody:") -> "parody" to raw.removePrefix("parody:")
            raw.startsWith("character:") -> "character" to raw.removePrefix("character:")
            raw.startsWith("artist:") -> "artist" to raw.removePrefix("artist:")
            raw.startsWith("group:") -> "group" to raw.removePrefix("group:")
            else -> "tag" to raw
        }
        val cleanSlug = slug.trim().trim('/')
        if (cleanSlug.isEmpty()) {
            throw ParseException("Invalid tag key: $key", "https://$domain/")
        }
        return section to cleanSlug
    }

    private fun parseListDocument(doc: Document, page: Int, requestUrl: String): List<Content> {
        val galleriesOverview = doc.selectFirst(".galleries_overview")
        val lcGalleries = galleriesOverview?.selectFirst(".lc_galleries")
        if (galleriesOverview != null && lcGalleries == null) {
            throw ParseException("Gallery list container not found", requestUrl)
        }
        val hasFoxList = lcGalleries != null
        val hasEmptySearchMarker = doc.selectFirst(".tag_info, .search_title") != null
        if (!hasFoxList && !hasEmptySearchMarker) {
            throw ParseException("Gallery list container not found", requestUrl)
        }

        val totalPages = parseTotalPages(doc)
        if (totalPages != null && page > totalPages) {
            return emptyList()
        }

        val rows = doc.select(".galleries_overview .lc_galleries > .thumb")
        if (rows.isEmpty()) {
            return emptyList()
        }
        val result = LinkedHashMap<Long, Content>(rows.size)
        for (row in rows) {
            val titleLink = row.selectFirst("h2.g_title a[href], h2.gallery_title a[href]")
            val link = titleLink ?: row.selectFirst("a[href*=/gallery/]")
                ?: throw ParseException("Gallery link not found", requestUrl)
            val href = link.attr("href")
            val galleryId = GALLERY_ID_REGEX.find(href)?.groupValues?.get(1)
                ?: throw ParseException("Invalid gallery link: $href", requestUrl)
            val galleryPath = "/gallery/$galleryId/"
            val title = titleLink?.text()?.trim()?.takeIf { it.isNotEmpty() }
                ?: link.text().trim().takeIf { it.isNotEmpty() }
                ?: row.selectFirst("img[alt]")?.attr("alt")?.trim()?.takeIf { it.isNotEmpty() }
                ?: throw ParseException("Gallery title not found for $galleryPath", requestUrl)
            val cover = row.selectFirst("img")?.src()?.takeIf { it.isNotEmpty() }
            val uid = generateUid(galleryPath)
            val content = Content(
                id = uid,
                title = title,
                altTitles = emptySet(),
                url = galleryPath,
                publicUrl = galleryPath.toAbsoluteUrl(domain),
                rating = RATING_UNKNOWN,
                contentRating = ContentRating.ADULT,
                coverUrl = cover,
                tags = parseCardTags(row),
                state = null,
                authors = emptySet(),
                largeCoverUrl = cover,
                source = source,
            )
            result.putIfAbsent(uid, content)
        }
        if (result.isEmpty()) {
            throw ParseException("No valid gallery cards", requestUrl)
        }
        return result.values.toList()
    }

    private fun parseTotalPages(doc: Document): Int? = doc
        .select(".pagination a.page-link, .pagination a")
        .mapNotNull { it.text().trim().toIntOrNull()?.takeIf { number -> number > 0 } }
        .maxOrNull()

    private fun parseCardTags(row: Element): Set<ContentTag> {
        val result = LinkedHashSet<ContentTag>()
        for (anchor in row.select("a[href]")) {
            val href = anchor.attr("href")
            val section = when {
                CATEGORY_LINK_REGEX.containsMatchIn(href) -> "category"
                LANGUAGE_LINK_REGEX.containsMatchIn(href) -> "language"
                else -> continue
            }
            val slug = extractMetadataSlug(href, section) ?: continue
            val title = anchor.text().trim().takeIf { it.isNotEmpty() } ?: slug.replace('-', ' ')
            result.add(ContentTag(title, "$section:$slug", source))
        }
        return result
    }

    private fun parseGalleryDetail(doc: Document, requestUrl: String): GalleryDetail {
        val title = doc.selectFirst(".gallery_right h1")
            ?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: doc.selectFirst(".display_gallery h1")
                ?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: doc.selectFirst("h1")
                ?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw ParseException("Gallery title not found", requestUrl)
        val coverUrl = doc.selectFirst(".gallery_left .cover img")
            ?.src()?.takeIf { it.isNotEmpty() }
            ?: doc.selectFirst(".cover img")?.src()?.takeIf { it.isNotEmpty() }
            ?: doc.selectFirst("meta[property=og:image]")?.attr("content")?.trim()
                ?.toAbsoluteUrlOrNull(domain)?.takeIf { it.isNotEmpty() }
            ?: throw ParseException("Gallery cover not found", requestUrl)

        val authors = LinkedHashSet<String>()
        val tags = LinkedHashSet<ContentTag>()
        collectFoxMetadata(doc, tags, authors)

        val loadId = doc.getElementById("load_id")?.attr("value")?.trim().orEmpty()
        if (loadId.isEmpty()) {
            throw ParseException("load_id not found", requestUrl)
        }
        val loadDir = doc.getElementById("load_dir")?.attr("value")?.trim().orEmpty()
        if (loadDir.isEmpty()) {
            throw ParseException("load_dir not found", requestUrl)
        }
        val galleryId = doc.getElementById("gallery_id")?.attr("value")?.trim()?.toLongOrNull()
            ?: GALLERY_ID_REGEX.find(requestUrl)?.groupValues?.get(1)?.toLongOrNull()
            ?: throw ParseException("gallery_id not found", requestUrl)
        val imageHost = if (galleryId > NEW_IMAGE_HOST_GALLERY_ID) {
            "i3.hentaifoxcd.com"
        } else {
            "i.hentaifoxcd.com"
        }

        val pages = parsePagesMapping(doc, requestUrl)
        return GalleryDetail(
            title = title,
            coverUrl = coverUrl,
            tags = tags,
            authors = authors,
            loadId = loadId,
            loadDir = loadDir,
            imageHost = imageHost,
            galleryId = galleryId,
            pages = pages,
        )
    }

    private fun collectFoxMetadata(
        doc: Document,
        tags: MutableSet<ContentTag>,
        authors: MutableSet<String>,
    ) {
        for ((selector, section) in FOX_METADATA_SELECTORS) {
            val container = doc.selectFirst(selector) ?: continue
            collectMetadataAnchors(container, section, tags, authors)
        }
    }

    private fun collectMetadataAnchors(
        container: Element,
        section: String,
        tags: MutableSet<ContentTag>,
        authors: MutableSet<String>,
    ) {
        for (anchor in container.select("a[href]")) {
            val href = anchor.attr("href")
            val slug = extractMetadataSlug(href, section) ?: continue
            val displayName = cleanMetadataLabel(anchor)
            if (section == "artist" || section == "group") {
                if (displayName.isNotEmpty()) {
                    authors.add(displayName)
                }
                continue
            }
            val title = displayName.ifEmpty { slug.replace('-', ' ') }
            val key = when (section) {
                "tag" -> slug
                "language" -> "language:$slug"
                "category" -> "category:$slug"
                "parody" -> "parody:$slug"
                "character" -> "character:$slug"
                else -> "$section:$slug"
            }
            tags.add(ContentTag(title, key, source))
        }
    }

    private fun cleanMetadataLabel(anchor: Element): String {
        val clone = anchor.clone()
        clone.select(".t_badge, .split_tag, .g_flag").remove()
        return clone.text().trim().replace(WHITESPACE_REGEX, " ")
    }

    private fun extractMetadataSlug(href: String, section: String): String? {
        val pattern = Regex("""(?:^|/)$section/([^/?#]+)""")
        val slug = pattern.find(href)?.groupValues?.get(1)?.trim().orEmpty()
        return slug.takeIf { it.isNotEmpty() }
    }

    private fun parsePagesMapping(doc: Document, requestUrl: String): List<GalleryPage> {
        var match: MatchResult? = null
        for (script in doc.select("script")) {
            val data = script.data()
            if (data.contains("g_th")) {
                match = G_TH_REGEX.find(data)
                if (match != null) {
                    break
                }
            }
        }
        val rawMatch = match ?: throw ParseException("g_th mapping not found", requestUrl)
        val jsonText = rawMatch.groupValues[1].unescapeJson()
        val json = jsonText.toJSONObjectOrNull() ?: throw ParseException("Invalid g_th mapping", requestUrl)
        val pages = ArrayList<GalleryPage>(json.length())
        val keys = json.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val number = key.toIntOrNull()
            if (number == null || number <= 0) {
                throw ParseException("Invalid page number in g_th: $key", requestUrl)
            }
            val entry = json.optString(key).trim()
            val parts = entry.split(',')
            if (parts.size != 3) {
                throw ParseException("Invalid g_th entry for page $number: $entry", requestUrl)
            }
            val ext = IMAGE_EXTENSIONS[parts[0].trim().lowercase()]
                ?: throw ParseException("Unsupported image type in g_th: ${parts[0]}", requestUrl)
            if (parts[1].trim().toIntOrNull()?.takeIf { it > 0 } == null) {
                throw ParseException("Invalid image width in g_th for page $number", requestUrl)
            }
            if (parts[2].trim().toIntOrNull()?.takeIf { it > 0 } == null) {
                throw ParseException("Invalid image height in g_th for page $number", requestUrl)
            }
            pages.add(GalleryPage(number, ext))
        }
        if (pages.isEmpty()) {
            throw ParseException("Empty g_th mapping", requestUrl)
        }
        pages.sortBy { it.number }
        return pages
    }

    private data class GalleryPage(
        val number: Int,
        val ext: String,
    )

    private data class GalleryDetail(
        val title: String,
        val coverUrl: String,
        val tags: Set<ContentTag>,
        val authors: Set<String>,
        val loadId: String,
        val loadDir: String,
        val imageHost: String,
        val galleryId: Long,
        val pages: List<GalleryPage>,
    )

    companion object {

        private const val NEW_IMAGE_HOST_GALLERY_ID = 140236L

        private val GALLERY_ID_REGEX = Regex("""/gallery/(\d+)""")
        private val CATEGORY_LINK_REGEX = Regex("""/category/[^/?#]+""")
        private val LANGUAGE_LINK_REGEX = Regex("""/language/[^/?#]+""")
        private val WHITESPACE_REGEX = Regex("""\s+""")

        private val G_TH_REGEX = Regex(
            """var\s+g_th\s*=\s*\$\.parseJSON\('(.*?)'\);""",
            RegexOption.DOT_MATCHES_ALL,
        )

        private val IMAGE_EXTENSIONS = mapOf(
            "j" to "jpg",
            "p" to "png",
            "b" to "bmp",
            "g" to "gif",
            "w" to "webp",
        )

        private val FOX_METADATA_SELECTORS = listOf(
            "ul.tags" to "tag",
            "ul.languages" to "language",
            "ul.categories" to "category",
            "ul.parodies" to "parody",
            "ul.characters" to "character",
            "ul.artists" to "artist",
            "ul.groups" to "group",
        )

        // Verified against the live taxonomy pages; keep sorted lists deterministic and offline-safe.
        private val TAGS = listOf(
            "ahegao" to "ahegao",
            "anal" to "anal",
            "bdsm" to "bdsm",
            "big-ass" to "big ass",
            "big-breasts" to "big breasts",
            "big-penis" to "big penis",
            "blowjob" to "blowjob",
            "bondage" to "bondage",
            "bunny-girl" to "bunny girl",
            "dickgirl-on-dickgirl" to "dickgirl on dickgirl",
            "double-penetration" to "double penetration",
            "enema" to "enema",
            "full-color" to "full color",
            "futanari" to "futanari",
            "guro" to "guro",
            "handjob" to "handjob",
            "huge-breasts" to "huge breasts",
            "impregnation" to "impregnation",
            "incest" to "incest",
            "lolicon" to "lolicon",
            "masturbation" to "masturbation",
            "milf" to "milf",
            "mind-control" to "mind control",
            "monster-girl" to "monster girl",
            "nakadashi" to "nakadashi",
            "netorare" to "netorare",
            "paizuri" to "paizuri",
            "pantyhose" to "pantyhose",
            "pregnant" to "pregnant",
            "rough-translation" to "rough translation",
            "scat" to "scat",
            "shotacon" to "shotacon",
            "stockings" to "stockings",
            "tentacles" to "tentacles",
            "twintails" to "twintails",
            "wormhole" to "wormhole",
        )

        private val CATEGORIES = listOf(
            "artist-cg" to "Artist CG",
            "doujinshi" to "Doujinshi",
            "image-set" to "Image Set",
            "manga" to "Manga",
            "misc" to "Misc",
            "non-h" to "Non-H",
            "western" to "Western",
        )

        private val LANGUAGES = listOf(
            "chinese" to "chinese",
            "english" to "english",
            "french" to "french",
            "german" to "german",
            "hindi" to "hindi",
            "indonesian" to "indonesian",
            "italian" to "italian",
            "japanese" to "japanese",
            "javanese" to "javanese",
            "korean" to "korean",
            "norwegian" to "norwegian",
            "portuguese" to "portuguese",
            "rewrite" to "rewrite",
            "romanian" to "romanian",
            "russian" to "russian",
            "sanskrit" to "sanskrit",
            "spanish" to "spanish",
            "speechless" to "speechless",
            "tagalog" to "tagalog",
            "text-cleaned" to "text cleaned",
            "textless-narrative" to "textless narrative",
            "thai" to "thai",
            "translated" to "translated",
            "turkish" to "turkish",
            "ukrainian" to "ukrainian",
            "vietnamese" to "vietnamese",
        )
    }
}
