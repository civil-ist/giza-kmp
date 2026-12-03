package mobi.giza.compose.ui.view.model

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip19Bech32.entities.NProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch

class WriteNewNoteViewModel(
    val activeUserPublicKey: HexKey,
    val replyToNostrEventId: HexKey?,
    val quotedNostrEventId: HexKey?,

    initialWriteNewNoteUIState: mobi.giza.compose.ui.view.state.WriteNewNoteUIState,
    val writeNewNoteFormState: mobi.giza.compose.ui.view.state.form.WriteNewNoteFormState = mobi.giza.compose.ui.view.state.form.WriteNewNoteFormState(),
    val nostrRepository: mobi.giza.compose.repository.NostrRepository
): ViewModel() {
    companion object {
        private const val TAG = "WriteNewNoteViewModel"

        fun factory(
            activeUserPublicKey: HexKey,
            replyToNostrEventId: HexKey?,
            quotedNostrEventId: HexKey?,
            initialWriteNewNoteUIState: mobi.giza.compose.ui.view.state.WriteNewNoteUIState,
            nostrRepository: mobi.giza.compose.repository.NostrRepository,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                WriteNewNoteViewModel(
                    activeUserPublicKey = activeUserPublicKey,
                    replyToNostrEventId = replyToNostrEventId,
                    quotedNostrEventId = quotedNostrEventId,
                    initialWriteNewNoteUIState = initialWriteNewNoteUIState,
                    nostrRepository = nostrRepository
                )
            }
        }
    }

    private val logger = Logger.withTag(TAG)

    val isActionPending: MutableState<Boolean> = mutableStateOf(false)

    var writeNewNoteUIState: mobi.giza.compose.ui.view.state.WriteNewNoteUIState by mutableStateOf(initialWriteNewNoteUIState)
        private set

    var mentionableProfiles = mutableStateListOf<mobi.giza.compose.database.model.Profile>()
        private set

    var mentionedProfiles = mutableStateListOf<mobi.giza.compose.database.model.Profile>()
        private set

    var atSymbolRange = mutableStateOf<TextRange?>(null)

    private var initiated: Boolean = false
    private var profileObserver: kotlinx.coroutines.Job? = null

    fun initiate() {
        if (initiated) return
        initiated = true
        observeActiveUserProfileWithFollowing()
        loadSearchableProfiles()
    }

    fun loadSearchableProfiles() {
        viewModelScope.launch(Dispatchers.IO) {
            mentionableProfiles.addAll(
                nostrRepository.searchableProfiles()
            )
        }
    }

    fun addProfileToMentionedProfiles(profile: mobi.giza.compose.database.model.Profile) {
        atSymbolRange.value?.let { range ->
            mentionedProfiles.add(profile)
            writeNewNoteFormState.textFieldForm.textFieldState.edit {
                val mentionProfile = "nostr:${
                    NProfile.create(
                        profile.publicKey,
                        null // TODO: Get the relay this profile was seen from...
                    )
                }"

                replace(
                    range.start,
                    range.end,
                    mentionProfile
                )
            }
        }
    }

    fun observeActiveUserProfileWithFollowing() {
        if (profileObserver != null) return
        logger.d("observeActiveUserProfileWithFollowing")
        profileObserver = viewModelScope.launch(Dispatchers.IO) {
            val nostrEventBeingRepliedTo = replyToNostrEventId?.let {
                nostrRepository.observeLocalNostrEventById(
                    it
                ).firstOrNull()
            }

            val nostrEventBeingQuoted = quotedNostrEventId?.let {
                nostrRepository.observeLocalNostrEventById(
                    it
                ).firstOrNull()
            }

            val activePublicKey = activeUserPublicKey

            // TODO: Get note being replied too...
            // TODO: Get users being mentioned...
            nostrRepository.observeProfileWithFollowing(
                activePublicKey
            ).collect { profileWithFollowing ->
                writeNewNoteUIState = if (profileWithFollowing != null) {
                    mobi.giza.compose.ui.view.state.WriteNewNoteUIState.InputPrompt(
                        localProfile = profileWithFollowing,
                        inReplyToNostrEvent = nostrEventBeingRepliedTo,
                        quotedNostrEvent = nostrEventBeingQuoted
                    )
                } else {
                    mobi.giza.compose.ui.view.state.WriteNewNoteUIState.Error
                }
            }
        }
    }

    fun confirmNote(
        localProfile: mobi.giza.compose.database.model.intermdiate.LocalProfileWithFollowing,
        inReplyToNostrEvent: mobi.giza.compose.database.model.intermdiate.LocalNostrEvent?,
        quotedNostrEvent: mobi.giza.compose.database.model.intermdiate.LocalNostrEvent?
    ) {
        validateInput().let { isInputValid ->
            if (isInputValid) {
                writeNewNoteUIState =
                    mobi.giza.compose.ui.view.state.WriteNewNoteUIState.ConfirmNote(
                        localProfile = localProfile,
                        inReplyToNostrEvent = inReplyToNostrEvent,
                        quotedNostrEvent = quotedNostrEvent,
                        text = writeNewNoteFormState.textFieldForm.textFieldState.text.toString(),
                    )
            }
        }

    }

    fun validateInput(): Boolean {
        if (writeNewNoteFormState.textFieldForm.textFieldState.text.isBlank()) {
            writeNewNoteFormState.textFieldForm.errorMessage.value = "Please input a note"
            return false
        } else {
            writeNewNoteFormState.textFieldForm.errorMessage.value = null
        }
        return true
    }

    fun createNewNote(
        activeUserPublicKey: HexKey,
        onNostrEventPublished: () -> Unit,
        inReplyToNostrEvent: mobi.giza.compose.database.model.intermdiate.LocalNostrEvent? = null,
        quotedNostrEvent: mobi.giza.compose.database.model.intermdiate.LocalNostrEvent? = null,
    ) {
        logger.d { "createAccount" }
        isActionPending.value = true

        viewModelScope.launch(Dispatchers.IO) {
            val mentionedPublicKeys = mobi.giza.compose.ui.composable.widgets.content.ContentParser.parse(
                writeNewNoteFormState.textFieldForm.textFieldState.text.toString(),
            ).filterIsInstance<mobi.giza.compose.ui.composable.widgets.content.ContentSegment.NostrProfileSegment>().map { it.pubkey }

            nostrRepository.createNewTextNote(
                publicKey = activeUserPublicKey,
                mentionedPublicKeys = mentionedPublicKeys,
                textInput = writeNewNoteFormState.textFieldForm.textFieldState.text.toString(),
                inReplyToNostrEvent = inReplyToNostrEvent,
                quotedNostrEvent = quotedNostrEvent,
                onError = {
                    writeNewNoteUIState = mobi.giza.compose.ui.view.state.WriteNewNoteUIState.Error
                },
                onSuccess = onNostrEventPublished
            )
        }
    }
}