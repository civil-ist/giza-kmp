package mobi.giza.compose.repository

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.network.relays.RelayPool
import kotlin.time.Duration.Companion.milliseconds

/**
 * As Seen in Primal
 *
 * https://github.com/PrimalHQ/primal-android-app/blob/ec22916b4e3472a20bade82d53957a7ef9b708b0/app/src/main/kotlin/net/primal/android/nostr/publish/NostrPublisher.kt#L20
 */
class NostrPublisherRepository(
    private val relaysSocketManager: mobi.giza.compose.network.relays.RelaysSocketManager,
    private val nostrNotary: NostrNotaryRepository,
    private val cachingImportRepository: CachingImportRepository,
) {
    val logger = Logger.withTag("NostrPublisherRepository")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun importEvent(event: mobi.giza.compose.database.model.NostrEvent) {
        scope.launch {
            runCatching {
                cachingImportRepository.importEvents(events = listOf(event))
            }.onFailure { error ->
                logger.w(throwable = error) { "Failed to import event ${event.id} to caching server." }
            }
        }
    }

    @Throws(mobi.giza.compose.exceptions.NostrPublishException::class, kotlin.coroutines.cancellation.CancellationException::class)
    private suspend fun publishAndImportEvent(signedNostrEvent: mobi.giza.compose.database.model.NostrEvent, outboxRelays: List<String> = emptyList()) {
        withTimeout(RelayPool.PUBLISH_TIMEOUT.milliseconds) {
            relaysSocketManager.publishEvent(signedNostrEvent).collect()
        }
        importEvent(signedNostrEvent)
        if (outboxRelays.isNotEmpty()) {
            runCatching {
                withTimeout(RelayPool.PUBLISH_TIMEOUT.milliseconds) {
                    relaysSocketManager.publishEvent(
                        nostrEvent = signedNostrEvent,
                        relays = outboxRelays.map {
                            mobi.giza.compose.network.dto.RelayDTO(
                                url = it,
                                read = false,
                                write = true
                            )
                        }.toSet(),
                    ).collect()
                }
            }.onFailure { error ->
                logger.w(throwable = error) { "Failed to publish to outbox relays." }
            }
        }
    }

    @Throws(mobi.giza.compose.exceptions.NostrPublishException::class, mobi.giza.compose.exceptions.SignatureException::class, kotlin.coroutines.cancellation.CancellationException::class)
    suspend fun signPublishImportNostrEvent(
        unsignedNostrEvent: mobi.giza.compose.database.model.UnsignedNostrEvent,
        outboxRelays: List<String>,
    ): mobi.giza.compose.database.model.NostrEvent {
        val signedNostrEvent = nostrNotary.signNostrEvent(unsignedNostrEvent = unsignedNostrEvent).unwrapOrThrow()
        publishAndImportEvent(signedNostrEvent = signedNostrEvent, outboxRelays = outboxRelays)
        return signedNostrEvent
    }


    @Throws(mobi.giza.compose.exceptions.NostrPublishException::class, mobi.giza.compose.exceptions.SignatureException::class, kotlin.coroutines.cancellation.CancellationException::class)
    suspend fun publishRelayList(userId: String, relays: List<mobi.giza.compose.network.dto.RelayDTO>): mobi.giza.compose.database.model.NostrEvent {
        val signedNostrEvent = nostrNotary.signRelayListMetadata(userId = userId, relays = relays).unwrapOrThrow()
        withTimeout(RelayPool.PUBLISH_TIMEOUT.milliseconds) {
            relaysSocketManager.publishEvent(nostrEvent = signedNostrEvent, relays = relays.toSet()).collect()
        }
        importEvent(signedNostrEvent)
        return signedNostrEvent
    }
}