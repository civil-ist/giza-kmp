package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.tags.dTag.DTag
import fr.acinq.bitcoin.ByteVector
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.bitcoin.crypto.frost.Frost
import fr.acinq.bitcoin.crypto.frost.IndividualNonce
import fr.acinq.bitcoin.crypto.frost.KeyMaterial
import fr.acinq.bitcoin.crypto.frost.SecretNonce
import fr.acinq.bitcoin.crypto.frost.Session
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.DkgSession
import mobi.giza.compose.database.model.KeyShareGeneration
import mobi.giza.compose.database.model.KeyShareMember
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.types.DkgRitualStage
import mobi.giza.compose.database.model.types.ShareGenerationState
import mobi.giza.compose.database.model.types.ShareStanding
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.frost.GroupKeyStateEvent
import mobi.giza.compose.nostr.frost.tags.FrostDerivationPathTag
import mobi.giza.compose.nostr.frost.tags.FrostKeyTag
import mobi.giza.compose.nostr.subgroup.SubgroupBirthCertificateEvent
import mobi.giza.compose.nostr.subgroup.tags.SubgroupBirthCertificateTag
import mobi.giza.compose.nostr.subgroup.tags.SubgroupParentTag

/**
 * A subgroup with two parents keeps both when a Giza member rotates its shares.
 *
 * Mantra founds a group under one parent and lets a second adopt it, writing the
 * lineage as paired, repeated `parent_group`/`birth_certificate` tags on the key
 * state (docs/subgroups-multiple-parents.md in Mantra). A rotation re-signs the
 * key state, and a key state is replaced wholesale, so a rotation that rebuilt it
 * from one parent would drop the other on every Mantra device in the group.
 *
 * The state here is built from raw tags rather than through `assembleTags`, so it
 * is exactly what a Mantra member's group signed, in the order Mantra signs it.
 */
class SubgroupLineageRotationJvmTest {
    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    @AfterTest
    fun closeDb() = db.close()

    private val path = SharedKeyDerivation.MARMOT_ADMIN_GROUP_PATH
    private val participants = 3
    private val threshold = 2

    private val childMaterial = keyMaterial("2bada550000000000000000000000000000000000000000000000000000000b2")
    private val firstParentMaterial = keyMaterial("1c0ffee0000000000000000000000000000000000000000000000000000000a1")
    private val secondParentMaterial = keyMaterial("3c0c0a0000000000000000000000000000000000000000000000000000000000c3")

    private val childKey = childMaterial.thresholdPublicKey.value.toHex()
    private val childRoomId = roomOf(childMaterial)
    private val firstParentRoomId = roomOf(firstParentMaterial)
    private val secondParentRoomId = roomOf(secondParentMaterial)

    private val members = List(participants) { KeyPair().pubKey.toHexKey() }
    private val user = members.first()
    private val ceremonyId = "child-ceremony"

    @Test
    fun `a two-parent key state rotated by generationTemplate still carries both pairs`(): Unit = runBlocking {
        val room = seedChildRoom()
        val key = seedRotatedCeremony()

        val certificates = mapOf(
            firstParentRoomId to certificate(firstParentRoomId, firstParentMaterial),
            secondParentRoomId to certificate(secondParentRoomId, secondParentMaterial),
        )
        val sortedParents = certificates.keys.sortedBy { it.lowercase() }
        val lineageTags = sortedParents.flatMap { parent ->
            listOf(SubgroupParentTag.assemble(parent), SubgroupBirthCertificateTag.assemble(certificates.getValue(parent)))
        }
        val signed = signedByRoom(
            material = childMaterial,
            kind = GroupKeyStateEvent.KIND,
            content = childKey,
            tags = arrayOf(
                DTag.assemble(childRoomId),
                FrostKeyTag.assemble(ceremonyId),
                FrostDerivationPathTag.assemble(path),
            ) + lineageTags.toTypedArray(),
        )

        assertNotNull(GroupKeyStateManager.record(db, childRoomId, signed), "the two-parent state is filed")

        val template = GroupKeyStateManager.generationTemplate(db, room, key, refreshId = "refresh-1")

        val lineage = template.tags.filter {
            it[0] == SubgroupParentTag.TAG_NAME || it[0] == SubgroupBirthCertificateTag.TAG_NAME
        }
        assertEquals(
            listOf(
                SubgroupParentTag.TAG_NAME, SubgroupBirthCertificateTag.TAG_NAME,
                SubgroupParentTag.TAG_NAME, SubgroupBirthCertificateTag.TAG_NAME,
            ),
            lineage.map { it[0] },
            "both parents, as adjacent pairs",
        )
        assertEquals(sortedParents, lineage.filter { it[0] == SubgroupParentTag.TAG_NAME }.map { it[1] })
        lineage.chunked(2).forEach { (parent, certificate) ->
            assertEquals(parent[1], Event.fromJson(certificate[1]).pubKey, "each id is followed by its own parent's certificate")
            assertEquals(certificates.getValue(parent[1]).toJson(), certificate[1])
        }
    }

