package mobi.giza.compose.database.repository

import mobi.giza.compose.database.keyPackageSuite
import mobi.giza.compose.database.primarySuite
import androidx.room3.Room
import com.vitorpamplona.crypto.random.RandomInstance
import com.vitorpamplona.marmot.appComponents.AppComponentIds
import com.vitorpamplona.marmot.appComponents.CurrentProfileGroupFactory
import com.vitorpamplona.marmot.appComponents.GroupProfileV1
import com.vitorpamplona.marmot.appComponents.accountIdentityProof.AccountIdentityProofV2
import com.vitorpamplona.marmot.groups.currentAdminIdentities
import com.vitorpamplona.marmot.groups.currentGroupState
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageUtils
import com.vitorpamplona.marmot.mip01Groups.MlsCiphersuite
import com.vitorpamplona.mls.codec.TlsReader
import com.vitorpamplona.mls.components.AppDataDictionary
import com.vitorpamplona.mls.messages.MlsKeyPackage
import com.vitorpamplona.mls.tree.Credential
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import com.vitorpamplona.quartz.marmot.mip02Welcome.WelcomeEvent
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.RumorAssembler
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import kotlin.io.encoding.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.nostr.MarmotProfile
import mobi.giza.compose.nostr.Relays

/**
 * This identity's own KeyPackage, on the current profile, and the join it makes possible.
 *
 * docs/marmot-v2.md, Phase 3. The current-profile package is what a peer on Amethyst
 * 1.15.2 or White Noise can add to a group -- a leaf carrying the account identity
 * proof, the KeyPackage framed in an MLSMessage, the current-profile tags -- and the
 * validator a peer runs on it is `KeyPackageUtils.isCryptographicallyValid`, so that
 * is what these run. The last test is the one that fails first whenever the leaf
 * shape drifts: a group made by quartz's own factory, standing in for Amethyst, adds
 * this app's package, and the app joins from the Welcome into a room keyed by the
 * routing id in the group's `0x8004` component.
 */
class CurrentProfileKeyPackageJvmTest {

    private val db: GizaDatabase = getRoomDatabase(
        Room.inMemoryDatabaseBuilder<GizaDatabase>()
    )
    private val scope = CoroutineScope(Dispatchers.Default)
    private val marmotRepository = DatabaseMarmotRepository(db, scope, keyPackageClientName = mobi.giza.compose.TestHost.keyPackageClientName)

    @AfterTest
    fun closeDb() = db.close()

    private val user = KeyPair()
    private val userHex = user.pubKey.toHexKey()
    private val relay = "wss://relay.example"

    /** What the notary does with a queued kind:30443: signs it as the identity. */
    private suspend fun signedKeyPackageEvents(): List<KeyPackageEvent> =
        db.unsignedNostrEventDao().getAllUnprocessedUnsignedNostrEvents()
            .filter { it.kind == KeyPackageEvent.KIND && it.pubKey == userHex && it.keyPackageSuite() == com.vitorpamplona.marmot.mip01Groups.MlsCiphersuite.DEFAULT.id }
            .map { unsigned ->
                NostrSignerSync(user).signNormal<KeyPackageEvent>(
                    createdAt = unsigned.createdAt.epochSeconds,
                    kind = unsigned.kind,
                    tags = unsigned.tags,
                    content = unsigned.content,
                )
            }

    @Test
    fun `one package, on the current profile, since the legacy slot was retired`() = runBlocking {
        marmotRepository.publishMarmotKeyPackageBundle(user)

        // docs/marmot-v2.md, Phase 9: the legacy package existed only for builds that
        // decode kind:30443 content as a bare KeyPackage, and is no longer published.
        val current = assertNotNull(signedKeyPackageEvents().singleOrNull(), "not exactly one package")
        assertTrue(current.isCurrentProfile(), "the one package is not on the current profile")

        val bundles = db.marmotKeyPackageBundleDao().getAllMarmotKeyPackageBundles(userHex).primarySuite()
        assertEquals(listOf(MarmotProfile.CURRENT), bundles.map { it.profileOrLegacy })
        assertEquals(listOf(current.id), bundles.map { it.id }, "the bundle is not keyed on the event's id")
    }

    @Test
    fun `asking for a legacy package is refused, not quietly skipped`() = runBlocking {
        assertFailsWith<IllegalArgumentException> {
            marmotRepository.publishMarmotKeyPackageBundle(user, setOf(MarmotProfile.LEGACY))
        }
        assertTrue(signedKeyPackageEvents().isEmpty(), "something was queued for a refused profile")
    }

