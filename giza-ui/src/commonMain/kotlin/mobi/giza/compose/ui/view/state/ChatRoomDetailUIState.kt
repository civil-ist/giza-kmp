package mobi.giza.compose.ui.view.state

import mobi.giza.compose.repository.model.SharesSummary
import mobi.giza.compose.repository.model.MemberActionOption
import mobi.giza.compose.repository.model.InboxRowSummary
import mobi.giza.compose.repository.model.GroupDmRow
import mobi.giza.compose.repository.model.GovernanceStatus
import mobi.giza.compose.repository.model.AdminLeave
import mobi.giza.compose.repository.GroupMadeHere
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.database.model.GroupKeyState
import mobi.giza.compose.managers.SubgroupManager
import mobi.giza.compose.database.model.GroupSignedEvent
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.nostr.GroupNostrProfile
import mobi.giza.compose.nostr.GroupPost
import mobi.giza.compose.nostr.GroupRelayList

sealed interface ChatRoomDetailUIState {
    data class Loaded(
        val localChatRoom: LocalChatRoom,
        /**
         * What the group has said this room signs with, or null while it has
         * said nothing.
         *
         * Sits above everything else on the screen because it is the fact the
         * rest of the room's signed work stands on: which key the room signs as
         * decides whether anything it has signed will be believed.
         */
        val groupKeyState: GroupKeyState? = null,
        /**
         * The event the group signed to say it, as the group signed it.
         *
         * Held beside [groupKeyState] rather than derived from it, because a
         * state is this device's reading and this is the statement -- with the
         * signature on it, which is the part worth copying somewhere it can be
         * checked. Null on a device that holds the reading and not the event.
         */
        val signedGroupKeyStateEvent: GroupSignedEvent? = null,
        /**
         * The groups this one has certified as its children.
         *
         * Off the parent's own signed certificates, so it lists a subgroup this
         * device holds no room for -- which is the normal position of a member
         * who is not in it, and of everybody between the certificate being
         * signed and the room being created.
         */
        val subgroups: List<SubgroupManager.Subgroup> = emptyList(),
        /**
         * The groups this room is a subgroup of, in canonical order, or none
         * when it is nobody's child.
         *
         * Verified: they come off the room's lineage, which only carries parents
         * whose certificates were checked. A member welcomed in after the
         * founding holds no state and so sees nothing here, even in a room that
         * really is a subgroup.
         */
        val parentChatRoomIds: List<HexKey> = emptyList(),
        /**
         * Whether this device could open a subgroup here at all.
         *
         * Two conditions and both are about capability rather than permission.
         * The room has to be a Marmot one, since a NIP-17 room has no admins to
         * be a parent's. And this device has to hold a share of the group's key,
         * because certifying a child is a signature by the parent and
         * `FrostSigningManager.proposeSigningBatch` throws for a device that
         * cannot make one -- throwing at a button is not a UI.
         *
         * The rest of the refusals are the picker's, where they can name who is
         * missing and what to do about it.
         */
        val canAddSubgroup: Boolean = false,
        /**
         * The kind:0 the group signed about itself, or null while this device holds
         * none. docs/group-nostr-profile-and-posts.md.
         */
        val groupNostrProfile: GroupNostrProfile? = null,
        /**
         * The kind:1s the group signed as itself, newest first, as many as this
         * device holds. docs/group-nostr-profile-and-posts.md.
         */
        val groupPosts: List<GroupPost> = emptyList(),
        /**
         * Where the group has said it lives on nostr, one entry per relay set, for the
         * row that counts how many it has agreed; the lists are read on
         * `GroupRelaysScreen`. Empty only in a room with none of this to say.
         * docs/group-nostr-profile-and-posts.md, D1.
         */
        val groupRelayLists: List<GroupRelayList> = emptyList(),
        /** How many confederation proposals naming this group this device holds. docs/confederation.md. */
        val confederationProposalCount: Int = 0,
        /** The group's inbox, for its row; null where this device has nothing of it to show. */
        val inbox: InboxRowSummary? = null,

        /** The formed confederations this group is a member of, as (id, name): each opens its own screen. */
        val memberConfederations: List<Pair<String, String>> = emptyList(),

        /** What the group's direct messages show here, or nothing. docs/group-threshold-ecdh.md. */
        val groupDmRow: GroupDmRow? = null,
        /**
         * Whether this device could put a profile or a post to the group's quorum:
         * a Marmot room it has not left, not disbanded, where it holds a share of
         * the key (D4 of docs/group-nostr-profile-and-posts.md). Capability, not
         * permission -- any member with a share may propose, and the quorum is what
         * decides. The identity's own capability, an npub that cannot sign at all,
         * is the screen's to add: it is a composition local, not room state.
         */
        val canProposeAsGroup: Boolean = false,
        /**
         * Whether this device could open a subgroup here but for the room's own
         * certificate saying `wallet=guarded`: a guarded group's subgroups are
         * guarded, and Giza takes no part in wallets. docs/giza-wallet-removal.md, W5.
         */
        val subgroupsNeedAWallet: Boolean = false,
        /**
         * Whether this device administers a current-profile room: it may remove a
         * member and disband the group, both commits through the publish gate. A
         * legacy room has neither action, and a member who is not an admin has
         * neither either. See docs/marmot-v2.md, Phase 7.
         */
        val canGovern: Boolean = false,
        /**
         * "Allow peer-to-peer files", as the group's signed media policy says it, or null where
         * there is no such setting to show: a legacy room, or the feature off.
         * docs/p2p-media-webtorrent.md, D6.
         */
        val peerToPeerFiles: Boolean? = null,
        /** Whether a change to the room's settings needs the group's signature: a governed room. */
        val settingsNeedGroupSignature: Boolean = false,
        /**
         * Whether the room takes new members: a Marmot room with a threshold key
         * behind it, still open. A one-to-one chat and a group its creator runs
         * alone take none -- inviting a third person is how one would become a
         * group run by one person. docs/remove-convenient-groups.md, D7.
         */
        val canInvite: Boolean = false,
        /**
         * The group's lifecycle says it is over. Absorbing: nothing is sent into it
         * and nobody rejoins, so every write entrance is hidden and the room says so.
         */
        val isDisbanded: Boolean = false,
        /**
         * The room's key as the Shares section shows it: the generation, who
         * holds what, and what this device is asked or may start. Null when the
         * room has no key (docs/frost-share-refresh.md, Phase 11).
         */
        val shares: SharesSummary? = null,
        /**
         * Who administers the room, read off the group's state rather than the
         * participants' `adminAt` flags. Labels each member row **Admin**.
         * docs/member-admin-promotion.md, D1 and Phase 11.
         */
        val adminPublicKeys: Set<HexKey> = emptySet(),
        /**
         * Who holds a live share of the room's key, for the **Holds a share**
         * label. Shown apart from [adminPublicKeys] on purpose: when the two
         * disagree, an enrollment or a rotation is still owed. Empty while share
         * rotation is behind its flag.
         */
        val shareHolders: Set<HexKey> = emptySet(),
        /**
         * What each member row's menu offers, by public key, open or not, with the
         * reasons an item is not; absent means no menu. Every other member has an
         * entry whatever the viewer's role, and this device's own row has one only
         * when stepping down is open. docs/member-row-actions.md, D1 and D2.
         */
        val memberActions: Map<HexKey, List<MemberActionOption>> = emptyMap(),
        /**
         * Members of a NIP-17 room whose inbox this device has not found, so what is sent to them
         * may not reach them yet (docs/nip17-inbox-routing.md, Phase 6). Empty for a keyed room,
         * whose messages go to the room's relays.
         */
        val membersWithoutInbox: Set<HexKey> = emptySet(),
        /** How **Leave group** goes when this device is an admin; null when it is not. */
        val adminLeave: AdminLeave? = null,
        /** Where a keyed room stands on needing the group's signature; null for any other room. */
        val governance: GovernanceStatus? = null,
        /**
         * An offer to this device's account to become an admin of this keyed room,
         * by public key of the offer and of who made it; null when there is none.
         * docs/member-admin-promotion.md, Phase 8.
         */
        val promotionOffer: Pair<HexKey, HexKey>? = null,
        /**
         * Founding members this room's founding invite never reached -- only ever
         * non-empty on the device that made the room, while it is still at epoch 0.
         * See `MarmotGroupCreation.uninvitedFounders`; docs/robust-group-admins.md,
         * Phase 4.
         */
        val uninvitedFounders: Set<HexKey> = emptySet(),
        /**
         * What to call the founders [uninvitedFounders] names. They are not in this
         * room, by definition, so the room's own rows cannot be asked.
         */
        val founderNames: Map<HexKey, String> = emptyMap(),
        /**
         * The groups this room's members have made in it, when this is a NIP-17
         * room: each one's ceremony, and the room its key makes once it has one. A
         * NIP-17 room has no admins of its own; those rooms are where its members
         * are admins, one per group. docs/robust-group-admins.md, Phase 5, and
         * docs/nip17-multiple-ceremonies.md, Phase 5.
         */
        val groups: List<GroupMadeHere> = emptyList(),
        /**
         * Who runs this group alone, when it is one: a Marmot room with no key
         * behind it, more than two members and one admin -- a group made before
         * every group was robust, or one a Bennu peer made. Null for every other
         * room, a one-to-one chat included, since one person running a chat for
         * two is not news. docs/remove-convenient-groups.md, Phase 5.
         */
        val soleAdminName: String? = null,
        /**
         * Whether this room requires `marmot.group.account-devices.v1` (`0x800d`), is eligible
         * to turn it on, or why it cannot synchronize across linked devices.
         */
        val multiDeviceStatus: MultiDeviceRoomStatus = MultiDeviceRoomStatus.NotApplicable,
        /**
         * Whether this device holds a live FROST signing share for this room's key.
         * False on a linked sibling device that only holds read-only group-signed metadata.
         */
        val canSign: Boolean = false,
    ): ChatRoomDetailUIState {
        /**
         * True when the room has a verified [groupKeyState] but this device holds no signing share
         * for it (e.g. a linked device showing read-only group-signed state).
         */
        val isReadOnlySigningDevice: Boolean
            get() = groupKeyState != null && !canSign
    }

    data class Error(
        val message: String
    ): ChatRoomDetailUIState
    data object Loading: ChatRoomDetailUIState
}

sealed interface MultiDeviceRoomStatus {
    data object NotApplicable : MultiDeviceRoomStatus

    data object LegacyUnsynchronized : MultiDeviceRoomStatus

    data object Active : MultiDeviceRoomStatus

    data class EligibleForAdmin(val governed: Boolean) : MultiDeviceRoomStatus

    data class Unavailable(val reason: Reason) : MultiDeviceRoomStatus {
        enum class Reason {
            NOT_ADMIN,
            MEMBERS_NOT_READY,
            DEVICE_LIMIT_EXCEEDED,
        }
    }
}
