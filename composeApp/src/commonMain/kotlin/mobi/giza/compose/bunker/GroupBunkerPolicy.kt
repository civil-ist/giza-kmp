package mobi.giza.compose.bunker

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.Kind
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip46RemoteSigner.NostrConnectEvent
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import kotlin.time.Clock
import mobi.giza.compose.managers.GroupStatementRefusal
import mobi.giza.compose.nostr.RetiredKinds
import mobi.giza.compose.nostr.confederation.ConfederationKinds
import mobi.giza.compose.nostr.dkg.DkgRitualEvents
import mobi.giza.compose.nostr.frost.FrostSigningEvents
import mobi.giza.compose.nostr.frost.GovernanceStatementEvent
import mobi.giza.compose.nostr.frost.GroupKeyStateEvent
import mobi.giza.compose.nostr.inbox.InboxAnnouncement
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

    private val INTERNAL_PROTOCOL_RANGE: IntRange = 30300..30399

    private val BLOCKED_EXPLICIT_KINDS: Set<Kind> = buildSet {
        add(GovernanceStatementEvent.KIND)
        add(GroupKeyStateEvent.KIND)
        add(SubgroupBirthCertificateEvent.KIND)
        addAll(DkgRitualEvents.ALL)
        addAll(FrostSigningEvents.ALL)
        addAll(ConfederationKinds.ALL)
        addAll(ConfederationKinds.CHANGE_KINDS)
        add(ConfederationKinds.VOUCHER)
        add(InboxAnnouncement.KEY_KIND)
        add(InboxAnnouncement.RELAYS_KIND)
        add(InboxSeal.KIND)
        add(GiftWrapEvent.KIND)
        add(NostrConnectEvent.KIND)
        add(MLS_KEY_PACKAGE_KIND)
        add(MLS_WELCOME_KIND)
        add(MLS_GROUP_EVENT_KIND)
    }

    sealed interface Decision {
        data object Allowed : Decision
        data class Refused(val reason: String) : Decision
    }

    fun isBlockedKind(kind: Kind): Boolean =
        kind < 0 ||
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
        if (isBlockedKind(kind)) {
            return Decision.Refused("Event kind $kind is reserved for internal Giza protocol use")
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
