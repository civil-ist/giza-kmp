package mobi.giza.bridge.e2e

import com.vitorpamplona.crypto.random.RandomInstance
import com.vitorpamplona.marmot.appComponents.CurrentProfileGroupFactory
import com.vitorpamplona.marmot.appComponents.GroupProfileV1
import com.vitorpamplona.marmot.groups.MarmotGroupPolicy
import com.vitorpamplona.mls.group.MlsGroup
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.marmot.mip03GroupMessages.GroupEventEncryption
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.RumorAssembler
import com.vitorpamplona.quartz.utils.TimeUtils
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.extensions.exporterSecret
import mobi.giza.compose.managers.GovernanceGate
import mobi.giza.compose.managers.GovernanceMarker
import mobi.giza.compose.managers.KeyedRoomPathParser
import mobi.giza.compose.managers.MarmotRoomIdentity
import mobi.giza.compose.managers.routingId
import mobi.giza.compose.nostr.frost.GovernanceCarrierEvent
import mobi.giza.compose.nostr.frost.GovernanceChange
import mobi.giza.compose.nostr.frost.GovernanceStatementEvent
import com.vitorpamplona.marmot.foundation.appEvents.MarmotAppEvent

/**
 * A governed room's security boundary: a bare (unsigned) commit that tries to add a member
 * must be dropped, while a commit carrying the room-signed `30370` statement -- delivered as
 * a `30373` carrier encrypted at the prior epoch -- must advance every member's epoch.
 *
 * This is the path where a mistake silently hands group control to whoever can publish a
 * kind:445 event. This in-memory scenario isolates the governance decision from relay
 * transport; the live matrix exercises relay delivery separately.
 */
class GovernedGroupScenariosTest {

    @Test
    fun bareCommitIsDroppedAndAuthorizedCommitAdvancesTheEpoch() = runBlocking {
        withScenario { scenario ->
            val kemal = scenario.human
            val kg = NostrSignerInternal(KeyPair())
            val thirdAdmin = NostrSignerInternal(KeyPair())
            val intruder = NostrSignerInternal(KeyPair())
            val roomSigner = NostrSignerInternal(KeyPair())
            val roomId = roomSigner.pubKey.lowercase()

            val agent = scenario.newClients(1, allowedGroups = setOf(roomId)).single()
            agent.start()
            val agentKp = agent.keyPackage()

            val description = MarmotRoomIdentity.describe(
                GovernanceMarker.describe(
                    "Civilist founders\n\n${KeyedRoomPathParser.PATH_MARKER}m/9420/0/0",
                    minimumAdmins = 3,
                ),
                roomId = roomId,
            )
            val kgKp = CurrentProfileGroupFactory.createKeyPackage(kg)
            val thirdKp = CurrentProfileGroupFactory.createKeyPackage(thirdAdmin)
            val kemalGroup = CurrentProfileGroupFactory.createGroup(
                signer = kemal,
                nostrGroupId = RandomInstance.bytes(32),
                relays = listOf(ClientTransport.DEFAULT_RELAY),
                profile = GroupProfileV1(name = "Civilist", description = description),
                additionalAdmins = listOf(kg.keyPair.pubKey, thirdAdmin.keyPair.pubKey),
            )
            kemalGroup.proposeAdd(kgKp.keyPackage.toTlsBytes())
            kemalGroup.proposeAdd(thirdKp.keyPackage.toTlsBytes())
            kemalGroup.proposeAdd(agentKp.tlsBytes())
            val foundingCommit = kemalGroup.commit()
            scenario.deliver(
                giftWrappedWelcome(
                    inviter = kemal,
                    recipientPubkey = agent.pubkeyHex,
                    welcomeBytes = checkNotNull(foundingCommit.welcomeBytes),
                    keyPackageEventId = agentKp.id,
                    relays = listOf(ClientTransport.DEFAULT_RELAY),
                ),
            )
            scenario.awaitUntil(description = "the agent joined the governed room") {
                agent.engine.status().joinedRooms.isNotEmpty()
            }
            val epochAfterJoin = agent.engine.status().joinedRooms.single().epoch
            assertTrue(agent.engine.status().joinedRooms.single().governed)

            // 1. A rogue bare commit adding the intruder must be dropped.
            val rogueCopy = MlsGroup.restore(kemalGroup.saveState(), MarmotGroupPolicy)
            val rogueCommit = rogueCopy.addMember(
                CurrentProfileGroupFactory.createKeyPackage(intruder).keyPackage.toTlsBytes(),
            )
            scenario.deliver(
                NostrSignerInternal(KeyPair()).sign(
                    GroupEvent.build(
                        encryptedContentBase64 = GroupEventEncryption.encrypt(
                            rogueCommit.framedCommitBytes,
                            rogueCommit.preCommitExporterSecret,
                        ),
                        nostrGroupId = kemalGroup.routingId().lowercase(),
                    ),
                ),
            )
            delay(500)
            assertEquals(
                epochAfterJoin,
                agent.engine.status().joinedRooms.single().epoch,
                "a bare commit must never advance a governed room",
            )

            // 2. A properly governed commit (30373 carrier -> room-signed 30370) must advance it.
            val intruderKp = CurrentProfileGroupFactory.createKeyPackage(intruder)
            val recorder = GovernanceGate.RecordingPolicy()
            val stagedCopy = MlsGroup.restore(kemalGroup.saveState(), recorder)
            stagedCopy.proposeAdd(intruderKp.keyPackage.toTlsBytes())
            val authorizedCommit = stagedCopy.commit()
            val (_, proposals, _) = checkNotNull(recorder.seen)
            val change = checkNotNull(GovernanceChange.of(kemalGroup.view(), proposals))
            val innerCommitEvent = NostrSignerInternal(KeyPair()).sign(
                GroupEvent.build(
                    encryptedContentBase64 = GroupEventEncryption.encrypt(
                        authorizedCommit.framedCommitBytes,
                        authorizedCommit.preCommitExporterSecret,
                    ),
                    nostrGroupId = kemalGroup.routingId().lowercase(),
                ),
            )
            val signedStatement = roomSigner.sign(
                EventTemplate<Event>(
                    createdAt = TimeUtils.now(),
                    kind = GovernanceStatementEvent.KIND,
                    tags = GovernanceStatementEvent.assembleTags(roomId, kemalGroup.epoch, change, kemal.pubKey),
                    content = innerCommitEvent.toJson(),
                ),
            )
            val carrierRumor = RumorAssembler.assembleRumor(
                pubKey = kemal.pubKey,
                ev = EventTemplate<Event>(
                    createdAt = TimeUtils.now(),
                    kind = GovernanceCarrierEvent.KIND,
                    tags = GovernanceCarrierEvent.assembleTags(roomId),
                    content = signedStatement.toJson(),
                ),
            )
            val carrierMls = kemalGroup.encrypt(MarmotAppEvent.fromEvent(carrierRumor).encodeToPayload())
            scenario.deliver(
                NostrSignerInternal(KeyPair()).sign(
                    GroupEvent.build(
                        encryptedContentBase64 = GroupEventEncryption.encrypt(
                            carrierMls,
                            kemalGroup.exporterSecret(),
                        ),
                        nostrGroupId = kemalGroup.routingId().lowercase(),
                    ),
                ),
            )
            scenario.awaitUntil(description = "the governed commit advanced the agent") {
                agent.engine.status().joinedRooms.single().epoch == epochAfterJoin + 1
            }
        }
    }
}
