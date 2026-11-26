package org.skepsun.kototoro.parsers.site.zh

import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentSourceParser
import org.skepsun.kototoro.parsers.model.ContentParserSource
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.site.iyf.IyfApiParser

/**
 * 酷番（原爱壹帆）主站，影视为主。
 * 数据来自 `m10.kubb.tv` 的签名 JSON 接口。
 */
@ContentSourceParser("KUBB", "酷番", "zh", type = ContentType.VIDEO)
internal class Kubb(context: ContentLoaderContext) : IyfApiParser(
	context = context,
	source = ContentParserSource.KUBB,
	cinema = 1,
	pageSize = 24,
) {

	override val defaultDomain: String = "www.kubb.tv"
}
