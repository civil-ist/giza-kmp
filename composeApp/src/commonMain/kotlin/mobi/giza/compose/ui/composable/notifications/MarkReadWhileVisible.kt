package mobi.giza.compose.ui.composable.notifications

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import mobi.giza.compose.AppLifecycle
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.notifications.*

/**
 * Keeps [chatRoomId] read for as long as it is composed and the app is in front: once on entry, and
 * again each time a line arrives in it. Also tells [VisibleConversation] which room is up.
 *
 * Emits no layout, so it can sit above a screen's `ScreenStateTransition` without taking that
 * transition's branches out of their scope.
 */
@Composable
fun MarkReadWhileVisible(
    activeUserPublicKey: String,
    chatRoomId: String,
    chatRepository: ChatRepository,
) {
    val inFront by AppLifecycle.isVisible.collectAsState()

    DisposableEffect(chatRoomId) {
        VisibleConversation.entered(chatRoomId)
        onDispose { VisibleConversation.left(chatRoomId) }
    }

    LaunchedEffect(activeUserPublicKey, chatRoomId, inFront) {
        if (!inFront) return@LaunchedEffect
        chatRepository.markChatRoomRead(chatRoomId)
        chatRepository.observeUnreadCounts(activeUserPublicKey).collect { unread ->
            if ((unread[chatRoomId]?.unread ?: 0) > 0) chatRepository.markChatRoomRead(chatRoomId)
        }
    }
}
