package mobi.giza.compose.bunker

import com.vitorpamplona.marmot.foundation.appEvents.MarmotAppEvent
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.Kind
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip46RemoteSigner.NostrConnectEvent
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import com.vitorpamplona.quartz.nipC7Chats.ChatEvent
import kotlin.time.Clock
import mobi.giza.compose.managers.GroupStatementRefusal
import mobi.giza.compose.nostr.RetiredKinds
import mobi.giza.compose.nostr.storedsecret.StoredSecretEvents
import mobi.giza.compose.nostr.confederation.ConfederationKinds
import mobi.giza.compose.nostr.dkg.DkgRitualEvents
import mobi.giza.compose.nostr.frost.FrostSigningEvents
import mobi.giza.compose.nostr.frost.GovernanceStatementEvent
import mobi.giza.compose.nostr.frost.GroupKeyStateEvent
import mobi.giza.compose.nostr.groupdm.GroupEcdhEvents
import mobi.giza.compose.nostr.inbox.InboxAnnouncement
import mobi.giza.compose.nostr.inbox.InboxKeyRitualEvents
import mobi.giza.compose.nostr.inbox.InboxSeal
import mobi.giza.compose.nostr.subgroup.SubgroupBirthCertificateEvent

/**
 * Fail-closed security policy governing what an external NIP-46 client may ask a Giza
 * FROST threshold group to sign.
 *
 * Every allowed request still requires `t-of-n` human admins to explicitly approve the
 * resulting FROST signing proposal inside Giza (`autoApproveCoordinator = false`).
 * This policy exists as defense in depth so an external app can never smuggle internal
 * Giza governance, key-state, DKG, confederation, inbox, MLS, retired wallet kinds, or
 * timestamp-pinning replaceable events into the approval queue.
 */
object GroupBunkerPolicy {
    const val MAX_CONTENT_BYTES = 64 * 1024
    const val MAX_TAGS = 256
    const val MAX_TAG_ELEMENTS = 32
    const val MAX_TAG_ELEMENT_BYTES = 1024
    const val MAX_TOTAL_TAG_BYTES = 16 * 1024

    /**
     * Bounds on client-requested `created_at` timestamps relative to wall-clock time.
     * Prevents far-future timestamp pinning attacks on replaceable/addressable events
     * (e.g. `kind:0`, `30617`, `30009`) while tolerating minor client clock skew.
     */
    const val MAX_FUTURE_DRIFT_SECONDS = 300L // 5 minutes
    const val MAX_PAST_DRIFT_SECONDS = 3600L // 1 hour

    private const val MLS_KEY_PACKAGE_KIND = 443
    private const val MLS_WELCOME_KIND = 444
    private const val MLS_GROUP_EVENT_KIND = 445
    private const val PR_QUORUM_ATTESTATION_KIND = 31980
    private const val PR_REVIEW_ATTESTATION_KIND = 31981

    private val INTERNAL_PROTOCOL_RANGE: IntRange = 30300..30399

    private val BLOCKED_EXPLICIT_KINDS: Set<Kind> = buildSet {
        add(GovernanceStatementEvent.KIND)
        add(GroupKeyStateEvent.KIND)
        add(SubgroupBirthCertificateEvent.KIND)
        addAll(DkgRitualEvents.ALL)
        addAll(FrostSigningEvents.ALL)
        // A stored secret's deal, answers, record and retirement: the group decides those in its
        // own room, and an outside app asking it to sign one is never the group deciding.
        addAll(StoredSecretEvents.ALL)
        addAll(ConfederationKinds.ALL)
        addAll(ConfederationKinds.CHANGE_KINDS)
        add(ConfederationKinds.VOUCHER)
        addAll(GroupEcdhEvents.ALL)
        addAll(InboxKeyRitualEvents.ALL)
        add(InboxAnnouncement.KEY_KIND)
        add(InboxAnnouncement.RELAYS_KIND)
        add(InboxSeal.KIND)
        add(ChatEvent.KIND)
        add(KeyPackageEvent.KIND)
        add(MarmotAppEvent.KIND_SYSTEM)
        add(MarmotAppEvent.KIND_EDIT)
        add(GiftWrapEvent.KIND)
        add(NostrConnectEvent.KIND)
        add(MLS_KEY_PACKAGE_KIND)
        add(MLS_WELCOME_KIND)
        add(MLS_GROUP_EVENT_KIND)
        add(PR_QUORUM_ATTESTATION_KIND)
        add(PR_REVIEW_ATTESTATION_KIND)
    }

