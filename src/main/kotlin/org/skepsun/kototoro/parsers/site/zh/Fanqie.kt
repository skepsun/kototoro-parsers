package org.skepsun.kototoro.parsers.site.zh

import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentSourceParser
import org.skepsun.kototoro.parsers.model.ContentParserSource
import org.skepsun.kototoro.parsers.model.ContentType

/**
 * 番茄动漫
 */
@ContentSourceParser(
    name = "FANQIE",
    title = "番茄动漫",
    locale = "zh",
    type = ContentType.VIDEO,
)
internal class Fanqie(
    context: ContentLoaderContext,
) : MxproCmsVideoParser(
    context = context,
    source = ContentParserSource.FANQIE,
    siteHost = "www.fqdm.cc",
) {
    override val addHeadersToVideo = mapOf(
        "referer" to "",
        "userAgent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
            "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/58.0.3029.110 Safari/537.3",
    )
}
