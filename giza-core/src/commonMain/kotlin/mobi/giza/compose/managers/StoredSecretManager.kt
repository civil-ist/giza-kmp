package mobi.giza.compose.managers

import androidx.room3.withWriteTransaction
import co.touchlab.kermit.Logger
import com.vitorpamplona.crypto.random.RandomInstance
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip44Encryption.Nip44
import fr.acinq.bitcoin.ByteVector
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.ByteVector64
import fr.acinq.bitcoin.Crypto
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.bitcoin.PublicKey
import kotlin.time.Clock
import kotlin.time.Instant
import mobi.giza.compose.nostr.MessageTime
import mobi.giza.compose.bunker.GroupBunkerKeyLifecycle
import mobi.giza.compose.cryptography.storedsecret.SecretCapsule
import mobi.giza.compose.cryptography.storedsecret.SecretDealer
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.DkgParticipantMessage
import mobi.giza.compose.database.model.DkgSession
import mobi.giza.compose.database.model.MarmotGroupEvent
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.StoredSecret
import mobi.giza.compose.database.model.StoredSecretHolder
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.types.DkgRitualStage
import mobi.giza.compose.database.model.types.KeyOrigin
import mobi.giza.compose.database.model.types.FrostSigningStage
import mobi.giza.compose.database.model.types.ShareGenerationState
import mobi.giza.compose.database.model.types.ShareStanding
import mobi.giza.compose.database.model.types.StoredSecretRecoveryState
import mobi.giza.compose.database.model.types.StoredSecretState
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.identity.CredentialParser
import mobi.giza.compose.identity.SignInCredential
import mobi.giza.compose.nostr.dkg.DkgRitualEvents
import mobi.giza.compose.nostr.groupdm.AdminSeal
import mobi.giza.compose.nostr.storedsecret.StoredSecretDeal
import mobi.giza.compose.nostr.storedsecret.StoredSecretEvents
import mobi.giza.compose.nostr.storedsecret.StoredSecretStatement
import mobi.giza.compose.nostr.storedsecret.StoredSecretType

/** Test hook for WAL verification inside stored-secret erasure and recovery paths. */
internal object StoredSecretWalScrub {
    internal var verifyScrub: suspend (GizaDatabase) -> Boolean = { it.scrubFreedPagesVerified() }
}

/**
 * A member storing a secret they hold with the group, by trusted dealer
 * (docs/group-stored-secrets.md).
 *
 * The dealer splits the secret `t`-of-`n` over the room's live key holders, with the room's
 * threshold ([SecretDealer.deal]), seals the deal to the holders and each share to its holder's
 * ChillDKG host key, and sends it as one inner event in the room. Each holder checks the table
 * and its own share, keeps the share on a dealt [DkgSession] -- which no lookup of the room's key
 * ever returns (D1) -- and acknowledges with a Schnorr signature by the share. Any holder that
 * finds the deal wrong declines out loud, and the deal fails for everyone.
 *
 * Once every holder has acknowledged, the dealer's device proposes a record for the room's key
 * to sign, and the group's signature on it is the decision to hold the secret (D7).
 */
object StoredSecretManager {
    private val logger = Logger.withTag("StoredSecretManager")

    /** Deterministic crash point after a refusal commits and before its DECLINE is broadcast. */
    internal var beforeDeclineBroadcastForTest: (suspend () -> Unit)? = null

    /** The largest label, in characters: it is a name, not a note. */
    const val MAX_LABEL_LENGTH = 80

    /** A share sealed to a host key: `share:secretId`, so a share cannot be replayed into another deal. */
    private fun sharePlaintext(share: PrivateKey, secretId: HexKey) = "${share.value.toHex()}:$secretId"

    // ---- dealing --------------------------------------------------------------------------------------------------

    /** Why a secret could not be dealt, in words a person can act on. */
    class DealRefused(message: String) : IllegalArgumentException(message)

    /**
     * Splits [secret] over the room's live key holders and sends the deal. The plaintext and the
     * dealt scalar live only in this call. Returns this device's row, which is [StoredSecretState.DEALING]
     * until every holder has checked their share.
     *
     * @throws DealRefused when the secret cannot be stored as asked: an unreadable nsec, the
     *   group's own key, one already held, a label or secret out of bounds.
     */
    suspend fun deal(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        userPublicKey: HexKey,
        nostrPrivateKey: ByteArray,
        type: StoredSecretType,
        label: String,
        secret: String,
    ): StoredSecret {
        val room = localChatRoom.chatRoom
        check(room.mlsGroupState != null) { "Only a group's own room can hold a secret" }
        val name = label.trim()
        if (name.isEmpty()) throw DealRefused("A stored secret needs a label")
        if (name.length > MAX_LABEL_LENGTH) throw DealRefused("A label is at most $MAX_LABEL_LENGTH characters")

        val roomKey = FrostSigningManager.completedKey(database, room.id, userPublicKey)
            ?: throw IllegalStateException("This group has no key to hold a secret with")
        val holders = holdersOf(database, roomKey)
        check(holders.any { it.member == userPublicKey }) { "Only a holder of the group's key can store a secret with it" }
        val t = roomKey.threshold
        check(holders.size >= t) { "Only ${holders.size} members hold the group's key; it takes $t" }

        val hostSecret = ChillDkgRitualManager.deriveHostSecretKey(nostrPrivateKey)
        val hostPublic = hostSecret.publicKey().value.toHex()

        val scalar: PrivateKey
        var capsule: SecretCapsule.Sealed? = null
        when (type) {
            StoredSecretType.NSEC -> {
                val credential = (CredentialParser.parse(secret) as? CredentialParser.Result.Recognised)?.credential
                val key = (credential as? SignInCredential.NostrSecret)?.privateKey
                    ?: throw DealRefused("That isn't a nostr secret key")
                val npub = key.publicKey().xOnly().value.toHex()
                if (npub == userPublicKey || npub in localProfileKeys(database)) throw DealRefused("This is your own key. Storing your own identity is not supported")
                if (npub == room.id) throw DealRefused("This is the group's own key")
                if (heldNpubs(database, room.id).contains(npub)) throw DealRefused("The group already holds this key")
                scalar = key
            }
            StoredSecretType.OPAQUE -> {
                if (secret.isBlank()) throw DealRefused("There is nothing to store")
                if (secret.encodeToByteArray().size > SecretCapsule.MAX_PLAINTEXT_BYTES) {
                    throw DealRefused("A stored secret is at most ${SecretCapsule.MAX_PLAINTEXT_BYTES / 1024} KB")
                }
                val k = randomScalar()
                capsule = SecretCapsule.seal(secret, k.publicKey(), randomScalar())
                // D7: the dealer opens what it sealed before anyone is sent anything.
                check(SecretCapsule.open(capsule.ciphertext, capsule.capsule * k) == secret) { "The secret did not seal" }
                scalar = k
            }
        }

        val material = SecretDealer.deal(scalar, holders.size, t, randomScalar().value.toByteArray())
        val thresholdPublicKey = material.thresholdPublicKey.value.toHex()
        val secretId = StoredSecretEvents.secretId(room.id, thresholdPublicKey, RandomInstance.bytes(32))

        val body = StoredSecretDeal(
            secret = secretId,
            type = type.wire,
            label = name,
            thresholdPublicKey = thresholdPublicKey,
            publicShares = material.publicShares.map { it.value.toHex() },
            threshold = t,
            holders = holders,
            dealerHostKey = hostPublic,
            capsule = capsule?.capsule?.value?.toHex(),
            ciphertext = capsule?.ciphertext,
        ).encode()

        val sealed = AdminSeal.seal(body, hostSecret, holders.map { it.host })
        val shares = holders.mapIndexed { id, holder ->
            holder.host to Nip44.encrypt(sharePlaintext(material.secretShares[id], secretId), hostSecret.value.toByteArray(), xOnly(holder.host)).encodePayload()
        }.toMap()

        val tags = arrayOf(
            arrayOf(StoredSecretEvents.SECRET_TAG, secretId),
            arrayOf("frost_key", secretId),
            arrayOf(StoredSecretEvents.HOST_KEY_TAG, hostPublic),
        ) + AdminSeal.slotTags(sealed.slots) + StoredSecretEvents.shareTags(shares)

        val event = broadcast(database, localChatRoom, userPublicKey, StoredSecretEvents.DEAL, sealed.content, tags)
        // The dealer is a holder like any other, and takes its share through the same checks.
        process(database, localChatRoom, event, userPublicKey, nostrPrivateKey)
        return database.storedSecretDao().getById(secretId)
            ?: throw IllegalStateException("The deal was sent and this device did not keep its own share")
    }

