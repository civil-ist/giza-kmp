package mobi.giza.compose.nostr

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip17Dm.settings.DmRelayListEvent
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import com.vitorpamplona.quartz.nip65RelayList.AdvertisedRelayListEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.closeAfterJoining
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.types.SynchronizationFilter
import mobi.giza.compose.database.repository.DatabaseChatRepository
import mobi.giza.compose.database.repository.DatabaseNostrRepository
import kotlin.time.Clock

/**
 * Relays as sets of events, and devices as databases, with nothing between them but what each
 * device queues -- for docs/nip17-inbox-routing.md.
 *
 * No sockets: [pump] stands where the broadcast queue, the sync queue and the live gift-wrap
 * subscription stand. It delivers each device's queued broadcasts to the relays they name,
 * answers each device's queued sync requests from the relays they name, and hands each device
 * the wraps addressed to it from the relays its own repository
 * says it reads (its DM relays and retired inbox relays) -- the same list the live subscription
 * and the catch-up follow. Everything a
 * device decides, it decides in production code.
 *
 * A relay in [down] accepts nothing and serves nothing. Putting the shared default there is how
 * a test takes away the relay every copy of this library happens to share, without touching the
 * global default list.
 */
class RelayNetwork {
    private val relays = mutableMapOf<String, MutableMap<HexKey, Event>>()
    val down = mutableSetOf<String>()

    /** Devices that are switched off: [pump] leaves their queues and their inboxes alone. */
    val offline = mutableSetOf<Device>()

    private val devices = mutableListOf<Device>()

    inner class Device(val name: String) {
        val keyPair = KeyPair()
        val publicKey: HexKey = keyPair.pubKey.toHexKey()
        val signer = NostrSignerInternal(keyPair)
        val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
        val scope = CoroutineScope(Job() + Dispatchers.Unconfined)
        val chat = DatabaseChatRepository(database = db, scope = scope)
        val nostr = DatabaseNostrRepository(db, scope)
        internal val deliveredBroadcasts = mutableSetOf<Long>()
        internal val answeredSyncs = mutableSetOf<String>()
        internal val received = mutableSetOf<Pair<String, HexKey>>()

        /** Signs and stores [kind] as this device's own, and places it on [on]: an announcement made elsewhere. */
        suspend fun announce(kind: Int, tags: Array<Array<String>>, on: Collection<String>, createdAt: Long = Clock.System.now().epochSeconds): Event {
            val event = signer.sign<Event>(createdAt, kind, tags, "")
            on.forEach { relay -> publish(relay, event) }
            return event
        }

        /** This device's kind 10050, naming [inbox], placed on [on]. */
        suspend fun announceInbox(inbox: List<String>, on: Collection<String> = inbox, createdAt: Long = Clock.System.now().epochSeconds) =
            announce(DmRelayListEvent.KIND, inbox.map { arrayOf("relay", it) }.toTypedArray(), on, createdAt).also { event ->
                // A device knows its own inbox: it wrote the list.
                NostrEvent.fromEvent(event)?.let { db.nostrEventDao().upsert(it) }
            }

        /** This device's NIP-65 list, writing to [write], placed on [on]. */
        suspend fun announceOutbox(write: List<String>, on: Collection<String>) =
            announce(AdvertisedRelayListEvent.KIND, write.map { arrayOf("r", it, "write") }.toTypedArray(), on)

        /** What this device can name: a kind 0 and a profile row for each of [people], as a contact list would leave. */
        suspend fun knows(vararg people: Device) {
            (people.toList() + this).forEach { person ->
                val id = person.publicKey.take(63) + "f"
                db.nostrEventDao().upsert(NostrEvent(id = id, pubKey = person.publicKey, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)))
                db.profileDao().upsert(Profile(publicKey = person.publicKey, userName = person.name, nostrEventId = id))
            }
        }

        /** The texts of every kind-14 line this device holds from someone else. */
        suspend fun receivedTexts(): List<String> =
            db.giftWrapPayloadDao().getByKinds(listOf(14))
                .filter { !it.publicKey.equals(publicKey, ignoreCase = true) }
                .map { it.content }

        /** The relays a held wrap arrived from. */
        suspend fun arrivalRelays(wrapId: HexKey): List<String> = db.nostrEventRelayDao().getRelayUrls(wrapId)

