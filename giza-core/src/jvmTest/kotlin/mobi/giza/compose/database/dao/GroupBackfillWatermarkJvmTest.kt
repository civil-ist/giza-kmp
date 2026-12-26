package mobi.giza.compose.database.dao

import androidx.room3.Room
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.NostrEvent
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Instant

/**
 * `GroupBackfill`'s watermark: the newest group event a device held before it came back.
 *
 * "Held before" is by `savedAt`, not `createdAt`. The live subscription stores the
 * newest events the moment the device is back, and those are the top of the gap the
 * backfill exists to fill -- counting them would put the watermark above all of it.
 */
class GroupBackfillWatermarkJvmTest {

    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    @AfterTest
    fun closeDb() = db.close()

    private val groupA = "a".repeat(64)
    private val groupB = "b".repeat(64)
    private var next = 0

    private suspend fun store(
        group: String,
        createdAt: Long,
        savedAt: Long,
        kind: Int = GroupEvent.KIND,
        tags: Array<Array<String>> = arrayOf(arrayOf("h", group)),
    ) {
        db.nostrEventDao().upsert(
            NostrEvent(
                id = (next++).toString().padStart(64, '0'),
                pubKey = "f".repeat(64),
                kind = kind,
                tags = tags,
                content = "",
                sig = "0".repeat(128),
                createdAt = Instant.fromEpochSeconds(createdAt),
                savedAt = Instant.fromEpochSeconds(savedAt),
            )
        )
    }

    private val cameBack = Instant.fromEpochSeconds(2_000)

    @Test
    fun `the newest event saved before coming back, not the newest the live window just stored`() = runBlocking {
        store(groupA, createdAt = 900, savedAt = 950)       // held before leaving
        store(groupA, createdAt = 1_000, savedAt = 1_010)   // the last thing seen
        store(groupA, createdAt = 1_900, savedAt = 2_005)   // the live window, on return

        assertEquals(Instant.fromEpochSeconds(1_000), db.nostrEventDao().newestGroupEventCreatedAt(groupA, cameBack))
    }

    @Test
    fun `only the group asked about, and only group events`() = runBlocking {
        store(groupA, createdAt = 1_000, savedAt = 1_010)
        store(groupB, createdAt = 1_500, savedAt = 1_510)
        store(groupA, createdAt = 1_600, savedAt = 1_610, kind = 1)

        assertEquals(Instant.fromEpochSeconds(1_000), db.nostrEventDao().newestGroupEventCreatedAt(groupA, cameBack))
    }

    @Test
    fun `a group never heard from has none`() = runBlocking {
        store(groupB, createdAt = 1_500, savedAt = 1_510)

        assertNull(db.nostrEventDao().newestGroupEventCreatedAt(groupA, cameBack))
    }

    /** What *Resync events* counts to say how many new events the relays had. */
    @Test
    fun `a room's group events are counted, and the count follows what is stored`() = runBlocking {
        store(groupA, createdAt = 1_000, savedAt = 1_010)
        store(groupB, createdAt = 1_100, savedAt = 1_110)
        store(groupA, createdAt = 1_200, savedAt = 1_210, kind = 1)

        val count = db.nostrEventDao().observeGroupEventCount(groupA)
        assertEquals(1, count.first())

        store(groupA, createdAt = 1_300, savedAt = 1_310)
        assertEquals(2, count.first())
    }

    /**
     * Another group's event that names this one -- an `e` tag pointing at its id, say -- is not
     * this group's. Matched against the tags as text it was, and it moved the watermark above the
     * history it was meant to find, and counted in a resync of a room it does not belong to.
     */
    @Test
    fun `another group's event that names this one in another tag is not this group's`() = runBlocking {
        store(groupA, createdAt = 1_000, savedAt = 1_010)
        store(groupB, createdAt = 1_500, savedAt = 1_510, tags = arrayOf(arrayOf("h", groupB), arrayOf("e", groupA)))

        assertEquals(Instant.fromEpochSeconds(1_000), db.nostrEventDao().newestGroupEventCreatedAt(groupA, cameBack))
        assertEquals(1, db.nostrEventDao().observeGroupEventCount(groupA).first())
    }
}