    /**
     * The room key's live holders, in participant order for a dealt key: the bytewise order of
     * their host keys, as a ceremony orders its participants and as [ShareGenerations] reads them
     * back.
     */
    suspend fun holdersOf(database: GizaDatabase, roomKey: DkgSession): List<StoredSecretDeal.Holder> =
        ShareGenerations.active(database, roomKey).roster
            .filter { it.standing == ShareStanding.LIVE }
            .map { StoredSecretDeal.Holder(it.memberPublicKey, it.hostPublicKey.lowercase()) }
            .sortedBy { it.host }

    /** The npubs of every profile on this device: storing one of those is out of scope (D6, check 4). */
    private suspend fun localProfileKeys(database: GizaDatabase): Set<HexKey> =
        database.unsignedNostrEventDao().getLocalAccounts().mapNotNull { it.unsignedNostrEvent?.pubKey }.toSet()

    private suspend fun heldNpubs(database: GizaDatabase, chatRoomId: String): Set<HexKey> =
        database.storedSecretDao().getForChatRoom(chatRoomId)
            .filter { it.state != StoredSecretState.FAILED && it.state != StoredSecretState.RETIRED }
            .mapNotNull { it.npub }
            .toSet()

    // ---- inbound --------------------------------------------------------------------------------------------------

    /** One inbound stored-secret message. Safe to call twice. */
    suspend fun process(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        innerEvent: Event,
        userPublicKey: HexKey,
        nostrPrivateKey: ByteArray,
    ) {
        when (innerEvent.kind) {
            StoredSecretEvents.DEAL -> acceptDeal(database, localChatRoom, innerEvent, userPublicKey, nostrPrivateKey)
            StoredSecretEvents.ACK -> recordAck(database, localChatRoom, innerEvent, userPublicKey)
            StoredSecretEvents.DECLINE -> recordDecline(database, localChatRoom, innerEvent)
            StoredSecretEvents.RECOVERY_REQUEST, StoredSecretEvents.RECOVERY_PARTIAL, StoredSecretEvents.RECOVERY_DECLINE ->
                StoredSecretRecoveryManager.process(database, localChatRoom, innerEvent, userPublicKey, nostrPrivateKey)
            else -> Unit
        }
    }

