package mobi.giza.compose.ui.composable.calls

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.calls.CallRooms
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.call_add_person
import mobi.giza.compose.resources.call_add_person_none
import mobi.giza.compose.resources.call_picker_start
import mobi.giza.compose.resources.call_picker_title
import mobi.giza.compose.resources.call_picker_supporting
import mobi.giza.compose.ui.composable.widgets.dialogs.ModalBottomSheet
import mobi.giza.compose.ui.composable.widgets.profile.ProfileAvatar
import mobi.giza.compose.ui.theme.spacing
import org.jetbrains.compose.resources.stringResource

/**
 * Who to ring, in a group larger than a call holds (docs/p2p-group-calls.md, G3): the members,
 * each to tick, up to [CallRooms.MAX_MESH] − 1 of them. The button names how many it will ring.
 */
@Composable
fun GroupCallPicker(
    members: List<Pair<HexKey, String>>,
    onDismiss: () -> Unit,
    onStart: (Set<HexKey>) -> Unit,
) {
    val chosen = remember { mutableStateListOf<HexKey>() }
    // Someone removed from the group while the sheet is open is no longer one to ring (G5).
    val keys = members.map { it.first }.toSet()
    chosen.retainAll(keys)
    val most = CallRooms.MAX_MESH - 1
    ModalBottomSheet(onDismiss = onDismiss) {
        Text(stringResource(Res.string.call_picker_title), style = MaterialTheme.typography.titleLarge)
        Text(
            stringResource(Res.string.call_picker_supporting, most),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = MaterialTheme.spacing.itemGap),
        )
        members.forEach { (key, name) ->
            val checked = key in chosen
            val enabled = checked || chosen.size < most
            ListItem(
                modifier = Modifier.toggleable(
                    value = checked,
                    enabled = enabled,
                    role = Role.Checkbox,
                    onValueChange = { if (it) chosen += key else chosen -= key },
                ),
                leadingContent = { ProfileAvatar(size = MemberAvatarSize, publicKey = key, profile = null) },
                headlineContent = { Text(name) },
                trailingContent = { Checkbox(checked = checked, onCheckedChange = null, enabled = enabled) },
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = MaterialTheme.spacing.itemGap),
            horizontalArrangement = Arrangement.End,
        ) {
            Button(onClick = { onStart(chosen.filter { it in keys }.toSet()) }, enabled = chosen.isNotEmpty()) {
                Text(stringResource(Res.string.call_picker_start, chosen.size))
            }
        }
    }
}

/**
 * Who of the room may be rung into the group call under way (G1, inviting): one tap rings them.
 */
@Composable
fun AddPersonSheet(
    candidates: List<Pair<HexKey, String>>,
    onDismiss: () -> Unit,
    onInvite: (HexKey) -> Unit,
) {
    ModalBottomSheet(onDismiss = onDismiss) {
        Text(stringResource(Res.string.call_add_person), style = MaterialTheme.typography.titleLarge)
        if (candidates.isEmpty()) {
            Text(
                stringResource(Res.string.call_add_person_none),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = MaterialTheme.spacing.itemGap),
            )
        }
        candidates.forEach { (key, name) ->
            ListItem(
                leadingContent = { ProfileAvatar(size = MemberAvatarSize, publicKey = key, profile = null) },
                headlineContent = { Text(name) },
                trailingContent = { TextButton(onClick = { onInvite(key) }) { Text(stringResource(Res.string.call_add_person)) } },
            )
        }
    }
}

private val MemberAvatarSize = 40.dp
