package mobi.giza.compose.ui.view.model

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip10Notes.TextNoteEvent
import com.vitorpamplona.quartz.nip18Reposts.RepostEvent
import com.vitorpamplona.quartz.nip25Reactions.ReactionEvent
import com.vitorpamplona.quartz.nip57Zaps.ZapReceiptEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class NostrEventDetailViewModel(
    val activeUserPublicKey: HexKey,
    val nostrEventId: HexKey,
    initialNostrEventDetailUIState: mobi.giza.compose.ui.view.state.NostrEventDetailUIState,
    val nostrRepository: mobi.giza.compose.repository.NostrRepository
): ViewModel() {
    var nostrEventDetailUIState: mobi.giza.compose.ui.view.state.NostrEventDetailUIState by mutableStateOf(initialNostrEventDetailUIState)
        private set

    fun retryLoad() {
        nostrEventDetailUIState = mobi.giza.compose.ui.view.state.NostrEventDetailUIState.Loading
        loadNostrFeed()
    }

    fun loadNostrFeed() {
        viewModelScope.launch(Dispatchers.IO) {
            // Sync Notifications... might want to also run this in the background
            nostrRepository.queueSynchronizeNostrEvent(
                mobi.giza.compose.nostr.Relays.DefaultDMRelayList.take(1).map { normalizedRelay -> // TODO: Sync from all relays instead of 1
                    mobi.giza.compose.database.model.SynchronizeNostrEventRequest(
                        purpose = "detail",
                        synchronizationFilters = arrayOf(
                            mobi.giza.compose.database.model.types.SynchronizationFilter(
                                kinds = arrayOf(
                                    TextNoteEvent.KIND,
                                    RepostEvent.KIND,
                                    ReactionEvent.KIND,
                                    ZapReceiptEvent.KIND,
                                ),
                                tags = mapOf(
                                    Pair(
                                        "p",
                                        listOf(
                                            activeUserPublicKey
                                        )
                                    )
                                ),
                                limit = 50
                            )
                        ),
                        relayURL = normalizedRelay.url,
                        level = 0
                    )
                }
            )

            // Get contact list and sync feed...
            nostrRepository.observeLocalNostrEventById(
                nostrEventId
            ).collectLatest { localNostrEvent ->
                nostrEventDetailUIState = if (localNostrEvent != null) {
                    mobi.giza.compose.ui.view.state.NostrEventDetailUIState.Loaded(
                        localNostrEvent = localNostrEvent
                    )
                } else {
                    mobi.giza.compose.ui.view.state.NostrEventDetailUIState.Error
                }
            }
        }
    }

    companion object {
        const val TAG = "NostrEventDetailViewModel"

        fun factory(
            nostrEventId: HexKey,
            activeUserPublicKey: HexKey,
            initialNostrEventDetailUIState: mobi.giza.compose.ui.view.state.NostrEventDetailUIState = mobi.giza.compose.ui.view.state.NostrEventDetailUIState.Loading,
            nostrRepository: mobi.giza.compose.repository.NostrRepository,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                NostrEventDetailViewModel(
                    nostrEventId = nostrEventId,
                    initialNostrEventDetailUIState = initialNostrEventDetailUIState,
                    nostrRepository = nostrRepository,
                    activeUserPublicKey = activeUserPublicKey
                )
            }
        }
    }
}