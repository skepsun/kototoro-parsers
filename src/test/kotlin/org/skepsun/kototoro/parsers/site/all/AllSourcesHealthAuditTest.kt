package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.exception.AuthRequiredException
import org.skepsun.kototoro.parsers.exception.ContentUnavailableException
import org.skepsun.kototoro.parsers.exception.NotFoundException
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentPage
import org.skepsun.kototoro.parsers.model.ContentParserSource
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.EbookFormat
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.util.await
import java.io.File
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.milliseconds

/**
 * 全源可用性审计（联网，默认关闭）。
 *
 * 运行方式：
 * ```
 * SOURCE_HEALTH_AUDIT_INTEGRATION_TEST=1 ./gradlew test --tests "org.skepsun.kototoro.parsers.site.all.AllSourcesHealthAuditTest"
 * ```
 * 可选环境变量：
 * - `SOURCE_HEALTH_AUDIT_ONLY=WENKU8,MANGADEX` 只跑指定源
 * - `SOURCE_HEALTH_AUDIT_CONCURRENCY=6` 并发源数量（默认 6）
 * - `SOURCE_HEALTH_AUDIT_TIMEOUT_SEC=180` 单个源超时秒数（默认 180）
 * - `SOURCE_HEALTH_AUDIT_DELAY_MS=100` 每步之间的间隔（默认 100）
 *
 * 判定方法：
 * 1. 拉取浏览列表，要求非空且 `source` 一致；
 * 2. 最多尝试 5 个列表条目获取详情，要求能拿到章节；
 * 3. 从章节里挑首/中/尾最多 3 个可读章节，拉取页面；
 * 4. 漫画图片检查首尾图片可访问且响应为图片；视频检查播放地址可访问且像 HLS/视频；
 *    小说检查正文可解析且不是错误占位；电子书检查下载链接可访问且不是 HTML 错误页；
 * 5. 任一阶段失败即记录阶段与异常，并给出 AUTH / NETWORK / EMPTY / PARSE / BLOCKED 分类。
 *
 * 报告输出到 `build/reports/source-health/`（tsv + md）。在线结果只代表当前网络与站点状态。
 */
@EnabledIfEnvironmentVariable(named = "SOURCE_HEALTH_AUDIT_INTEGRATION_TEST", matches = "1")
internal class AllSourcesHealthAuditTest {

	@Test
	fun auditAllSourcesHealth() = runBlocking {
		val only = System.getenv("SOURCE_HEALTH_AUDIT_ONLY")
			?.split(',')
			?.map { it.trim().uppercase() }
			?.filter { it.isNotEmpty() }
			?.toSet()
			.orEmpty()
		val concurrency = System.getenv("SOURCE_HEALTH_AUDIT_CONCURRENCY")?.toIntOrNull()?.coerceIn(1, 16) ?: 6
		val timeoutSec = System.getenv("SOURCE_HEALTH_AUDIT_TIMEOUT_SEC")?.toLongOrNull()?.coerceIn(30, 900) ?: 180L
		val delayMs = System.getenv("SOURCE_HEALTH_AUDIT_DELAY_MS")?.toLongOrNull()?.coerceIn(0, 5_000) ?: 100L

		val sources = ContentParserSource.entries.filter { only.isEmpty() || it.name in only }
		val semaphore = Semaphore(concurrency)
		val startedAt = System.currentTimeMillis()
		val progressDir = File("build/reports/source-health").apply { mkdirs() }
		val progressFile = File(progressDir, "progress.tsv").apply { writeText("") }
		val progressLock = Any()
		val clientCache = ConcurrentHashMap<String, okhttp3.OkHttpClient>()

		println("Source health audit: ${sources.size} sources, concurrency=$concurrency, per-source timeout=${timeoutSec}s")

		val results = coroutineScope {
			sources.map { source ->
				async(Dispatchers.IO) {
					semaphore.withPermit {
						val result = withTimeoutOrNull(timeoutSec * 1000) {
							auditSource(source, clientCache, delayMs.milliseconds)
						} ?: HealthAuditResult(
							source = source.name,
							title = source.title,
							type = source.contentType.name,
							verdict = Verdict.TIMEOUT,
							stage = "timeout",
							error = "audit timed out after ${timeoutSec}s",
						)
						synchronized(progressLock) {
							progressFile.appendText(
								"${result.source}\t${result.verdict.name}\t${result.stage}\t" +
									"${result.listCount}\t${result.chapterCount}\t${result.pageCount}\t" +
									"${(result.error ?: "").take(160)}\n",
							)
						}
						println("[health] ${result.source} -> ${result.verdict.name} (${result.stage})")
						result
					}
				}
			}.awaitAll()
		}.sortedBy { it.source }

		writeTsv(File(progressDir, "source-health.tsv"), results)
		writeMarkdown(File(progressDir, "source-health.md"), results, sources.size, System.currentTimeMillis() - startedAt)
		printSummary(results, progressDir)
	}