    @Test
    fun `the package passes the validator a peer runs`() = runBlocking {
        marmotRepository.publishMarmotKeyPackageBundle(user)

        val event = signedKeyPackageEvents().single()
        assertTrue(KeyPackageUtils.isValid(event), "${event.tags.toList().map { it.toList() }} is not a valid kind:30443")
        assertTrue(KeyPackageUtils.isCryptographicallyValid(event), "the package does not verify")
    }

    @Test
    fun `the current-profile leaf carries a proof the account key signed`() = runBlocking {
        marmotRepository.publishMarmotKeyPackageBundle(user, setOf(MarmotProfile.CURRENT))

        val event = signedKeyPackageEvents().single()
        val keyPackage = KeyPackageUtils.decodeKeyPackage(Base64.decode(event.content))
        val credential = keyPackage.leafNode.credential as Credential.Basic
        assertEquals(userHex, credential.identity.toHexKey())

        val dictionary = assertNotNull(AppDataDictionary.fromExtensions(keyPackage.leafNode.extensions), "the leaf has no app data dictionary")
        assertTrue(
            AccountIdentityProofV2.isValid(
                componentData = dictionary[AppComponentIds.ACCOUNT_IDENTITY_PROOF_V2],
                credentialIdentity = credential.identity,
                mlsSignatureKey = keyPackage.leafNode.signatureKey,
                ciphersuite = MlsCiphersuite.DEFAULT,
            ),
            "the identity proof does not bind this leaf to the account",
        )
        // Advertised because the reference client requires it of every leaf it invites.
        assertTrue(event.appComponents().orEmpty().any { it.equals(AppComponentIds.toHex(AppComponentIds.AGENT_TEXT_STREAM_QUIC_V1), true) })
    }

    @Test
    fun `a rotation republishes into the same slot`() = runBlocking {
        marmotRepository.publishMarmotKeyPackageBundle(user)
        val firstSlots = db.marmotKeyPackageBundleDao().getAllMarmotKeyPackageBundles(userHex).primarySuite()
            .associate { it.profileOrLegacy to it.dTag }

        marmotRepository.publishMarmotKeyPackageBundle(user)
        val bundles = db.marmotKeyPackageBundleDao().getAllMarmotKeyPackageBundles(userHex).primarySuite()

        assertEquals(2, bundles.size)
        MarmotProfile.PUBLISHED.forEach { profile ->
            val slots = bundles.filter { it.profileOrLegacy == profile }.map { it.dTag }.toSet()
            assertEquals(setOf(firstSlots[profile]), slots, "$profile did not keep its slot across a rotation")
        }
    }

    /**
     * The Amethyst case, end to end. The stand-in creates a current-profile group with
     * quartz's own factory, adds this app's published package, and the app is handed the
     * Welcome the way it arrives: as a NIP-59 gift wrap through the sync funnel.
     */
    @Test
    fun `a current-profile group made elsewhere can invite this app, and it joins`() = runBlocking {
        marmotRepository.publishMarmotKeyPackageBundle(user, setOf(MarmotProfile.CURRENT))
        val ourEvent = signedKeyPackageEvents().single()
        val ourKeyPackage = KeyPackageUtils.decodeKeyPackage(Base64.decode(ourEvent.content))
        // Participant rows are keyed onto Profile, and Profile onto its kind 0.
        db.nostrEventDao().upsert(
            NostrEvent(id = "a".repeat(64), pubKey = userHex, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128))
        )
        db.profileDao().upsert(Profile(publicKey = userHex, userName = "us", nostrEventId = "a".repeat(64)))

        // Amethyst, with a fresh account and a random routing id, as the spec requires.
        val inviter = KeyPair()
        val inviterHex = inviter.pubKey.toHexKey()
        val routingId = RandomInstance.bytes(32)
        val group = CurrentProfileGroupFactory.createGroup(
            signer = NostrSignerInternal(inviter),
            nostrGroupId = routingId,
            relays = Relays.DefaultDMRelayList.map { it.url },
            profile = GroupProfileV1(name = "made elsewhere", description = "by the reference factory"),
        )
        val commit = group.addMember(ourKeyPackage.toTlsBytes())
        val welcomeBytes = assertNotNull(commit.welcomeBytes, "adding a member produced no Welcome")

