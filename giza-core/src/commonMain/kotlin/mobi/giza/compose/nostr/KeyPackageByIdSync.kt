package mobi.giza.compose.nostr

import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip17Dm.settings.DmRelayListEvent
import com.vitorpamplona.quartz.nip65RelayList.AdvertisedRelayListEvent
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.SynchronizeNostrEventRequest
import mobi.giza.compose.database.model.types.SynchronizationFilter

/**
 * Targeted relay fetch for one ceremony-pinned `kind:30443` KeyPackage event ID.
 *
 * Queries by exact `ids` + `authors` + `kinds` across the default DM relays, the peer's
 * verified `kind:10050` DM relays, and the peer's NIP-65 write relays (`kind:10002`),
 * filtered through [RelayUrlSecurity], so a coordinator or invitee can fetch the exact
 * share-holding device's KeyPackage even when other clients/devices have published newer ones.
 */
object KeyPackageByIdSync {
    const val PURPOSE = "ceremony-key-package"

    suspend fun targetRelayUrlsFor(
        database: GizaDatabase,
        authorPublicKey: HexKey,
    ): List<String> {
        val normalizedAuthor = authorPublicKey.lowercase()
        val dmRelays = DmRelayRouting.extractVerifiedAnnouncedRelays(
            candidates = database.nostrEventDao().getNostrEventsByPublicKeyAndKind(
                publicKey = normalizedAuthor,
                kind = DmRelayListEvent.KIND,
            ),
            expectedAuthor = normalizedAuthor,
        ).map { it.url }

        val outboxRelays = database.nostrEventDao()
            .getNostrEventByPublicKeyAndKind(normalizedAuthor, AdvertisedRelayListEvent.KIND)
            ?.let { SignInSync.writeRelaysOf(it.tags, alreadyAsked = emptyList()) }
            ?.map { it.url }
            .orEmpty()

        return (Relays.DefaultDMRelayList.map { it.url } + dmRelays + outboxRelays)
            .mapNotNull { raw -> RelayUrlSecurity.normalizeAllowedRelayUrlOrNull(raw)?.url }
            .distinct()
    }

    suspend fun enqueueFetchById(
        database: GizaDatabase,
        keyPackageEventId: HexKey,
        authorPublicKey: HexKey,
        ownerPublicKey: HexKey? = null,
    ) {
        val normalizedId = keyPackageEventId.lowercase()
        val normalizedAuthor = authorPublicKey.lowercase()
        val normalizedOwner = ownerPublicKey?.lowercase()
        val relayUrls = targetRelayUrlsFor(database, normalizedAuthor)
        if (relayUrls.isEmpty()) return

        val filter = SynchronizationFilter(
            ids = arrayOf(normalizedId),
            authors = arrayOf(normalizedAuthor),
            kinds = arrayOf(KeyPackageEvent.KIND),
        )
        database.synchronizeNostrEventRequestDao().insert(
            relayUrls.map { relayUrl ->
                SynchronizeNostrEventRequest(
                    purpose = PURPOSE,
                    synchronizationFilters = arrayOf(filter),
                    relayURL = relayUrl,
                    level = 0,
                    ownerPublicKey = normalizedOwner,
                )
            }
        )
    }
}
