package mobi.giza.compose.ui.composable

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import mobi.giza.compose.ui.composable.widgets.UiTestTags
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import mobi.giza.compose.database.model.types.DkgApprovalStep
import mobi.giza.compose.managers.CeremonyLeadership
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.DkgRepository
import mobi.giza.compose.ui.view.model.DkgRitualViewModel
import mobi.giza.compose.ui.view.state.DkgRitualUIState
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.identity.Identity
import kotlinx.coroutines.flow.StateFlow
import mobi.giza.compose.ui.theme.spacing
import mobi.giza.compose.ui.composable.widgets.Decorative
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.ceremony_handled_on_another_device
import mobi.giza.compose.resources.ceremony_handled_on_device
import org.jetbrains.compose.resources.stringResource
import mobi.giza.compose.resources.back
import mobi.giza.compose.resources.not_now
import androidx.compose.material3.SnackbarHost
import mobi.giza.compose.ui.composable.widgets.LocalSnackbarHostState
import mobi.giza.compose.ui.composable.widgets.NavigateBackButton
import mobi.giza.compose.ui.theme.readableContent

/**
 * The frame a ChillDKG approval screen sits in: the view model, the states where
 * there is nothing to approve, and the approve/decline bar.
 *
 * There is one such screen now, the join (docs/automatic-key-ceremony.md); there
 * were three, and the frame stays apart from it because the guard below is a
 * correctness concern rather than a cosmetic one, and is the same whatever step a
 * screen asks about.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DkgApprovalScaffold(
    step: DkgApprovalStep,
    title: String,
    approveLabel: String,
    activeUserPublicKey: HexKey,
    chatRoomId: String,
    dkgSessionId: String,
    activeIdentityStateFlow: StateFlow<Identity?>,
    chatRepository: ChatRepository,
    dkgRepository: DkgRepository,
    onDone: () -> Unit,
    /** Whether this step can be approved at all; false leaves only *Not now*. */
    canApprove: (DkgRitualUIState.Loaded) -> Boolean = { true },
    body: @Composable (DkgRitualUIState.Loaded) -> Unit,
) {
    val dkgRitualViewModel: DkgRitualViewModel = viewModel(
        factory = DkgRitualViewModel.factory(
            chatRoomId = chatRoomId,
            dkgSessionId = dkgSessionId,
            activeUserPublicKey = activeUserPublicKey,
            activeIdentityStateFlow = activeIdentityStateFlow,
            chatRepository = chatRepository,
            dkgRepository = dkgRepository
        )
    )

    // Nothing loads the room or starts watching the session until this runs, so
    // without it the screen sits on its initial Loading state forever.
    LaunchedEffect(true) {
        dkgRitualViewModel.initiate()
    }

    Scaffold(
        snackbarHost = { SnackbarHost(LocalSnackbarHostState.current) },
        topBar = {
            TopAppBar(
                title = { Text(text = title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                // The same leave as "Not now" below, reachable from the loading and error
                // states too -- which have no other way off the screen on desktop.
                navigationIcon = { NavigateBackButton(onDone) },
            )
        }
    ) { padding ->
        when (val state = dkgRitualViewModel.dkgRitualUIState) {
            is DkgRitualUIState.Loading -> Column(
                modifier = Modifier.fillMaxWidth().padding(padding).readableContent().padding(MaterialTheme.spacing.space250),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Spacer(modifier = Modifier.height(MaterialTheme.spacing.space600))
                CircularProgressIndicator()
            }

            is DkgRitualUIState.Error -> Column(
                modifier = Modifier.fillMaxWidth().padding(padding).readableContent().padding(MaterialTheme.spacing.space250),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Spacer(modifier = Modifier.height(MaterialTheme.spacing.space600))
                Text(text = state.message, textAlign = TextAlign.Center)
            }

            is DkgRitualUIState.Loaded -> {
                // The ritual may have moved on since this screen was opened -- a
                // redelivery can carry it forward, and the member may have approved
                // on another device. Approving anyway would be approving a step that
                // is no longer the question, so the screen says so instead. The
                // manager checks this too; this is the half the member can see.
                if (state.pendingApproval != step) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(padding)
                            .readableContent()
                            .padding(MaterialTheme.spacing.space250),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space150)
                    ) {
                        Spacer(modifier = Modifier.height(MaterialTheme.spacing.space500))
                        Icon(
                            imageVector = Icons.Default.CheckCircle,
                            contentDescription = Decorative,
                            modifier = Modifier.size(40.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        val passive = state.ceremonyLeadership as? CeremonyLeadership.Passive
                        Text(
                            text = when {
                                passive == null -> "There is nothing to approve here right now. The ceremony has " +
                                    "either moved on or is waiting on somebody else."
                                !passive.leaderLabel.isNullOrBlank() -> stringResource(
                                    Res.string.ceremony_handled_on_device,
                                    passive.leaderLabel!!,
                                )
                                else -> stringResource(Res.string.ceremony_handled_on_another_device)
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                        TextButton(onClick = onDone) { Text(text = stringResource(Res.string.back)) }
                    }

                    return@Scaffold
                }

                val isActionPending = dkgRitualViewModel.isActionPending.value

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(padding)
                        .readableContent()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = MaterialTheme.spacing.space250, vertical = MaterialTheme.spacing.containerPadding),
                    verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space200)
                ) {
                    body(state)

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space150),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        // Declining is deliberately not a button that refuses on the
                        // member's behalf: there is no "no" in ChillDKG short of
                        // abandoning the ceremony, and quietly leaving is what a
                        // member who is not ready actually wants. Abandoning is on
                        // the ritual screen, where the consequence can be spelled out.
                        TextButton(
                            onClick = onDone,
                            enabled = !isActionPending,
                            modifier = Modifier.testTag(UiTestTags.DKG_NOT_NOW_BUTTON),
                        ) {
                            Text(text = stringResource(Res.string.not_now))
                        }

                        Button(
                            // Closes once the approval has gone out, not on the
                            // press: closing clears the view model and would cancel
                            // the publish with it. The button spins meanwhile.
                            onClick = { dkgRitualViewModel.approve(step, onApproved = onDone) },
                            enabled = !isActionPending && canApprove(state),
                            modifier = Modifier.weight(1f).testTag(UiTestTags.DKG_APPROVE_BUTTON)
                        ) {
                            if (isActionPending) {
                                CircularProgressIndicator(modifier = Modifier.size(20.dp))
                            } else {
                                Text(text = approveLabel)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** One "this is what happens" line on an approval screen. */
@Composable
internal fun DkgApprovalPoint(text: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space125)
    ) {
        Text(text = "•", style = MaterialTheme.typography.bodyMedium)
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