        // The Welcome as it travels: a kind:444 rumor, sealed by the inviter, wrapped by
        // a throwaway key, p-tagged to us.
        val inviterSigner = NostrSignerSync(inviter)
        val welcomeTemplate = WelcomeEvent.build(
            welcomeBase64 = Base64.encode(welcomeBytes),
            keyPackageEventId = ourEvent.id,
            relays = Relays.DefaultDMRelayList,
            nostrGroupId = routingId.toHexKey(),
        )
        val rumor = RumorAssembler.assembleRumor<WelcomeEvent>(pubKey = inviterHex, ev = welcomeTemplate)
        val seal = inviterSigner.signNormal<SealEvent>(
            createdAt = rumor.createdAt,
            kind = SealEvent.KIND,
            tags = emptyArray(),
            content = inviterSigner.nip44Encrypt(rumor.toJson(), userHex),
        )
        val wrap = GiftWrapEvent.create(event = seal, recipientPubKey = userHex, createdAt = rumor.createdAt)

        db.nostrDao().storeNostrEvent(
            nostrEvent = NostrEvent(
                id = wrap.id, pubKey = wrap.pubKey, kind = wrap.kind, tags = wrap.tags,
                content = wrap.content, sig = wrap.sig, createdAt = Instant.fromEpochSeconds(wrap.createdAt),
            ),
            relayURL = relay,
            synchronizationRelayURLs = listOf(relay),
            level = 0,
            activeKeyPair = user,
        )

        // The room is keyed on the routing id from the group's 0x8004 component, and its
        // restored state is a current-profile group that names the inviter as admin. The
        // client named it without a mark, and it is stored bare, as every Marmot room is
        // (docs/group-name-braces.md, D4).
        val room = assertNotNull(db.chatRoomDao().findChatRoomById(routingId.toHexKey()), "no room was made for the routing id")
        assertEquals("made elsewhere", room.chatRoom.subject)
        val restored = assertNotNull(room.chatRoom.toMlsGroup(), "the joined state does not restore")
        assertTrue(restored.currentGroupState().isCurrentProfile, "the restored group is not on the current profile")
        assertEquals(setOf(inviterHex), restored.currentAdminIdentities())
        assertEquals(setOf(inviterHex, userHex), restored.currentMemberIdentities())
        assertEquals(group.epoch, restored.epoch)

