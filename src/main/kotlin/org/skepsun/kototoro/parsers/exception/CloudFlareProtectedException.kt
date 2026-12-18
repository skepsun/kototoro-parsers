package org.skepsun.kototoro.parsers.exception

import okio.IOException

/**
 * 站点要求先在浏览器中完成验证（Cloudflare、DDoS-Guard 等）。
 *
 * 宿主的 parser-host（iOS / 桌面）按类名识别该异常并折叠为 CHALLENGE_REQUIRED，
 * 再从 [url] 取得需要打开的验证页面；Android 则通过 cause 链保留的
 * InteractiveActionRequiredException 弹出内置浏览器验证入口。
 */
public class CloudFlareProtectedException @JvmOverloads constructor(
    public val url: String,
    cause: Throwable? = null,
) : IOException("Browser verification required: $url", cause)
