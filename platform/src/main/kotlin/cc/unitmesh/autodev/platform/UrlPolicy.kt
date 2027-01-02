package cc.unitmesh.autodev.platform

import java.net.Inet6Address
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
        resolvePublicHttp(url, allowPrivate)
    }

    fun resolvePublicHttp(url: String, allowPrivate: Boolean = false): List<InetAddress> {
        val uri = URI(url)
        require(uri.scheme == "http" || uri.scheme == "https") { "Only HTTP(S) URLs are allowed" }
        require(uri.host != null) { "URL host is required" }
        require(uri.userInfo == null) { "URL must not contain credentials" }
        val addresses = InetAddress.getAllByName(uri.host).toList()
        if (allowPrivate) return addresses
        val host = uri.host.lowercase()
        require(host != "localhost" && !host.endsWith(".localhost")) { "Private hosts are blocked" }
        for (address in addresses) {
            require(!isPrivateAddress(address)) { "Private network addresses are blocked" }
        }
        return addresses
    }

    fun isPrivateAddress(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress
        ) {
            return true
        }
        val bytes = address.address
        // Shared address space 100.64.0.0/10 is not covered by isSiteLocalAddress.
        if (bytes.size == 4 && bytes[0] == 100.toByte() && (bytes[1].toInt() and 0xc0) == 0x40) return true
        if (address is Inet6Address) {
            // Unique local addresses fc00::/7 are not covered by isSiteLocalAddress.
            if (bytes.size == 16 && (bytes[0].toInt() and 0xfe) == 0xfc) return true
        }
        return false
    }
}
