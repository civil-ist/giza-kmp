package mobi.giza.bridge

import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertFalse

class BridgeModelRedactionTest {

    @Test
    fun secretBearingBridgeModelsRedactPrivateMaterialInToString() {
        val privKeyCanary = "aa".repeat(32)
        val initPrivCanary = "bb".repeat(32)
        val encPrivCanary = "cc".repeat(32)
        val sigPrivCanary = "dd".repeat(32)
        val r1Canary = "ee".repeat(32)
        val r2Canary = "ef".repeat(32)
        val shareCanary = "f0".repeat(32)
        val nonceCanary = "f1".repeat(32)
        val payloadCanary = "SECRET_UNSIGNED_PAYLOAD_55123"

        val config = BridgeProfileConfig(
            name = "agent",
            privateKeyHex = privKeyCanary,
            relays = listOf("wss://relay.twentyone.ist"),
            allowedUsersHex = setOf("11".repeat(32)),
            allowedGroupsHex = emptySet(),
            stateDir = Path.of("/tmp/bridge-test"),
        )
        val bundle = StoredKeyPackageBundle(
            eventId = "22".repeat(32),
            dTag = "slot-1",
            keyPackageTlsHex = "001122",
            initPrivateKeyHex = initPrivCanary,
            encryptionPrivateKeyHex = encPrivCanary,
            signaturePrivateKeyHex = sigPrivCanary,
            createdAt = 1L,
        )
        val dkg = StoredDkgSession(
            id = "33".repeat(32),
            transport = BridgeFrostTransportKind.MARMOT,
            chatRoomId = "44".repeat(32),
            coordinatorPubkey = "11".repeat(32),
            threshold = 2,
            participants = listOf("11".repeat(32), "55".repeat(32)),
            hostPublicKey = "02" + "66".repeat(32),
            round1Random = r1Canary,
            round2AuxRandom = r2Canary,
            secretShare = shareCanary,
        )
        val frostItem = StoredFrostItem(
            eventId = "77".repeat(32),
            unsignedEventJson = "{\"content\":\"$payloadCanary\"}",
            nonceRandom = nonceCanary,
        )
        val storedMessageCanary = "SECRET_CHAT_HISTORY_PLAINTEXT_99182"
        val storedMessage = BridgeStoredMessage(
            roomId = "44".repeat(32),
            routingId = "44".repeat(32),
            isDm = false,
            eventId = "88".repeat(32),
            senderPubkey = "11".repeat(32),
            createdAt = 1_700_000_000L,
            text = storedMessageCanary,
        )
        val outboundPublish = StoredOutboundPublish(
            eventId = "99".repeat(32),
            eventJson = "{}",
            relays = listOf("wss://relay.twentyone.ist"),
            historyMessage = storedMessage,
        )

        val rendered = listOf(config, bundle, dkg, frostItem, storedMessage, outboundPublish)
            .joinToString("\n") { it.toString() }
        for (canary in listOf(
            privKeyCanary,
            initPrivCanary,
            encPrivCanary,
            sigPrivCanary,
            r1Canary,
            r2Canary,
            shareCanary,
            nonceCanary,
            payloadCanary,
            storedMessageCanary,
        )) {
            assertFalse(rendered.contains(canary, ignoreCase = true), "Canary leaked in bridge toString(): $canary")
        }
    }
}
