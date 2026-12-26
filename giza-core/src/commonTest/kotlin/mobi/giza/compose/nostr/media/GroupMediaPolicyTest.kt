package mobi.giza.compose.nostr.media

import com.vitorpamplona.marmot.appComponents.BlobStoreEndpointV2
import com.vitorpamplona.marmot.appComponents.EncryptedMediaPolicyV2
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** "Allow peer-to-peer files" as the group's media policy says it. docs/p2p-media-webtorrent.md, D6. */
class GroupMediaPolicyTest {

    private val twoServers = EncryptedMediaPolicyV2(
        allowedLocatorKinds = listOf(MediaLocators.BLOSSOM_V1),
        defaultBlobEndpoints = listOf(
            BlobStoreEndpointV2(MediaLocators.BLOSSOM_V1, "https://b.example/"),
            BlobStoreEndpointV2(MediaLocators.BLOSSOM_V1, "https://a.example/"),
        ),
    )

    @Test
    fun `a new group starts with peer-to-peer files on - and Blossom behind them`() {
        val policy = GroupMediaPolicy.NEW_GROUP

        assertTrue(GroupMediaPolicy.allowsPeerToPeerFiles(policy))
        assertEquals(listOf(MediaLocators.WEBTORRENT_V1, MediaLocators.BLOSSOM_V1), policy.allowedLocatorKinds)
        assertEquals(EncryptedMediaPolicyV2.REFERENCE.defaultBlobEndpoints, policy.defaultBlobEndpoints)
        // Signed group state: its bytes have to be the canonical ones every peer decodes.
        assertEquals(policy, EncryptedMediaPolicyV2.decode(policy.encode()))
    }

    @Test
    fun `a new group's plan sends the file by torrent - with no Blossom copy unless the chat has a server`() {
        assertEquals(AttachmentPlan(torrent = true, blossomServer = null), AttachmentPlans.forGroup(GroupMediaPolicy.NEW_GROUP, chatServer = null))
    }

    @Test
    fun `a group with no media policy does not allow them`() {
        assertFalse(GroupMediaPolicy.allowsPeerToPeerFiles(null))
        assertFalse(GroupMediaPolicy.allowsPeerToPeerFiles(EncryptedMediaPolicyV2.REFERENCE))
    }

    @Test
    fun `turning them on keeps the servers and their order`() {
        val on = GroupMediaPolicy.withPeerToPeerFiles(twoServers, allowed = true)

        assertEquals(listOf(MediaLocators.WEBTORRENT_V1, MediaLocators.BLOSSOM_V1), on.allowedLocatorKinds)
        assertEquals(twoServers.defaultBlobEndpoints, on.defaultBlobEndpoints)
    }

    @Test
    fun `turning them off takes only the torrent kind away`() {
        val off = GroupMediaPolicy.withPeerToPeerFiles(GroupMediaPolicy.withPeerToPeerFiles(twoServers, true), allowed = false)

        assertEquals(twoServers, off)
        assertFalse(GroupMediaPolicy.allowsPeerToPeerFiles(off))
    }

    @Test
    fun `a group with no policy starts from the reference one`() {
        assertEquals(
            EncryptedMediaPolicyV2.REFERENCE.copy(allowedLocatorKinds = listOf(MediaLocators.WEBTORRENT_V1, MediaLocators.BLOSSOM_V1)),
            GroupMediaPolicy.withPeerToPeerFiles(null, allowed = true),
        )
        assertEquals(EncryptedMediaPolicyV2.REFERENCE, GroupMediaPolicy.withPeerToPeerFiles(null, allowed = false))
    }

    @Test
    fun `a policy that already says so is left alone - and there is nothing to commit`() {
        val on = GroupMediaPolicy.NEW_GROUP
        assertSame(on, GroupMediaPolicy.withPeerToPeerFiles(on, allowed = true))
        assertNull(GroupMediaPolicy.change(on, allowed = true))
        assertNull(GroupMediaPolicy.change(twoServers, allowed = false))
        assertNull(GroupMediaPolicy.change(null, allowed = false))
        assertContentEquals(GroupMediaPolicy.withPeerToPeerFiles(twoServers, true).encode(), GroupMediaPolicy.change(twoServers, allowed = true))
    }
}
