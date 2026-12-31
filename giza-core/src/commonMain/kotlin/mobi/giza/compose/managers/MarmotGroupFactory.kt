package mobi.giza.compose.managers

import com.vitorpamplona.crypto.curve25519.Ed25519
import com.vitorpamplona.crypto.random.RandomInstance
import com.vitorpamplona.marmot.appComponents.AccountDevicesV1
import com.vitorpamplona.marmot.appComponents.CurrentProfileGroupFactory
import com.vitorpamplona.marmot.appComponents.EncryptedMediaPolicyV2
import com.vitorpamplona.marmot.appComponents.GroupProfileV1
import com.vitorpamplona.marmot.groups.MarmotGroupPolicy
import com.vitorpamplona.marmot.groups.currentGroupState
import com.vitorpamplona.marmot.mip01Groups.MarmotGroupData
import com.vitorpamplona.marmot.mip01Groups.MlsCiphersuite
import com.vitorpamplona.crypto.mldsa.MlDsaKeyPair
import com.vitorpamplona.marmot.appComponents.accountIdentityProof.AccountIdentityProofs
import com.vitorpamplona.mls.components.AppDataDictionary
import com.vitorpamplona.mls.components.ComponentData
import com.vitorpamplona.mls.components.ComponentsList
import com.vitorpamplona.mls.group.MlsGroup
import com.vitorpamplona.mls.messages.MlsKeyPackage
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import mobi.giza.compose.nostr.MarmotProfile
import mobi.giza.compose.nostr.media.GroupMediaPolicy

enum class AccountDevicesActivationResult {
    ACTIVATED,
    PROPOSED_FOR_QUORUM,
}

/**
 * The one place a Marmot group is minted, on whichever profile new rooms are on.
 *
 * Two sites make rooms -- a direct message, and the derived room
 * `MarmotGroupCreation` builds around a threshold key. A third, the "convenient"
 * group its creator ran alone, went with docs/remove-convenient-groups.md, and
 * `MarmotRoomEntryPointsJvmTest` keeps it gone. Each used to hand
 * `MlsGroup.create` a `0xF2EE` extension of its own. The current profile is not one
 * more extension: epoch 0 carries `required_capabilities` naming extension `0x0006`
 * and proposal `0x0008`, a GroupContext dictionary with the required-component list,
 * the admin policy, the routing and the profile, and the creator's leaf with its
 * account identity proof -- and no `0xF2EE` at all, because RFC 9420 requires every
 * member to support every GroupContext extension and an MDK leaf does not advertise
 * it. So the profile is decided here, once, from [MarmotProfile.DEFAULT_FOR_NEW_ROOMS]
 * unless a caller says otherwise, and the sites only say what the room is.
 *
 * **The routing id.** A legacy room's `nostr_group_id` is its room id; that is how
 * every room was keyed and how every other client keys the rooms it makes. A
 * current-profile room's is minted here at random, whatever its room id, because the
 * routing component says it must never be derived from a public key and the derived
 * room id is exactly that. The caller records the pair in `MarmotRouting`; the room
 * id stays the identity everything else is keyed on. See docs/marmot-v2.md, Phase 4.
 */
object MarmotGroupFactory {
    class Created(
        val group: MlsGroup,
        /** The `h` tag the room's kind:445 traffic carries. Equal to the room id on the legacy profile. */
        val routingId: HexKey,
        val profile: MarmotProfile,
    )

