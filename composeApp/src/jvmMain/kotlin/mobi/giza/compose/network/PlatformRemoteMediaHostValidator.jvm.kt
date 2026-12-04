package mobi.giza.compose.network

import java.net.InetAddress

internal actual fun isRemoteMediaHostResolvablePublic(host: String): Boolean {
    if (RemoteMediaPolicy.isDisallowedLocalOrPrivateHost(host)) return false
    val addresses = try {
        InetAddress.getAllByName(host)
    } catch (_: Exception) {
        return false
    }
    if (addresses.isEmpty()) return false
    return addresses.all { addr ->
        !addr.isAnyLocalAddress &&
            !addr.isLoopbackAddress &&
            !addr.isLinkLocalAddress &&
            !addr.isSiteLocalAddress &&
            !addr.isMulticastAddress &&
            !RemoteMediaPolicy.isDisallowedLocalOrPrivateHost(addr.hostAddress.substringBefore('%'))
    }
}
