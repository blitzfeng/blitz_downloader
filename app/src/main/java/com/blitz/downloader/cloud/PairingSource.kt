package com.blitz.downloader.cloud

import com.blitz.core.cloud.safeId
import com.blitzfeng.core.pairing.Candidate
import com.blitzfeng.core.pairing.siteRoot

internal class PairingSource(val site: String?, val library: String, private val generation: String) {
    fun prepare(latest: Config?, address: String, user: String, password: String): Candidate {
        val current = project(latest)
        if (latest == null || current == null || current.generation != generation ||
            current.library != library || current.site != site) throw Problem("备份配置已变化，请重新扫码")
        if (latest.account.user.trim().equals(user.trim(), true) || latest.account.password == password)
            throw Problem("请使用与备份账号、密码均不同的独立只读身份")
        if (siteRoot(address) == null || site != null && site != address) throw Problem("请核对 HTTPS 站点和代理路径")
        return Candidate(address, library, user.trim(), password)
    }

    companion object {
        fun project(config: Config?): PairingSource? {
            if (config == null || !safeId.matches(config.library)) return null
            val raw = config.account.address.removeSuffix("/")
            val root = if (raw.endsWith("/dav") && siteRoot(raw) != null)
                siteRoot(raw.removeSuffix("dav")) else null
            return PairingSource(root, config.library, config.generation)
        }
    }
}
