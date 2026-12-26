package mobi.giza.compose.managers

import com.vitorpamplona.marmot.appComponents.AccountDevicesV1
import com.vitorpamplona.marmot.appComponents.AppComponentIds
import com.vitorpamplona.marmot.appComponents.CurrentProfileGroupFactory
import com.vitorpamplona.marmot.groups.currentAdminIdentities
import com.vitorpamplona.marmot.groups.currentGroupState
import com.vitorpamplona.marmot.groups.currentMarmotData
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageUtils
import com.vitorpamplona.mls.components.AppDataDictionary
import com.vitorpamplona.mls.components.ComponentData
import com.vitorpamplona.mls.components.ComponentsList
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.dao.marmotKeyPackageFor
import mobi.giza.compose.nostr.MarmotProfile
import mobi.giza.compose.nostr.Relays

/**
 * The one place a Marmot group is minted, on either profile. docs/marmot-v2.md, Phase 4.
 */
class MarmotGroupFactoryJvmTest {
    private val creator = KeyPair()
    private val creatorHex = creator.pubKey.toHexKey()
    private val admin = KeyPair().pubKey.toHexKey()
    // A real point, as a threshold key is; the derivation refuses anything else.
    private val roomId = SharedKeyDerivation.marmotGroupId("02" + KeyPair().pubKey.toHexKey())
    private val relays = Relays.DefaultDMRelayList.map { it.url }

    @Test
    fun `a legacy group is addressed by the room id and names its admins in 0xF2EE`() = runBlocking {
        val created = MarmotGroupFactory.create(
            creator = creator, roomId = roomId, name = "room", description = "d",
            adminPublicKeys = listOf(admin), relays = relays, profile = MarmotProfile.LEGACY,
        )

        assertEquals(MarmotProfile.LEGACY, created.profile)
        assertEquals(roomId, created.routingId)
        assertEquals(roomId, created.group.roomId())
        assertEquals(roomId, created.group.routingId())
        assertFalse(created.group.currentGroupState().isCurrentProfile)
        assertEquals(setOf(creatorHex, admin), created.group.currentAdminIdentities())
        assertEquals("room", created.group.roomName())
    }

    @Test
    fun `a current-profile group mints an address apart from the room id and names the room`() = runBlocking {
        val created = MarmotGroupFactory.create(
            creator = creator, roomId = roomId, name = "room", description = "Admins of room.",
            adminPublicKeys = listOf(admin), relays = relays, profile = MarmotProfile.CURRENT,
        )

        assertEquals(MarmotProfile.CURRENT, created.profile)
        assertNotEquals(roomId, created.routingId)
        assertEquals(64, created.routingId.length)
        assertTrue(created.group.currentGroupState().isCurrentProfile)
        assertNull(created.group.currentMarmotData(), "a current-profile group carries no 0xF2EE")

        assertEquals(created.routingId, created.group.routingId())
        assertEquals(roomId, created.group.roomId(), "the room id does not ride in the group's description")
        assertEquals(setOf(creatorHex, admin), created.group.currentAdminIdentities())
        assertEquals("room", created.group.roomName())
        assertTrue(created.group.roomDescription()!!.startsWith("Admins of room."))
        assertEquals(relays.sorted(), created.group.roomRelays().sorted())
    }

    @Test
    fun `two current-profile groups never share an address`() = runBlocking {
        val first = MarmotGroupFactory.create(creator, roomId, "a", null, emptyList(), relays, MarmotProfile.CURRENT)
        val second = MarmotGroupFactory.create(creator, roomId, "a", null, emptyList(), relays, MarmotProfile.CURRENT)

        assertNotEquals(first.routingId, second.routingId)
    }

    @Test
    fun `a current-profile group needs a creator that can sign`() = runBlocking<Unit> {
        val readOnly = KeyPair(privKey = null, pubKey = creator.pubKey)

        assertFailsWith<IllegalArgumentException> {
            MarmotGroupFactory.create(readOnly, roomId, "a", null, emptyList(), relays, MarmotProfile.CURRENT)
        }
        // And a legacy one does not.
        MarmotGroupFactory.create(readOnly, roomId, "a", null, emptyList(), relays, MarmotProfile.LEGACY)
    }

    @Test
    fun `a current-profile leaf fits either group and a legacy leaf fits only a legacy one`() = runBlocking {
        val legacyGroup = MarmotGroupFactory.create(creator, roomId, "a", null, emptyList(), relays, MarmotProfile.LEGACY).group
        val currentGroup = MarmotGroupFactory.create(creator, roomId, "a", null, emptyList(), relays, MarmotProfile.CURRENT).group
        val legacyLeaf = KeyPackageUtils.decodeKeyPackage(marmotKeyPackageFor(admin).tlsEncodedMarmotKeyPackage)
        val currentLeaf = CurrentProfileGroupFactory.createKeyPackage(NostrSignerInternal(KeyPair())).keyPackage

        assertTrue(MarmotGroupFactory.leafFits(legacyGroup, legacyLeaf))
        assertTrue(MarmotGroupFactory.leafFits(legacyGroup, currentLeaf))
        assertTrue(MarmotGroupFactory.leafFits(currentGroup, currentLeaf))
        assertFalse(MarmotGroupFactory.leafFits(currentGroup, legacyLeaf))
    }

