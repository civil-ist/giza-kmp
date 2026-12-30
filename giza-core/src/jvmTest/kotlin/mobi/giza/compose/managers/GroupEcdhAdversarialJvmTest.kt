package mobi.giza.compose.managers

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip44Encryption.Nip44v2
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.Crypto
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.bitcoin.PublicKey
import fr.acinq.bitcoin.crypto.frost.Frost
import fr.acinq.bitcoin.crypto.frost.KeyMaterial
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.cryptography.threshold.Dleq
import mobi.giza.compose.cryptography.threshold.EcdhPartial
import mobi.giza.compose.cryptography.threshold.NpubTweak
import mobi.giza.compose.cryptography.threshold.ThresholdEcdh
import mobi.giza.compose.database.model.GroupEcdhRound
import mobi.giza.compose.database.model.GroupEcdhRoundState
import mobi.giza.compose.database.model.KeyShareGeneration
import mobi.giza.compose.database.model.KeyShareMember
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.model.types.ShareGenerationState
import mobi.giza.compose.database.model.types.ShareStanding
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.groupdm.AdminSeal
import mobi.giza.compose.nostr.groupdm.EcdhPurpose
import mobi.giza.compose.nostr.groupdm.GroupEcdhEvents
import mobi.giza.compose.nostr.groupdm.GroupEcdhPayload

class GroupEcdhAdversarialJvmTest {
    private val net = GroupDmNetwork(n = 4, t = 2)
    private val a get() = net.devices[0]
    private val b get() = net.devices[1]
    private val c get() = net.devices[2]
    private val d get() = net.devices[3]
    private val aux = ByteArray(32) { 0x5a }
    private var wireSequence = 0

    @BeforeTest
    fun setUp() = runBlocking {
        wireSequence = 0
        net.admins = net.members.take(3).toSet()
        net.install()
        net.all()
        Unit
    }

    @AfterTest
    fun tearDown() = net.close()

    private fun peer(label: String) =
        KeyPair(privKey = Crypto.sha256("group-ecdh-adversarial/$label".encodeToByteArray()))

    private fun evidence(peer: KeyPair): Event =
        NostrSignerSync(peer).sign(1_700_000_000, 0, emptyArray(), "evidence")

    private fun point(peer: KeyPair): PublicKey = ThresholdEcdh.pointOf(peer.pubKey.toHexKey())!!

    private fun recipientItem(
        device: GroupDmNetwork.Device,
        peer: KeyPair,
        evidence: Event = evidence(peer),
        generation: Int = 0,
        proofId: Int = net.idOf[device.index],
    ): GroupEcdhPayload.Item {
        val id = net.idOf[device.index]
        val share = net.keyMaterial.secretShares[id]
        val p = point(peer)
        val partial = EcdhPartial.compute(share, p)
        val proof = Dleq.prove(
            share,
            net.keyMaterial.publicShares[id],
            p,
            partial,
            Dleq.context(net.roomId, generation, proofId, EcdhPurpose.RECIPIENT),
            aux,
        )
        return GroupEcdhPayload.Item(
            point = peer.pubKey.toHexKey(),
            purpose = EcdhPurpose.RECIPIENT,
            evidence = evidence,
            partial = partial,
            proof = proof,
        )
    }

    private suspend fun deliver(
        from: GroupDmNetwork.Device,
        to: GroupDmNetwork.Device,
        payload: GroupEcdhPayload,
    ): MarmotInnerEvent = deliverEncoded(from, to, payload.encode())

    private suspend fun deliverEncoded(
        from: GroupDmNetwork.Device,
        to: GroupDmNetwork.Device,
        encoded: String,
    ): MarmotInnerEvent {
        val sequence = ++wireSequence
        val sealed = AdminSeal.seal(
            encoded,
            ChillDkgRitualManager.deriveHostSecretKey(from.privateKey),
            listOf(net.hostKeys[to.index]),
        )
        val event = MarmotInnerEvent(
            id = sequence.toString(16).padStart(64, '0'),
            publicKey = from.publicKey,
            kind = GroupEcdhEvents.PARTIALS,
            createdAt = Instant.fromEpochSeconds(1_700_000_000L + sequence),
            tags = GroupEcdhEvents.partialsTags(sealed),
            content = sealed.content,
            chatRoomId = net.roomId,
        )
        net.deliver(event, to)
        return event
    }

