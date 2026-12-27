package mobi.giza.compose.ui.composable

import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.GroupKeyState
import mobi.giza.compose.database.model.GroupSignedEvent
import mobi.giza.compose.nostr.GroupNostrProfile
import mobi.giza.compose.nostr.GroupPost
import mobi.giza.compose.nostr.GroupRelay
import mobi.giza.compose.nostr.GroupRelayList
import mobi.giza.compose.nostr.GroupRelaySet
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.quartz.nip01Core.metadata.MetadataEvent
import com.vitorpamplona.quartz.nip01Core.metadata.UserMetadata
import com.vitorpamplona.quartz.nip10Notes.TextNoteEvent
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import kotlin.time.Instant

/**
 * One group, for the screens that show it.
 *
 * Everything here is built rather than read out of a signed event, and these
 * tests are about the screens rather than about signatures -- so nothing here
 * verifies, and none of the keys derive.
 */
internal object GroupSignedWorkFixtures {

    val chatRoomId = "d4c3b2a1".repeat(8)

    val activeUserPublicKey = "a".repeat(64)

    /** The room, as this device names it. */
    fun localChatRoom(mlsGroupState: String? = "state") = LocalChatRoom(
        chatRoom = ChatRoom(
            id = chatRoomId,
            userPublicKey = activeUserPublicKey,
            subject = "Translation room",
            description = "A group translating hard books.",
            initialGiftWrapPayloadId = "sdfaer",
            mlsGroupState = mlsGroupState
        )
    )

    /**
     * A key state, so the signing key row is on the group's screen. Not a real
     * key: nothing here derives.
     */
    val groupKeyState = GroupKeyState(
        chatRoomId = chatRoomId,
        dkgSessionId = "c".repeat(64),
        thresholdPublicKey = "02".padEnd(66, 'a'),
        derivationPath = "m/9420/0/0",
        announcedBy = chatRoomId,
        announcedAt = Instant.fromEpochSeconds(1_700_000_000)
    )

    /** The group's nostr profile. docs/group-nostr-profile-and-posts.md. */
    val profile = GroupNostrProfile(
        signedEvent = GroupSignedEvent(
            id = "e".repeat(64),
            chatRoomId = chatRoomId,
            publicKey = chatRoomId,
            kind = MetadataEvent.KIND,
            tags = emptyArray(),
            content = "",
            signature = "f".repeat(128),
            createdAt = Instant.fromEpochSeconds(1_700_000_000)
        ),
        metadata = UserMetadata().apply {
            displayName = "Translation collective"
            about = "A group translating hard books into Sesotho."
            nip05 = "group@example.com"
        }
    )

    /** One of the group's posts, at [createdAt]. */
    /**
     * Two agreed sets and two absences, which is the only fixture that exercises
     * the three things a relay row can say: a list, "not set yet", and "no
     * relays". Ported from Curare.
     */
    fun signedRelayLists(): List<GroupRelayList> = GroupRelaySet.entries.map { set ->
        when (set) {
            GroupRelaySet.General -> GroupRelayList(
                set = set,
                signedEvent = relaySignedEvent(set),
                relays = listOf(GroupRelay(RelayUrlNormalizer.normalize("wss://relay.one.example")))
            )
            // Agreed and empty: the group withdrew its list rather than never
            // having had one.
            GroupRelaySet.Blocked -> GroupRelayList(
                set = set,
                signedEvent = relaySignedEvent(set),
                relays = emptyList()
            )
            else -> GroupRelayList(set = set, signedEvent = null, relays = emptyList())
        }
    }

    fun relaySignedEvent(set: GroupRelaySet) = GroupSignedEvent(
        id = "a" + set.kind.toString().padStart(5, '0') + "0".repeat(58),
        chatRoomId = chatRoomId,
        publicKey = chatRoomId,
        kind = set.kind,
        tags = emptyArray(),
        content = "",
        signature = "f".repeat(128),
        createdAt = Instant.fromEpochSeconds(1_700_000_000)
    )

    fun post(content: String, createdAt: Long) = GroupPost(
        signedEvent = GroupSignedEvent(
            id = createdAt.toString().padStart(64, 'b'),
            chatRoomId = chatRoomId,
            publicKey = chatRoomId,
            kind = TextNoteEvent.KIND,
            tags = emptyArray(),
            content = content,
            signature = "f".repeat(128),
            createdAt = Instant.fromEpochSeconds(createdAt)
        )
    )
}