	private suspend fun auditSource(
		source: ContentParserSource,
		clientCache: ConcurrentHashMap<String, okhttp3.OkHttpClient>,
		stepDelay: kotlin.time.Duration,
	): HealthAuditResult {
		var parserDomain = ""
		fun result(
			verdict: Verdict,
			stage: String,
			error: String? = null,
			listCount: Int = 0,
			chapterCount: Int = 0,
			pageCount: Int = 0,
			detail: String = "",
		) = HealthAuditResult(
			source = source.name,
			title = source.title,
			type = source.contentType.name,
			domain = runCatching { parserDomain }.getOrDefault(""),
			verdict = verdict,
			stage = stage,
			listCount = listCount,
			chapterCount = chapterCount,
			pageCount = pageCount,
			detail = detail,
			error = error,
		)

		val parser = runCatching { ContentLoaderContextMock.newParserInstance(source) }.getOrElse { error ->
			return result(Verdict.ERROR, "init", error.describe())
		}
		parserDomain = runCatching { parser.domain }.getOrDefault("")

		val order = preferredOrder(parser)
		val list = runCatching { parser.getList(0, order, ContentListFilter()) }.getOrElse { error ->
			return result(classify(error), "list", error.describe())
		}
		if (list.isEmpty()) {
			return result(Verdict.EMPTY, "list", "empty list", listCount = 0)
		}
		if (list.any { it.source != source }) {
			return result(
				Verdict.PARSE,
				"list",
				"source mismatch: ${list.first { it.source != source }.source}",
				listCount = list.size,
			)
		}
		val listCount = list.size
		delayIfNeeded(stepDelay)

		// 有些站点列表前排条目可能是公告/广告/已下架内容，最多用 5 个条目做完整链路验证。
		// 不能只看“能拿到章节”，还要继续检查页面与媒体，否则一个无图公告会把整个源误判为失效。
		var furthestStage = 0 // 1=details, 2=pages, 3=media
		var bestError: Throwable? = null
		var bestChapterCount = 0
		var bestPageCount = 0
		for ((index, item) in list.distinctBy { it.url }.take(5).withIndex()) {
			val detailsAttempt = runCatching { parser.getDetails(item) }
			val details = detailsAttempt.getOrNull()
			if (details == null || details.chapters.isNullOrEmpty()) {
				val error = detailsAttempt.exceptionOrNull() ?: IllegalStateException("no chapters for ${item.url}")
				if (furthestStage < 1) {
					furthestStage = 1
					bestError = error
				}
				continue
			}
			val chapters = details.chapters.orEmpty()
			bestChapterCount = maxOf(bestChapterCount, chapters.size)
			delayIfNeeded(stepDelay)

			val chapterCandidates = listOfNotNull(
				chapters.firstOrNull(),
				chapters.getOrNull(chapters.size / 2),
				chapters.lastOrNull(),
			).distinctBy { it.url }
			for (chapter in chapterCandidates) {
				val pagesAttempt = runCatching { parser.getPages(chapter) }
				val pages = pagesAttempt.getOrNull()
				if (pages.isNullOrEmpty()) {
					val error = pagesAttempt.exceptionOrNull() ?: IllegalStateException("no pages for ${chapter.url}")
					if (furthestStage < 2) {
						furthestStage = 2
						bestError = error
					}
					continue
				}
				val media = runCatching { verifyMedia(parser, source, chapter, pages, clientCache) }
				if (media.isSuccess) {
					return result(
						Verdict.OK,
						"media",
						listCount = listCount,
						chapterCount = chapters.size,
						pageCount = pages.size,
						detail = media.getOrThrow(),
					)
				}
				if (furthestStage < 3) {
					furthestStage = 3
					bestError = media.exceptionOrNull()
					bestPageCount = pages.size
				}
			}
			if (index < 4) delayIfNeeded(stepDelay)
		}
		val error = bestError ?: IllegalStateException("no readable content in first 5 items")
		val stage = when (furthestStage) {
			3 -> "media"
			2 -> "pages"
			else -> "details"
		}
		return result(
			classify(error),
			stage,
			error.describe(),
			listCount = listCount,
			chapterCount = bestChapterCount,
			pageCount = bestPageCount,
		)
	}