    private fun roundId(peer: KeyPair, generation: Int = 0) =
        GroupEcdhPayload.roundId(net.roomId, generation, peer.pubKey.toHexKey(), EcdhPurpose.RECIPIENT)

    private fun expectedKey(peer: KeyPair) =
        Nip44v2().computeConversationKey(peer.privKey!!, net.roomId.hexToByteArray()).toHex()

    private fun flipped(value: ByteVector32) = ByteVector32(
        value.toByteArray().also { it[0] = (it[0].toInt() xor 1).toByte() },
    )

    @Test
    fun `tampered DLEQ challenges and responses are rejected`() {
        val p = point(peer("dleq-tamper"))
        val id = net.idOf[0]
        val share = net.keyMaterial.secretShares[id]
        val partial = EcdhPartial.compute(share, p)
        val context = Dleq.context(net.roomId, 0, id, EcdhPurpose.RECIPIENT)
        val proof = Dleq.prove(share, net.keyMaterial.publicShares[id], p, partial, context, aux)
        val y = net.keyMaterial.publicShares[id]

        assertTrue(Dleq.verify(y, p, partial, context, proof))
        assertFalse(Dleq.verify(y, p, partial, context, proof.copy(c = flipped(proof.c))), "challenge")
        assertFalse(Dleq.verify(y, p, partial, context, proof.copy(z = flipped(proof.z))), "response")
    }

    @Test
    fun `a proof replayed against another peer room generation or purpose is rejected`() {
        val p = point(peer("replay-original"))
        val id = net.idOf[0]
        val share = net.keyMaterial.secretShares[id]
        val partial = EcdhPartial.compute(share, p)
        val context = Dleq.context(net.roomId, 0, id, EcdhPurpose.RECIPIENT)
        val proof = Dleq.prove(share, net.keyMaterial.publicShares[id], p, partial, context, aux)
        val y = net.keyMaterial.publicShares[id]

        assertFalse(Dleq.verify(y, point(peer("replay-other")), partial, context, proof), "another peer")
        assertFalse(Dleq.verify(y, p, partial, Dleq.context("b".repeat(64), 0, id), proof), "another room")
        assertFalse(Dleq.verify(y, p, partial, Dleq.context(net.roomId, 1, id, EcdhPurpose.RECIPIENT), proof), "another generation")
        assertFalse(Dleq.verify(y, p, partial, Dleq.context(net.roomId, 0, id, EcdhPurpose.WRAP), proof), "another purpose")
    }

    private fun dealer(seed: Int): Pair<PrivateKey, KeyMaterial> {
        val secret = PrivateKey(Crypto.sha256("threshold-ecdh/$seed".encodeToByteArray()))
        return secret to Frost.trustedDealerKeygen(secret, 4, 2)
    }

    private fun wholeSecret(secret: PrivateKey, keys: KeyMaterial): Pair<PrivateKey, List<Boolean>> {
        val derived = SharedKeyDerivation.derive(keys.thresholdPublicKey.value.toByteArray().toHex())
        var q = keys.thresholdPublicKey
        var negate = false
        var b: PrivateKey? = null
        val parities = mutableListOf<Boolean>()
        derived.tweaks.forEach { tweak ->
            parities += q.isEven()
            val tau = PrivateKey(tweak)
            if (q.isOdd()) {
                q = -q
                negate = !negate
                b = b?.let { -it }
            }
            q += tau.publicKey()
            b = b?.let { it + tau } ?: tau
        }
        val whole = (if (negate) -secret else secret) + b!!
        assertEquals(derived.publicKey, whole.publicKey().xOnly())
        return whole to parities
    }

