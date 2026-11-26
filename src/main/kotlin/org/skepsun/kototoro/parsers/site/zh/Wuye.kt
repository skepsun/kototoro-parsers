package org.skepsun.kototoro.parsers.site.zh

import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentSourceParser
import org.skepsun.kototoro.parsers.model.ContentParserSource
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.site.iyf.IyfApiParser

/**
 * 午夜TV，酷番的成人分站（`cinema=2`，接口在 `api8.wuye.tv`）。
 */
@ContentSourceParser("WUYE", "午夜TV", "zh", type = ContentType.VIDEO)
internal class Wuye(context: ContentLoaderContext) : IyfApiParser(
	context = context,
	source = ContentParserSource.WUYE,
	cinema = 2,
	pageSize = 24,
) {

	override val defaultDomain: String = "www.wuye.tv"

	override val contentRating: ContentRating = ContentRating.ADULT
}
