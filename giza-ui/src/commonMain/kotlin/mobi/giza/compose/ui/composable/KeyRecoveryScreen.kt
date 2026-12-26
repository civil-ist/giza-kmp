package mobi.giza.compose.ui.composable

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AddToDrive
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.LocalHospital
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Password
import androidx.compose.material.icons.filled.Spellcheck
import androidx.compose.material.icons.filled.VolunteerActivism
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.identity.IdentityKind
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.back_up_group_host_key
import mobi.giza.compose.resources.back_up_group_host_key_description
import mobi.giza.compose.resources.cloud_backup
import mobi.giza.compose.resources.copy_group_host_key
import mobi.giza.compose.resources.download_and_securely_store_everything
import mobi.giza.compose.resources.emergency_kit
import mobi.giza.compose.resources.encrypt_and_back_your_recovery_information
import mobi.giza.compose.resources.key_held_by_remote_signer
import mobi.giza.compose.resources.group_host_key_copied
import mobi.giza.compose.resources.key_recovery
import mobi.giza.compose.resources.not_backed_up_yet
import mobi.giza.compose.resources.nostr_secret_key
import mobi.giza.compose.resources.recovery_code
import mobi.giza.compose.resources.recovery_phrase
import mobi.giza.compose.resources.write_down_and_secure_the_nine_block_code
import mobi.giza.compose.resources.store_the_nsec_that_signs_as_this_profile
import mobi.giza.compose.resources.these_are_your_keys_keep_them_safe_no_wallet
import mobi.giza.compose.resources.you_said_you_stored_it
import mobi.giza.compose.resources.these_are_your_keys_keep_them_safe_so_they
import mobi.giza.compose.resources.write_down_and_secure_the_12_word_phrase
import mobi.giza.compose.resources.yolo
import mobi.giza.compose.resources.you_only_live_once_lose_this_phone_and_the
import mobi.giza.compose.resources.you_said_you_wrote_it_down
import org.jetbrains.compose.resources.stringResource
import mobi.giza.compose.extensions.hexToNpubHrp
import mobi.giza.compose.ui.composable.navigation.routes.ImplementationPendingRoute
import mobi.giza.compose.ui.composable.navigation.routes.NostrSecretRoute
import mobi.giza.compose.ui.composable.navigation.routes.RecoveryCodeRoute
import mobi.giza.compose.ui.composable.navigation.routes.RecoveryPhraseRoute
import mobi.giza.compose.ui.composable.navigation.routes.Route
import mobi.giza.compose.ui.composable.widgets.Decorative
import mobi.giza.compose.ui.composable.widgets.NavigateBackButton
import mobi.giza.compose.ui.theme.ConformancePreviews
import mobi.giza.compose.ui.theme.readableContent
import mobi.giza.compose.ui.theme.spacing