    private suspend fun acceptDeal(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        event: Event,
        userPublicKey: HexKey,
        nostrPrivateKey: ByteArray,
    ) {
        val secretId = StoredSecretEvents.parseSecretId(event.tags) ?: return
        val existing = database.storedSecretDao().getById(secretId)
        if (existing != null) {
            if (existing.state == StoredSecretState.RETIRED || existing.state == StoredSecretState.FAILED) {
                // Inbound filing happens before dispatch. A terminal tombstone must erase a
                // redelivered DEAL again rather than leaving its sealed shares beside the row.
                wipeShare(database, secretId)
            }
            return
        }
        // The id is the dealer's to choose, and a dealt key is filed under it beside the room's
        // own: one that names a key this device already holds -- the room's, above all -- is
        // refused before anything is written, or the upsert below would replace that key's share.
        if (database.dkgSessionDao().getSessionById(secretId, userPublicKey) != null) {
            logger.w("A deal names ${secretId.take(8)}, a key this device already holds; ignoring")
            return
        }
        val dealerHost = StoredSecretEvents.value(event.tags, StoredSecretEvents.HOST_KEY_TAG)?.lowercase()?.takeIf { it.length == 66 } ?: return

        val hostSecret = ChillDkgRitualManager.deriveHostSecretKey(nostrPrivateKey)
        val hostPublic = hostSecret.publicKey().value.toHex()
        val slots = AdminSeal.parseSlots(event.tags)

        // A member who is not a holder learns that a secret was stored, and nothing about it.
        if (hostPublic !in slots) {
            announceOnce(database, localChatRoom.chatRoom.id, ChatMessage.TYPE_STORED_SECRET_DEALT, "stored a secret with the group's admins.", event.pubKey, userPublicKey, MessageTime.claimed(event.createdAt))
            return
        }

        val refuse: suspend (String) -> Unit = { reason -> decline(database, localChatRoom, secretId, userPublicKey, reason) }

        val plaintext = AdminSeal.open(AdminSeal.Sealed(event.content, slots), hostSecret, hostPublic, dealerHost)
            ?: return refuse("The deal doesn't open")
        val deal = StoredSecretDeal.decode(plaintext) ?: return refuse("The deal can't be read")
        val type = deal.secretType()!!

        val myId = deal.holders.indexOfFirst { it.host == hostPublic && it.member == userPublicKey }
        val sealedShare = StoredSecretEvents.parseShares(event.tags)[hostPublic]
        val share = runCatching {
            Nip44.decrypt(sealedShare!!, hostSecret.value.toByteArray(), xOnly(dealerHost))
        }.getOrNull()?.split(":")?.takeIf { it.size == 2 && it[1] == secretId }
            ?.let { runCatching { PrivateKey(ByteVector32(it[0])) }.getOrNull() }

        val roomKey = FrostSigningManager.completedKey(database, localChatRoom.chatRoom.id, userPublicKey)
        val expected = roomKey?.let { holdersOf(database, it) }
        val thresholdPublicKey = runCatching { PublicKey(ByteVector(deal.thresholdPublicKey.hexToByteArray())) }.getOrNull()
        val publicShares = runCatching { deal.publicShares.map { PublicKey(ByteVector(it.hexToByteArray())) } }.getOrNull()
        val myName = "this device"

        val reason = when {
            deal.secret != secretId -> "The deal names another secret"
            deal.dealerHostKey != dealerHost -> "The deal names another dealer"
            deal.holders.none { it.member == event.pubKey && it.host == dealerHost } -> "Whoever stored it isn't one of its holders"
            roomKey == null || expected == null -> "This device doesn't hold the group's key"
            deal.holders != expected -> "The holders aren't the group's key holders"
            deal.threshold != roomKey.threshold -> "It takes ${deal.threshold} to open, and the group's threshold is ${roomKey.threshold}"
            myId < 0 -> "This device isn't one of its holders"
            thresholdPublicKey == null || publicShares == null || publicShares.size != deal.holders.size -> "The deal's key can't be read"
            share == null -> "The share sent to $myName doesn't open"
            !SecretDealer.checks(thresholdPublicKey, publicShares, deal.threshold, myId, share) -> "The share sent to $myName didn't match"
            type == StoredSecretType.NSEC && thresholdPublicKey.xOnly().value.toHex() == localChatRoom.chatRoom.id -> "This is the group's own key"
            type == StoredSecretType.NSEC && heldNpubs(database, localChatRoom.chatRoom.id).contains(thresholdPublicKey.xOnly().value.toHex()) -> "The group already holds this key"
            type == StoredSecretType.NSEC && thresholdPublicKey.xOnly().value.toHex().let { it == userPublicKey || it in localProfileKeys(database) } ->
                "This is the key of a profile on this device"
            type == StoredSecretType.OPAQUE && (deal.capsule == null || deal.ciphertext == null) -> "The sealed secret is missing"
            type == StoredSecretType.OPAQUE && runCatching { PublicKey(ByteVector(deal.capsule!!.hexToByteArray())).isValid() }.getOrDefault(false).not() -> "The sealed secret can't be read"
            type == StoredSecretType.OPAQUE && deal.ciphertext!!.length > MAX_CIPHERTEXT_LENGTH -> "The sealed secret is too large"
            deal.label.isBlank() || deal.label.length > MAX_LABEL_LENGTH -> "The label is empty or too long"
            else -> null
        }
        if (reason != null) {
            logger.w("Declining stored secret ${secretId.take(8)}: $reason")
            // A refusal is terminal at its first write: a crash before the DECLINE is sent must
            // never leave a shareless DEALING row that resume cannot distinguish from a live deal.
            if (myId >= 0 && deal.secret == secretId) {
                val now = Clock.System.now()
                database.withWriteTransaction {
                    database.storedSecretDao().upsert(
                        StoredSecret(
                            id = secretId,
                            chatRoomId = localChatRoom.chatRoom.id,
                            userPublicKey = userPublicKey,
                            type = type,
                            label = deal.label.take(MAX_LABEL_LENGTH),
                            thresholdPublicKey = deal.thresholdPublicKey,
                            threshold = deal.threshold,
                            dealerPublicKey = event.pubKey,
                            dealEventId = event.id,
                            dealHash = StoredSecretDeal.hashOf(plaintext),
                            state = StoredSecretState.FAILED,
                            failureReason = reason,
                        )
                    )
                    database.storedSecretDao().upsertHolders(
                        deal.holders.mapIndexed { id, holder ->
                            StoredSecretHolder(
                                secretId = secretId,
                                participantId = id,
                                memberPublicKey = holder.member,
                                hostPublicKey = holder.host,
                                declinedAt = if (id == myId) now else null,
                                declineReason = if (id == myId) reason else null,
                            )
                        }
                    )
                }
                announceOnce(
                    database,
                    localChatRoom.chatRoom.id,
                    ChatMessage.TYPE_STORED_SECRET_FAILED,
                    "“${deal.label.take(MAX_LABEL_LENGTH)}” couldn't be stored: $reason",
                    userPublicKey,
                    userPublicKey,
                    Clock.System.now(),
                )
            }
            return refuse(reason)
        }
        share!!
        publicShares!!

        val now = Clock.System.now()
        // The share, its key and the secret's row land together, or a crash between them leaves a
        // share this device would not know to wipe.
        database.withWriteTransaction {
            database.dkgSessionDao().upsert(
                DkgSession(
                    id = secretId,
                    chatRoomId = localChatRoom.chatRoom.id,
                    coordinatorPublicKey = event.pubKey,
                    userPublicKey = userPublicKey,
                    threshold = deal.threshold,
                    participantCount = deal.holders.size,
                    participantPublicKeys = DkgSession.formatParticipants(deal.holders.map { it.member }.toSet()),
                    stage = DkgRitualStage.COMPLETE,
                    hostPublicKey = hostPublic,
                    round1Random = "",
                    round2AuxRandom = "",
                    thresholdPublicKey = deal.thresholdPublicKey,
                    secretShare = share.value.toHex(),
                    publicShares = deal.publicShares.joinToString(","),
                    hostKeyApprovedAt = now,
                    origin = KeyOrigin.DEALT,
                    createdAt = now,
                )
            )
            // Generation 0's ids are read the way a ceremony's are: from each holder's host key.
            deal.holders.forEach { holder ->
                database.dkgSessionDao().upsert(
                    DkgParticipantMessage(sessionId = secretId, userPublicKey = userPublicKey, participantPublicKey = holder.member, kind = DkgRitualEvents.HOST_KEY, payload = holder.host)
                )
            }
            database.storedSecretDao().upsert(
                StoredSecret(
                    id = secretId,
                    chatRoomId = localChatRoom.chatRoom.id,
                    userPublicKey = userPublicKey,
                    type = type,
                    label = deal.label,
                    thresholdPublicKey = deal.thresholdPublicKey,
                    npub = if (type == StoredSecretType.NSEC) thresholdPublicKey!!.xOnly().value.toHex() else null,
                    capsule = deal.capsule,
                    ciphertext = deal.ciphertext,
                    threshold = deal.threshold,
                    dealerPublicKey = event.pubKey,
                    dealEventId = event.id,
                    dealHash = StoredSecretDeal.hashOf(plaintext),
                    createdAt = now,
                )
            )
            database.storedSecretDao().upsertHolders(
                deal.holders.mapIndexed { id, holder -> StoredSecretHolder(secretId, id, holder.member, holder.host) }
            )
        }
        announceOnce(database, localChatRoom.chatRoom.id, ChatMessage.TYPE_STORED_SECRET_DEALT, "stored “${deal.label}” with the group's admins.", event.pubKey, userPublicKey, MessageTime.claimed(event.createdAt))

        sendAck(database, localChatRoom, secretId, share, userPublicKey)

        // Answers that arrived before the deal did.
        database.marmotInnerEventDao()
            .getByChatRoomAndKinds(localChatRoom.chatRoom.id, listOf(StoredSecretEvents.ACK, StoredSecretEvents.DECLINE))
            .filter { StoredSecretEvents.parseSecretId(it.tags) == secretId && it.publicKey != userPublicKey }
            .forEach { stored ->
                process(database, localChatRoom, stored.toEvent(), userPublicKey, ByteArray(0))
            }
        settleIfAllAcked(database, localChatRoom, secretId, userPublicKey)
    }

