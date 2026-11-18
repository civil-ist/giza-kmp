package mobi.giza.compose.ui.composable

import org.jetbrains.compose.resources.stringResource
import mobi.giza.compose.resources.this_subgroup_s_wallet_is_to_be_guarded
import mobi.giza.compose.database.model.isGuardedSubgroup
import mobi.giza.compose.resources.Res
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import mobi.giza.compose.database.model.types.DkgApprovalStep
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.DkgRepository
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.identity.Identity
import kotlinx.coroutines.flow.StateFlow
import mobi.giza.compose.ui.theme.spacing

/**
 * Asks whether to join a shared key ceremony somebody else opened.
 *
 * The first and most consequential of the three approvals. Publishing a host key
 * is what puts this member in the participant set, and the set is what `n` is
 * counted over — so a member who joins and then stops answering does not merely
 * fail to help, they hold the ceremony open for everybody else. Saying that
 * plainly here is the point of the screen.
 *
 * Until this is approved nothing has left the device, which is worth stating
 * outright: the member is being asked to start, not to continue.
 */
@Composable
fun DkgJoinApprovalScreen(
    activeUserPublicKey: HexKey,
    chatRoomId: String,
    dkgSessionId: String,
    activeIdentityStateFlow: StateFlow<Identity?>,
    chatRepository: ChatRepository,
    dkgRepository: DkgRepository,
    onDone: () -> Unit,
) {
    DkgApprovalScaffold(
        step = DkgApprovalStep.HOST_KEY,
        title = "Join the key ceremony?",
        approveLabel = "Join the ceremony",
        activeUserPublicKey = activeUserPublicKey,
        chatRoomId = chatRoomId,
        dkgSessionId = dkgSessionId,
        activeIdentityStateFlow = activeIdentityStateFlow,
        chatRepository = chatRepository,
        dkgRepository = dkgRepository,
        onDone = onDone,
        canApprove = { state -> !state.session.isGuardedSubgroup },
    ) { state ->
        val session = state.session
        val group = state.localChatRoom.chatRoom.subject ?: "this group"

        Text(
            text = "$group is creating a shared key that takes " +
                "${session.threshold} of ${state.participantCount} members to sign with.",
            style = MaterialTheme.typography.bodyLarge
        )

        // A Bennu subgroup whose wallet is to be guarded: its certificate has to
        // be guarded, which Giza does not sign, so it does not join (W5,
        // docs/giza-wallet-removal.md). Said rather than hidden.
        if (session.isGuardedSubgroup) {
            Text(
                text = stringResource(Res.string.this_subgroup_s_wallet_is_to_be_guarded),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.error
            )
        }

        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap)
        ) {
            DkgApprovalPoint("Your device publishes the key it will be identified by for the rest of the ceremony.")
            DkgApprovalPoint("You will be asked twice more before anything of your key material goes out.")
            DkgApprovalPoint(
                "The ceremony cannot finish until every member has taken part, so joining and " +
                    "then stopping leaves the group waiting."
            )
        }

        Text(
            text = "Nothing has been published from this device yet. Declining leaves the ceremony " +
                "for the others to abandon or wait on, and you can join later from the shared key screen.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