    @Test
    fun `foundingRequiresAccountDevices checks epoch 0, profile, and every leaf advertisement`() = runBlocking {
        val currentGroup = MarmotGroupFactory.create(creator, roomId, "a", null, emptyList(), relays, MarmotProfile.CURRENT).group
        val legacyGroup = MarmotGroupFactory.create(creator, roomId, "a", null, emptyList(), relays, MarmotProfile.LEGACY).group
        val inviteeSigner = NostrSignerInternal(KeyPair())
        val supportingKp = CurrentProfileGroupFactory.createKeyPackage(inviteeSigner).keyPackage
        val oldComponents = CurrentProfileGroupFactory.SUPPORTED_COMPONENTS - AppComponentIds.ACCOUNT_DEVICES_V1
        val nonSupportingKp = CurrentProfileGroupFactory.createKeyPackage(
            signer = inviteeSigner,
            supportedComponents = oldComponents,
        ).keyPackage

        assertTrue(MarmotGroupFactory.foundingRequiresAccountDevices(currentGroup, listOf(supportingKp)))
        assertFalse(MarmotGroupFactory.foundingRequiresAccountDevices(currentGroup, listOf(nonSupportingKp)))
        assertFalse(MarmotGroupFactory.foundingRequiresAccountDevices(currentGroup, listOf(supportingKp, nonSupportingKp)))
        assertFalse(MarmotGroupFactory.foundingRequiresAccountDevices(currentGroup, emptyList()))
        assertFalse(MarmotGroupFactory.foundingRequiresAccountDevices(legacyGroup, listOf(supportingKp)))

        // Past epoch 0 (creator is no longer at founding epoch)
        currentGroup.addMember(supportingKp.toTlsBytes())
        assertFalse(MarmotGroupFactory.foundingRequiresAccountDevices(currentGroup, listOf(supportingKp)))
    }

    @Test
    fun `accountDevicesActivationBlocker classifies active, legacy, missing advertisement, data-carrying leaf, and eligible`() = runBlocking {
        val legacyGroup = MarmotGroupFactory.create(creator, roomId, "a", null, emptyList(), relays, MarmotProfile.LEGACY).group
        assertEquals(
            MarmotGroupFactory.AccountDevicesBlocker.LEGACY_PROFILE,
            MarmotGroupFactory.accountDevicesActivationBlocker(legacyGroup),
        )

        val eligibleGroup = MarmotGroupFactory.create(creator, roomId, "a", null, emptyList(), relays, MarmotProfile.CURRENT).group
        assertNull(MarmotGroupFactory.accountDevicesActivationBlocker(eligibleGroup))

        val peerSigner = NostrSignerInternal(KeyPair())
        val peerWithout0x800d = CurrentProfileGroupFactory.createKeyPackage(
            signer = peerSigner,
            supportedComponents = CurrentProfileGroupFactory.SUPPORTED_COMPONENTS - AppComponentIds.ACCOUNT_DEVICES_V1,
        ).keyPackage
        eligibleGroup.addMember(peerWithout0x800d.toTlsBytes())
        assertEquals(
            MarmotGroupFactory.AccountDevicesBlocker.MEMBER_NOT_ADVERTISING,
            MarmotGroupFactory.accountDevicesActivationBlocker(eligibleGroup),
        )

        val leafWithDataGroup = MarmotGroupFactory.create(creator, roomId, "a", null, emptyList(), relays, MarmotProfile.CURRENT).group
        val peerWithData = CurrentProfileGroupFactory.createKeyPackage(
            signer = peerSigner,
            lastResort = true,
            ciphersuite = com.vitorpamplona.marmot.mip01Groups.MlsCiphersuite.DEFAULT,
            supportedComponents = CurrentProfileGroupFactory.SUPPORTED_COMPONENTS,
        ) {
            listOf(ComponentData(AccountDevicesV1.COMPONENT_ID, byteArrayOf(1)))
        }.keyPackage
        leafWithDataGroup.addMember(peerWithData.toTlsBytes())
        assertEquals(
            MarmotGroupFactory.AccountDevicesBlocker.LEAF_CARRIES_DATA,
            MarmotGroupFactory.accountDevicesActivationBlocker(leafWithDataGroup),
        )

        // Already required
        val activeGroup = MarmotGroupFactory.create(creator, roomId, "a", null, emptyList(), relays, MarmotProfile.CURRENT).group
        val required = ComponentsList.supportedOrRequired(
            AppDataDictionary.fromExtensionsOrEmpty(activeGroup.extensions)
        ).toMutableSet().apply { add(AccountDevicesV1.COMPONENT_ID) }
        activeGroup.proposeAppDataUpdate(ComponentsList.APP_COMPONENTS_ID, ComponentsList.encode(required))
        activeGroup.commit()
        assertEquals(
            MarmotGroupFactory.AccountDevicesBlocker.ALREADY_ACTIVE,
            MarmotGroupFactory.accountDevicesActivationBlocker(activeGroup),
        )
    }

    @Test
    fun `leafFits rejects key packages missing 0x800d once group requires it`() = runBlocking {
        val group = MarmotGroupFactory.create(creator, roomId, "a", null, emptyList(), relays, MarmotProfile.CURRENT).group
        val required = ComponentsList.supportedOrRequired(
            AppDataDictionary.fromExtensionsOrEmpty(group.extensions)
        ).toMutableSet().apply { add(AccountDevicesV1.COMPONENT_ID) }
        group.proposeAppDataUpdate(ComponentsList.APP_COMPONENTS_ID, ComponentsList.encode(required))
        group.commit()

        val peerSigner = NostrSignerInternal(KeyPair())
        val supportingKp = CurrentProfileGroupFactory.createKeyPackage(peerSigner).keyPackage
        val missing0x800dKp = CurrentProfileGroupFactory.createKeyPackage(
            signer = peerSigner,
            supportedComponents = CurrentProfileGroupFactory.SUPPORTED_COMPONENTS - AppComponentIds.ACCOUNT_DEVICES_V1,
        ).keyPackage

        assertTrue(MarmotGroupFactory.leafFits(group, supportingKp))
        assertFalse(MarmotGroupFactory.leafFits(group, missing0x800dKp))
    }
}