	private suspend fun verifyMedia(
		parser: org.skepsun.kototoro.parsers.ContentParser,
		source: ContentParserSource,
		chapter: org.skepsun.kototoro.parsers.model.ContentChapter,
		pages: List<ContentPage>,
		clientCache: ConcurrentHashMap<String, okhttp3.OkHttpClient>,
	): String {
		val client = clientCache.computeIfAbsent(source.name) {
			ContentLoaderContextMock.httpClient.newBuilder().addInterceptor(parser).build()
		}
		val type = source.contentType
		return when (type) {
			ContentType.VIDEO, ContentType.HENTAI_VIDEO -> {
				var lastFailure: Throwable? = null
				for (page in listOf(pages.first(), pages.last()).distinctBy { it.url }) {
					val attempt = runCatching {
						val url = parser.getPageUrl(page)
						require(url.isNotBlank()) { "empty page url" }
						val probe = probeMedia(client, parser, page, url, ProbeKind.VIDEO)
						require(probe.ok) { "video $url: ${probe.detail}" }
						"video ${probe.detail} url=$url"
					}
					if (attempt.isSuccess) return attempt.getOrThrow()
					lastFailure = attempt.exceptionOrNull()
				}
				throw lastFailure ?: IllegalStateException("no playable video page")
			}

			ContentType.NOVEL, ContentType.HENTAI_NOVEL -> {
				val chapterContent = runCatching { parser.getChapterContent(chapter) }.getOrNull()
				if (chapterContent != null) {
					require(chapterContent.html.length >= 100) { "chapter content too short: ${chapterContent.html.length}" }
					require(!isNovelError(chapterContent.html)) { "error page: ${chapterContent.html.take(80)}" }
					"chapter html(${chapterContent.html.length}) images=${chapterContent.images.size}"
				} else {
					verifyNovel(parser, client, pages)
				}
			}

			else -> {
				// 漫画、图集、CG 等：首尾图片可访问且是图片
				val targets = listOf(pages.first(), pages.last()).distinctBy { it.url }
				val details = targets.map { page ->
					val url = parser.getPageUrl(page)
					require(url.isNotBlank()) { "empty page url" }
					if (url.startsWith("data:")) {
						val html = decodeDataUrl(url)
						require(html.length >= 100) { "data page too short: ${html.length}" }
						return@map "data(${html.length})"
					}
					val probe = probeMedia(client, parser, page, url, ProbeKind.IMAGE)
					require(probe.ok) { "image $url: ${probe.detail}" }
					probe.detail
				}
				"images ${details.joinToString("; ")}"
			}
		}
	}

