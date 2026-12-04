package mobi.giza.compose.network

internal actual fun isRemoteMediaHostResolvablePublic(host: String): Boolean =
    !RemoteMediaPolicy.isDisallowedLocalOrPrivateHost(host)