    private suspend fun seedChildRoom(): LocalChatRoom {
        members.forEach { member ->
            val nostrEventId = "e$member".take(64)
            db.nostrEventDao().upsert(NostrEvent(id = nostrEventId, pubKey = member, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)))
            db.profileDao().upsert(Profile(publicKey = member, nostrEventId = nostrEventId))
        }
        val chatRoom = ChatRoom(id = childRoomId, userPublicKey = user, subject = "Translation team", description = null, mlsGroupState = null)
        db.chatRoomDao().upsert(chatRoom)
        return LocalChatRoom(chatRoom = chatRoom)
    }

    /** The child's ceremony, and a first rotation of its shares, so a key state at generation 1 is due. */
    private suspend fun seedRotatedCeremony(): DkgSession {
        val publicShares = childMaterial.publicShares.joinToString(",") { it.value.toHex() }
        val key = DkgSession(
            id = ceremonyId,
            chatRoomId = childRoomId,
            coordinatorPublicKey = user,
            userPublicKey = user,
            threshold = threshold,
            participantCount = participants,
            stage = DkgRitualStage.COMPLETE,
            hostPublicKey = "02" + "11".repeat(32),
            round1Random = "aa".repeat(32),
            round2AuxRandom = "bb".repeat(32),
            thresholdPublicKey = childKey,
            secretShare = childMaterial.secretShares[0].value.toHex(),
            publicShares = publicShares,
        )
        db.dkgSessionDao().upsert(key)
        db.keyShareDao().upsert(
            KeyShareGeneration(
                dkgSessionId = ceremonyId,
                userPublicKey = key.userPublicKey,
                generation = 1,
                secretShare = key.secretShare,
                publicShares = publicShares,
                state = ShareGenerationState.ACTIVE,
                refreshSessionId = "refresh-1",
            )
        )
        db.keyShareDao().upsert(
            members.mapIndexed { id, member ->
                KeyShareMember(
                    dkgSessionId = ceremonyId,
                    userPublicKey = key.userPublicKey,
                    generation = 1,
                    participantId = id,
                    memberPublicKey = member,
                    hostPublicKey = "02" + id.toString().padStart(2, '0').repeat(32),
                    standing = ShareStanding.LIVE,
                )
            }
        )
        return key
    }

    /** A certificate by [parentRoomId]'s group saying the child is its subgroup. */
    private fun certificate(parentRoomId: String, parentMaterial: KeyMaterial): Event = signedByRoom(
        material = parentMaterial,
        kind = SubgroupBirthCertificateEvent.KIND,
        content = childRoomId,
        tags = SubgroupBirthCertificateEvent.assembleTags(
            subgroupChatRoomId = childRoomId,
            parentChatRoomId = parentRoomId,
            thresholdPublicKey = childKey,
            adminPublicKeys = members,
            name = "Translation team",
            path = path,
        ),
    )

    private fun keyMaterial(secret: String): KeyMaterial =
        Frost.trustedDealerKeygen(PrivateKey(ByteVector32(secret)), participants, threshold)

    private fun roomOf(material: KeyMaterial): String =
        SharedKeyDerivation.marmotGroupId(material.thresholdPublicKey.value.toHex(), path)

    /** An event signed by a quorum of [material]'s group, as the room its key derives at the admin path. */
    private fun signedByRoom(material: KeyMaterial, kind: Int, content: String, tags: Array<Array<String>>): Event {
        val createdAt = 1_700_000_000L
        val derived = SharedKeyDerivation.derive(material.thresholdPublicKey.value.toHex(), path)
        val id = EventHasher.hashId(pubKey = derived.hex, createdAt = createdAt, kind = kind, tags = tags, content = content)

        val message = ByteVector(id.hexToByteArray())
        val signerIds = listOf(0, 1)
        val nonces = signerIds.map { signerId ->
            SecretNonce.generate(
                sessionRandom = ByteVector32("a".repeat(63) + "${signerId + 1}"),
                secretShare = material.secretShares[signerId],
                publicShare = material.publicShares[signerId],
                tweakedThresholdPublicKey = derived.cache.tweakedPublicKey,
                message = message,
                extraInput = null,
            )
        }
        val session = Session.create(
            aggregatedNonce = IndividualNonce.aggregate(nonces.map { it.second }).right!!,
            signerIds = signerIds.map { it.toUInt() },
            signerPublicShares = signerIds.map { material.publicShares[it] },
            nParticipants = participants,
            threshold = threshold,
            tweakCache = derived.cache,
            message = message,
        )
        val partials = signerIds.mapIndexed { position, signerId ->
            session.sign(nonces[position].first, material.secretShares[signerId], signerId.toUInt()).right!!
        }
        val sig = session.aggregateSigs(partials).right!!.toByteArray().toHex()

        return Event(id = id, pubKey = derived.hex, createdAt = createdAt, kind = kind, tags = tags, content = content, sig = sig)
    }
}
