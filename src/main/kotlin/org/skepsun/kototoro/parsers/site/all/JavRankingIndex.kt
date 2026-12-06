package org.skepsun.kototoro.parsers.site.all

import org.json.JSONArray

/**
 * `/{locale}/filter-index.json` 的列式内存模型。
 *
 * 站点没有任何服务端接口：探索页、筛选、排序和搜索全部由浏览器在同一个约 15 MB 的
 * `filter-index.json` 上完成（`cols` 定义了每一行的字段顺序）。整份 JSON 交给 `JSONObject`
 * 会占用 130 MB 以上，这里改为一次扫描并只保留列表渲染需要的列（分类 id 用扁平 IntArray
 * 存，65 003 条索引最终常驻约 10 MB）。
 */
internal class JavRankingIndex(
	val categories: List<Category>,
	val size: Int,
	private val ids: IntArray,
	private val codes: Array<String>,
	private val titles: Array<String>,
	private val scores: IntArray,
	private val scopes: ByteArray,
	private val covers: Array<String?>,
	/** 发售日，打包成 `yyyyMMdd`，0 表示未知 */
	private val dates: IntArray,
	/** bit0 = 中文字幕，bit1 = LTX 破解 */
	private val flags: ByteArray,
	private val categoryIds: IntArray,
	private val categoryOffsets: IntArray,
) {

	val categoriesById: Map<Int, Category> = categories.associateBy { it.id }

	/** 索引里 `id -> 行号` 的映射，供详情与随机推荐反查。 */
	val positionsById: Map<Int, Int> by lazy {
		HashMap<Int, Int>(size * 2).also { map ->
			for (position in 0 until size) {
				map[ids[position]] = position
			}
		}
	}

	class Category(
		val id: Int,
		val name: String,
		val dimension: String,
	)

	fun idAt(index: Int): Int = ids[index]

	fun codeAt(index: Int): String = codes[index]

	fun titleAt(index: Int): String = titles[index]

	fun scoreAt(index: Int): Int = scores[index]

	/** 0 = 有码, 1 = 无码, 2 = FC2 */
	fun scopeAt(index: Int): Int = scopes[index].toInt()

	fun coverAt(index: Int): String? = covers[index]

	fun dateAt(index: Int): Int = dates[index]

	fun yearAt(index: Int): Int = dates[index] / 10000

	fun hasSub(index: Int): Boolean = flags[index].toInt() and FLAG_SUB != 0

	fun hasLtx(index: Int): Boolean = flags[index].toInt() and FLAG_LTX != 0

	fun hasCategory(index: Int, categoryId: Int): Boolean {
		for (position in categoryOffsets[index] until categoryOffsets[index + 1]) {
			if (categoryIds[position] == categoryId) return true
		}
		return false
	}

	fun coverUrlAt(index: Int): String = covers[index] ?: "$STATIC_BASE/video/cover/${ids[index]}.webp"

	companion object {
		const val STATIC_BASE: String = "https://static.javranking.cc"
		internal const val FLAG_SUB: Int = 1
		internal const val FLAG_LTX: Int = 2
		const val SCOPE_CENSORED: Int = 0
		const val SCOPE_UNCENSORED: Int = 1
		const val SCOPE_FC2: Int = 2
	}
}

internal fun parseJavRankingIndex(json: String): JavRankingIndex {
	val categories = parseCategories(json)
	val videosStart = findArrayStart(json, "\"videos\"")
	require(videosStart >= 0) { "Malformed filter-index.json: missing videos array" }
	val ids = IntList(66000)
	val codes = ArrayList<String>(66000)
	val titles = ArrayList<String>(66000)
	val scores = IntList(66000)
	val scopes = ByteList(66000)
	val covers = ArrayList<String?>(66000)
	val dates = IntList(66000)
	val flags = ByteList(66000)
	val categoryIds = IntList(400000)
	val categoryOffsets = IntList(66002).apply { add(0) }

	var position = videosStart + 1
	while (position < json.length) {
		when (json[position]) {
			']' -> break
			'[' -> {
				val end = findArrayEnd(json, position)
				if (end < 0) break
				val row = runCatching { JSONArray(json.substring(position, end + 1)) }.getOrNull()
				if (row != null) {
					val id = row.optInt(0, -1)
					if (id >= 0) {
						ids.add(id)
						codes.add(row.optString(1))
						titles.add(row.optString(2))
						scores.add(row.optInt(3))
						scopes.add(row.optInt(4).toByte())
						covers.add(parseCover(row.opt(5)))
						dates.add(parseDate(row.optString(6)))
						var rowFlags = 0
						if (row.optInt(7) == 1) rowFlags = rowFlags or JavRankingIndex.FLAG_SUB
						if (row.optInt(8) == 1) rowFlags = rowFlags or JavRankingIndex.FLAG_LTX
						flags.add(rowFlags.toByte())
						val rowCategoryIds = row.optJSONArray(9)
						if (rowCategoryIds != null) {
							for (index in 0 until rowCategoryIds.length()) {
								val categoryId = rowCategoryIds.optInt(index, -1)
								if (categoryId >= 0) categoryIds.add(categoryId)
							}
						}
						categoryOffsets.add(categoryIds.size)
					}
				}
				position = end + 1
			}
			else -> position++
		}
	}
	return JavRankingIndex(
		categories = categories,
		size = ids.size,
		ids = ids.toArray(),
		codes = codes.toTypedArray(),
		titles = titles.toTypedArray(),
		scores = scores.toArray(),
		scopes = scopes.toArray(),
		covers = covers.toTypedArray(),
		dates = dates.toArray(),
		flags = flags.toArray(),
		categoryIds = categoryIds.toArray(),
		categoryOffsets = categoryOffsets.toArray(),
	)
}