    @Test
    fun `odd and even Y tweaks give standard NIP44 keys across multiple tweaks`() {
        val seenParities = mutableSetOf<Pair<Int, Boolean>>()
        (1..40).forEach { seed ->
            val (secret, keys) = dealer(seed)
            val (whole, parities) = wholeSecret(secret, keys)
            val tweak = NpubTweak.of(keys.thresholdPublicKey)
            val other = PrivateKey(Crypto.sha256("group-ecdh-adversarial/peer/$seed".encodeToByteArray()))
            val p = other.publicKey()
            val expected = Nip44v2().computeConversationKey(whole.value.toByteArray(), p.xOnly().value.toByteArray())
            val partials = listOf(0, 1).associateWith { EcdhPartial.compute(keys.secretShares[it], p) }
            val actual = ThresholdEcdh.conversationKey(ThresholdEcdh.combine(partials, tweak, p))

            assertTrue(parities.size > 1)
            parities.forEachIndexed { step, even -> seenParities += step to even }
            assertContentEquals(expected, actual, "seed $seed")
            val derived = SharedKeyDerivation.derive(keys.thresholdPublicKey.value.toByteArray().toHex())
            assertContentEquals(
                expected,
                Nip44v2().computeConversationKey(other.value.toByteArray(), derived.publicKey.value.toByteArray()),
                "sender side, seed $seed",
            )
        }
        val expectedParities = seenParities.map { it.first }.toSet()
            .flatMap { step -> listOf(step to false, step to true) }
            .toSet()
        assertEquals(expectedParities, seenParities)
    }

    @Test
    fun `malformed off-curve zero and invalid-length peer keys are rejected`() {
        listOf(
            "",
            "0",
            "g".repeat(64),
            "00".repeat(32),
            "0".repeat(63) + "5",
            "02" + "00".repeat(32),
        ).forEach { assertNull(ThresholdEcdh.pointOf(it), it) }
    }

    @Test
    fun `invalid peer points neither store rounds nor emit partials`(): Unit = runBlocking {
        val template = recipientItem(a, peer("invalid-template"))
        listOf("00".repeat(32), "0".repeat(63) + "5").forEach { badPoint ->
            val item = GroupEcdhPayload.Item(
                point = badPoint,
                purpose = EcdhPurpose.WRAP,
                ref = "f".repeat(64),
                partial = template.partial,
                proof = template.proof,
            )
            deliverEncoded(a, b, GroupEcdhPayload(0, net.idOf[0], listOf(item)).encode())
        }

        assertTrue(b.db.groupDmDao().getAllOpenRounds().isEmpty())
        assertTrue(net.outbox(b, listOf(GroupEcdhEvents.PARTIALS)).isEmpty())
        assertTrue(b.db.groupDmDao().getConversationKeys(net.roomId).isEmpty())
    }

    @Test
    fun `missing and forged recipient evidence produce no partial`(): Unit = runBlocking {
        val missingPeer = peer("missing-evidence")
        val missing = GroupEcdhManager.open(
            a.db,
            a.context()!!,
            missingPeer.pubKey.toHexKey(),
            EcdhPurpose.RECIPIENT,
        )
        val forgedPeer = peer("forged-evidence")
        val signed = evidence(forgedPeer)
        val forged = Event(
            signed.id,
            signed.pubKey,
            signed.createdAt,
            signed.kind,
            signed.tags,
            signed.content + "tampered",
            signed.sig,
        )
        val refused = GroupEcdhManager.open(
            a.db,
            a.context()!!,
            forgedPeer.pubKey.toHexKey(),
            EcdhPurpose.RECIPIENT,
            evidence = forged,
        )

        listOf(missing, refused).forEach { round ->
            assertEquals(GroupEcdhRoundState.OPEN, round.state)
            assertNull(round.partialSentAt)
            assertTrue(a.db.groupDmDao().getPartials(round.id).isEmpty())
        }
        assertTrue(net.outbox(a, listOf(GroupEcdhEvents.PARTIALS)).isEmpty())
    }