        val participants = db.participantDao().findParticipantsByChatRoomId(routingId.toHexKey())
        assertEquals(setOf(inviterHex, userHex), participants.map { it.participantPublicKey }.toSet())
    }

    @Test
    fun `republishing into the same slot retires the prior bundle and advances createdAt`() = runBlocking {
        marmotRepository.publishMarmotKeyPackageBundle(user)
        val first = db.marmotKeyPackageBundleDao().getAllMarmotKeyPackageBundles(userHex).primarySuite().single()
        assertFalse(first.rotated)

        // Even within the same wall-clock second, the replacement must get a strictly newer createdAt
        // and mark the prior bundle in that dTag slot rotated so it cannot linger as a zombie.
        marmotRepository.publishMarmotKeyPackageBundle(user)
        val bundles = db.marmotKeyPackageBundleDao().getAllMarmotKeyPackageBundles(userHex).primarySuite()
            .associateBy { it.id }
        assertEquals(2, bundles.size)
        val secondId = (bundles.keys - first.id).single()
        val firstAfter = assertNotNull(bundles[first.id])
        val second = assertNotNull(bundles[secondId])

        assertTrue(firstAfter.rotated, "prior bundle in the reused dTag slot must be marked rotated")
        assertFalse(second.rotated, "new bundle must remain unrotated")
        assertTrue(
            second.createdAt > firstAfter.createdAt,
            "replacement createdAt (${second.createdAt}) must be strictly greater than prior (${firstAfter.createdAt})"
        )

        val active = marmotRepository.observeActiveMarmotKeyPackageBundles(userHex).first().primarySuite()
        assertEquals(listOf(second.id), active.map { it.id })
    }

    @Test
    fun `retireSupersededKeyPackageBundles heals zombie unrotated bundle while preserving legacy and other slots`() = runBlocking {
        marmotRepository.publishMarmotKeyPackageBundle(user)
        val first = db.marmotKeyPackageBundleDao().getAllMarmotKeyPackageBundles(userHex).primarySuite().single()

        marmotRepository.publishMarmotKeyPackageBundle(user)
        val second = db.marmotKeyPackageBundleDao().getAllMarmotKeyPackageBundles(userHex).primarySuite()
            .single { it.id != first.id }

        // Simulate pre-fix corrupted DB state: older bundle unrotated + unconsumed, newer bundle consumed + unrotated.
        db.marmotKeyPackageBundleDao().upsert(first.copy(rotated = false, consumed = false))
        db.marmotKeyPackageBundleDao().upsert(second.copy(rotated = false, consumed = true))

        // Add a legacy bundle (dTag = null) and an unrelated account's active bundle that must not be retired.
        db.marmotKeyPackageBundleDao().upsert(
            first.copy(
                id = "1".repeat(64),
                dTag = null,
                profile = MarmotProfile.LEGACY.wireName,
                rotated = false,
                consumed = false,
                createdAt = Instant.fromEpochSeconds(first.createdAt.epochSeconds - 10),
            )
        )
        val otherUser = KeyPair().pubKey.toHexKey()
        db.marmotKeyPackageBundleDao().upsert(
            first.copy(
                id = "2".repeat(64),
                publicKey = otherUser,
                rotated = false,
                consumed = false,
            )
        )

        val retiredCount = marmotRepository.retireSupersededKeyPackageBundles(userHex)
        assertEquals(1, retiredCount)

        val healedFirst = assertNotNull(db.marmotKeyPackageBundleDao().getMarmotKeyPackageBundleById(first.id))
        assertTrue(healedFirst.rotated, "superseded bundle must be healed to rotated=true")
        val healedSecond = assertNotNull(db.marmotKeyPackageBundleDao().getMarmotKeyPackageBundleById(second.id))
        assertFalse(healedSecond.rotated, "newest bundle in the slot must stay rotated=false")

        val activePublished = marmotRepository.observeActiveMarmotKeyPackageBundles(userHex).first().primarySuite()
            .filter { it.profileOrLegacy in MarmotProfile.PUBLISHED }
        assertTrue(activePublished.isEmpty(), "after healing, CURRENT has no zombie active bundle so Notary can mint a fresh one")

        val untouchedLegacy = assertNotNull(db.marmotKeyPackageBundleDao().getMarmotKeyPackageBundleById("1".repeat(64)))
        assertFalse(untouchedLegacy.rotated)
        val untouchedOther = assertNotNull(db.marmotKeyPackageBundleDao().getMarmotKeyPackageBundleById("2".repeat(64)))
        assertFalse(untouchedOther.rotated)
    }

    @Test
    fun `retireSupersededKeyPackageBundles keeps lowest id on equal createdAt per NIP-01`() = runBlocking {
        marmotRepository.publishMarmotKeyPackageBundle(user)
        val templateBundle = db.marmotKeyPackageBundleDao().getAllMarmotKeyPackageBundles(userHex).primarySuite().single()

        val sharedTimestamp = Instant.fromEpochSeconds(templateBundle.createdAt.epochSeconds)
        val lowId = "0".repeat(64)
        val highId = "f".repeat(64)
        db.marmotKeyPackageBundleDao().upsert(
            templateBundle.copy(id = lowId, rotated = false, consumed = false, createdAt = sharedTimestamp)
        )
        db.marmotKeyPackageBundleDao().upsert(
            templateBundle.copy(id = highId, rotated = false, consumed = false, createdAt = sharedTimestamp)
        )
        // Mark the original random bundle rotated/older so only the equal-timestamp pair competes.
        db.marmotKeyPackageBundleDao().upsert(
            templateBundle.copy(rotated = true, createdAt = Instant.fromEpochSeconds(sharedTimestamp.epochSeconds - 1))
        )

        val retiredCount = marmotRepository.retireSupersededKeyPackageBundles(userHex)
        assertEquals(1, retiredCount)

        val lowAfter = assertNotNull(db.marmotKeyPackageBundleDao().getMarmotKeyPackageBundleById(lowId))
        val highAfter = assertNotNull(db.marmotKeyPackageBundleDao().getMarmotKeyPackageBundleById(highId))
        assertFalse(lowAfter.rotated, "NIP-01 retains the lowest event ID when created_at ties")
        assertTrue(highAfter.rotated, "higher event ID at equal created_at must be retired as superseded")
    }
}