    /** This holder's `ACK`, with the share's proof of possession; sent once, and marked here. */
    private suspend fun sendAck(database: GizaDatabase, localChatRoom: LocalChatRoom, secretId: HexKey, share: PrivateKey, userPublicKey: HexKey) {
        val sent = database.marmotInnerEventDao()
            .getByChatRoomAndKinds(localChatRoom.chatRoom.id, listOf(StoredSecretEvents.ACK))
            .any { it.publicKey == userPublicKey && StoredSecretEvents.parseSecretId(it.tags) == secretId }
        if (!sent) {
            val proof = Crypto.signSchnorr(ByteVector32(secretId), share, null)
            broadcast(
                database, localChatRoom, userPublicKey, StoredSecretEvents.ACK, "",
                arrayOf(arrayOf(StoredSecretEvents.SECRET_TAG, secretId), arrayOf(StoredSecretEvents.PROOF_TAG, proof.toHex())),
            )
        }
        markAcked(database, secretId, userPublicKey, Clock.System.now())
    }

    private suspend fun recordAck(database: GizaDatabase, localChatRoom: LocalChatRoom, event: Event, userPublicKey: HexKey) {
        val secretId = StoredSecretEvents.parseSecretId(event.tags) ?: return
        val secret = inRoom(database, secretId, localChatRoom) ?: return
        if (secret.state != StoredSecretState.DEALING) return
        val holder = database.storedSecretDao().getHolders(secretId).firstOrNull { it.memberPublicKey == event.pubKey } ?: return
        if (holder.ackedAt != null) return
        val key = database.dkgSessionDao().getSessionById(secretId, userPublicKey) ?: return
        val expected = key.publicShareList()?.getOrNull(holder.participantId) ?: return
        val proof = StoredSecretEvents.value(event.tags, StoredSecretEvents.PROOF_TAG)
            ?.let { runCatching { ByteVector64(it) }.getOrNull() }
        if (proof == null || !Crypto.verifySignatureSchnorr(ByteVector32(secretId), proof, expected.xOnly())) {
            logger.w("An acknowledgement for ${secretId.take(8)} carries no proof of its share")
            return
        }
        markAcked(database, secretId, event.pubKey, Instant.fromEpochSeconds(event.createdAt))
        settleIfAllAcked(database, localChatRoom, secretId, userPublicKey)
    }

    private suspend fun markAcked(database: GizaDatabase, secretId: HexKey, member: HexKey, at: Instant) {
        val holders = database.storedSecretDao().getHolders(secretId)
        holders.firstOrNull { it.memberPublicKey == member && it.ackedAt == null }?.let {
            database.storedSecretDao().upsertHolders(listOf(it.copy(ackedAt = at)))
        }
    }

    /** Every holder has its share: the deal is done, and the group is asked to hold it (Phase 5). */
    private suspend fun settleIfAllAcked(database: GizaDatabase, localChatRoom: LocalChatRoom, secretId: HexKey, userPublicKey: HexKey) {
        val secret = database.storedSecretDao().getById(secretId) ?: return
        if (secret.state != StoredSecretState.DEALING) return
        val holders = database.storedSecretDao().getHolders(secretId)
        if (holders.isEmpty() || holders.any { it.ackedAt == null }) return
        if (database.storedSecretDao().markAwaitingRecordIfDealing(secretId, Clock.System.now()) > 0) {
            onAllAcked(database, localChatRoom, secretId, userPublicKey)
        }
    }

    /**
     * Every holder has its share: the dealer's device asks the group to hold it, with a record
     * the room's key signs (D7). Nobody else has to remember to; a holder's device that sees
     * the deal settle does nothing but wait for the signature.
     */
    private suspend fun onAllAcked(database: GizaDatabase, localChatRoom: LocalChatRoom, secretId: HexKey, userPublicKey: HexKey) {
        val secret = database.storedSecretDao().getById(secretId) ?: return
        if (secret.dealerPublicKey != userPublicKey || secret.recordSessionId != null) return
        proposeRecord(database, localChatRoom, secret, userPublicKey)
    }

    /** The record, proposed for the room's key to sign. Idempotent on the secret's row. */
    suspend fun proposeRecord(database: GizaDatabase, localChatRoom: LocalChatRoom, secret: StoredSecret, userPublicKey: HexKey): String? {
        check(secret.chatRoomId == localChatRoom.chatRoom.id) { "Another group holds this secret" }
        val session = FrostSigningManager.proposeSigning(
            database = database,
            localChatRoom = localChatRoom,
            userPublicKey = userPublicKey,
            kind = StoredSecretEvents.RECORD,
            tags = arrayOf(arrayOf(StoredSecretEvents.SECRET_TAG, secret.id)),
            content = StoredSecretStatement(secret = secret.id, deal = secret.dealHash).encode(),
        )
        database.storedSecretDao().setRecordSessionIfUnset(secret.id, session.id, Clock.System.now())
        return session.id
    }

    /**
     * A signature the room's key made: a record moves the secret to held, on every holder's
     * device that ran the session. Called from `FrostSigningManager.complete`.
     */
    suspend fun onSigned(database: GizaDatabase, session: mobi.giza.compose.database.model.FrostSigningSession, signedEvents: List<Event>) {
        signedEvents.forEach { event ->
            when (event.kind) {
                StoredSecretEvents.RECORD -> {
                    val statement = StoredSecretStatement.decode(event.content) ?: return@forEach
                    val secret = signedFor(database, statement.secret, session) ?: return@forEach
                    if (statement.deal != secret.dealHash) return@forEach
                    val movedToHeld = database.storedSecretDao().markHeldIfDealing(
                        id = secret.id,
                        dealHash = statement.deal,
                        sessionId = session.id,
                        now = Clock.System.now(),
                    ) > 0
                    if (movedToHeld) {
                        announceOnce(
                            database, secret.chatRoomId, ChatMessage.TYPE_STORED_SECRET_HELD,
                            "The group now holds \u201c${secret.label}\u201d.", session.coordinatorPublicKey, secret.userPublicKey,
                            Clock.System.now(),
                        )
                    }
                }
                StoredSecretEvents.RETIRE -> onRetired(database, event, session)
            }
        }
    }