/** 索引里 `cover` 为 1 表示走站点默认封面地址，其余情况可能是完整 URL。 */
private fun parseCover(value: Any?): String? = when (value) {
	is Number -> null
	is String -> value.takeIf { it.isNotEmpty() && it != "1" }
	else -> null
}

private fun parseDate(value: String): Int {
	// "2026-08-12" -> 20260812
	if (value.length < 10) return 0
	val year = value.substring(0, 4).toIntOrNull() ?: return 0
	val month = value.substring(5, 7).toIntOrNull() ?: return 0
	val day = value.substring(8, 10).toIntOrNull() ?: return 0
	return year * 10000 + month * 100 + day
}

private fun parseCategories(json: String): List<JavRankingIndex.Category> {
	val arrayStart = findArrayStart(json, "\"categories\"")
	if (arrayStart < 0) return emptyList()
	val end = findArrayEnd(json, arrayStart)
	if (end < 0) return emptyList()
	val array = JSONArray(json.substring(arrayStart, end + 1))
	return buildList(array.length()) {
		for (index in 0 until array.length()) {
			val item = array.optJSONObject(index) ?: continue
			val id = item.optInt("id", -1)
			val name = item.optString("name")
			if (id < 0 || name.isEmpty()) continue
			add(JavRankingIndex.Category(id, name, item.optString("dimension")))
		}
	}
}

/**
 * 找到 [key] 之后 `:` 之后的第一个 `[` 的下标。
 * 站点线上文件是单行 minified，但夹具与手工样本会带空格换行，这里统一跳过空白。
 */
private fun findArrayStart(json: String, key: String): Int {
	val keyStart = json.indexOf(key)
	if (keyStart < 0) return -1
	var index = keyStart + key.length
	while (index < json.length && json[index].isWhitespace()) index++
	if (index >= json.length || json[index] != ':') return -1
	index++
	while (index < json.length && json[index].isWhitespace()) index++
	if (index >= json.length || json[index] != '[') return -1
	return index
}

/** [start] 指向 `[`，返回与之配对的 `]` 的下标。 */
private fun findArrayEnd(json: String, start: Int): Int {
	var depth = 0
	var index = start
	while (index < json.length) {
		when (json[index]) {
			'"' -> {
				index = skipString(json, index)
				continue
			}
			'[' -> depth++
			']' -> {
				depth--
				if (depth == 0) return index
			}
		}
		index++
	}
	return -1
}

/** [start] 指向 `"`，返回配对引号之后的下标。 */
private fun skipString(json: String, start: Int): Int {
	var index = start + 1
	while (index < json.length) {
		when (json[index]) {
			'\\' -> index += 2
			'"' -> return index + 1
			else -> index++
		}
	}
	return index
}

internal class IntList(initialCapacity: Int) {

	private var data = IntArray(initialCapacity)
	var size: Int = 0
		private set

	fun add(value: Int) {
		if (size == data.size) data = data.copyOf(size * 2)
		data[size++] = value
	}

	fun toArray(): IntArray = data.copyOf(size)
}

internal class ByteList(initialCapacity: Int) {

	private var data = ByteArray(initialCapacity)
	var size: Int = 0
		private set

	fun add(value: Byte) {
		if (size == data.size) data = data.copyOf(size * 2)
		data[size++] = value
	}

	fun toArray(): ByteArray = data.copyOf(size)
}