        suspend fun close() {
            db.closeAfterJoining(scope)
            scope.cancel()
        }
    }

    fun device(name: String) = Device(name).also { devices += it }

    fun relay(url: String): Map<HexKey, Event> = relays[normalize(url)].orEmpty()

    fun publish(relay: String, event: Event) {
        val url = normalize(relay)
        if (url in down) return
        relays.getOrPut(url) { mutableMapOf() }[event.id] = event
    }

    /**
     * Runs every queue to a standstill: seals what is waiting, carries broadcasts, answers syncs,
     * and delivers inboxes, round after round until nothing moves (or [maxRounds]).
     */
    suspend fun pump(maxRounds: Int = 12) {
        repeat(maxRounds) {
            var moved = false
            devices.filter { it !in offline }.forEach { device ->
                moved = seal(device) or moved
                moved = broadcast(device) or moved
                moved = answerSyncs(device) or moved
                moved = deliverInbox(device) or moved
            }
            if (!moved) return
        }
    }

    suspend fun closeAll() = devices.forEach { it.close() }

    private suspend fun seal(device: Device): Boolean {
        val unsealed = device.db.giftWrapPayloadDao().getUnsealedByPublicKey(device.publicKey)
        unsealed.forEach { device.chat.sealGiftWrapPayload(it, NostrSignerSync(device.keyPair)) }
        return unsealed.isNotEmpty()
    }

    private suspend fun broadcast(device: Device): Boolean {
        var moved = false
        device.db.broadcastNostrEventRequestDao().getAllBroadcastNostrEventRequests()
            .filter { it.id !in device.deliveredBroadcasts && it.status == "pending" }
            .forEach { request ->
                device.deliveredBroadcasts += request.id
                val event = device.db.nostrEventDao().getNostrEventById(request.nostrEventId)?.toEvent() ?: return@forEach
                publish(request.relayURL, event)
                moved = true
            }
        return moved
    }

    private suspend fun answerSyncs(device: Device): Boolean {
        var moved = false
        val asks = device.db.synchronizeNostrEventRequestDao().getAll()
            .filter { it.status == "pending" }
            .flatMap { request -> request.synchronizationFilters.map { Triple(request.id, request.relayURL, it to request.level) } } +
            device.db.negentropySynchronizeRequestDao().getAll()
                .filter { it.status == "pending" }
                .map { Triple(it.id, it.relayURL, it.synchronizationFilter to it.level) }
        asks.forEach { (id, relay, filterAndLevel) ->
            val key = "$id@$relay#${filterAndLevel.first.hashCode()}"
            if (key in device.answeredSyncs) return@forEach
            device.answeredSyncs += key
            moved = true
            val url = normalize(relay)
            if (url in down) return@forEach
            relays[url].orEmpty().values.filter { matches(filterAndLevel.first, it) }.forEach { event ->
                ingest(device, event, url, filterAndLevel.second)
            }
        }
        return moved
    }

    private suspend fun deliverInbox(device: Device): Boolean {
        var moved = false
        (device.chat.getDmRelaysForPublicKey(device.publicKey) + device.chat.getRetiredInboxRelays(device.publicKey))
            .map { it.url }.distinct().forEach { url ->
            if (url in down) return@forEach
            relays[url].orEmpty().values
                .filter { it.kind == GiftWrapEvent.KIND && it.tags.any { tag -> tag.size >= 2 && tag[0] == "p" && tag[1] == device.publicKey } }
                .forEach { event ->
                    if (device.received.add(url to event.id)) {
                        ingest(device, event, url, level = 0)
                        moved = true
                    }
                }
        }
        return moved
    }

    /** [event] handed to [device] as if [relay] had sent it: the real ingestion path. */
    suspend fun ingest(device: Device, event: Event, relay: String, level: Int = 0) {
        val nostrEvent = NostrEvent.fromEvent(event) ?: return
        device.db.nostrDao().storeNostrEvent(
            nostrEvent = nostrEvent,
            relayURL = relay,
            synchronizationRelayURLs = listOf(relay),
            level = level,
            activeKeyPair = device.keyPair,
        )
    }

    private fun matches(filter: SynchronizationFilter, event: Event): Boolean {
        filter.ids?.let { if (event.id !in it) return false }
        filter.authors?.let { if (event.pubKey !in it) return false }
        filter.kinds?.let { if (event.kind !in it) return false }
        filter.since?.let { if (event.createdAt < it.epochSeconds) return false }
        filter.until?.let { if (event.createdAt > it.epochSeconds) return false }
        filter.tags?.forEach { (name, values) ->
            if (event.tags.none { it.size >= 2 && it[0] == name && it[1] in values }) return false
        }
        return true
    }

    companion object {
        fun normalize(url: String): String = url.trimEnd('/') + "/"
    }
}
