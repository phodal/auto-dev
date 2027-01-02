package cc.unitmesh.autodev.platform

import java.net.InetAddress
import java.net.URI

/** Reject loopback, link-local, and private targets unless the caller explicitly allows them. */
object UrlPolicy {
    fun checkPublicHttp(url: String, allowPrivate: Boolean = false) {
        val uri = URI(url)
        require(uri.scheme == "http" || uri.scheme == "https") { "Only HTTP(S) URLs are allowed" }
        require(uri.host != null) { "URL host is required" }
        require(uri.userInfo == null) { "URL must not contain credentials" }
        if (allowPrivate) return
        val host = uri.host.lowercase()
        require(host != "localhost" && !host.endsWith(".localhost")) { "Private hosts are blocked" }
        val addresses = InetAddress.getAllByName(uri.host)
        for (address in addresses) {
            require(!address.isAnyLocalAddress && !address.isLoopbackAddress && !address.isLinkLocalAddress &&
                !address.isSiteLocalAddress && !address.isMulticastAddress) {
                "Private network addresses are blocked"
            }
        }
    }
}