    /**
     * Asks the group to stop holding [secretId]: a retirement the room's key signs, after which
     * every holder wipes its share (docs/group-stored-secrets.md, Phase 11).
     */
    suspend fun proposeRetire(database: GizaDatabase, localChatRoom: LocalChatRoom, userPublicKey: HexKey, secretId: HexKey): String {
        val secret = database.storedSecretDao().getById(secretId) ?: throw IllegalStateException("This device holds no such secret")
        check(secret.chatRoomId == localChatRoom.chatRoom.id) { "Another group holds this secret" }
        check(secret.state == StoredSecretState.HELD) { "The group doesn't hold this secret" }
        return FrostSigningManager.proposeSigning(
            database = database,
            localChatRoom = localChatRoom,
            userPublicKey = userPublicKey,
            kind = StoredSecretEvents.RETIRE,
            tags = arrayOf(arrayOf(StoredSecretEvents.SECRET_TAG, secretId)),
            content = StoredSecretStatement(secret = secretId).encode(),
        ).id
    }

    /** The group no longer holds it: this device's share goes atomically with the transition, and the row stays to say so. */
    private suspend fun onRetired(database: GizaDatabase, event: Event, session: mobi.giza.compose.database.model.FrostSigningSession) {
        val statement = StoredSecretStatement.decode(event.content) ?: return
        val secret = signedFor(database, statement.secret, session) ?: return
        val (transitioned, scrubGeneration) = GroupBunkerKeyLifecycle.withKeyRevoked(
            chatRoomId = secret.chatRoomId,
            signAs = secret.id,
        ) {
            database.withWriteTransaction<Pair<Boolean, Long?>> {
                val current = database.storedSecretDao().getById(secret.id) ?: return@withWriteTransaction false to null
                when (current.state) {
                    StoredSecretState.HELD -> {
                        val cleared = clearShareRows(database, current.id, current.userPublicKey)
                        val updated = update(database, current) {
                            it.copy(
                                state = StoredSecretState.RETIRED,
                                walScrubPending = it.walScrubPending || cleared,
                                walScrubGeneration = if (cleared) it.walScrubGeneration + 1L else it.walScrubGeneration,
                            )
                        }
                        true to if (updated.walScrubPending) updated.walScrubGeneration else null
                    }
                    StoredSecretState.RETIRED -> {
                        val cleared = clearShareRows(database, current.id, current.userPublicKey)
                        val updated = if (cleared) {
                            update(database, current) {
                                it.copy(
                                    walScrubPending = true,
                                    walScrubGeneration = it.walScrubGeneration + 1L,
                                )
                            }
                        } else {
                            current
                        }
                        false to if (updated.walScrubPending) updated.walScrubGeneration else null
                    }
                    else -> false to null
                }
            }
        }
        if (scrubGeneration != null) scrubSecretIfVerified(database, secret.id, scrubGeneration)
        if (transitioned) {
            announceOnce(
                database, secret.chatRoomId, ChatMessage.TYPE_STORED_SECRET_RETIRED,
                "The group no longer holds \u201c${secret.label}\u201d. Every admin's share of it is deleted.", session.coordinatorPublicKey, secret.userPublicKey,
                Clock.System.now(),
            )
        }
    }

    private suspend fun recordDecline(database: GizaDatabase, localChatRoom: LocalChatRoom, event: Event) {
        val secretId = StoredSecretEvents.parseSecretId(event.tags) ?: return
        val secret = inRoom(database, secretId, localChatRoom) ?: return
        val holders = database.storedSecretDao().getHolders(secretId)
        val holder = holders.firstOrNull { it.memberPublicKey == event.pubKey } ?: return
        if (holder.declinedAt == null) {
            database.storedSecretDao().upsertHolders(
                listOf(holder.copy(declinedAt = Instant.fromEpochSeconds(event.createdAt), declineReason = event.content.take(280)))
            )
        }
        fail(database, secret, event.content.take(280), event.pubKey)
    }

    /** Declines a deal out loud, and fails it here too if this device had kept anything of it. */
    private suspend fun decline(database: GizaDatabase, localChatRoom: LocalChatRoom, secretId: HexKey, userPublicKey: HexKey, reason: String) {
        beforeDeclineBroadcastForTest?.invoke()
        val already = database.marmotInnerEventDao()
            .getByChatRoomAndKinds(localChatRoom.chatRoom.id, listOf(StoredSecretEvents.DECLINE))
            .any { it.publicKey == userPublicKey && StoredSecretEvents.parseSecretId(it.tags) == secretId }
        if (!already) {
            broadcast(database, localChatRoom, userPublicKey, StoredSecretEvents.DECLINE, reason, arrayOf(arrayOf(StoredSecretEvents.SECRET_TAG, secretId)))
        }
        database.storedSecretDao().getById(secretId)?.let { fail(database, it, reason, userPublicKey) }
    }

    /**
     * [secretId], if it is [localChatRoom]'s: a message about a secret counts only in the room
     * that holds it. Admins of two groups overlap, and a holder's ack, decline or request in one
     * room must not move a secret the other room holds.
     */
    internal suspend fun inRoom(database: GizaDatabase, secretId: HexKey, localChatRoom: LocalChatRoom): StoredSecret? =
        database.storedSecretDao().getById(secretId)?.takeIf { it.chatRoomId == localChatRoom.chatRoom.id }

    /**
     * [secretId], if [session] was signed by its own room's key: a record or a retirement is
     * the decision of the group that holds the secret, and of no other. [StoredSecretRefusal]
     * declines the rest before signing; this is the same rule on the way out, for a device
     * that signed before it held the secret, or a session it did not check.
     */
    private suspend fun signedFor(database: GizaDatabase, secretId: HexKey, session: mobi.giza.compose.database.model.FrostSigningSession): StoredSecret? {
        val secret = database.storedSecretDao().getById(secretId) ?: return null
        val key = database.dkgSessionDao().getSessionById(session.dkgSessionId, session.userPublicKey) ?: return null
        if (session.chatRoomId != secret.chatRoomId || !FrostSigningManager.isRoomCeremonyKey(database, secret.chatRoomId, key)) {
            logger.w("A signature about ${secretId.take(8)} from another group's key; ignoring")
            return null
        }
        return secret
    }