	private suspend fun verifyNovel(
		parser: org.skepsun.kototoro.parsers.ContentParser,
		client: okhttp3.OkHttpClient,
		pages: List<ContentPage>,
	): String {
		val details = pages.take(2).map { page ->
			val url = parser.getPageUrl(page)
			require(url.isNotBlank()) { "empty page url" }
			val isEbook = page.preview?.let { EbookFormat.fromExtension(it) } != null
			if (isEbook || url.substringBefore('?').substringAfterLast('.').lowercase() in ebookExtensions) {
				val probe = probeMedia(client, parser, page, url, ProbeKind.EBOOK)
				require(probe.ok) { "ebook $url: ${probe.detail}" }
				"ebook ${probe.detail}"
			} else if (url.startsWith("data:")) {
				val html = decodeDataUrl(url)
				require(html.length >= 100) { "data page too short: ${html.length}" }
				require(!isNovelError(html)) { "error page: ${html.take(80)}" }
				"data(${html.length})"
			} else {
				val response = client.newCall(
					Request.Builder().url(url).headers(parser.getRequestHeaders())
						.applyPageHeaders(page)
						.header("Referer", page.headers?.get("Referer") ?: "https://${parser.domain}/")
						.build(),
				).await()
				response.use {
					require(it.isSuccessful) { "HTTP ${it.code}" }
					val body = it.peekBody(200_000).string()
					require(body.length >= 200) { "novel page too short: ${body.length}" }
					require(!isNovelError(body)) { "error page: ${body.take(80)}" }
					"html(${body.length})"
				}
			}
		}
		return details.firstOrNull() ?: "empty"
	}

	private suspend fun probeMedia(
		client: okhttp3.OkHttpClient,
		parser: org.skepsun.kototoro.parsers.ContentParser,
		page: ContentPage,
		url: String,
		kind: ProbeKind,
	): Probe {
		val headers = parser.getRequestHeaders().newBuilder()
			.add("Referer", page.headers?.get("Referer") ?: "https://${parser.domain}/")
		page.headers?.forEach { (name, value) ->
			if (!name.equals("Referer", ignoreCase = true)) headers.set(name, value)
		}
		val requestHeaders = headers.build()

		// 很多 CDN 拒绝 HEAD，失败后再用带 Range 的 GET 探测
		val head = runCatching {
			client.newCall(Request.Builder().url(url).headers(requestHeaders).head().build()).await().use {
				Probe(
					it.isSuccessful,
					"HTTP ${it.code} ${it.header("Content-Type").orEmpty()} (HEAD)",
					it.code,
					it.header("Content-Type"),
				)
			}
		}.getOrNull()
		if (head != null && head.ok && head.matches(kind)) {
			return head
		}

		val getProbe = runCatching {
			client.newCall(
				Request.Builder().url(url).headers(requestHeaders).header("Range", "bytes=0-4095").build(),
			).await().use { response ->
				val bytes = response.peekBody(4096).bytes()
				Probe(
					ok = response.isSuccessful && looksLike(kind, bytes, response.header("Content-Type")),
					detail = "HTTP ${response.code} ${response.header("Content-Type").orEmpty()} " +
						"magic=${bytes.take(8).joinToString("") { "%02x".format(it) }}",
					code = response.code,
					contentType = response.header("Content-Type"),
				)
			}
		}
		val first = getProbe.getOrNull()
		if (first != null) {
			if (first.ok) return first
			return Probe(false, "HEAD=${head?.detail ?: "error"} GET=${first.detail}", first.code)
		}
		return Probe(false, "HEAD=${head?.detail ?: "error"} GET=${getProbe.exceptionOrNull()?.describe()}", head?.code)
	}

	private fun Probe.matches(kind: ProbeKind): Boolean {
		val type = contentType.orEmpty()
		return when (kind) {
			ProbeKind.IMAGE -> type.startsWith("image/")
			ProbeKind.VIDEO -> type.startsWith("video/") ||
				type.contains("mpegurl", ignoreCase = true) ||
				type.contains("dash+xml", ignoreCase = true)
			ProbeKind.EBOOK -> type.isNotEmpty() && !type.startsWith("text/html")
			ProbeKind.NOVEL -> !type.startsWith("text/html") // 不会走到这里
		}
	}