    /**
     * @param creator the room's creator. Its private key is needed on the current
     *   profile, where the creator's leaf carries a proof only the account key can
     *   sign; a legacy room needs only the public half.
     * @param roomId what `ChatRoom.id` will be: derived for a room with a threshold key
     *   behind it, random otherwise.
     * @param adminPublicKeys the founding admins. The creator is one whether or not it
     *   is listed.
     * @param encryptedMedia the group's media policy (`0x800b`) at epoch 0: by default the one
     *   with peer-to-peer files on ([GroupMediaPolicy.forNewGroups]). A legacy room has none.
     */
    suspend fun create(
        creator: KeyPair,
        roomId: HexKey,
        name: String?,
        description: String?,
        adminPublicKeys: Collection<HexKey>,
        relays: List<String>,
        profile: MarmotProfile = MarmotProfile.DEFAULT_FOR_NEW_ROOMS,
        signer: NostrSigner? = null,
        encryptedMedia: EncryptedMediaPolicyV2? = GroupMediaPolicy.forNewGroups(),
        supportedComponents: List<Int> = PqIdentityProofs.ORDINARY_COMPONENTS,
        leafComponents: (signatureKey: ByteArray) -> List<ComponentData> = { emptyList() },
        /**
         * The creator's ML-DSA keypair for its leaf's `0x8011` proof, given its signer; null, or
         * returning null, founds a leaf with the `0x8009` proof alone
         * (docs/post-quantum-ciphersuites.md, Phase 1).
         */
        pqKeyPair: (suspend (NostrSigner) -> MlDsaKeyPair?)? = null,
        /** The group's suite, fixed for its life. `0x0020` needs [pqKeyPair] to answer: its leaves sign with ML-DSA and carry `0x8011`. */
        ciphersuite: MlsCiphersuite = MlsCiphersuite.DEFAULT,
    ): Created {
        val creatorHex = creator.pubKey.toHexKey()
        val effectiveSigner = signer ?: creator.privKey?.let { NostrSignerInternal(creator) }
        return create(
            creatorPublicKey = creatorHex,
            signer = effectiveSigner,
            roomId = roomId,
            name = name,
            description = description,
            adminPublicKeys = adminPublicKeys,
            relays = relays,
            profile = profile,
            encryptedMedia = encryptedMedia,
            supportedComponents = supportedComponents,
            leafComponents = leafComponents,
            pqKeyPair = pqKeyPair,
            ciphersuite = ciphersuite,
        )
    }

    suspend fun create(
        creatorPublicKey: HexKey,
        signer: NostrSigner?,
        roomId: HexKey,
        name: String?,
        description: String?,
        adminPublicKeys: Collection<HexKey>,
        relays: List<String>,
        profile: MarmotProfile = MarmotProfile.DEFAULT_FOR_NEW_ROOMS,
        encryptedMedia: EncryptedMediaPolicyV2? = GroupMediaPolicy.forNewGroups(),
        supportedComponents: List<Int> = PqIdentityProofs.ORDINARY_COMPONENTS,
        leafComponents: (signatureKey: ByteArray) -> List<ComponentData> = { emptyList() },
        /**
         * The creator's ML-DSA keypair for its leaf's `0x8011` proof, given its signer; null, or
         * returning null, founds a leaf with the `0x8009` proof alone
         * (docs/post-quantum-ciphersuites.md, Phase 1).
         */
        pqKeyPair: (suspend (NostrSigner) -> MlDsaKeyPair?)? = null,
        /** The group's suite, fixed for its life. `0x0020` needs [pqKeyPair] to answer: its leaves sign with ML-DSA and carry `0x8011`. */
        ciphersuite: MlsCiphersuite = MlsCiphersuite.DEFAULT,
    ): Created {
        val creatorHex = creatorPublicKey
        val admins = (listOf(creatorHex) + adminPublicKeys.filterNot { it == creatorHex }).distinct()

        return when (profile) {
            MarmotProfile.LEGACY -> {
                val metadata = MarmotGroupData(
                    nostrGroupId = roomId,
                    name = name.orEmpty(),
                    description = description.orEmpty(),
                    adminPubkeys = admins,
                    relays = relays,
                )
                val group = MlsGroup.create(
                    identity = creatorHex.hexToByteArray(),
                    signingKey = Ed25519.generateKeyPair().privateKey,
                    initialExtensions = listOf(metadata.toExtension()),
                    policy = MarmotGroupPolicy,
                )
                Created(group = group, routingId = roomId, profile = profile)
            }

            MarmotProfile.CURRENT -> {
                val activeSigner = requireNotNull(signer) {
                    "A current-profile room needs an identity that can sign: its leaf carries an account identity proof"
                }
                val pq = pqKeyPair?.invoke(activeSigner)
                require(!ciphersuite.isPostQuantum || pq != null) {
                    "A ${ciphersuite.code} room needs a post-quantum identity: its leaves carry 0x8011"
                }
                val routingId = RandomInstance.bytes(32)
                // The routing id is an address; the room id is what every member keys
                // the room on and what a joiner has to be told. It rides in the
                // description, as the derivation path does -- see MarmotRoomIdentity.
                val describedRoom = MarmotRoomIdentity.describe(description, roomId)
                val group = CurrentProfileGroupFactory.createGroup(
                    signer = activeSigner,
                    nostrGroupId = routingId,
                    relays = relays,
                    // Byte-capped by the component (256 and 4096); a name is an `&name`
                    // and a description is a sentence, a path and a room id, so the
                    // caps only ever bind on input nobody meant, and cutting the
                    // front of the description beats refusing the room over it. The
                    // room-id line is last and is what must survive the cut.
                    profile = GroupProfileV1(
                        name = name.orEmpty().truncatedToBytes(GroupProfileV1.NAME_MAX_BYTES),
                        description = describedRoom.truncatedToBytesKeepingTail(GroupProfileV1.DESCRIPTION_MAX_BYTES),
                    ),
                    additionalAdmins = admins.filterNot { it == creatorHex }.map { it.hexToByteArray() },
                    retention = null,
                    // "Allow peer-to-peer files", on by default (docs/p2p-media-webtorrent.md, D6).
                    encryptedMedia = encryptedMedia,
                    ciphersuite = ciphersuite,
                    supportedComponents = CurrentProfileGroupFactory.withPqAdvertisement(supportedComponents, carriesV3 = pq != null),
                    // Every suite the creator runs, so the group can tell when all its leaves could
                    // move to `0x0020` (docs/post-quantum-ciphersuites.md, Phase 3).
                    supportedCiphersuites = if (pq != null) listOf(MlsCiphersuite.DEFAULT.id, PqIdentityProofs.PQ_SUITE.id) else emptyList(),
                    pqIdentity = pq,
                    leafComponents = leafComponents,
                )
                Created(group = group, routingId = routingId.toHexKey(), profile = profile)
            }
        }
    }