    /** The deal is over: nothing is held, and this device's share of it is wiped atomically with the transition. */
    private suspend fun fail(database: GizaDatabase, secret: StoredSecret, reason: String, actor: HexKey) {
        val currentBeforeRevoke = database.storedSecretDao().getById(secret.id) ?: return
        if (currentBeforeRevoke.state == StoredSecretState.HELD || currentBeforeRevoke.state == StoredSecretState.RETIRED) {
            return
        }
        val (transitioned, scrubGeneration) = GroupBunkerKeyLifecycle.withKeyRevoked(
            chatRoomId = secret.chatRoomId,
            signAs = secret.id,
        ) {
            database.withWriteTransaction<Pair<Boolean, Long?>> {
                val current = database.storedSecretDao().getById(secret.id) ?: return@withWriteTransaction false to null
                when (current.state) {
                    StoredSecretState.HELD, StoredSecretState.RETIRED -> false to null
                    StoredSecretState.FAILED -> {
                        val cleared = clearShareRows(database, current.id, current.userPublicKey)
                        val updated = if (cleared) {
                            update(database, current) {
                                it.copy(
                                    walScrubPending = true,
                                    walScrubGeneration = it.walScrubGeneration + 1L,
                                )
                            }
                        } else {
                            current
                        }
                        false to if (updated.walScrubPending) updated.walScrubGeneration else null
                    }
                    else -> {
                        val cleared = clearShareRows(database, current.id, current.userPublicKey)
                        val updated = update(database, current) {
                            it.copy(
                                state = StoredSecretState.FAILED,
                                failureReason = reason,
                                walScrubPending = it.walScrubPending || cleared,
                                walScrubGeneration = if (cleared) it.walScrubGeneration + 1L else it.walScrubGeneration,
                            )
                        }
                        true to if (updated.walScrubPending) updated.walScrubGeneration else null
                    }
                }
            }
        }
        if (scrubGeneration != null) scrubSecretIfVerified(database, secret.id, scrubGeneration)
        if (transitioned) {
            announceOnce(database, secret.chatRoomId, ChatMessage.TYPE_STORED_SECRET_FAILED, "“${secret.label}” couldn't be stored: $reason", actor, secret.userPublicKey, Clock.System.now())
        }
    }

    private suspend fun hasUnwipedShare(database: GizaDatabase, secretId: HexKey, userPublicKey: HexKey): Boolean {
        val key = database.dkgSessionDao().getSessionById(secretId, userPublicKey)?.takeIf { it.origin == KeyOrigin.DEALT }
        if (key != null) {
            if (key.secretShare != null || key.round1Random.isNotEmpty() || key.round2AuxRandom.isNotEmpty()) return true
            if (database.keyShareDao().getGenerations(key.id, key.userPublicKey).any { it.secretShare != null || it.state != ShareGenerationState.WIPED }) return true
        }
        val secret = database.storedSecretDao().getById(secretId) ?: return false
        if (dealRows(database, secret).any { it.content.isNotEmpty() || StoredSecretEvents.parseShares(it.tags).isNotEmpty() }) return true
        val recoveries = database.storedSecretDao().getRecoveries(secretId)
        if (recoveries.any { it.state != StoredSecretRecoveryState.CLOSED && it.state != StoredSecretRecoveryState.DECLINED }) return true
        if (recoveries.any { it.walScrubPending }) return true
        val requestIds = recoveries.mapTo(HashSet()) { it.id }
        if (requestIds.isEmpty()) return false
        return database.marmotInnerEventDao()
            .getByChatRoomAndKinds(secret.chatRoomId, listOf(StoredSecretEvents.RECOVERY_PARTIAL))
            .any { StoredSecretEvents.parseRequestId(it.tags) in requestIds }
    }

    private suspend fun dealRows(database: GizaDatabase, secret: StoredSecret): List<MarmotInnerEvent> =
        database.marmotInnerEventDao()
            .getByKinds(listOf(StoredSecretEvents.DEAL))
            .filter { StoredSecretEvents.parseSecretId(it.tags) == secret.id }

    /**
     * Atomically files an inbound or outbound `DEAL` inner row and its [outerGroupEventId] link:
     * erases any replaced outer transport/replay copies and immediately sanitizes (and returns
     * `false` to skip outbound broadcast) if the secret is already terminal or the row was already
     * sanitized.
     */
    internal suspend fun fileDealTransport(
        database: GizaDatabase,
        innerEvent: MarmotInnerEvent,
        outerEvent: NostrEvent?,
        outerGroupEvent: MarmotGroupEvent?,
        outerGroupEventId: HexKey,
    ): Boolean = database.withWriteTransaction {
        val existing = database.marmotInnerEventDao().getById(innerEvent.id)
        val previousOuterId = existing?.marmotGroupEventId?.takeIf { it != outerGroupEventId }
        if (previousOuterId != null) {
            database.marmotInnerEventDao().sanitizeOuterGroupEventsByIds(listOf(previousOuterId))
            database.marmotInnerEventDao().sanitizeOuterNostrEventsByIds(listOf(previousOuterId))
        }
        val secretId = StoredSecretEvents.parseSecretId(innerEvent.tags)
            ?: existing?.let { StoredSecretEvents.parseSecretId(it.tags) }
        val storedSecret = secretId?.let { database.storedSecretDao().getById(it) }
        val isTerminal = storedSecret?.let {
            it.state == StoredSecretState.RETIRED || it.state == StoredSecretState.FAILED
        } == true
        val alreadySanitized = existing != null &&
            existing.content.isEmpty() &&
            StoredSecretEvents.parseShares(existing.tags).isEmpty()
        val sanitizeNow = isTerminal || alreadySanitized
        if (outerEvent != null) {
            database.nostrEventDao().upsert(if (sanitizeNow) outerEvent.copy(content = "") else outerEvent)
        }
        if (outerGroupEvent != null) {
            database.marmotGroupEventDao().upsert(
                if (sanitizeNow) outerGroupEvent.copy(encryptedContent = "") else outerGroupEvent
            )
        }
        if (sanitizeNow) {
            if (outerEvent == null) {
                database.marmotInnerEventDao().sanitizeOuterNostrEventsByIds(listOf(outerGroupEventId))
            }
            if (outerGroupEvent == null) {
                database.marmotInnerEventDao().sanitizeOuterGroupEventsByIds(listOf(outerGroupEventId))
            }
            database.marmotInnerEventDao().upsert(
                innerEvent.copy(
                    marmotGroupEventId = outerGroupEventId,
                    content = "",
                    tags = emptyArray(),
                )
            )
            false
        } else {
            database.marmotInnerEventDao().upsert(
                innerEvent.copy(marmotGroupEventId = outerGroupEventId)
            )
            true
        }
    }

    /** Erases inner shares and both encrypted outer copies, retaining only id-only replay shells. */
    private suspend fun sanitizeDealRows(database: GizaDatabase, secret: StoredSecret): Boolean {
        val rows = dealRows(database, secret)
        if (rows.isEmpty()) return false
        val innerIds = rows.map { it.id }
        val outerIds = rows.mapNotNull { it.marmotGroupEventId }.distinct()
        innerIds.chunked(500).forEach { database.marmotInnerEventDao().sanitizePayloadsByIds(it) }
        outerIds.chunked(500).forEach { ids ->
            database.marmotInnerEventDao().sanitizeOuterGroupEventsByIds(ids)
            database.marmotInnerEventDao().sanitizeOuterNostrEventsByIds(ids)
        }
        return true
    }

