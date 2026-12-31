package mobi.giza.compose.managers

import co.touchlab.kermit.Logger
import com.vitorpamplona.marmot.appComponents.NostrWelcomeWrapKeyV1
import com.vitorpamplona.marmot.groups.MarmotGroupPolicy
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageUtils
import com.vitorpamplona.marmot.mip02Welcome.MarmotPqWelcomeV1
import com.vitorpamplona.mls.group.MlsGroup
import com.vitorpamplona.mls.messages.KeyPackageBundle
import com.vitorpamplona.mls.tree.Credential
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import kotlin.io.encoding.Base64
import mobi.giza.compose.database.GizaDatabase

/**
 * A kind 442 post-quantum Welcome (`MarmotPqWelcomeV1`) to one of this app's KeyPackages, opened
 * into what the kind 444 path joins from (docs/post-quantum-ciphersuites.md, Phase 5).
 *
 * The envelope is X-Wing HPKE to the `0x8014` wrap key of exactly one package, bound to that
 * package's ref and to this account, so it is tried against every stored package's wrap key in
 * turn. A kind 442's author is a throwaway key (`E2`, transports/nostr.md), so the inviter is read
 * from the Welcome itself: the leaf that signed its GroupInfo.
 */
internal object PqWelcomeIntake {
    private val logger = Logger.withTag("PqWelcomeIntake")

    class Opened(
        /** The MLS Welcome, base64, as a kind 444 carries it. */
        val welcomeBase64: String,
        /** The account whose leaf signed the GroupInfo. */
        val inviterPublicKey: HexKey,
        /** The id of the bundle row whose package it was sealed to: the `e` a kind 444 would name. */
        val keyPackageEventId: HexKey,
    )

    /** [content] opened for [recipient], or null when it is malformed, for none of its packages, or names a tree by reference. */
    suspend fun open(database: GizaDatabase, content: String, recipient: HexKey): Opened? {
        val envelope = runCatching {
            val bytes = Base64.decode(content)
            require(Base64.encode(bytes) == content) { "not canonical base64" }
            MarmotPqWelcomeV1.parse(bytes)
        }.getOrElse {
            logger.w { "Refusing a kind 442 Welcome that does not parse: ${it.message}" }
            return null
        }
        val recipientBytes = recipient.hexToByteArray()
        for (row in database.marmotKeyPackageBundleDao().getAllMarmotKeyPackageBundles(recipient)) {
            val wrapHex = row.ncryptsecWrapPrivateKey ?: continue
            val keyPackage = runCatching { KeyPackageUtils.decodeKeyPackage(row.tlsEncodedMarmotKeyPackage) }.getOrNull() ?: continue
            val wrapPublic = (NostrWelcomeWrapKeyV1.presenceIn(keyPackage) as? NostrWelcomeWrapKeyV1.Presence.Present)?.key?.publicKey ?: continue
            val wrapPrivate = wrapHex.hexToByteArray()
            val plain = try {
                MarmotPqWelcomeV1.tryOpen(envelope, recipientBytes, MarmotPqWelcomeV1.Candidate(wrapPrivate, wrapPublic, keyPackage.reference()))
            } finally {
                wrapPrivate.fill(0)
            } ?: continue
            val payload = try {
                MarmotPqWelcomeV1.decodePlain(plain)
            } catch (e: IllegalArgumentException) {
                logger.w { "Refusing a kind 442 Welcome whose plaintext is malformed: ${e.message}" }
                return null
            } finally {
                plain.fill(0)
            }
            if (payload.ratchetTree != null) {
                // Phase 2: this app does not fetch a ratchet tree by reference yet.
                logger.w { "Ignoring a kind 442 Welcome that names its ratchet tree by reference" }
                return null
            }
            val bundle = KeyPackageBundle(
                keyPackage = keyPackage,
                initPrivateKey = row.ncryptsecInitPrivateKey.hexToByteArray(),
                encryptionPrivateKey = row.ncryptsecEncryptionPrivateKey.hexToByteArray(),
                signaturePrivateKey = row.ncryptsecSignaturePrivateKey.hexToByteArray(),
            )
            val inviter = runCatching {
                val staged = MlsGroup.stageWelcome(payload.mlsWelcome, bundle, MarmotGroupPolicy)
                val welcomer = staged.members().firstOrNull { it.first == staged.welcomerLeafIndex }?.second
                (welcomer?.credential as? Credential.Basic)?.identity?.toHexKey()
            }.getOrNull()
            if (inviter == null) {
                logger.w { "Refusing a kind 442 Welcome whose GroupInfo signer is not a member" }
                return null
            }
            return Opened(Base64.encode(payload.mlsWelcome), inviter, row.id)
        }
        logger.w { "Ignoring a kind 442 Welcome that no local KeyPackage's wrap key opens (likely another device's)" }
        return null
    }
}
