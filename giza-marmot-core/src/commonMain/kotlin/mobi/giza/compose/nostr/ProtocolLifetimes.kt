package mobi.giza.compose.nostr

object ProtocolLifetimes {
    const val MINUTE: Long = 60L
    const val HOUR: Long = 60 * MINUTE
    const val DAY: Long = 24 * HOUR

    const val SIGNING_FLOOR: Long = DAY
    const val CEREMONY_FLOOR: Long = 7 * DAY
    const val WRAP_SLACK: Long = 2 * DAY
}