    @Test
    fun `a partial replayed under another purpose cannot complete an existing round`(): Unit = runBlocking {
        val peer = peer("purpose-replay")
        val evidence = evidence(peer)
        GroupEcdhManager.open(a.db, a.context()!!, peer.pubKey.toHexKey(), EcdhPurpose.RECIPIENT, evidence = evidence)
        GroupEcdhManager.open(b.db, b.context()!!, peer.pubKey.toHexKey(), EcdhPurpose.RECIPIENT, evidence = evidence)
        val honest = recipientItem(c, peer, evidence)
        val relabelled = GroupEcdhPayload.Item(
            point = honest.point,
            purpose = EcdhPurpose.WRAP,
            ref = "f".repeat(64),
            partial = honest.partial,
            proof = honest.proof,
        )

        deliver(c, b, GroupEcdhPayload(0, net.idOf[2], listOf(relabelled)))

        val id = roundId(peer)
        assertNull(
            b.db.groupDmDao().getPartials(id).firstOrNull { it.participantId == net.idOf[2] },
            "a purpose mismatch must not be filed under the existing recipient round",
        )
        assertEquals(GroupEcdhRoundState.OPEN, b.db.groupDmDao().getRound(id)!!.state)
        assertNull(b.db.groupDmDao().getConversationKey(net.roomId, peer.pubKey.toHexKey()))
    }

    @Test
    fun `valid requests from a non-admin and a removed admin are ignored`(): Unit = runBlocking {
        assertNull(d.context())
        val nonAdminPeer = peer("active-non-admin")
        val nonAdminItem = recipientItem(d, nonAdminPeer)
        deliver(d, a, GroupEcdhPayload(0, net.idOf[3], listOf(nonAdminItem)))
        assertNull(a.db.groupDmDao().getRound(roundId(nonAdminPeer)))

        net.admins = setOf(net.members[0], net.members[1])
        assertNull(c.context())
        val removedPeer = peer("active-removed-admin")
        val removedItem = recipientItem(c, removedPeer)
        deliver(c, a, GroupEcdhPayload(0, net.idOf[2], listOf(removedItem)))
        assertNull(a.db.groupDmDao().getRound(roundId(removedPeer)))
        assertTrue(net.outbox(a, listOf(GroupEcdhEvents.PARTIALS)).isEmpty())
    }

    @Test
    fun `duplicate partials at one participant index do not satisfy threshold two`(): Unit = runBlocking {
        val sender = peer("duplicate-partials")
        val wrap = net.wrapFrom(sender, "duplicate")
        net.ledger(a, wrap)
        GroupEcdhManager.open(a.db, a.context()!!, wrap.pubKey, EcdhPurpose.WRAP, ref = wrap.id)
        val queued = net.outbox(a).single { it.kind == GroupEcdhEvents.PARTIALS }

        net.deliver(queued, b)
        net.deliver(queued, b)

        val id = GroupEcdhPayload.roundId(net.roomId, 0, wrap.pubKey, EcdhPurpose.WRAP, wrap.id)
        val partials = b.db.groupDmDao().getPartials(id)
        assertEquals(listOf(net.idOf[0]), partials.map { it.participantId })
        assertTrue(partials.single().verified)
        assertEquals(GroupEcdhRoundState.OPEN, b.db.groupDmDao().getRound(id)!!.state)
        assertTrue(GroupEcdhManager.combine(b.db, b.context()!!).isEmpty())
        assertTrue(net.outbox(b, listOf(GroupEcdhEvents.PARTIALS)).isEmpty())
    }