    private suspend fun clearShareRows(database: GizaDatabase, secretId: HexKey, userPublicKey: HexKey): Boolean {
        var modified = false
        val now = Clock.System.now()
        val key = database.dkgSessionDao().getSessionById(secretId, userPublicKey)?.takeIf { it.origin == KeyOrigin.DEALT }
        if (key != null) {
            database.keyShareDao().getGenerations(key.id, key.userPublicKey)
                .filter { it.secretShare != null || it.state != ShareGenerationState.WIPED }
                .forEach { row ->
                    database.keyShareDao().upsert(row.copy(secretShare = null, state = ShareGenerationState.WIPED, wipedAt = now, updatedAt = now))
                    modified = true
                }
            if (key.secretShare != null || key.round1Random.isNotEmpty() || key.round2AuxRandom.isNotEmpty()) {
                database.dkgSessionDao().upsert(key.copy(secretShare = null, round1Random = "", round2AuxRandom = ""))
                modified = true
            }
        }
        val secret = database.storedSecretDao().getById(secretId)
        if (secret != null) {
            if (sanitizeDealRows(database, secret)) modified = true
            val recoveries = database.storedSecretDao().getRecoveries(secretId)
            val requestIds = recoveries.mapTo(HashSet()) { it.id }
            if (requestIds.isNotEmpty()) {
                database.marmotInnerEventDao()
                    .getByChatRoomAndKinds(secret.chatRoomId, listOf(StoredSecretEvents.RECOVERY_PARTIAL))
                    .filter { StoredSecretEvents.parseRequestId(it.tags) in requestIds }
                    .forEach { row ->
                        database.marmotInnerEventDao().deleteById(row.id)
                        StoredSecretEvents.parseRequestId(row.tags)?.let { reqId ->
                            database.storedSecretDao().bumpPendingRecoveryWalScrubGeneration(reqId)
                        }
                        modified = true
                    }
            }
            if (database.storedSecretDao().closeOpenRecoveriesForSecret(secretId, now) > 0) {
                modified = true
            }
        }
        return modified
    }

    private suspend fun scrubSecretIfVerified(
        database: GizaDatabase,
        secretId: HexKey,
        expectedGeneration: Long,
    ): Boolean {
        if (!StoredSecretWalScrub.verifyScrub(database)) return false
        return database.storedSecretDao().clearWalScrubPendingIfGeneration(secretId, expectedGeneration) > 0
    }

    /** This device's share of a dealt key, gone, with the write-ahead log truncated and verified behind it. */
    internal suspend fun wipeShare(database: GizaDatabase, secretId: HexKey): Boolean {
        val chatRoomId = database.storedSecretDao().getById(secretId)?.chatRoomId
        val performWipe: suspend () -> Pair<Boolean, Long?> = {
            database.withWriteTransaction {
                // The stored secret's owner's share; with no row left to say whose, every
                // profile's here (docs/two-profiles-in-one-group.md, D3).
                val owners = database.storedSecretDao().getById(secretId)?.userPublicKey?.let(::listOf)
                    ?: database.dkgSessionDao().getOwnersOf(secretId)
                val didClear = owners.map { clearShareRows(database, secretId, it) }.any { it }
                val current = database.storedSecretDao().getById(secretId)
                val updated = if (didClear && current != null) {
                    update(database, current) {
                        it.copy(
                            walScrubPending = true,
                            walScrubGeneration = it.walScrubGeneration + 1L,
                        )
                    }
                } else {
                    current
                }
                val token = if (updated?.walScrubPending == true) updated.walScrubGeneration else null
                didClear to token
            }
        }
        val (cleared, scrubGeneration) = if (chatRoomId != null) {
            GroupBunkerKeyLifecycle.withKeyRevoked(chatRoomId = chatRoomId, signAs = secretId, block = performWipe)
        } else {
            performWipe()
        }
        val scrubbed = if (scrubGeneration != null) scrubSecretIfVerified(database, secretId, scrubGeneration) else false
        return cleared || scrubbed
    }

    // ---- after a restart -----------------------------------------------------------------------------------------

    /**
     * Picks up whatever a crash or a kill cut short, for [userPublicKey]'s rooms. Each step is
     * one this device would have taken anyway, and each is idempotent, so the sweep can run on
     * every start; returns how many secrets it moved.
     *
     * - A deal on file with no row: it arrived and was never processed.
     * - A deal still `DEALING`: this device's own `ACK` may never have gone out, and answers
     *   on file may never have been counted.
     * - The dealer's secret, every holder acked and no record proposed.
     * - A record or retirement the room's key finished signing, whose effect here -- held,
     *   or retired and wiped -- never landed. The session reads `COMPLETE` before the effect
     *   is applied, so nothing else would ever apply it.
     */
    suspend fun resume(database: GizaDatabase, userPublicKey: HexKey, nostrPrivateKey: ByteArray): Int {
        var moved = 0
        database.marmotInnerEventDao().getByKinds(listOf(StoredSecretEvents.DEAL)).forEach { stored ->
            val secretId = StoredSecretEvents.parseSecretId(stored.tags) ?: return@forEach
            if (database.storedSecretDao().getById(secretId) != null) return@forEach
            val room = database.chatRoomDao().findChatRoomById(stored.chatRoomId) ?: return@forEach
            if (room.chatRoom.userPublicKey != userPublicKey) return@forEach
            runCatching { process(database, room, stored.toEvent(), userPublicKey, nostrPrivateKey) }
                .onFailure { logger.e("Could not resume the deal of ${secretId.take(8)}", it) }
            moved++
        }

        val rooms = database.storedSecretDao().getForUser(userPublicKey).groupBy { it.chatRoomId }
        rooms.forEach { (chatRoomId, secrets) ->
            val room = database.chatRoomDao().findChatRoomById(chatRoomId) ?: return@forEach
            secrets.forEach { secret ->
                runCatching { if (resumeSecret(database, room, secret, userPublicKey)) moved++ }
                    .onFailure { logger.e("Could not resume stored secret ${secret.id.take(8)}", it) }
            }
            // Signatures the room's key finished about any of them.
            database.frostSigningSessionDao().getSessionsForChatRoom(chatRoomId, userPublicKey)
                .filter { it.stage == FrostSigningStage.COMPLETE }
                .forEach { session ->
                    val statements = database.frostSigningSessionDao().getItems(session.id, session.userPublicKey).mapNotNull { item ->
                        val unsigned = Event.fromJsonOrNull(item.unsignedEventJson) ?: return@mapNotNull null
                        if (unsigned.kind !in StoredSecretEvents.STATEMENTS || item.signature == null) return@mapNotNull null
                        Event(item.eventId, unsigned.pubKey, unsigned.createdAt, unsigned.kind, unsigned.tags, unsigned.content, item.signature)
                    }
                    if (statements.isEmpty()) return@forEach
                    val before = statements.mapNotNull { StoredSecretStatement.decode(it.content)?.secret }
                        .associateWith { id ->
                            val row = database.storedSecretDao().getById(id)
                            Triple(row?.state, row?.walScrubPending, hasUnwipedShare(database, id, userPublicKey))
                        }
                    runCatching { onSigned(database, session, statements) }
                        .onFailure { logger.e("Could not resume signed session ${session.id.take(8)}", it) }
                    moved += before.count { (id, prev) ->
                        val row = database.storedSecretDao().getById(id)
                        Triple(row?.state, row?.walScrubPending, hasUnwipedShare(database, id, userPublicKey)) != prev
                    }
                }
        }
        return moved
    }

