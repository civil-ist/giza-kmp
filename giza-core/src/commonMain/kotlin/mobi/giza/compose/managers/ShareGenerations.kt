package mobi.giza.compose.managers

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import fr.acinq.bitcoin.ByteVector
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.crypto.dkg.chill.ChillDKG
import fr.acinq.bitcoin.crypto.frost.FrostRefresh
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import fr.acinq.bitcoin.Crypto
import kotlin.time.Clock
import mobi.giza.compose.extensions.toHex
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.bitcoin.PublicKey
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.DkgSession
import mobi.giza.compose.database.model.KeyShareGeneration
import mobi.giza.compose.database.model.types.ShareGenerationState
import mobi.giza.compose.database.model.types.ShareStanding
import mobi.giza.compose.nostr.dkg.DkgRitualEvents

/**
 * The one door signing reads a share through (docs/frost-share-refresh.md,
 * Phase 6).
 *
 * A key's shares can be refreshed: every member given a new share of the same
 * key, on a new polynomial, so that the old ones stop combining with the new.
 * Which share signs, which public shares it is checked against, and who can
 * sign at all then depend on the *generation*. Generation 0 is what ChillDKG
 * made and lives on [DkgSession]; every later one is a [KeyShareGeneration]
 * row. Nothing outside this object should read `DkgSession.secretShare` to
 * sign: the day a key has been refreshed, that column is the share the group
 * has moved away from, and then nothing at all.
 */
object ShareGenerations {

    /**
     * One generation of a key's shares as this device holds it.
     *
     * [signerIds] is who can sign at this generation -- every participant whose
     * share is of it -- keyed by their nostr key. [participantIds] is everyone
     * who has an id at all, including a member withheld from the refresh that
     * made it: the ids are the ceremony's and do not move.
     */
    class Shares(
        val generation: Int,
        val secretShare: PrivateKey?,
        val publicShares: List<PublicKey>?,
        val signerIds: Map<HexKey, Int>,
        val participantIds: Map<HexKey, Int>,
        /** Every participant id of the key in order, retired ones included: who holds it, their host key, and what they hold. */
        val roster: List<RosterEntry> = emptyList(),
    ) {
        override fun toString(): String =
            "Shares(generation=$generation, secretShare=${if (secretShare == null) "null" else "<secret>"}, " +
                "signers=${signerIds.size}/${participantIds.size})"
    }

    /** One participant id at one generation. */
    data class RosterEntry(
        val participantId: Int,
        val memberPublicKey: HexKey,
        val hostPublicKey: HexKey,
        val standing: ShareStanding,
    )

    /**
     * The generation the group signs with, by this device's account: the newest
     * active one, or the ceremony's while there has been no refresh.
     *
     * A device withheld from the newest refresh gets that generation back with
     * no secret share, which is right: the group has moved on, and the share it
     * still holds signs nothing the group will aggregate.
     */
    suspend fun active(database: GizaDatabase, key: DkgSession): Shares =
        database.keyShareDao().getActive(key.id, key.userPublicKey)?.let { row -> fromRow(database, row) }
            ?: ceremony(database, key)

    /**
     * Generation [generation] of [key], or null when this device knows nothing of
     * it -- a refresh it never heard about -- or knows it only as pending, which
     * nothing signs with.
     */
    suspend fun at(database: GizaDatabase, key: DkgSession, generation: Int): Shares? {
        if (generation == 0) return ceremony(database, key)
        if (generation < 0) return null

        val row = database.keyShareDao().getGeneration(key.id, key.userPublicKey, generation) ?: return null
        if (row.state == ShareGenerationState.PENDING) return null

        return fromRow(database, row)
    }

    /**
     * Non-retired participant ids in [key] at [generation], including when [generation] is
     * still [ShareGenerationState.PENDING]. Returns `null` when [generation] is negative or
     * unknown to this device.
     *
     * Unlike [at], this reads pending generations' rosters so signing sessions targeting a
     * pending generation do not fall back to an older active generation whose retired members
     * are no longer authorized participants.
     */
    suspend fun participantIdsAt(database: GizaDatabase, key: DkgSession, generation: Int): Map<HexKey, Int>? {
        if (generation == 0) return ceremony(database, key).participantIds
        if (generation < 0) return null

        val row = database.keyShareDao().getGeneration(key.id, key.userPublicKey, generation) ?: return null
        return fromRow(database, row).participantIds
    }

    /**
     * The hash of a public-share table that a signed key state carries, so a
     * device can check its own table against the one the group signed: SHA-256
     * of the 33-byte shares in participant order.
     */
    fun publicSharesHash(publicShares: List<PublicKey>): String =
        Crypto.sha256(publicShares.fold(ByteArray(0)) { acc, p -> acc + p.value.toByteArray() }).toHex()

    /**
     * Deletes this device's shares of every generation of [key] older than
     * [generation] (docs/frost-share-refresh.md, Phase 8, and D6). The public
     * tables stay; the secrets go, and so does the ceremony randomness that
     * rebuilds generation 0's share on its own -- a wipe that left it would wipe
     * nothing. Then the write-ahead log is scrubbed, since it keeps page images
     * of everything written (`GizaDatabase.scrubFreedPages`).
     *
     * Nothing here proves deletion to anybody else. Each member's wipe is on
     * their own device, on trust.
     */
    suspend fun wipeBefore(database: GizaDatabase, key: DkgSession, generation: Int) {
        val now = Clock.System.now()
        database.keyShareDao().getGenerations(key.id, key.userPublicKey)
            .filter { it.generation < generation && (it.secretShare != null || it.state != ShareGenerationState.WIPED) }
            .forEach { row ->
                database.keyShareDao().upsert(row.copy(secretShare = null, state = ShareGenerationState.WIPED, wipedAt = now, updatedAt = now))
            }
        if (generation >= 1 && (key.secretShare != null || key.round1Random.isNotEmpty() || key.round2AuxRandom.isNotEmpty())) {
            // Emptied rather than nulled: the columns are not nullable, and a
            // COMPLETE ceremony never reads them again (ChillDkgRitualManager.advance
            // returns before it would).
            database.dkgSessionDao().upsert(key.copy(secretShare = null, round1Random = "", round2AuxRandom = ""))
        }
        database.scrubFreedPages()
    }