    @Test
    fun `a replayed proof is blamed and two valid partials still complete the round`(): Unit = runBlocking {
        val originalPeer = peer("proof-replay-original")
        val targetPeer = peer("proof-replay-target")
        val targetEvidence = evidence(targetPeer)
        GroupEcdhManager.open(
            b.db,
            b.context()!!,
            targetPeer.pubKey.toHexKey(),
            EcdhPurpose.RECIPIENT,
            evidence = targetEvidence,
        )
        val original = recipientItem(a, originalPeer)
        val replayed = GroupEcdhPayload.Item(
            point = targetPeer.pubKey.toHexKey(),
            purpose = EcdhPurpose.RECIPIENT,
            evidence = targetEvidence,
            partial = original.partial,
            proof = original.proof,
        )
        deliver(a, b, GroupEcdhPayload(0, net.idOf[0], listOf(replayed)))

        val id = roundId(targetPeer)
        val bad = b.db.groupDmDao().getPartials(id).single { it.participantId == net.idOf[0] }
        assertFalse(bad.verified)
        assertNotNull(bad.blamedAt)
        assertEquals(GroupEcdhRoundState.OPEN, b.db.groupDmDao().getRound(id)!!.state)
        assertNull(b.db.groupDmDao().getConversationKey(net.roomId, targetPeer.pubKey.toHexKey()))

        val valid = recipientItem(c, targetPeer, targetEvidence)
        deliver(c, b, GroupEcdhPayload(0, net.idOf[2], listOf(valid)))

        val partials = b.db.groupDmDao().getPartials(id)
        assertEquals(3, partials.size)
        assertEquals(
            setOf(net.idOf[1], net.idOf[2]),
            partials.filter { it.verified }.map { it.participantId }.toSet(),
        )
        assertEquals(GroupEcdhRoundState.COMBINED, b.db.groupDmDao().getRound(id)!!.state)
        assertEquals(
            expectedKey(targetPeer),
            b.db.groupDmDao().getConversationKey(net.roomId, targetPeer.pubKey.toHexKey())!!.conversationKey,
        )
    }

    @Test
    fun `swapped participant indices are rejected in proofs and payloads`(): Unit = runBlocking {
        val proofPeer = peer("swapped-proof-index")
        val proofEvidence = evidence(proofPeer)
        GroupEcdhManager.open(
            b.db,
            b.context()!!,
            proofPeer.pubKey.toHexKey(),
            EcdhPurpose.RECIPIENT,
            evidence = proofEvidence,
        )
        val wrongContext = recipientItem(a, proofPeer, proofEvidence, proofId = net.idOf[1])
        deliver(a, b, GroupEcdhPayload(0, net.idOf[0], listOf(wrongContext)))

        val proofRound = roundId(proofPeer)
        val bad = b.db.groupDmDao().getPartials(proofRound).single { it.participantId == net.idOf[0] }
        assertFalse(bad.verified)
        assertNotNull(bad.blamedAt)
        assertEquals(GroupEcdhRoundState.OPEN, b.db.groupDmDao().getRound(proofRound)!!.state)

        val payloadPeer = peer("swapped-payload-index")
        val validItem = recipientItem(a, payloadPeer)
        deliver(a, b, GroupEcdhPayload(0, net.idOf[1], listOf(validItem)))
        assertNull(b.db.groupDmDao().getRound(roundId(payloadPeer)))
    }

    private suspend fun refreshAll() {
        val tweak = PrivateKey(Crypto.sha256("group-ecdh-adversarial/refresh".encodeToByteArray()))
        val newShares = net.keyMaterial.secretShares.mapIndexed { id, share ->
            share + tweak * PrivateKey(ByteArray(32).also { it[31] = (id + 1).toByte() })
        }
        val publicShares = newShares.joinToString(",") { it.publicKey().value.toHex() }
        net.devices.forEach { device ->
            device.db.keyShareDao().upsert(
                KeyShareGeneration(
                    dkgSessionId = net.ceremonyId,
                    userPublicKey = device.publicKey,
                    generation = 1,
                    secretShare = newShares[net.idOf[device.index]].value.toHex(),
                    publicShares = publicShares,
                    state = ShareGenerationState.ACTIVE,
                    activatedAt = Instant.fromEpochSeconds(1_700_000_100),
                ),
            )
            device.db.keyShareDao().upsert(
                net.members.indices.map { i ->
                    KeyShareMember(net.ceremonyId, device.publicKey, 1, net.idOf[i], net.members[i], net.hostKeys[i], ShareStanding.LIVE)
                },
            )
        }
    }