/**
 * Everything that can put this profile back on another phone.
 *
 * A Giza profile is its key: the npub that signs comes out of one secret that
 * never leaves the device -- twelve words, or a bare nostr key that was signed in
 * with. There is no account to
 * reset, so this screen is the only thing standing between a lost phone and a
 * lost identity -- it exists to get the user to take a backup while they still
 * can.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalMaterial3Api::class)
@Composable
fun KeyRecoveryScreen(
    activeUserPublicKey: HexKey,
    activeIdentityStateFlow: StateFlow<Identity?>,
    onNavigateBack: () -> Unit,
    onNavigateToRoute: (Route) -> Unit,
) {
    val activeIdentity by activeIdentityStateFlow.collectAsState()
    val clipboardManager = LocalClipboardManager.current

    // The same preference the recovery phrase screen writes, so the state of the backup is
    // visible before the user goes looking for it.
    val showBackupNotice by remember(activeIdentity) {
        activeIdentity?.internalPrefs?.showSeedBackupNotice ?: flowOf(false)
    }.collectAsState(initial = false)

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = stringResource(Res.string.key_recovery)
                    )
                },
                navigationIcon = { NavigateBackButton(onNavigateBack) }
            )
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .padding(innerPadding)
                .readableContent()
                .padding(horizontal = MaterialTheme.spacing.screenMargin),
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            item {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = MaterialTheme.spacing.containerPadding),
                    verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        // The same sentence for every kind since the wallets went
                        // (docs/giza-wallet-removal.md); kept exhaustive so a kind added
                        // later is a decision rather than a fall-through. A read-only identity
                        // is never offered this screen (docs/npub-sign-in.md, Phase 5).
                        text = when (activeIdentity?.kind) {
                            IdentityKind.RemoteSigner -> stringResource(Res.string.key_held_by_remote_signer)
                            IdentityKind.NostrSecret,
                            IdentityKind.NostrPublic -> stringResource(Res.string.these_are_your_keys_keep_them_safe_no_wallet)
                            IdentityKind.Mnemonic,
                            IdentityKind.RecoveryCode,
                            null -> stringResource(Res.string.these_are_your_keys_keep_them_safe_so_they)
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        textAlign = TextAlign.Center
                    )

                    Text(
                        text = activeUserPublicKey.hexToNpubHrp(),
                        style = MaterialTheme.typography.labelSmall,
                        textAlign = TextAlign.Center
                    )
                }
            }

            item {
                // The backup an identity has depends on what it was made from. Twelve words
                // for a phrase profile; for a bare key there is no phrase, and the key is the
                // whole backup. Same flags underneath -- they are per identity and mean "this
                // identity's secret is not backed up" for whichever secret it is.
                when (activeIdentity?.kind) {
                    IdentityKind.NostrSecret -> KeyRecoveryOption(
                        icon = Icons.Default.Key,
                        title = stringResource(Res.string.nostr_secret_key),
                        description = stringResource(Res.string.store_the_nsec_that_signs_as_this_profile),
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        status = if (showBackupNotice) {
                            KeyRecoveryStatus(
                                icon = Icons.Default.Warning,
                                text = stringResource(Res.string.not_backed_up_yet)
                            )
                        } else {
                            KeyRecoveryStatus(
                                icon = Icons.Default.CheckCircle,
                                text = stringResource(Res.string.you_said_you_stored_it)
                            )
                        },
                        onClick = {
                            onNavigateToRoute.invoke(NostrSecretRoute)
                        }
                    )

                    // Nothing personal to recover for a read-only identity.
                    IdentityKind.NostrPublic -> Unit

                    IdentityKind.RemoteSigner -> Unit

                    // Nine blocks for a profile made from a code. Its 24 words are on the
                    // code's own screen, for other apps; the code is the backup.
                    IdentityKind.RecoveryCode -> KeyRecoveryOption(
                        icon = Icons.Default.Password,
                        title = stringResource(Res.string.recovery_code),
                        description = stringResource(Res.string.write_down_and_secure_the_nine_block_code),
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        status = if (showBackupNotice) {
                            KeyRecoveryStatus(
                                icon = Icons.Default.Warning,
                                text = stringResource(Res.string.not_backed_up_yet)
                            )
                        } else {
                            KeyRecoveryStatus(
                                icon = Icons.Default.CheckCircle,
                                text = stringResource(Res.string.you_said_you_wrote_it_down)
                            )
                        },
                        onClick = {
                            onNavigateToRoute.invoke(RecoveryCodeRoute)
                        }
                    )

                    IdentityKind.Mnemonic,
                    null -> KeyRecoveryOption(
                        icon = Icons.Default.Spellcheck,
                        title = stringResource(Res.string.recovery_phrase),
                        description = stringResource(Res.string.write_down_and_secure_the_12_word_phrase),
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        status = if (showBackupNotice) {
                            KeyRecoveryStatus(
                                icon = Icons.Default.Warning,
                                text = stringResource(Res.string.not_backed_up_yet)
                            )
                        } else {
                            KeyRecoveryStatus(
                                icon = Icons.Default.CheckCircle,
                                text = stringResource(Res.string.you_said_you_wrote_it_down)
                            )
                        },
                        onClick = {
                            onNavigateToRoute.invoke(RecoveryPhraseRoute)
                        }
                    )
                }

                val hostSeed = activeIdentity?.hostKeySeed
                if (activeIdentity?.kind == IdentityKind.RemoteSigner || activeIdentity?.hostKeySeedOverride != null) {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(MaterialTheme.spacing.containerPadding),
                            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap),
                        ) {
                            Text(
                                text = stringResource(Res.string.back_up_group_host_key),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                text = stringResource(Res.string.back_up_group_host_key_description),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Text(
                                text = hostSeed?.toHexKey().orEmpty(),
                                style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                            )
                            var copied by remember { mutableStateOf(false) }
                            TextButton(
                                onClick = {
                                    clipboardManager.setText(buildAnnotatedString { append(hostSeed?.toHexKey().orEmpty()) })
                                    copied = true
                                }
                            ) {
                                Icon(Icons.Default.ContentCopy, contentDescription = Decorative)
                                Spacer(modifier = Modifier.width(MaterialTheme.spacing.relatedGap))
                                Text(stringResource(if (copied) Res.string.group_host_key_copied else Res.string.copy_group_host_key))
                            }
                        }
                    }
                }
            }

            item {
                KeyRecoveryOption(
                    icon = Icons.Default.AddToDrive,
                    title = stringResource(Res.string.cloud_backup),
                    description = stringResource(Res.string.encrypt_and_back_your_recovery_information),
                    onClick = {
                        onNavigateToRoute.invoke(
                            ImplementationPendingRoute("Cloud backup")
                        )
                    }
                )
            }

            item {
                KeyRecoveryOption(
                    icon = Icons.Default.LocalHospital,
                    title = stringResource(Res.string.emergency_kit),
                    description = stringResource(Res.string.download_and_securely_store_everything),
                    onClick = {
                        onNavigateToRoute.invoke(
                            ImplementationPendingRoute("Emergency kit")
                        )
                    }
                )
            }

            item {
                KeyRecoveryOption(
                    icon = Icons.Default.VolunteerActivism,
                    title = stringResource(Res.string.yolo),
                    description = stringResource(Res.string.you_only_live_once_lose_this_phone_and_the),
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    onClick = {
                        onNavigateBack.invoke()
                    }
                )
            }

            item {
                Spacer(
                    modifier = Modifier.height(MaterialTheme.spacing.itemGap)
                )
            }
        }
    }
}

/** A one-line verdict on an option, shown under it. */
private data class KeyRecoveryStatus(
    val icon: ImageVector,
    val text: String,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun KeyRecoveryOption(
    icon: ImageVector,
    title: String,
    description: String,
    onClick: () -> Unit,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerHigh,
    contentColor: Color = MaterialTheme.colorScheme.onSurface,
    status: KeyRecoveryStatus? = null,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        onClick = onClick,
        colors = CardDefaults.cardColors(
            containerColor = containerColor,
            contentColor = contentColor
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(MaterialTheme.spacing.containerPadding),
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    icon,
                    contentDescription = Decorative
                )

                Spacer(
                    modifier = Modifier.width(MaterialTheme.spacing.space125)
                )

                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium
                )
            }

            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall
            )

            status?.let {
                Row(
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        it.icon,
                        contentDescription = Decorative,
                        modifier = Modifier.size(16.dp)
                    )

                    Spacer(
                        modifier = Modifier.width(MaterialTheme.spacing.relatedGap)
                    )

                    Text(
                        text = it.text,
                        style = MaterialTheme.typography.labelSmall
                    )
                }
            }
        }
    }
}

@ConformancePreviews
@Composable
private fun KeyRecoveryScreenPreview() {
    mobi.giza.compose.ui.theme.GizaTheme {
        Surface(
            modifier = Modifier.fillMaxSize()
        ) {
            KeyRecoveryScreen(
                activeUserPublicKey = "84dee6e676e5bb67b4ad4e042cf70cbd8681155db535942fcc6a0533858a7240",
                activeIdentityStateFlow = MutableStateFlow(null),
                onNavigateBack = {},
                onNavigateToRoute = {}
            )
        }
    }
}
