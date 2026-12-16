package org.skepsun.kototoro.parsers.site.all

import okhttp3.Headers
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentSourceParser
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.core.PagedContentParser
import org.skepsun.kototoro.parsers.model.*
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid
import org.skepsun.kototoro.parsers.util.toAbsoluteUrl
import org.skepsun.kototoro.parsers.util.toAbsoluteUrlOrNull
import org.skepsun.kototoro.parsers.util.urlEncoded
import java.util.EnumSet

@ContentSourceParser("PORN3DX", "Porn3dx Videos", "en", type = ContentType.HENTAI_VIDEO)
internal class Porn3dx(context: ContentLoaderContext) :
	Porn3dxBase(context, ContentParserSource.PORN3DX, ContentType.HENTAI_VIDEO, mediaType = "video")

@ContentSourceParser("PORN3DX_IMAGE", "Porn3dx Images", "en", type = ContentType.HENTAI_MANGA)
internal class Porn3dxImage(context: ContentLoaderContext) :
	Porn3dxBase(context, ContentParserSource.PORN3DX_IMAGE, ContentType.HENTAI_MANGA, mediaType = "image")

internal abstract class Porn3dxBase(
	context: ContentLoaderContext,
	source: ContentParserSource,
	private val contentType: ContentType,
	private val mediaType: String,
) : PagedContentParser(context, source, pageSize = 30) {

	override val configKeyDomain = ConfigKey.Domain("porn3dx.com")

	override val defaultSortOrder: SortOrder = SortOrder.POPULARITY

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.UPDATED,
		SortOrder.POPULARITY,
		SortOrder.POPULARITY_WEEK,
		SortOrder.POPULARITY_MONTH,
	)

	override val filterCapabilities: ContentListFilterCapabilities
		get() = ContentListFilterCapabilities(
			isSearchSupported = true,
			isSearchWithFiltersSupported = false,
			isMultipleTagsSupported = false,
		)

	private val tagIds = mutableMapOf<String, String>()

	override fun getRequestHeaders(): Headers = Headers.Builder()
		.add("User-Agent", UserAgents.CHROME_DESKTOP)
		.add("Referer", "https://$domain/")
		.build()

	override suspend fun getFilterOptions(): ContentListFilterOptions = ContentListFilterOptions(
		availableContentTypes = EnumSet.of(contentType),
		tagGroups = listOf(
			ContentTagGroup(
				title = "AI",
				tags = linkedSetOf(
					ContentTag("All", "ai:all", source),
					ContentTag("Original", "ai:hide_ai", source),
					ContentTag("AI Generated", "ai:ai_only", source),
				),
				isExclusive = true,
			),
			ContentTagGroup(
				title = "Tags",
				tags = listOf(
					"original" to "Original",
					"ai-generated" to "AI Generated",
					"3d-porn" to "3d Porn",
					"blender" to "Blender",
					"3d" to "3d",
					"sexy" to "Sexy",
					"big-tits" to "Big Tits",
					"boobs" to "Boobs",
					"ass" to "Ass",
					"bigboobs" to "Big boobs",
					"picture" to "Picture",
					"big-ass" to "Big Ass",
					"animation" to "Animation",
					"animated" to "Animated",
					"sound" to "Sound",
					"futanari" to "Futanari",
					"anal" to "Anal",
				).mapTo(LinkedHashSet()) { (key, title) -> ContentTag(title, key, source) },
			),
		),
	)

	override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
		val json = webClient.httpGet(buildListUrl(page, order, filter), getRequestHeaders()).body.string()
		return parseList(json, filter)
	}

	override suspend fun getDetails(manga: Content): Content {
		val html = webClient.httpGet(manga.publicUrl, getRequestHeaders()).body.string()
		val description = html.replace("\\\"", "\"").extractJsonValue("description")?.html()?.takeIf { it.isNotBlank() }
		val cover = html.extractJsonValue("thumbnail_url_complete")?.html()?.toAbsoluteUrlOrNull(domain)
			?: Jsoup.parse(html).selectFirst("meta[property=og:image]")?.attr("content")?.toAbsoluteUrlOrNull(domain)
			?: manga.coverUrl
		val tags = Regex("&quot;slug&quot;:&quot;([^&]+)&quot;,&quot;tag_category_id&quot;:[^,]+,&quot;name&quot;:&quot;([^&]+)&quot;")
			.findAll(html).mapTo(LinkedHashSet()) { ContentTag(it.groupValues[2].html(), it.groupValues[1].html(), source) }
		return manga.copy(
			title = manga.title,
			description = description,
			coverUrl = cover,
			largeCoverUrl = cover,
			tags = if (tags.isNotEmpty()) tags else manga.tags,
			contentRating = ContentRating.ADULT,
			chapters = listOf(ContentChapter(
				id = generateUid(manga.url),
				title = if (mediaType == "video") "Watch" else "Open",
				number = 1f,
				volume = 0,
				url = manga.url,
				scanlator = null,
				uploadDate = 0L,
				branch = null,
				source = source,
			)),
		)
	}

	override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
		val html = webClient.httpGet(chapter.url.toAbsoluteUrl(domain), getRequestHeaders()).body.string()
		val urls = LinkedHashSet<String>()
		if (mediaType == "video") {
			// 2026-12 起播放地址移到 og:video（m.porn3dx.com/.../master.m3u8），
			// 旧模板仍可能内嵌 Livewire 的 bunny_guid。
			Jsoup.parse(html).select("meta[property=og:video]").map { it.attr("content") }
				.filter { it.isNotBlank() }
				.forEach(urls::add)
			extractBunnyGuids(html).forEach { guid ->
				urls.add("https://vz-c0fe498e-5ab.b-cdn.net/$guid/playlist.m3u8")
			}
		} else {
			extractImageUrls(html, chapter.url).forEach(urls::add)
			Regex("&quot;url_complete&quot;:&quot;([^&]*)&quot;").findAll(html).forEach {
				it.groupValues[1].html().takeIf { url -> url.startsWith("http") }?.let(urls::add)
			}
		}
		return urls.map { url -> ContentPage(id = generateUid(url), url = url, preview = null, source = source) }
	}

	private fun extractBunnyGuids(html: String): Set<String> {
		return Regex("""(?:&quot;|")bunny_guid(?:&quot;|")\s*:\s*(?:&quot;|")([^"&]+)(?:&quot;|")""")
			.findAll(html)
			.mapTo(LinkedHashSet()) { it.groupValues[1].html() }
	}

	private fun extractImageUrls(html: String, pageUrl: String): List<String> {
		val postId = Regex("/post/(\\d+)/").find(pageUrl)?.groupValues?.get(1) ?: return emptyList()
		val unescaped = html.replace("\\\"", "\"")
		val postStart = unescaped.indexOf("\"id\":$postId").takeIf { it >= 0 } ?: return emptyList()
		val mediaKey = "\"media\":"
		val mediaStart = unescaped.indexOf(mediaKey, postStart).takeIf { it >= 0 } ?: return emptyList()
		val mediaEnd = unescaped.indexOf(",\"mediaCount\":", mediaStart).takeIf { it >= 0 } ?: return emptyList()
		val media = runCatching {
			JSONArray(unescaped.substring(mediaStart + mediaKey.length, mediaEnd))
		}.getOrNull() ?: return emptyList()
		return buildList {
			for (index in 0 until media.length()) {
				val item = media.optJSONObject(index) ?: continue
				if (item.optString("type") != "image") continue
				item.optString("url").takeIf { it.isNotBlank() }?.let(::add)
			}
		}
	}

	private suspend fun buildListUrl(page: Int, order: SortOrder, filter: ContentListFilter): String {
		val query = filter.query?.trim().orEmpty()
		val sort = when (order) {
			SortOrder.UPDATED -> "latest"
			SortOrder.POPULARITY_WEEK -> "week"
			SortOrder.POPULARITY_MONTH -> "month"
			else -> "trending"
		}
		val apiType = if (mediaType == "image") "gallery" else "video"
		// 2026-12 起站点改为 Next.js：页面路由的 page 参数不会翻页，需调用站点自己的 JSON API。
		if (query.isNotEmpty()) {
			return "https://$domain/api/search/posts?q=${query.urlEncoded()}&type=$apiType&sort=$sort&page=$page"
		}
		val tag = filter.tags.firstOrNull { !it.key.startsWith("ai:") }
		return if (tag != null) {
			"https://$domain/api/explore?tagId=${resolveTagId(tag.key)}&type=$apiType&sort=$sort&page=$page"
		} else {
			"https://$domain/api/explore?type=$apiType&sort=$sort&page=$page"
		}
	}

	private suspend fun resolveTagId(slug: String): String {
		tagIds[slug]?.let { return it }
		val html = webClient.httpGet("https://$domain/tag/${slug.urlEncoded()}", getRequestHeaders()).body.string()
		val tagId = Regex("\"tagId\"\\s*:\\s*\"?(\\d+)\"?")
			.find(html.replace("\\\"", "\""))
			?.groupValues
			?.get(1)
			?: error("Porn3dx: tag id not found for $slug")
		tagIds[slug] = tagId
		return tagId
	}

	private fun parseList(json: String, filter: ContentListFilter): List<Content> {
		val root = runCatching { JSONObject(json) }
			.getOrElse { throw IllegalStateException("Porn3dx: invalid list response", it) }
		val items = root.optJSONArray("items") ?: return emptyList()
		val aiFilter = filter.tags.firstOrNull { it.key.startsWith("ai:") }?.key?.substringAfter(':')
		return buildList {
			for (index in 0 until items.length()) {
				val item = items.optJSONObject(index) ?: continue
				val isAi = item.optBoolean("isAi")
				if (aiFilter == "ai_only" && !isAi) continue
				if (aiFilter == "hide_ai" && isAi) continue
				val id = item.optLong("id").takeIf { it > 0 } ?: continue
				val slug = item.optString("slug").takeIf { it.isNotBlank() } ?: continue
				val title = item.optString("title").html().takeIf { it.isNotBlank() } ?: continue
				val publicUrl = "https://$domain/post/$id/$slug"
				val type = item.optString("type")
				val tags = linkedSetOf<ContentTag>()
				if (isAi) tags.add(ContentTag("AI Generated", "ai-generated", source))
				if (type == "video") {
					tags.add(ContentTag("Video", "video", source))
				} else {
					tags.add(ContentTag("Image", "image", source))
				}
				val author = item.optString("author").takeIf { it.isNotBlank() }
					?: item.optJSONObject("author")?.optString("displayUsername")?.takeIf { it.isNotBlank() }
				add(
					Content(
						id = generateUid(publicUrl),
						title = title,
						altTitles = emptySet(),
						url = "/post/$id/$slug",
						publicUrl = publicUrl,
						rating = RATING_UNKNOWN,
						contentRating = ContentRating.ADULT,
						coverUrl = item.optString("thumbnail").html().toAbsoluteUrlOrNull(domain),
						tags = tags,
						state = null,
						authors = author?.let(::setOf) ?: emptySet(),
						source = source,
					),
				)
			}
		}.distinctBy { it.id }
	}

	private fun String.html(): String = Parser.unescapeEntities(replace("\\/", "/"), true)

	private fun String.extractJsonValue(name: String): String? {
		return Regex("&quot;$name&quot;:&quot;([^&]*)&quot;").find(this)?.groupValues?.get(1)
			?: Regex("\"$name\"\\s*:\\s*\"([^\"]*)\"").find(this)?.groupValues?.get(1)
	}
}