    @Test
    fun `a stale-generation partial with valid evidence is neither stored nor answered`(): Unit = runBlocking {
        val peer = peer("stale-generation")
        val evidence = evidence(peer)
        GroupEcdhManager.open(a.db, a.context()!!, peer.pubKey.toHexKey(), EcdhPurpose.RECIPIENT, evidence = evidence)
        val stale = net.outbox(a).single { it.kind == GroupEcdhEvents.PARTIALS }
        refreshAll()
        assertEquals(1, b.context()!!.generation)

        net.deliver(stale, b)
        GroupEcdhManager.advance(b.db, b.context()!!)

        assertNull(b.db.groupDmDao().getRound(roundId(peer, generation = 0)))
        assertTrue(net.outbox(b, listOf(GroupEcdhEvents.PARTIALS)).isEmpty())
        assertNull(b.db.groupDmDao().getConversationKey(net.roomId, peer.pubKey.toHexKey()))
    }

    @Test
    fun `legacy v1 payloads are ignored without blame and legacy open rounds upgrade to v2`(): Unit = runBlocking {
        val peer = peer("legacy-v1-upgrade")
        val peerPub = peer.pubKey.toHexKey()
        val ev = evidence(peer)
        val senderId = net.idOf[0]
        val p = point(peer)
        val partial = EcdhPartial.compute(net.keyMaterial.secretShares[senderId], p)
        val legacyProof = Dleq.prove(
            net.keyMaterial.secretShares[senderId],
            net.keyMaterial.publicShares[senderId],
            p,
            partial,
            Dleq.context(net.roomId, 0, senderId),
            aux,
        )
        val legacyPayload = GroupEcdhPayload(
            generation = 0,
            from = senderId,
            items = listOf(GroupEcdhPayload.Item(peerPub, EcdhPurpose.RECIPIENT, evidence = ev, partial = partial, proof = legacyProof)),
            version = GroupEcdhPayload.LEGACY_VERSION,
        )
        deliver(a, b, legacyPayload)

        val v2RoundId = roundId(peer, generation = 0)
        assertNull(b.db.groupDmDao().getRound(v2RoundId))
        assertTrue(net.outbox(b, listOf(GroupEcdhEvents.FAILURE)).isEmpty(), "legacy peer must not be blamed")

        val legacyRoundId = Crypto.sha256(net.roomId.hexToByteArray() + "0".encodeToByteArray() + peerPub.hexToByteArray()).toHex()
        b.db.groupDmDao().insertRound(
            GroupEcdhRound(
                id = legacyRoundId,
                chatRoomId = net.roomId,
                generation = 0,
                point = peerPub,
                purpose = EcdhPurpose.RECIPIENT,
                evidenceJson = ev.toJson(),
                state = GroupEcdhRoundState.OPEN,
            )
        )
        GroupEcdhManager.advance(b.db, b.context()!!)

        assertEquals(GroupEcdhRoundState.FAILED, b.db.groupDmDao().getRound(legacyRoundId)?.state)
        assertEquals(GroupEcdhRoundState.OPEN, b.db.groupDmDao().getRound(v2RoundId)?.state)
        val sentEvent = net.outbox(b, listOf(GroupEcdhEvents.PARTIALS)).single()
        val opened = AdminSeal.open(
            AdminSeal.Sealed(sentEvent.content, AdminSeal.parseSlots(sentEvent.tags)),
            ChillDkgRitualManager.deriveHostSecretKey(a.privateKey),
            net.hostKeys[a.index],
            net.hostKeys[b.index],
        )
        val sentPayload = assertNotNull(opened?.let(GroupEcdhPayload::decode))
        assertEquals(GroupEcdhPayload.VERSION, sentPayload.version)
    }
}