    /**
     * Why an existing group cannot require `marmot.group.account-devices.v1` (`0x800d`) yet,
     * matching `MlsGroupManager.accountDevicesActivationBlocker` without naming specific members.
     */
    enum class AccountDevicesBlocker {
        ALREADY_ACTIVE,
        LEGACY_PROFILE,
        MEMBER_NOT_ADVERTISING,
        LEAF_CARRIES_DATA,
        ACCOUNT_DEVICE_LIMIT,
    }

    /**
     * Whether founding [group] (epoch 0, creator alone) with [keyPackages] should require
     * `marmot.group.account-devices.v1` (`0x800d`) in the founding Add Commit.
     */
    fun foundingRequiresAccountDevices(
        group: MlsGroup,
        keyPackages: List<MlsKeyPackage>,
    ): Boolean {
        if (AccountDevicesV1.COMPONENT_ID !in GIZA_ORDINARY_SUPPORTED_COMPONENTS) return false
        if (!group.currentGroupState().isCurrentProfile) return false
        if (group.epoch != 0L || group.members().size != 1) return false
        if (AccountDevicesV1.isRequired(group.extensions)) return false
        if (keyPackages.isEmpty()) return false
        val leaves = group.members().map { it.second } + keyPackages.map { it.leafNode }
        return leaves.all { AccountDevicesV1.isAdvertisedBy(it) }
    }

    /**
     * Pure read-only check of whether [group] can be activated to require `0x800d`
     * (`AccountDevicesV1`), or the group-level blocker why it cannot.
     */
    fun accountDevicesActivationBlocker(group: MlsGroup): AccountDevicesBlocker? {
        val view = group.view()
        if (AccountDevicesV1.isRequired(view.extensions)) return AccountDevicesBlocker.ALREADY_ACTIVE
        if (!group.currentGroupState().isCurrentProfile) return AccountDevicesBlocker.LEGACY_PROFILE
        val perAccount = mutableMapOf<HexKey, Int>()
        for ((_, leaf) in group.members()) {
            if (!AccountDevicesV1.isAdvertisedBy(leaf)) return AccountDevicesBlocker.MEMBER_NOT_ADVERTISING
            if (AppDataDictionary.fromExtensionsOrEmpty(leaf.extensions).contains(AccountDevicesV1.COMPONENT_ID)) {
                return AccountDevicesBlocker.LEAF_CARRIES_DATA
            }
            val account = AccountDevicesV1.accountOf(leaf) ?: continue
            val count = (perAccount[account] ?: 0) + 1
            if (count > AccountDevicesV1.MAX_LEAVES_PER_ACCOUNT) return AccountDevicesBlocker.ACCOUNT_DEVICE_LIMIT
            perAccount[account] = count
        }
        return null
    }

