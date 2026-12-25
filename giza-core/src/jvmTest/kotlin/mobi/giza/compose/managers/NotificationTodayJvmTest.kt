package mobi.giza.compose.managers

import mobi.giza.compose.SourceTree
import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.repository.DatabaseMarmotRepository

/**
 * What the app does today that notifications change, pinned so each change is made on purpose.
 * docs/notifications-and-background-sync.md, Phase 1.
 *
 * The third pin of that phase -- that going to the background closes every live subscription --
 * is `LiveSubscriptionReconcileTest`'s `backgrounding closes the subscriptions and foregrounding rebuilds them`, and Phase 8 moves it.
 */
class NotificationTodayJvmTest {

    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
    private val marmotRepository = DatabaseMarmotRepository(db, CoroutineScope(Dispatchers.Default), keyPackageClientName = mobi.giza.compose.TestHost.keyPackageClientName)

    @AfterTest
    fun closeDb() = db.close()

    private val user = KeyPair()
    private val userHex = user.pubKey.toHexKey()
    private val peer = MarmotClientStandIn()

    /**
     * The premise of the background pass (Phase 0, check 5): a Welcome and the first message after
     * it are filed by `storeNostrEvent` alone, with no view model running. Phase 4 flipped the second
     * half: the room now knows the message has not been read.
     */
    @Test
    fun `a group message is filed with no view model, and counts as unread`() = runBlocking {
        MarmotStandIn.seedProfile(db, userHex, "us")
        MarmotStandIn.seedProfile(db, peer.hex, "peer")
        val roomId = peer.inviteApp(db, marmotRepository, user, peer.createGroup("notify"))

        val bundle = peer.client.buildTextMessage(roomId, "are you there", persistOwn = false)
        MarmotStandIn.storeInApp(db, user, bundle.outbound.signedEvent)

        val line = assertNotNull(
            db.chatMessageDao().getChatMessagesByChatRoomId(roomId)
                .map { it.chatMessage }
                .firstOrNull { it.content == "are you there" },
            "the message was not filed without a view model",
        )
        assertFalse(line.isUserMessage)

        assertEquals(1, db.notificationDao().unreadCount(roomId))
    }

    /** Every module's common sources (SourceTree), not just the engine's. */

    private val sources: Sequence<File> = SourceTree.kotlinFiles(listOf("commonMain")).asSequence()

    /**
     * The object graph used to be built inside a composable, so nothing could run without a UI.
     * Phase 2 moved it to `GizaRuntime`, one per process, and this names that file instead. A
     * second construction site is a second database handle and a second relay pool.
     */
    @Test
    fun `the repositories are constructed in GizaRuntime and nowhere else`() {
        val builders = sources
            .filter { it.isFile && it.extension == "kt" }
            .filter { "DatabaseNostrRepository(" in it.readText().replace("class DatabaseNostrRepository(", "") }
            .map { it.nameWithoutExtension }
            .toSet()

        assertEquals(setOf("GizaRuntime"), builders)
    }
}
