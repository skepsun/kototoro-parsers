@file:JvmName("WpScriptUtils")

package org.skepsun.kototoro.parsers.util

import org.jsoup.nodes.Document

/**
 * WP-Script 主题（CosXplay、XAnimu 等）在搜索无命中时的表现：
 * 页面照旧渲染一张「推荐/热门」卡片网格，只有顶部标题的数字会变成 0
 * （`huge tits Porn (0 Videos)`），并且 WordPress 会给 `<body>` 加上 `search-no-results`。
 *
 * 这些卡片与关键词无关，当成搜索结果返回就会表现为「换什么关键词都是同一批」，
 * 因此这里只做判定，由调用方返回空列表。
 *
 * 两个信号都用，命中任一即认为无结果；两个都读不到时返回 false，保持原有行为不额外过滤。
 */
public fun Document.wpScriptSearchHasNoHits(): Boolean {
	if (body()?.hasClass("search-no-results") == true) {
		return true
	}
	return wpScriptSearchHitCount() == 0
}

/**
 * 搜索结果顶部标题里的命中总数，例如 `huge tits Porn (299 Videos)`、`(1,299 Videos)`。
 * 读不到返回 null。
 */
public fun Document.wpScriptSearchHitCount(): Int? {
	val header = selectFirst("h1")?.text() ?: return null
	val raw = WP_SCRIPT_HIT_COUNT.find(header)?.groupValues?.get(1) ?: return null
	return raw.replace(",", "").toIntOrNull()
}

// 线上真实形态是 `(299 Videos)`，个别模板会省掉括号，所以括号与 Video/Videos 都放宽
private val WP_SCRIPT_HIT_COUNT = Regex("""(\d[\d,]*)\s*Videos?""")