	private fun looksLike(kind: ProbeKind, bytes: ByteArray, contentType: String?): Boolean {
		val type = contentType.orEmpty()
		return when (kind) {
			ProbeKind.IMAGE -> {
				val magic = isImageMagic(bytes)
				magic || type.startsWith("image/")
			}

			ProbeKind.VIDEO -> {
				val text = bytes.decodeToString(0, minOf(bytes.size, 64))
				text.startsWith("#EXTM3U") ||
					type.startsWith("video/") ||
					type.contains("mpegurl", ignoreCase = true) ||
					isVideoMagic(bytes)
			}

			ProbeKind.EBOOK -> {
				val text = bytes.decodeToString(0, minOf(bytes.size, 64))
				!type.startsWith("text/html") &&
					(text.startsWith("%PDF") || text.startsWith("PK") || text.startsWith("Rar!") ||
						text.startsWith("AT&TFORM") || text.startsWith("<?xml") || text.startsWith("BOOKMOBI") ||
						type.contains("pdf") || type.contains("epub") || type.contains("octet-stream") ||
						type.startsWith("application/zip") || type.startsWith("application/r") ||
						type.startsWith("text/plain"))
			}

			ProbeKind.NOVEL -> true
		}
	}

	private fun isImageMagic(bytes: ByteArray): Boolean {
		if (bytes.size < 4) return false
		fun at(index: Int): Int = bytes[index].toInt() and 0xff
		return (at(0) == 0xff && at(1) == 0xd8 && at(2) == 0xff) ||
			(at(0) == 0x89 && at(1) == 0x50 && at(2) == 0x4e && at(3) == 0x47) ||
			(bytes.decodeToString(0, 3) == "GIF") ||
			(bytes.size >= 12 && bytes.decodeToString(0, 4) == "RIFF" && bytes.decodeToString(8, 12) == "WEBP") ||
			(bytes.size >= 8 && bytes.decodeToString(4, 8) == "ftyp") ||
			(bytes.decodeToString(0, 2) == "BM")
	}

	private fun isVideoMagic(bytes: ByteArray): Boolean {
		if (bytes.size < 8) return false
		val text4 = bytes.decodeToString(4, 8)
		return text4 == "ftyp" ||
			(bytes[0].toInt() and 0xff) == 0x1a && (bytes[1].toInt() and 0xff) == 0x45 &&
			(bytes[2].toInt() and 0xff) == 0xdf && (bytes[3].toInt() and 0xff) == 0xa3 ||
			(bytes[0].toInt() and 0xff) == 0x47
	}

	private fun isNovelError(html: String): Boolean {
		if (html.length > 2_000) return false
		return listOf(
			"加载失败",
			"内容为空",
			"Invalid chapter URL",
			"页面不存在",
			"404错误",
			"chapter not found",
			"本书已下架",
			"章节不存在",
		).any { html.contains(it, ignoreCase = true) }
	}

	private fun decodeDataUrl(url: String): String {
		val comma = url.indexOf(',')
		if (comma < 0) return ""
		val meta = url.substring(5, comma)
		val data = url.substring(comma + 1)
		return if (meta.contains("base64", ignoreCase = true)) {
			String(Base64.getDecoder().decode(data), StandardCharsets.UTF_8)
		} else {
			URLDecoder.decode(data, "UTF-8")
		}
	}

	private fun Request.Builder.applyPageHeaders(page: ContentPage): Request.Builder = apply {
		page.headers?.forEach { (name, value) ->
			if (!name.equals("Referer", ignoreCase = true)) header(name, value)
		}
	}

	private fun classify(error: Throwable): Verdict {
		val chain = generateSequence(error) { it.cause }.toList()
		val message = chain.joinToString(" | ") { "${it.javaClass.simpleName}: ${it.message.orEmpty()}" }
		return when {
			chain.any { it is AuthRequiredException } -> Verdict.AUTH
			message.contains("CloudFlare", ignoreCase = true) ||
				message.contains("captcha", ignoreCase = true) ||
				message.contains("验证码", ignoreCase = true) -> Verdict.BLOCKED
			chain.any { it is ContentUnavailableException } -> Verdict.UNAVAILABLE
			message.contains("HTTP 403", ignoreCase = true) || message.contains("HTTP 429", ignoreCase = true) -> Verdict.BLOCKED
			chain.any { it is NotFoundException } -> Verdict.PARSE
			message.contains("timeout", ignoreCase = true) ||
				message.contains("SSL", ignoreCase = true) ||
				message.contains("ConnectException", ignoreCase = true) ||
				message.contains("UnknownHost", ignoreCase = true) ||
				message.contains("handshake", ignoreCase = true) -> Verdict.NETWORK
			chain.any { it is IllegalArgumentException } -> Verdict.PARSE
			else -> Verdict.ERROR
		}
	}