    /** One secret's unfinished deal, moved on as far as this device can; true if it moved. */
    private suspend fun resumeSecret(database: GizaDatabase, room: LocalChatRoom, secret: StoredSecret, userPublicKey: HexKey): Boolean {
        val before = database.storedSecretDao().getById(secret.id) ?: return false
        val recoveryCleaned = StoredSecretRecoveryManager.resumeCleanup(database, secret.id, userPublicKey)
        if (before.state == StoredSecretState.RETIRED || before.state == StoredSecretState.FAILED) {
            var declineRepublished = false
            if (before.state == StoredSecretState.FAILED) {
                val mine = database.storedSecretDao().getHolders(secret.id).firstOrNull { it.memberPublicKey == userPublicKey }
                if (mine?.declinedAt != null) {
                    val alreadySent = database.marmotInnerEventDao()
                        .getByChatRoomAndKinds(room.chatRoom.id, listOf(StoredSecretEvents.DECLINE))
                        .any { it.publicKey == userPublicKey && StoredSecretEvents.parseSecretId(it.tags) == secret.id }
                    if (!alreadySent) {
                        broadcast(
                            database,
                            room,
                            userPublicKey,
                            StoredSecretEvents.DECLINE,
                            mine.declineReason ?: before.failureReason.orEmpty(),
                            arrayOf(arrayOf(StoredSecretEvents.SECRET_TAG, secret.id)),
                        )
                        declineRepublished = true
                    }
                }
            }
            val shareWiped = if (hasUnwipedShare(database, secret.id, secret.userPublicKey)) {
                wipeShare(database, secret.id)
            } else {
                val current = database.storedSecretDao().getById(secret.id)
                if (current?.walScrubPending == true) {
                    scrubSecretIfVerified(database, secret.id, current.walScrubGeneration)
                } else {
                    false
                }
            }
            return shareWiped || recoveryCleaned || declineRepublished
        }
        if (before.state == StoredSecretState.DEALING) {
            val mine = database.storedSecretDao().getHolders(secret.id).firstOrNull { it.memberPublicKey == userPublicKey }
            val share = database.dkgSessionDao().getSessionById(secret.id, secret.userPublicKey)?.secretShare
            if (mine != null && mine.ackedAt == null && mine.declinedAt == null && share != null) {
                sendAck(database, room, secret.id, PrivateKey(ByteVector32(share)), userPublicKey)
            }
            database.marmotInnerEventDao()
                .getByChatRoomAndKinds(room.chatRoom.id, listOf(StoredSecretEvents.ACK, StoredSecretEvents.DECLINE))
                .filter { StoredSecretEvents.parseSecretId(it.tags) == secret.id }
                .forEach { process(database, room, it.toEvent(), userPublicKey, ByteArray(0)) }
            settleIfAllAcked(database, room, secret.id, userPublicKey)
        }
        val now = database.storedSecretDao().getById(secret.id) ?: return false
        if (now.state == StoredSecretState.AWAITING_RECORD && now.dealerPublicKey == userPublicKey && now.recordSessionId == null) {
            proposeRecord(database, room, now, userPublicKey)
        }
        val after = database.storedSecretDao().getById(secret.id)
        return recoveryCleaned || after?.state != before.state || after?.recordSessionId != before.recordSessionId
    }

    // ---- storage, transport and transcript ------------------------------------------------------------------------

    /** Upper bound on a deal's ciphertext: an 8 KiB plaintext, NIP-44's padding and base64. */
    private const val MAX_CIPHERTEXT_LENGTH = 12_000

    private suspend fun update(database: GizaDatabase, secret: StoredSecret, change: (StoredSecret) -> StoredSecret): StoredSecret {
        val current = database.storedSecretDao().getById(secret.id) ?: secret
        val now = Clock.System.now()
        val updated = change(current).copy(updatedAt = now, savedAt = now)
        database.storedSecretDao().upsert(updated)
        return updated
    }

    private fun randomScalar(): PrivateKey {
        while (true) {
            val candidate = PrivateKey(ByteVector32(RandomInstance.bytes(32)))
            if (candidate.isValid()) return candidate
        }
    }

    private fun xOnly(hostPublicKey: HexKey): ByteArray = hostPublicKey.hexToByteArray().copyOfRange(1, 33)

    private fun MarmotInnerEvent.toEvent(): Event =
        Event(id = id, pubKey = publicKey, createdAt = createdAt.epochSeconds, kind = kind, tags = tags, content = content, sig = "")

    internal suspend fun broadcast(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        author: HexKey,
        kind: Kind,
        content: String,
        tags: Array<Array<String>>,
    ): Event {
        var createdAt = Clock.System.now().epochSeconds
        var id = EventHasher.hashId(pubKey = author, createdAt = createdAt, kind = kind, tags = tags, content = content)
        var attempts = 0
        while (attempts < 16 && database.marmotInnerEventDao().getById(id) != null) {
            createdAt += 1
            id = EventHasher.hashId(pubKey = author, createdAt = createdAt, kind = kind, tags = tags, content = content)
            attempts += 1
        }
        database.marmotInnerEventDao().upsert(
            MarmotInnerEvent(id = id, publicKey = author, kind = kind, createdAt = Instant.fromEpochSeconds(createdAt), tags = tags, content = content, chatRoomId = localChatRoom.chatRoom.id)
        )
        return Event(id = id, pubKey = author, createdAt = createdAt, kind = kind, tags = tags, content = content, sig = "")
    }

    internal suspend fun announce(
        database: GizaDatabase,
        chatRoomId: String,
        messageType: String,
        content: String,
        actor: HexKey,
        userPublicKey: HexKey,
        // When it happened: the member's message for what they did, this device's clock for what
        // this device did or concluded (docs/message-timestamps.md, Phase 2).
        at: Instant,
    ) {
        database.chatMessageDao().upsert(
            ChatMessage(
                senderPublicKey = actor,
                isUserMessage = actor == userPublicKey,
                giftWrapPayloadId = null,
                marmotGroupEventId = null,
                marmotInnerEventId = null,
                chatRoomId = chatRoomId,
                content = content,
                messageType = messageType,
                createdAt = at,
            )
        )
    }

    /** [announce], once: a redelivered message writes no second line. */
    internal suspend fun announceOnce(
        database: GizaDatabase,
        chatRoomId: String,
        messageType: String,
        content: String,
        actor: HexKey,
        userPublicKey: HexKey,
        at: Instant,
    ) {
        if (database.chatMessageDao().countLines(chatRoomId, messageType, actor, content) > 0) return
        announce(database, chatRoomId, messageType, content, actor, userPublicKey, at)
    }
}
