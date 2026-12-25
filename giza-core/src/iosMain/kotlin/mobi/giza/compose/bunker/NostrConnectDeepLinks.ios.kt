package mobi.giza.compose.bunker

/** Called by SwiftUI `onOpenURL` / UIKit when iOS delivers a `nostrconnect://` URL to Giza. */
fun onNostrConnectUrl(url: String) {
    NostrConnectDeepLinks.received(url)
}
