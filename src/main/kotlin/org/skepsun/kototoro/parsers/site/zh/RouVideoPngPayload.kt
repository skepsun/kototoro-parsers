package org.skepsun.kototoro.parsers.site.zh

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.InflaterInputStream

/**
 * 肉视频的 HLS 播放列表与分片都被站点包进了「假 PNG」：响应是 `image/png`，
 * 真实内容放在自定义的 `roUd` 数据块里（站点前端播放器 `v._id.index` 里的 `Vt()` 就是这么拆的）。
 *
 * - `/api/hls/{id}` 302 到 `…/index.png`，其 `roUd` 块解出来是 m3u8 文本；
 * - m3u8 里的每个分片 `…/C-000.png` 同样是 PNG 包装，`roUd` 块解出来是 MPEG-TS（首字节 0x47）。
 *
 * 块格式：`[1 字节标志][负载]`，标志位 bit0 为 1 表示负载经 zlib(deflate) 压缩。
 * 这只是传输封装，没有密钥也不涉及权限校验，所以放在响应链里对播放器透明还原。
 *
 * 只处理路径含 `/hls/` 的请求：封面等普通图片不会被误拆；
 * 判定同时要求 PNG 魔数 + `roUd` 块，缺任何一项都原样透传。
 */
internal object RouVideoPngPayload {

    private const val PAYLOAD_CHUNK = "roUd"
    private const val FLAG_DEFLATE = 1
    private const val MAX_PAYLOAD_BYTES = 64 * 1024 * 1024

    private val PNG_SIGNATURE = byteArrayOf(
        0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a,
    )

    fun isHlsRequest(path: String): Boolean = path.contains("/hls/")

    fun decodeResponse(response: Response): Response {
        if (!response.isSuccessful || !isHlsRequest(response.request.url.encodedPath)) {
            return response
        }
        val body = response.body ?: return response
        val raw = body.bytes()
        val payload = extract(raw)
        val data = payload ?: raw
        val type = if (payload == null) body.contentType() else detectMediaType(payload).toMediaType()
        return response.newBuilder()
            .removeHeader("Content-Encoding")
            .removeHeader("Content-Length")
            .header("Content-Type", (type ?: "application/octet-stream".toMediaType()).toString())
            .body(data.toResponseBody(type))
            .build()
    }

    /** 取出 `roUd` 块里的真实负载；不是 PNG、没有该块或块损坏时返回 null。 */
    fun extract(data: ByteArray): ByteArray? {
        if (data.size < PNG_SIGNATURE.size || !data.copyOfRange(0, PNG_SIGNATURE.size).contentEquals(PNG_SIGNATURE)) {
            return null
        }
        var pos = PNG_SIGNATURE.size
        while (pos + CHUNK_HEADER_SIZE <= data.size) {
            val length = readUInt32(data, pos)
            val type = String(data, pos + 4, 4, Charsets.ISO_8859_1)
            val start = pos + CHUNK_HEADER_SIZE
            if (length > data.size - start) {
                return null
            }
            if (type == PAYLOAD_CHUNK) {
                if (length < 1) return null
                val end = start + length.toInt()
                val flag = data[start].toInt() and 0xff
                val payload = data.copyOfRange(start + 1, end)
                return if (flag and FLAG_DEFLATE != 0) inflate(payload) else payload
            }
            // 数据长度 + 4 字节 CRC
            val next = start.toLong() + length + CRC_SIZE
            if (next > data.size) return null
            pos = next.toInt()
        }
        return null
    }

    fun detectMediaType(payload: ByteArray): String = when {
        payload.size >= 7 && String(payload, 0, 7, Charsets.ISO_8859_1) == "#EXTM3U" ->
            "application/vnd.apple.mpegurl"
        payload.isNotEmpty() && payload[0] == TS_SYNC_BYTE -> "video/mp2t"
        else -> "application/octet-stream"
    }

    private fun inflate(payload: ByteArray): ByteArray? = try {
        InflaterInputStream(ByteArrayInputStream(payload)).use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                out.write(buffer, 0, read)
                if (out.size() > MAX_PAYLOAD_BYTES) return null
            }
            out.toByteArray()
        }
    } catch (_: IOException) {
        null
    }

    private fun readUInt32(data: ByteArray, offset: Int): Long =
        ((data[offset].toLong() and 0xff) shl 24) or
            ((data[offset + 1].toLong() and 0xff) shl 16) or
            ((data[offset + 2].toLong() and 0xff) shl 8) or
            (data[offset + 3].toLong() and 0xff)

    private const val CHUNK_HEADER_SIZE = 8
    private const val CRC_SIZE = 4
    private const val BUFFER_SIZE = 16 * 1024
    private const val TS_SYNC_BYTE: Byte = 0x47
}