	private fun preferredOrder(parser: org.skepsun.kototoro.parsers.ContentParser): SortOrder =
		parser.availableSortOrders.firstOrNull { it == SortOrder.UPDATED }
			?: parser.availableSortOrders.firstOrNull { it == SortOrder.POPULARITY }
			?: parser.availableSortOrders.first()

	private suspend fun delayIfNeeded(stepDelay: kotlin.time.Duration) {
		if (stepDelay > kotlin.time.Duration.ZERO) kotlinx.coroutines.delay(stepDelay.inWholeMilliseconds)
	}

	private fun Throwable.describe(): String =
		generateSequence(this) { it.cause }
			.joinToString(" <- ") { "${it.javaClass.simpleName}: ${it.message.orEmpty()}" }
			.take(400)

	private fun writeTsv(file: File, results: List<HealthAuditResult>) {
		file.writeText(
			buildString {
				appendLine(
					"source\ttitle\ttype\tdomain\tverdict\tstage\tlist_count\tchapters\tpages\tdetail\terror",
				)
				for (r in results) {
					appendLine(
						listOf(
							r.source,
							r.title,
							r.type,
							r.domain,
							r.verdict.name,
							r.stage,
							r.listCount.toString(),
							r.chapterCount.toString(),
							r.pageCount.toString(),
							r.detail.replace('\t', ' '),
							(r.error ?: "").replace('\t', ' ').replace('\n', ' '),
						).joinToString("\t"),
					)
				}
			},
		)
	}

	private fun writeMarkdown(file: File, results: List<HealthAuditResult>, total: Int, elapsedMs: Long) {
		file.writeText(
			buildString {
				appendLine("# 全源可用性审计")
				appendLine()
				appendLine("- 时间：${java.time.LocalDateTime.now()}")
				appendLine("- 源数量：$total，耗时：${elapsedMs / 1000}s")
				appendLine("- 分类：OK / EMPTY（空列表或空章节）/ AUTH / BLOCKED / NETWORK / PARSE / ERROR / TIMEOUT")
				appendLine()
				appendLine("| 源 | 标题 | 类型 | 结果 | 阶段 | 列表 | 章节 | 页面 | 详情 | 错误 |")
				appendLine("| --- | --- | --- | --- | --- | ---: | ---: | ---: | --- | --- |")
				for (r in results) {
					appendLine(
						"| ${r.source} | ${r.title.escapeMd()} | ${r.type} | ${r.verdict.name} | ${r.stage} | " +
							"${r.listCount} | ${r.chapterCount} | ${r.pageCount} | ${r.detail.escapeMd()} | " +
							"${(r.error ?: "").escapeMd()} |",
					)
				}
			},
		)
	}

	private fun printSummary(results: List<HealthAuditResult>, reportDir: File) {
		val byVerdict = results.groupBy { it.verdict }
		for ((verdict, group) in byVerdict) {
			println("${verdict.name} (${group.size}): ${group.joinToString(", ") { it.source }}")
		}
		println("报告：${reportDir.absolutePath}")
	}

	private fun String.escapeMd(): String = replace("|", "\\|").replace("\n", " ").take(300)

	private enum class Verdict {
		OK,
		EMPTY,
		AUTH,
		BLOCKED,
		NETWORK,
		PARSE,
		ERROR,
		TIMEOUT,
		UNAVAILABLE,
	}

	private enum class ProbeKind { IMAGE, VIDEO, EBOOK, NOVEL }

	private data class Probe(
		val ok: Boolean,
		val detail: String,
		val code: Int? = null,
		val contentType: String? = null,
	)

	private data class HealthAuditResult(
		val source: String,
		val title: String,
		val type: String,
		val domain: String = "",
		val verdict: Verdict,
		val stage: String,
		val listCount: Int = 0,
		val chapterCount: Int = 0,
		val pageCount: Int = 0,
		val detail: String = "",
		val error: String? = null,
	)

	private companion object {
		val ebookExtensions = setOf("epub", "pdf", "djvu", "fb2", "txt", "mobi", "azw3", "cbz", "cbr", "docx")
	}
}
