package mobi.giza.compose.ui.view.state

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.database.model.GroupSignedEvent
import mobi.giza.compose.database.model.StoredSecret
import mobi.giza.compose.database.model.StoredSecretHolder
import mobi.giza.compose.database.model.StoredSecretRecovery
import mobi.giza.compose.database.model.StoredSecretRecoveryAnswer
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.text.ProposedEvent

/** The list of a group's stored secrets (docs/group-stored-secrets.md, Phase 8). */
sealed interface GroupSecretsUIState {
    data object Loading : GroupSecretsUIState
    data class Error(val message: String) : GroupSecretsUIState
    data class Loaded(
        val localChatRoom: LocalChatRoom,
        val secrets: List<Row>,
        val canStore: Boolean,
    ) : GroupSecretsUIState {
        val keys: Int get() = secrets.count { it.secret.npub != null }
        val others: Int get() = secrets.size - keys
    }

    data class Row(val secret: StoredSecret, val openProposals: Int = 0)
}

/** The composer (docs/group-stored-secrets.md, Phase 8). */
sealed interface StoreGroupSecretUIState {
    data object Loading : StoreGroupSecretUIState
    data class Error(val message: String) : StoreGroupSecretUIState
    data class Loaded(
        val localChatRoom: LocalChatRoom,
        /** Who would hold it, by name, and how many it takes. Null when nothing can be stored. */
        val holderNames: List<String>?,
        val threshold: Int,
    ) : StoreGroupSecretUIState
}

/** One stored secret (docs/group-stored-secrets.md, Phase 9). */
sealed interface GroupSecretUIState {
    data object Loading : GroupSecretUIState
    data class Error(val message: String) : GroupSecretUIState
    data class Loaded(
        val localChatRoom: LocalChatRoom,
        val secret: StoredSecret,
        val dealerName: String,
        val holders: List<Holder>,
        val proposals: List<ProposalRow> = emptyList(),
        val signed: List<GroupSignedEvent> = emptyList(),
        val recoveries: List<Recovery> = emptyList(),
        val canPropose: Boolean = false,
        val isDealer: Boolean = false,
        val me: HexKey? = null,
        /** Holders of it who no longer hold the group's key, by name (Phase 11). */
        val formerAdmins: List<String> = emptyList(),
        /** Holders of the group's key who hold no share of it, by name (Phase 11). */
        val adminsWithoutShare: List<String> = emptyList(),
    ) : GroupSecretUIState

    data class Holder(val row: StoredSecretHolder, val name: String)

    data class ProposalRow(val sessionId: String, val summary: ProposedEvent.Summary?, val state: ProposalState)

    data class Recovery(
        val recovery: StoredSecretRecovery,
        val requesterName: String,
        val answers: List<StoredSecretRecoveryAnswer>,
        val awaitsMe: Boolean,
        val isMine: Boolean,
    ) {
        val approvals: Int get() = answers.count { it.approved }
    }
}