    sealed interface Decision {
        data object Allowed : Decision
        data class Refused(val reason: String) : Decision
    }

    fun isBlockedKind(kind: Kind): Boolean =
        kind !in 0..65535 ||
            kind in BLOCKED_EXPLICIT_KINDS ||
            kind in INTERNAL_PROTOCOL_RANGE ||
            kind in RetiredKinds.WALLET ||
            kind in RetiredKinds.GROUP_LIGHTNING

    fun validate(
        template: EventTemplate<*>,
        nowEpochSeconds: Long = Clock.System.now().epochSeconds,
    ): Decision = validate(
        kind = template.kind,
        tags = template.tags,
        content = template.content,
        createdAt = template.createdAt,
        nowEpochSeconds = nowEpochSeconds,
    )

    fun validate(
        kind: Kind,
        tags: Array<Array<String>>,
        content: String,
        createdAt: Long? = null,
        nowEpochSeconds: Long = Clock.System.now().epochSeconds,
    ): Decision {
        if (kind !in 0..65535) {
            return Decision.Refused("Event kind must be in the NIP-01 range 0..65535")
        }
        if (isBlockedKind(kind)) {
            return Decision.Refused("Event kind $kind is reserved for this app's own protocol")
        }
        if (createdAt != null) {
            if (createdAt <= 0L) {
                return Decision.Refused("Event created_at timestamp must be positive")
            }
            if (createdAt > nowEpochSeconds + MAX_FUTURE_DRIFT_SECONDS) {
                return Decision.Refused(
                    "Event created_at is more than ${MAX_FUTURE_DRIFT_SECONDS}s in the future",
                )
            }
            if (createdAt < nowEpochSeconds - MAX_PAST_DRIFT_SECONDS) {
                return Decision.Refused(
                    "Event created_at is more than ${MAX_PAST_DRIFT_SECONDS}s in the past",
                )
            }
        }
        if (content.encodeToByteArray().size > MAX_CONTENT_BYTES) {
            return Decision.Refused("Event content exceeds ${MAX_CONTENT_BYTES} byte bunker limit")
        }
        if (tags.size > MAX_TAGS) {
            return Decision.Refused("Event exceeds $MAX_TAGS tag bunker limit")
        }
        if (tags.any { it.size > MAX_TAG_ELEMENTS }) {
            return Decision.Refused("Event tag exceeds $MAX_TAG_ELEMENTS element bunker limit")
        }
        var totalTagBytes = 0L
        for (tag in tags) {
            for (element in tag) {
                val elementBytes = element.encodeToByteArray().size
                if (elementBytes > MAX_TAG_ELEMENT_BYTES) {
                    return Decision.Refused("Event tag element exceeds $MAX_TAG_ELEMENT_BYTES byte bunker limit")
                }
                totalTagBytes += elementBytes
                if (totalTagBytes > MAX_TOTAL_TAG_BYTES) {
                    return Decision.Refused("Event tags exceed $MAX_TOTAL_TAG_BYTES total byte bunker limit")
                }
            }
        }
        val probe = Event(
            id = "",
            pubKey = "",
            createdAt = createdAt ?: 0L,
            kind = kind,
            tags = tags,
            content = content,
            sig = "",
        )
        GroupStatementRefusal.of(probe)?.let { why ->
            return Decision.Refused("Refused by group statement policy: $why")
        }
        return Decision.Allowed
    }
}