    /**
     * Whether [keyPackage]'s leaf can be added to [group]: it advertises what the
     * group's `required_capabilities` and required app components name, matches the
     * group's ciphersuite, and respects `0x800d` non-data rules when required.
     *
     * A current-profile group requires the `app_data_dictionary` extension and the
     * `app_data_update` proposal (plus every component listed as required in its
     * `GroupContext`); a legacy group requires the `0xF2EE` extension and the
     * `self_remove` proposal. A current-profile leaf advertises all four, so it fits
     * either; a legacy leaf fits only a legacy group. The library checks the same
     * thing at `addMember` and refuses with the missing numbers; this is the same
     * answer a step earlier, so the refusal can name an actionable reason instead.
     */
    /**
     * Whether a founding Add makes [group] require `{0x8011}` in place of `{0x8009}`
     * (`account-identity-proof-v3.md`, "New group selection"): a post-quantum group whose
     * creator leaf and every founding package carry a valid `0x8011`. A `0x0001` group keeps
     * `{0x8009}`, as marmot-kmp's `KEEP_V2` does while White Noise before MDK 0.24 is about
     * (docs/post-quantum-ciphersuites.md, Phase 4).
     */
    fun foundingRequiresPqIdentity(group: MlsGroup, keyPackages: List<MlsKeyPackage>): Boolean {
        val suite = MlsCiphersuite.fromId(group.cipherSuite.id) ?: return false
        if (!suite.isPostQuantum) return false
        if (!group.currentGroupState().isCurrentProfile) return false
        if (group.members().any { !AccountIdentityProofs.carriesValidV3(it.second, suite) }) return false
        return keyPackages.isNotEmpty() && keyPackages.all { AccountIdentityProofs.carriesValidV3(it.leafNode, suite) }
    }

    fun leafFits(group: MlsGroup, keyPackage: MlsKeyPackage): Boolean {
        val capabilities = keyPackage.leafNode.capabilities
        return if (group.currentGroupState().isCurrentProfile) {
            if (!capabilities.extensions.contains(AppDataDictionary.EXTENSION_TYPE) ||
                !capabilities.proposals.contains(APP_DATA_UPDATE_PROPOSAL_TYPE)
            ) {
                return false
            }
            if (keyPackage.cipherSuite != group.cipherSuite.id) return false
            val required = ComponentsList.supportedOrRequired(AppDataDictionary.fromExtensionsOrEmpty(group.extensions)).toSet()
            if (required.isNotEmpty() && !AccountDevicesV1.advertised(keyPackage.leafNode.extensions).containsAll(required)) {
                return false
            }
            if (AccountDevicesV1.isRequired(group.extensions) &&
                (AppDataDictionary.fromExtensionsOrEmpty(keyPackage.leafNode.extensions).contains(AccountDevicesV1.COMPONENT_ID) ||
                    AppDataDictionary.fromExtensionsOrEmpty(keyPackage.extensions).contains(AccountDevicesV1.COMPONENT_ID))
            ) {
                return false
            }
            true
        } else {
            capabilities.extensions.contains(MarmotGroupData.EXTENSION_ID_INT) &&
                capabilities.proposals.contains(SELF_REMOVE_PROPOSAL_TYPE)
        }
    }

    /** MLS proposal type `app_data_update` (draft-ietf-mls-extensions). */
    private const val APP_DATA_UPDATE_PROPOSAL_TYPE = 0x0008

    /** MLS proposal type `self_remove` (draft-ietf-mls-extensions). */
    private const val SELF_REMOVE_PROPOSAL_TYPE = 0x000A

    /** [this] cut to at most [maxBytes] of UTF-8, on a character boundary. */
    private fun String.truncatedToBytes(maxBytes: Int): String {
        if (encodeToByteArray().size <= maxBytes) return this
        var end = length
        while (end > 0 && substring(0, end).encodeToByteArray().size > maxBytes) end--
        return substring(0, end)
    }

    /** [this] cut from the front to at most [maxBytes] of UTF-8, keeping its last line whole. */
    private fun String.truncatedToBytesKeepingTail(maxBytes: Int): String {
        if (encodeToByteArray().size <= maxBytes) return this
        val tail = substringAfterLast('\n')
        val head = substringBeforeLast('\n', missingDelimiterValue = "")
        val room = maxBytes - tail.encodeToByteArray().size - 1
        return if (room <= 0) tail else head.truncatedToBytes(room) + "\n" + tail
    }
}