    /**
     * Rebuilds this device's share of every generation of [key] from its host
     * secret key alone, as a restored device would (docs/frost-share-refresh.md,
     * Phase 12): ChillDKG's recovery data gives generation 0, and each refresh's
     * recovery data, applied to the generation before, gives the next.
     *
     * The walk stops at the first generation this host key was withheld from --
     * its share there came from a repair, which leaves no recovery data, or from
     * nothing -- and at the first generation whose recovery data is not on file.
     * Returns the shares it could rebuild, by generation.
     */
    suspend fun recover(database: GizaDatabase, key: DkgSession, hostSecretKey: PrivateKey): Map<Int, PrivateKey> {
        val recovery = key.recoveryData ?: return emptyMap()
        val generation0 = ChillDKG.participantRecover(hostSecretKey, ByteVector(recovery.hexToByteArray())).secretShare ?: return emptyMap()
        return recoverFrom(database, key, hostSecretKey, generation0)
    }

    /** [recover], from a generation-0 share already in hand. */
    suspend fun recoverFrom(database: GizaDatabase, key: DkgSession, hostSecretKey: PrivateKey, generation0: PrivateKey): Map<Int, PrivateKey> {
        val shares = linkedMapOf(0 to generation0)
        var share = generation0
        for (row in database.keyShareDao().getGenerations(key.id, key.userPublicKey).sortedBy { it.generation }) {
            if (row.generation != shares.size) break
            val data = row.recoveryData ?: break
            val next = FrostRefresh.participantRecover(hostSecretKey, share, ByteVector(data.hexToByteArray()))
            share = next.newSecretShare?.takeIf { next.fault.isOk } ?: break
            shares[row.generation] = share
        }
        return shares
    }

    /** Whether this device can sign with [key] today: it holds a share of the generation the group signs with. */
    suspend fun canSign(database: GizaDatabase, key: DkgSession): Boolean =
        active(database, key).secretShare != null

    /** [member]'s participant id in [key], whatever their standing. */
    suspend fun participantIdOf(database: GizaDatabase, key: DkgSession, member: HexKey): Int? =
        active(database, key).participantIds[member] ?: ceremonyIds(ceremonyHostKeys(database, key))[member]

    /**
     * Generation 0: the ceremony's own output, read where the ceremony wrote it.
     *
     * The ids are each member's index in the ceremony's participant order, the
     * bytewise sort of the host public keys -- the same ordering ChillDKG hashed
     * into the session identity, and so the same one the public shares are in.
     * Deriving them rather than storing them means signing cannot disagree with
     * the ceremony that made the key.
     */
    private suspend fun ceremony(database: GizaDatabase, key: DkgSession): Shares {
        val hostKeys = ceremonyHostKeys(database, key)
        val ids = ceremonyIds(hostKeys)
        return Shares(
            generation = 0,
            secretShare = key.secretShare?.let { PrivateKey(ByteVector32(it)) },
            publicShares = key.publicShareList(),
            signerIds = ids,
            participantIds = ids,
            roster = ids.entries
                .sortedBy { it.value }
                .map { (member, id) -> RosterEntry(id, member, hostKeys.getValue(member), ShareStanding.LIVE) },
        )
    }

    private suspend fun ceremonyHostKeys(database: GizaDatabase, key: DkgSession): Map<HexKey, HexKey> {
        val allowed = key.participantPublicKeySet()
        return database.dkgSessionDao()
            .getMessagesByKind(key.id, key.userPublicKey, DkgRitualEvents.HOST_KEY)
            .let { rows -> if (allowed != null) rows.filter { it.participantPublicKey in allowed } else rows }
            .associate { it.participantPublicKey to it.payload.lowercase() }
    }

    private fun ceremonyIds(hostKeys: Map<HexKey, HexKey>): Map<HexKey, Int> {
        val order = hostKeys.values.sorted()
        return hostKeys.mapNotNull { (member, hostKey) ->
            order.indexOf(hostKey).takeIf { it >= 0 }?.let { member to it }
        }.toMap()
    }


    private suspend fun fromRow(database: GizaDatabase, row: KeyShareGeneration): Shares {
        val members = database.keyShareDao().getMembers(row.dkgSessionId, row.userPublicKey, row.generation)
        return Shares(
            generation = row.generation,
            secretShare = row.secretShare
                ?.takeIf { row.state == ShareGenerationState.ACTIVE || row.state == ShareGenerationState.RETIRING }
                ?.let { PrivateKey(ByteVector32(it)) },
            publicShares = row.publicShareList(),
            signerIds = members
                .filter { it.standing == ShareStanding.LIVE }
                .associate { it.memberPublicKey to it.participantId },
            participantIds = members
                .filter { it.standing != ShareStanding.RETIRED }
                .associate { it.memberPublicKey to it.participantId },
            roster = members
                .sortedBy { it.participantId }
                .map { RosterEntry(it.participantId, it.memberPublicKey, it.hostPublicKey.lowercase(), it.standing) },
        )
    }
}
