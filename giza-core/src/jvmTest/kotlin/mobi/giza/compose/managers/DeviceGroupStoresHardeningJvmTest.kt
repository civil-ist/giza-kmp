package mobi.giza.compose.managers

import androidx.room3.Room
import androidx.room3.immediateTransaction
import androidx.room3.useWriterConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.vitorpamplona.marmot.appComponents.CurrentProfileGroupFactory
import com.vitorpamplona.marmot.client.MarmotIngestResult
import com.vitorpamplona.marmot.client.MarmotManager
import com.vitorpamplona.marmot.client.MarmotPublisher
import com.vitorpamplona.marmot.client.ingest
import com.vitorpamplona.marmot.features.deviceGroup.DeviceGroupWork
import com.vitorpamplona.marmot.features.deviceGroup.PrivateKeyPackages
import com.vitorpamplona.marmot.features.devicePairing.ExistingDevicePairing
import com.vitorpamplona.marmot.features.devicePairing.NewDevicePairing
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageBundleStore
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageRotationManager
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageUtils
import com.vitorpamplona.mls.codec.TlsReader
import com.vitorpamplona.mls.codec.TlsWriter
import com.vitorpamplona.mls.group.OwnSenderRatchet
import com.vitorpamplona.mls.group.RetainedEpochSecrets
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import fr.acinq.phoenix.security.JvmKeyStore
import fr.acinq.phoenix.security.KeyStoreNames
import fr.acinq.phoenix.security.keyStoreEncryption
import java.io.File
import java.nio.file.Files
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.MarmotCommitResult
import mobi.giza.compose.database.model.MarmotDeviceGroupBlob
import mobi.giza.compose.database.model.MarmotDeviceGroupRetainedEpoch
import mobi.giza.compose.database.model.MarmotDeviceGroupState
import mobi.giza.compose.database.model.MarmotKeyPackage
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.nostr.MarmotProfile
import mobi.giza.compose.nostr.Relays
import mobi.giza.compose.security.DatabaseSecretCipher
import mobi.giza.compose.security.DatabaseSecretDecryptionException
import mobi.giza.compose.security.DatabaseSecretKeyException
import mobi.giza.compose.security.DatabaseSecretKeySource
import mobi.giza.compose.security.DatabaseSecretKeyStore
import mobi.giza.compose.security.loadPlatformStateEpoch
import okio.Path.Companion.toPath

@OptIn(ExperimentalEncodingApi::class)
class DeviceGroupStoresHardeningJvmTest {
    private val databases = mutableListOf<GizaDatabase>()

    @AfterTest
    fun closeDatabases() {
        try {
            closeOpenDatabases()
        } finally {
            JvmKeyStore.lock()
        }
    }

    /**
     * Also called before a test deletes its directory, whether it passed or not. A database left
     * open there runs Room's invalidation refresh after its last write, and the file hardening on
     * that refresh's commit puts the deleted directory back, or throws into a later `runTest`
     * (RoomCloseBeforeDeleteJvmTest).
     */
    private fun closeOpenDatabases() {
        databases.forEach { it.close() }
        databases.clear()
    }

    private inner class PersistentDevice(
        val keys: KeyPair,
        val db: GizaDatabase,
        ownerArg: String = keys.pubKey.toHexKey(),
    ) {
        private var isEngineActive: () -> Boolean = { true }

        init {
            databases += db
        }

        val stores = DeviceGroupStores(db, ownerArg) { isEngineActive() }
        lateinit var manager: MarmotManager
            private set
        val engine = MarmotEngine(
            database = db,
            deviceStores = stores,
            managerFactory = { store, obligations ->
                MarmotManager(
                    signer = NostrSignerInternal(keys),
                    store = store,
                    messageStore = null,
                    keyPackageStore = stores.keyPackageRotation,
                    publisher = MarmotPublisher { _, _ -> true },
                    publishObligationStore = obligations,
                    deviceGroupConfig = stores.config(listOf("wss://relay.invalid")),
                ).also { manager = it }
            },
        ).also { created -> isEngineActive = { created.isActive } }
        val groups get() = manager.deviceGroups!!

        suspend fun slot(): String = manager.keyPackageRotationManager.getOrCreateSlotDTag(KeyPackageUtils.PRIMARY_SLOT)
    }

    private fun openPersistentDb(directory: File): GizaDatabase {
        directory.mkdirs()
        val sharedStore = File(directory.parentFile, "keystore.properties")
        if (sharedStore.isFile) {
            sharedStore.copyTo(File(directory, "keystore.properties"), overwrite = true)
        }
        return getRoomDatabase(
            Room.databaseBuilder<GizaDatabase>(name = File(directory, "aux.db").absolutePath),
            DatabaseSecretKeySource.PlatformKeyStore(directory.absolutePath.toPath()),
        )
    }

    private suspend fun linkDevices(a: PersistentDevice, b: PersistentDevice, now: Long): String {
        val kp = b.manager.generateKeyPackageEvent(relays = emptyList())
        val kpBytes = Base64.decode(kp.content)
        val decoded = KeyPackageUtils.decodeKeyPackage(kpBytes)
        val kpRef = decoded.reference().toHexKey()
        val newDevice = NewDevicePairing.start(b.manager.signer.pubKey, kp.id, kpRef, now)
        val existing = ExistingDevicePairing(a.manager.signer.pubKey, a.slot())
        existing.receive(newDevice.requestMessage, now, now)
        val answer = existing.answer(newDevice.sessionId, ExistingDevicePairing.PublishedKeyPackage(kp.id, kpRef), now)
        val reveal = assertIs<NewDevicePairing.Event.Reveal>(newDevice.receive(answer, now)).reveal
        existing.receive(reveal, now, now)
        val (groupId, signatureKey) = a.groups.confirmTarget()
        newDevice.receive(existing.confirmLink(newDevice.sessionId, groupId, signatureKey, now), now)
        val linked = assertIs<NewDevicePairing.Confirmation.Linked>(newDevice.confirmMatch(now))
        b.groups.recordLink(linked.link, now)
        assertIs<ExistingDevicePairing.Event.Linked>(existing.receive(linked.confirm, now, now))

        val bSlot = b.slot()
        val founding = a.groups.approve(linked.link, kpBytes, bSlot, "B", now)
        val welcome = assertNotNull(a.groups.applyStaged(founding).welcome)
        assertIs<MarmotIngestResult.JoinedGroup>(b.manager.ingest(welcome.giftWrapEvent))
        val firstCommit = assertNotNull(b.groups.applyStaged(b.groups.stageFirstCommit()).event)
        assertIs<MarmotIngestResult.Commit>(a.manager.ingest(firstCommit.signedEvent))
        val announcement = assertNotNull(a.groups.applyStaged(a.groups.stageAnnouncement("a1".repeat(32))).event)
        assertIs<MarmotIngestResult.Commit>(b.manager.ingest(announcement.signedEvent))
        return founding.nostrGroupId.lowercase()
    }

    private fun retainedBytes(epoch: Long, seed: Byte = epoch.toByte()): ByteArray = TlsWriter().also { writer ->
        RetainedEpochSecrets(
            epoch = epoch,
            senderDataSecret = ByteArray(32) { seed },
            encryptionSecret = ByteArray(32) { (seed + 1).toByte() },
            leafCount = 2,
            exporterSecret = ByteArray(32) { (seed + 2).toByte() },
        ).encodeTls(writer)
    }.toByteArray()

    private fun mutateCiphertextByte(ciphertext: ByteArray): ByteArray = ciphertext.copyOf().also {
        it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0x01).toByte()
    }

    /** Injects a single trailing byte into the first MlsKeyPackage opaque4 entry of [sectionIndex] (0-based: 0 or 4). */
    private fun injectTrailingByteInKeyPackage(snapshot: ByteArray, targetSection: Int): ByteArray {
        val reader = TlsReader(snapshot)
        val writer = TlsWriter()
        writer.putUint16(reader.readUint16())

        fun copyCount(): Int = reader.readUint32().toInt().also { writer.putUint32(it.toLong()) }

        // Section 0: active bundles
        val activeCount = copyCount()
        repeat(activeCount) { idx ->
            writer.putOpaque2(reader.readOpaque2())
            val kpBytes = reader.readOpaque4()
            writer.putOpaque4(if (targetSection == 0 && idx == 0) kpBytes + byteArrayOf(0x7f) else kpBytes)
            repeat(3) { writer.putOpaque2(reader.readOpaque2()) }
        }
        // Section 1: published slots
        repeat(copyCount()) { writer.putOpaque2(reader.readOpaque2()) }
        // Section 2: slot event ids
        repeat(copyCount()) {
            writer.putOpaque2(reader.readOpaque2())
            writer.putOpaque2(reader.readOpaque2())
        }
        // Section 3: slot refs
        repeat(copyCount()) {
            writer.putOpaque2(reader.readOpaque2())
            writer.putOpaque2(reader.readOpaque2())
        }
        // Section 4: previous bundles
        val prevCount = copyCount()
        repeat(prevCount) { idx ->
            writer.putOpaque2(reader.readOpaque2())
            val kpBytes = reader.readOpaque4()
            writer.putOpaque4(if (targetSection == 4 && idx == 0) kpBytes + byteArrayOf(0x7f) else kpBytes)
            repeat(3) { writer.putOpaque2(reader.readOpaque2()) }
        }
        // Section 5: retired packages
        repeat(copyCount()) {
            writer.putOpaque2(reader.readOpaque2())
            writer.putOpaque2(reader.readOpaque2())
            writer.putUint8(reader.readUint8())
            writer.putUint64(reader.readUint64())
        }
        return writer.toByteArray()
    }

    @Test
    fun `preflightRecovery fails closed on corrupt or tampered device-group state and retained epoch rows`() = runBlocking {
        val dir = Files.createTempDirectory("giza-dg-preflight").toFile()
        JvmKeyStore.unlock("giza-dg-preflight".toCharArray(), dir)
        keyStoreEncryption("PHOENIX_KEY_NO_AUTH", byteArrayOf(0))
        try {
            val account = KeyPair()
            val owner = account.pubKey.toHexKey().lowercase()
            val a = PersistentDevice(account, openPersistentDb(dir.resolve("a")))
            val b = PersistentDevice(account, openPersistentDb(dir.resolve("b")))
            a.engine.ensureRestored()
            b.engine.ensureRestored()
            val groupId = linkDevices(a, b, 1_800_000_000L)
            val validSenderRatchet = OwnSenderRatchet(
                epoch = 1L,
                leafIndex = 0,
                treeBinder = ByteArray(32) { 0x01 },
                handshakeSecret = ByteArray(32) { 0x11 },
                handshakeGeneration = 0,
                applicationSecret = ByteArray(32) { 0x22 },
                applicationGeneration = 1,
            ).encodeTls()
            assertNotNull(OwnSenderRatchet.decodeTlsOrNull(validSenderRatchet))
            assertTrue(a.stores.mls.saveSenderRatchet(groupId, validSenderRatchet))
            a.db.close()
            b.db.close()

            val baseRow = PersistentDevice(account, openPersistentDb(dir.resolve("a"))).let { dev ->
                dev.stores.preflightRecovery()
                dev.engine.ensureRestored()
                val rawState = assertNotNull(dev.db.rawMarmotDeviceGroupStateDao().get(owner, groupId))
                val plainState = assertNotNull(dev.db.marmotDeviceGroupStateDao().get(owner, groupId))
                val rawRetainedBlob = assertNotNull(dev.db.rawMarmotDeviceGroupBlobDao().get(owner, "retained_epochs:$groupId"))
                val decryptedRetained = dev.stores.mls.loadRetainedEpochs(groupId)
                assertTrue(decryptedRetained.isNotEmpty())
                dev.db.close()
                listOf(rawState, plainState, rawRetainedBlob, decryptedRetained)
            }
            val rawState = baseRow[0] as MarmotDeviceGroupState
            val plainState = baseRow[1] as MarmotDeviceGroupState
            val rawRetainedBlob = baseRow[2] as MarmotDeviceGroupBlob
            @Suppress("UNCHECKED_CAST")
            val decryptedRetained = baseRow[3] as List<ByteArray>

            // 1. Corrupt raw state ciphertext fails AEAD authentication on preflightRecovery().
            PersistentDevice(account, openPersistentDb(dir.resolve("a"))).let { dev ->
                dev.db.rawMarmotDeviceGroupStateDao().updateState(owner, groupId, mutateCiphertextByte(assertNotNull(rawState.state)))
                assertFailsWith<DatabaseSecretDecryptionException> { dev.stores.preflightRecovery() }
                dev.db.rawMarmotDeviceGroupStateDao().updateState(owner, groupId, assertNotNull(rawState.state))
                dev.stores.preflightRecovery()
                dev.db.close()
            }

            // 2. Garbage decrypted TLS state bytes fail preflightRecovery() and engine.ensureRestored().
            PersistentDevice(account, openPersistentDb(dir.resolve("a"))).let { dev ->
                dev.db.marmotDeviceGroupStateDao().updateState(owner, groupId, byteArrayOf(0x01, 0x02))
                assertFails { dev.stores.preflightRecovery() }
                assertFails { dev.engine.ensureRestored() }
                dev.db.marmotDeviceGroupStateDao().updateState(owner, groupId, assertNotNull(plainState.state))
                dev.stores.preflightRecovery()
                dev.db.close()
            }

            // 3. Corrupt senderRatchet (tampered ciphertext and corrupt plaintext) fails closed.
            PersistentDevice(account, openPersistentDb(dir.resolve("a"))).let { dev ->
                dev.db.rawMarmotDeviceGroupStateDao().updateSenderRatchet(owner, groupId, mutateCiphertextByte(assertNotNull(rawState.senderRatchet)))
                assertFailsWith<DatabaseSecretDecryptionException> { dev.stores.preflightRecovery() }
                dev.db.marmotDeviceGroupStateDao().updateSenderRatchet(owner, groupId, byteArrayOf(0x01))
                assertFailsWith<IllegalArgumentException> { dev.stores.preflightRecovery() }
                dev.db.marmotDeviceGroupStateDao().updateSenderRatchet(owner, groupId, assertNotNull(plainState.senderRatchet))
                dev.stores.preflightRecovery()
                dev.db.close()
            }

            // 4. Corrupt convergenceWindow (tampered ciphertext, empty, bad version, truncated header, trailing byte) fails preflightRecovery() and ensureRestored().
            val validWindow = assertNotNull(plainState.convergenceWindow)
            PersistentDevice(account, openPersistentDb(dir.resolve("a"))).let { dev ->
                assertFalse(dev.stores.mls.saveConvergenceWindow(groupId, byteArrayOf(99, 0, 0)))
                dev.db.rawMarmotDeviceGroupStateDao().updateConvergenceWindow(
                    owner,
                    groupId,
                    mutateCiphertextByte(assertNotNull(rawState.convergenceWindow)),
                )
                assertFailsWith<DatabaseSecretDecryptionException> { dev.stores.preflightRecovery() }
                dev.db.rawMarmotDeviceGroupStateDao().updateConvergenceWindow(owner, groupId, assertNotNull(rawState.convergenceWindow))

                val validV1Window = TlsWriter().apply {
                    putUint8(1)
                    putUint16(0)
                    putUint16(0)
                }.toByteArray()
                assertTrue(dev.stores.mls.saveConvergenceWindow(groupId, validV1Window))
                dev.stores.preflightRecovery()

                val validV2Window = TlsWriter().apply {
                    putUint8(2)
                    putUint16(0)
                    putUint16(0)
                    putUint16(1)
                    putOpaqueVarInt(ByteArray(32) { 0x11 })
                }.toByteArray()
                assertTrue(dev.stores.mls.saveConvergenceWindow(groupId, validV2Window))
                dev.stores.preflightRecovery()

                val validV3Window = TlsWriter().apply {
                    putUint8(3)
                    putUint16(0)
                    putUint16(0)
                    putUint16(1)
                    putOpaqueVarInt(ByteArray(32) { 0x22 })
                    putUint16(1)
                    putUint64(5L)
                    putOpaqueVarInt(ByteArray(16) { 0x33 })
                }.toByteArray()
                assertTrue(dev.stores.mls.saveConvergenceWindow(groupId, validV3Window))
                dev.stores.preflightRecovery()

                val validV4Window = TlsWriter().apply {
                    putUint8(4)
                    putUint16(0)
                    putUint16(0)
                    putUint16(1)
                    putOpaqueVarInt(ByteArray(32) { 0x22 })
                    putUint16(1)
                    putUint64(5L)
                    putOpaqueVarInt(ByteArray(16) { 0x33 })
                    putUint16(1)
                    putOpaqueVarInt(ByteArray(32) { 0x44 })
                    putOpaqueVarInt(assertNotNull(plainState.state))
                }.toByteArray()
                assertTrue(dev.stores.mls.saveConvergenceWindow(groupId, validV4Window))
                dev.stores.preflightRecovery()
                // Verify cold restore accepts persisted v4 window without setting restored on the malformed-check handle.
                PersistentDevice(account, openPersistentDb(dir.resolve("a"))).let { coldDev ->
                    coldDev.engine.ensureRestored()
                    coldDev.db.close()
                }

                val malformedV4BadState = TlsWriter().apply {
                    putUint8(4)
                    putUint16(0)
                    putUint16(0)
                    putUint16(1)
                    putOpaqueVarInt(ByteArray(32) { 0x22 })
                    putUint16(1)
                    putUint64(5L)
                    putOpaqueVarInt(ByteArray(16) { 0x33 })
                    putUint16(1)
                    putOpaqueVarInt(ByteArray(32) { 0x44 })
                    putOpaqueVarInt(byteArrayOf(0x01, 0x02))
                }.toByteArray()

                val malformedPayloads = listOf(
                    ByteArray(0),
                    byteArrayOf(99, 0, 0, 0, 0, 0, 0),
                    byteArrayOf(5, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0),
                    validV1Window + byteArrayOf(0, 0),
                    validV3Window.copyOf(validV3Window.size - 1),
                    validV3Window + byteArrayOf(0x01),
                    validV4Window.copyOf(validV4Window.size - 1),
                    validV4Window + byteArrayOf(0x01),
                    malformedV4BadState,
                    validWindow.copyOf(validWindow.size - 1),
                    validWindow + byteArrayOf(0x7f),
                )
                malformedPayloads.forEach { badWindow ->
                    dev.db.marmotDeviceGroupStateDao().updateConvergenceWindow(owner, groupId, badWindow)
                    assertFailsWith<IllegalArgumentException> { dev.stores.preflightRecovery() }
                    assertFailsWith<IllegalArgumentException> { dev.engine.ensureRestored() }
                }

                dev.db.marmotDeviceGroupStateDao().updateConvergenceWindow(owner, groupId, validWindow)
                dev.engine.ensureRestored()
                dev.db.close()
            }

            // 5. Corrupt/tampered/trailing/orphaned retained-epoch blobs and legacy fallback rows fail closed.
            PersistentDevice(account, openPersistentDb(dir.resolve("a"))).let { dev ->
                dev.db.rawMarmotDeviceGroupBlobDao().upsert(rawRetainedBlob.copy(bytes = mutateCiphertextByte(rawRetainedBlob.bytes)))
                assertFailsWith<DatabaseSecretDecryptionException> { dev.stores.preflightRecovery() }
                dev.db.rawMarmotDeviceGroupBlobDao().upsert(rawRetainedBlob)

                // Corrupt retained_epochs:* blob payload fails closed on preflightRecovery and ensureRestored().
                dev.db.marmotDeviceGroupBlobDao().upsert(MarmotDeviceGroupBlob(owner, rawRetainedBlob.name, byteArrayOf(0, 1, 0, 0, 0, 1)))
                assertFails { dev.stores.preflightRecovery() }
                assertFails { dev.engine.ensureRestored() }

                // Orphaned retained_epochs:* blob for another group is still validated.
                dev.db.rawMarmotDeviceGroupBlobDao().upsert(rawRetainedBlob)
                val orphanGroup = "f".repeat(64)
                dev.db.marmotDeviceGroupBlobDao().upsert(
                    MarmotDeviceGroupBlob(owner, "retained_epochs:$orphanGroup", byteArrayOf(0, 1, 0, 0, 0, 1)),
                )
                assertFails { dev.stores.preflightRecovery() }
                dev.db.marmotDeviceGroupBlobDao().delete(owner, "retained_epochs:$orphanGroup")

                // Dual-storage conflict between retained_epochs:* blob and legacy retained table fails closed.
                val firstEpoch = RetainedEpochSecrets.decodeTls(TlsReader(decryptedRetained.first())).epoch
                dev.db.marmotDeviceGroupRetainedEpochDao().upsert(
                    MarmotDeviceGroupRetainedEpoch(owner, groupId, firstEpoch, decryptedRetained.first()),
                )
                assertFailsWith<IllegalArgumentException> { dev.stores.preflightRecovery() }

                // Validate legacy fallback path once blob is removed: trailing bytes & epoch mismatch fail closed.
                dev.db.marmotDeviceGroupBlobDao().delete(owner, rawRetainedBlob.name)
                dev.db.marmotDeviceGroupRetainedEpochDao().upsert(
                    MarmotDeviceGroupRetainedEpoch(owner, groupId, firstEpoch, retainedBytes(firstEpoch) + byteArrayOf(0x55)),
                )
                assertFailsWith<IllegalArgumentException> { dev.stores.preflightRecovery() }

                dev.db.marmotDeviceGroupRetainedEpochDao().upsert(
                    MarmotDeviceGroupRetainedEpoch(owner, groupId, firstEpoch, retainedBytes(firstEpoch + 99)),
                )
                assertFailsWith<IllegalArgumentException> { dev.stores.preflightRecovery() }

                dev.db.marmotDeviceGroupRetainedEpochDao().delete(owner, groupId)
                dev.db.rawMarmotDeviceGroupBlobDao().upsert(rawRetainedBlob)
                dev.engine.ensureRestored()
                dev.db.close()
            }
        } finally {
            closeOpenDatabases()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `validateRotationSnapshot rejects embedded KeyPackage trailing bytes and oversized snapshots`() = runBlocking {
        val dir = Files.createTempDirectory("giza-dg-snapshot").toFile()
        JvmKeyStore.unlock("giza-dg-snapshot".toCharArray(), dir)
        keyStoreEncryption("PHOENIX_KEY_NO_AUTH", byteArrayOf(0))
        try {
            val account = KeyPair()
            val owner = account.pubKey.toHexKey().lowercase()
            val dev = PersistentDevice(account, openPersistentDb(dir.resolve("a")))
            dev.engine.ensureRestored()
            val relay = com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl("wss://relay.invalid")
            dev.manager.generateKeyPackageEvent(relays = listOf(relay))
            dev.manager.generateKeyPackageEvent(relays = listOf(relay))
            val validSnapshot = assertNotNull(dev.stores.keyPackageRotation.load())
            DeviceGroupStores.validateRotationSnapshot(validSnapshot)
            dev.stores.preflightRecovery()

            // Section 0 trailing byte inside embedded MlsKeyPackage slice.
            val badActive = injectTrailingByteInKeyPackage(validSnapshot, targetSection = 0)
            assertFailsWith<IllegalArgumentException> {
                DeviceGroupStores.validateRotationSnapshot(badActive)
            }
            dev.db.marmotDeviceGroupBlobDao().upsert(MarmotDeviceGroupBlob(owner, "key_package_rotation", badActive))
            assertFailsWith<IllegalArgumentException> { dev.stores.preflightRecovery() }

            // Section 4 trailing byte check when previous-bundle list is populated (take section 0 bytes into section 4).
            val withPrevEntry = run {
                val r = TlsReader(validSnapshot)
                val w = TlsWriter()
                w.putUint16(r.readUint16())
                val c0 = r.readUint32().toInt()
                w.putUint32(c0.toLong())
                var firstSlot: Triple<ByteArray, ByteArray, List<ByteArray>>? = null
                repeat(c0) { idx ->
                    val s = r.readOpaque2()
                    val kp = r.readOpaque4()
                    val tail = List(3) { r.readOpaque2() }
                    if (idx == 0) firstSlot = Triple(s, kp, tail)
                    w.putOpaque2(s); w.putOpaque4(kp); tail.forEach { w.putOpaque2(it) }
                }
                repeat(r.readUint32().toInt().also { w.putUint32(it.toLong()) }) { w.putOpaque2(r.readOpaque2()) }
                repeat(r.readUint32().toInt().also { w.putUint32(it.toLong()) }) { w.putOpaque2(r.readOpaque2()); w.putOpaque2(r.readOpaque2()) }
                repeat(r.readUint32().toInt().also { w.putUint32(it.toLong()) }) { w.putOpaque2(r.readOpaque2()); w.putOpaque2(r.readOpaque2()) }
                val c4 = r.readUint32().toInt()
                w.putUint32((c4 + 1).toLong())
                val injected = firstSlot!!
                w.putOpaque2(injected.first)
                w.putOpaque4(injected.second + byteArrayOf(0x7e))
                injected.third.forEach { w.putOpaque2(it) }
                repeat(c4) {
                    w.putOpaque2(r.readOpaque2()); w.putOpaque4(r.readOpaque4())
                    repeat(3) { w.putOpaque2(r.readOpaque2()) }
                }
                repeat(r.readUint32().toInt().also { w.putUint32(it.toLong()) }) {
                    w.putOpaque2(r.readOpaque2()); w.putOpaque2(r.readOpaque2()); w.putUint8(r.readUint8()); w.putUint64(r.readUint64())
                }
                w.toByteArray()
            }
            assertFailsWith<IllegalArgumentException> {
                DeviceGroupStores.validateRotationSnapshot(withPrevEntry)
            }

            // Oversized snapshot bound is enforced before decoding even with a valid v5 header prefix.
            val oversized = ByteArray(DeviceGroupStores.MAX_SNAPSHOT_BYTES + 1).also { buf ->
                validSnapshot.copyInto(buf, endIndex = minOf(validSnapshot.size, buf.size))
            }
            val oversizedError = assertFailsWith<IllegalArgumentException> {
                DeviceGroupStores.validateRotationSnapshot(oversized)
            }
            assertTrue(oversizedError.message.orEmpty().contains("exceeds maximum size"))

            // Trailing garbage after the optional 0x8014 wrapKeys section must also be rejected.
            assertFailsWith<IllegalArgumentException> {
                DeviceGroupStores.validateRotationSnapshot(validSnapshot + byteArrayOf(0x55))
            }

            // Independent 3.5.0-format v5 snapshot constructed via TlsWriter from a non-0x8014 KeyPackage (ending after retainedInfo).
            val legacyBundle = CurrentProfileGroupFactory.createKeyPackage(
                signer = NostrSignerInternal(account),
                supportedComponents = GIZA_ORDINARY_SUPPORTED_COMPONENTS,
            )
            val legacySlot = KeyPackageUtils.PRIMARY_SLOT
            val legacyV5WithoutWrapKeys = TlsWriter().apply {
                putUint16(5)
                putUint32(1L) // activeBundles
                putOpaque2(legacySlot.encodeToByteArray())
                putOpaque4(legacyBundle.keyPackage.toTlsBytes())
                putOpaque2(legacyBundle.initPrivateKey)
                putOpaque2(legacyBundle.encryptionPrivateKey)
                putOpaque2(legacyBundle.signaturePrivateKey)
                putUint32(0L) // pendingRotations
                putUint32(1L) // eventIdToSlot
                putOpaque2("a".repeat(64).encodeToByteArray())
                putOpaque2(legacySlot.encodeToByteArray())
                putUint32(0L) // namedSlotDTags
                putUint32(0L) // retainedBundles
                putUint32(0L) // retainedInfo (stops before 3.6.0 wrapKeys table)
            }.toByteArray()
            DeviceGroupStores.validateRotationSnapshot(legacyV5WithoutWrapKeys)
            val inMemoryStore = object : KeyPackageBundleStore {
                private var data: ByteArray? = legacyV5WithoutWrapKeys
                override suspend fun load(): ByteArray? = data
                override suspend fun save(bytes: ByteArray) {
                    data = bytes
                }
                override suspend fun delete() {
                    data = null
                }
            }
            val restoredRotation = KeyPackageRotationManager(inMemoryStore)
            restoredRotation.restoreFromStore()
            val restoredLegacyBundle = assertNotNull(
                restoredRotation.findBundleByRef(legacyBundle.keyPackage.reference()),
            )
            assertContentEquals(
                legacyBundle.keyPackage.toTlsBytes(),
                restoredLegacyBundle.keyPackage.toTlsBytes(),
            )

            dev.db.marmotDeviceGroupBlobDao().upsert(MarmotDeviceGroupBlob(owner, "key_package_rotation", validSnapshot))
            dev.stores.preflightRecovery()
        } finally {
            closeOpenDatabases()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `mixed-case nostrGroupId and ownerPublicKey canonicalize cleanly without duplicate rows or AAD mismatch`() = runBlocking {
        val dir = Files.createTempDirectory("giza-dg-casing").toFile()
        JvmKeyStore.unlock("giza-dg-casing".toCharArray(), dir)
        keyStoreEncryption("PHOENIX_KEY_NO_AUTH", byteArrayOf(0))
        try {
            val account = KeyPair()
            val ownerLower = account.pubKey.toHexKey().lowercase()
            val ownerUpper = ownerLower.uppercase()

            // Create a valid MlsGroupState by linking two devices, then save/query through mixed-case APIs.
            val a = PersistentDevice(account, openPersistentDb(dir.resolve("seed-a")))
            val b = PersistentDevice(account, openPersistentDb(dir.resolve("seed-b")))
            a.engine.ensureRestored()
            b.engine.ensureRestored()
            val realGroupIdLower = linkDevices(a, b, 1_800_000_000L)
            val realGroupState = assertNotNull(a.stores.mls.load(realGroupIdLower))
            val realGroupIdMixed = realGroupIdLower.mapIndexed { idx, ch ->
                if (idx % 2 == 0) ch.uppercaseChar() else ch.lowercaseChar()
            }.joinToString("")
            val realGroupIdUpper = realGroupIdLower.uppercase()
            a.db.close()
            b.db.close()

            val ratchet = OwnSenderRatchet(
                epoch = 1L,
                leafIndex = 0,
                treeBinder = ByteArray(32) { 0x02 },
                handshakeSecret = ByteArray(32) { 0x31 },
                handshakeGeneration = 0,
                applicationSecret = ByteArray(32) { 0x32 },
                applicationGeneration = 1,
            ).encodeTls()

            val validWindowBytes = TlsWriter().apply {
                putUint8(2)
                putUint16(0)
                putUint16(0)
                putUint16(0)
            }.toByteArray()

            val dev = PersistentDevice(account, openPersistentDb(dir.resolve("canonical")), ownerArg = ownerUpper)
            val routed = dev.engine.store as RoutedMlsGroupStateStore
            assertEquals(listOf<String>(), dev.stores.mls.listGroups())
            assertEquals(false, routed.isStoredDeviceGroup(realGroupIdUpper))

            routed.save(realGroupIdMixed, realGroupState)
            routed.save(realGroupIdUpper, realGroupState)
            assertTrue(routed.saveSenderRatchet(realGroupIdUpper, ratchet))
            assertTrue(routed.saveConvergenceWindow(realGroupIdMixed, validWindowBytes))
            routed.saveRetainedEpochs(realGroupIdMixed, listOf(retainedBytes(1L), retainedBytes(2L)))
            dev.stores.savePendingLinkWelcome(
                PendingLinkWelcome(
                    eventId = "a".repeat(64),
                    nostrGroupId = realGroupIdUpper,
                    minEpoch = 1L,
                    relays = listOf("wss://relay.invalid"),
                    expiresAt = 1_900_000_000L,
                    eventJson = """{"id":"${"a".repeat(64)}","pubkey":"$ownerLower","created_at":1,"kind":1059,"tags":[],"content":"","sig":"${"0".repeat(128)}"}""",
                ),
            )

            // Verify canonical lowercase PK storage and zero duplicate rows in SQLite.
            assertEquals(listOf(realGroupIdLower), dev.stores.mls.listGroups())
            assertEquals(listOf(realGroupIdLower), dev.db.marmotDeviceGroupStateDao().listGroups(ownerUpper))
            assertTrue(routed.isStoredDeviceGroup(realGroupIdUpper))
            assertTrue(routed.isStoredDeviceGroup(realGroupIdLower))
            val rawState = assertNotNull(dev.db.rawMarmotDeviceGroupStateDao().get(ownerLower, realGroupIdLower))
            assertTrue(DatabaseSecretCipher.isEncryptedBytes(assertNotNull(rawState.state)))
            assertNull(dev.db.rawMarmotDeviceGroupStateDao().get(ownerUpper, realGroupIdUpper))
            val rawRetainedBlob = assertNotNull(dev.db.rawMarmotDeviceGroupBlobDao().get(ownerLower, "retained_epochs:$realGroupIdLower"))
            assertTrue(DatabaseSecretCipher.isEncryptedBytes(rawRetainedBlob.bytes))
            assertNull(dev.db.rawMarmotDeviceGroupBlobDao().get(ownerUpper, "retained_epochs:$realGroupIdUpper"))
            assertTrue(dev.db.rawMarmotDeviceGroupRetainedEpochDao().getByOwner(ownerLower).isEmpty())

            // Round-trip reads with mixed case succeed and decrypt cleanly across cold DB reopen.
            assertContentEquals(realGroupState, routed.load(realGroupIdLower))
            assertContentEquals(realGroupState, routed.load(realGroupIdUpper))
            assertContentEquals(ratchet, routed.loadSenderRatchet(realGroupIdLower))
            assertContentEquals(validWindowBytes, routed.loadConvergenceWindow(realGroupIdUpper))
            assertEquals(2, routed.loadRetainedEpochs(realGroupIdUpper).size)
            assertEquals(realGroupIdLower, dev.stores.loadPendingLinkWelcomes().single().nostrGroupId)
            dev.db.close()

            val reopened = PersistentDevice(account, openPersistentDb(dir.resolve("canonical")), ownerArg = ownerLower)
            reopened.stores.preflightRecovery()
            val reopenedRouted = reopened.engine.store as RoutedMlsGroupStateStore
            assertContentEquals(realGroupState, reopenedRouted.load(realGroupIdUpper))
            assertEquals(2, reopenedRouted.loadRetainedEpochs(realGroupIdMixed).size)
            reopenedRouted.delete(realGroupIdUpper)
            assertNull(reopenedRouted.load(realGroupIdLower))
            assertTrue(reopened.stores.mls.listGroups().isEmpty())
            assertNull(reopened.db.marmotDeviceGroupBlobDao().get(ownerUpper, "retained_epochs:$realGroupIdLower"))
            assertTrue(reopened.db.marmotDeviceGroupRetainedEpochDao().getByOwner(ownerUpper).isEmpty())
            reopened.db.close()
        } finally {
            closeOpenDatabases()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `saveRetainedEpochs preserves ordered same-epoch branches, validates envelopes, and migrates legacy rows`() = runBlocking {
        val dir = Files.createTempDirectory("giza-dg-retained-order").toFile()
        JvmKeyStore.unlock("giza-dg-retained-order".toCharArray(), dir)
        keyStoreEncryption("PHOENIX_KEY_NO_AUTH", byteArrayOf(0))
        try {
            val account = KeyPair()
            val owner = account.pubKey.toHexKey().lowercase()
            val groupId = "b".repeat(64)
            val epoch1a = retainedBytes(1L, seed = 0x10)
            val epoch1b = retainedBytes(1L, seed = 0x20)
            val epoch2 = retainedBytes(2L, seed = 0x30)

            openPersistentDb(dir.resolve("store")).also { databases += it }.let { db ->
                val stores = DeviceGroupStores(db, owner)

                // Trailing bytes rejected before touching persisted storage.
                assertFailsWith<IllegalArgumentException> {
                    stores.mls.saveRetainedEpochs(groupId, listOf(epoch1a + byteArrayOf(0x01)))
                }

                // Multiple distinct secrets for the same epoch preserve exact sequence (e.g. A -> B -> A rewind).
                val rewindSequence = listOf(epoch1a, epoch1b, epoch1a, epoch2)
                stores.mls.saveRetainedEpochs(groupId, rewindSequence)
                val firstLoaded = stores.mls.loadRetainedEpochs(groupId)
                assertEquals(rewindSequence.size, firstLoaded.size)
                rewindSequence.indices.forEach { idx ->
                    assertContentEquals(rewindSequence[idx], firstLoaded[idx])
                }
                stores.preflightRecovery()
                db.close()
            }

            // Order survives cold DB reopen.
            openPersistentDb(dir.resolve("store")).also { databases += it }.let { db ->
                val stores = DeviceGroupStores(db, owner)
                stores.preflightRecovery()
                val reopened = stores.mls.loadRetainedEpochs(groupId)
                assertEquals(4, reopened.size)
                assertContentEquals(epoch1a, reopened[0])
                assertContentEquals(epoch1b, reopened[1])
                assertContentEquals(epoch1a, reopened[2])
                assertContentEquals(epoch2, reopened[3])

                // Corrupt retained_epochs:* trailing byte fails closed.
                val validBlob = assertNotNull(db.marmotDeviceGroupBlobDao().get(owner, "retained_epochs:$groupId"))
                db.marmotDeviceGroupBlobDao().upsert(validBlob.copy(bytes = validBlob.bytes + byteArrayOf(0x42)))
                assertFailsWith<IllegalArgumentException> { stores.preflightRecovery() }

                // Empty window deletes the retained_epochs:* blob cleanly.
                stores.mls.saveRetainedEpochs(groupId, emptyList())
                assertTrue(stores.mls.loadRetainedEpochs(groupId).isEmpty())
                assertNull(db.marmotDeviceGroupBlobDao().get(owner, "retained_epochs:$groupId"))
                stores.preflightRecovery()

                // Legacy MarmotDeviceGroupRetainedEpoch fallback reads cleanly, then clears when active blob writes.
                db.marmotDeviceGroupRetainedEpochDao().upsert(MarmotDeviceGroupRetainedEpoch(owner, groupId, 1L, epoch1a))
                stores.preflightRecovery()
                assertContentEquals(epoch1a, stores.mls.loadRetainedEpochs(groupId).single())
                stores.mls.saveRetainedEpochs(groupId, listOf(epoch1b))
                assertTrue(db.marmotDeviceGroupRetainedEpochDao().get(owner, groupId).isEmpty())
                assertContentEquals(epoch1b, stores.mls.loadRetainedEpochs(groupId).single())
                db.close()
            }
        } finally {
            closeOpenDatabases()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `MlsGroupManager repeated same-epoch convergence rewind persists across cold reopen`() = runBlocking {
        val dir = Files.createTempDirectory("giza-dg-rewind").toFile()
        JvmKeyStore.unlock("giza-dg-rewind".toCharArray(), dir)
        keyStoreEncryption("PHOENIX_KEY_NO_AUTH", byteArrayOf(0))
        try {
            val account = KeyPair()
            val a = PersistentDevice(account, openPersistentDb(dir.resolve("a")))
            val b = PersistentDevice(account, openPersistentDb(dir.resolve("b")))
            a.engine.ensureRestored()
            b.engine.ensureRestored()
            val groupId = linkDevices(a, b, 1_800_000_000L)

            // Capture parent epoch E, then produce two distinct states at the same next epoch (branch A vs branch Alt).
            val stateE = com.vitorpamplona.mls.group.MlsGroupState.decodeTls(assertNotNull(a.stores.mls.load(groupId)))

            val commitA = assertNotNull(a.groups.applyStaged(a.groups.stageAnnouncement("aa".repeat(32))).event)
            val epochA = assertNotNull(a.manager.groupManager.getGroup(groupId)).epoch
            val stateABytes = assertNotNull(a.stores.mls.load(groupId))
            val stateA = com.vitorpamplona.mls.group.MlsGroupState.decodeTls(stateABytes)

            a.manager.groupManager.installState(groupId, stateE)
            assertNotNull(a.groups.applyStaged(a.groups.stageAnnouncement("bb".repeat(32))).event)
            val epochAlt = assertNotNull(a.manager.groupManager.getGroup(groupId)).epoch
            val stateAltBytes = assertNotNull(a.stores.mls.load(groupId))
            val stateAlt = com.vitorpamplona.mls.group.MlsGroupState.decodeTls(stateAltBytes)
            assertEquals(epochA, epochAlt)
            assertFalse(stateABytes.contentEquals(stateAltBytes))

            // Drive MlsGroupManager through A -> Alt -> A at the exact same epoch:
            // each installState pushes the replaced branch's RetainedEpochSecrets at `epochA` and calls saveRetainedEpochs.
            a.manager.groupManager.installState(groupId, stateA)
            a.manager.groupManager.installState(groupId, stateAlt)
            a.manager.groupManager.installState(groupId, stateA)

            val sameEpochSecrets = a.stores.mls.loadRetainedEpochs(groupId).filter { bytes ->
                RetainedEpochSecrets.decodeTls(TlsReader(bytes)).epoch == epochA
            }
            assertTrue(sameEpochSecrets.size >= 2)
            assertFalse(sameEpochSecrets.first().contentEquals(sameEpochSecrets.last()))
            a.db.close()

            // Reopen cold, ensureRestored succeeds with preflightRecovery(), and same-epoch retained secrets remain intact.
            val reopenedA = PersistentDevice(account, openPersistentDb(dir.resolve("a")))
            reopenedA.engine.ensureRestored()
            val reloadedSameEpoch = reopenedA.stores.mls.loadRetainedEpochs(groupId).filter { bytes ->
                RetainedEpochSecrets.decodeTls(TlsReader(bytes)).epoch == epochA
            }
            assertEquals(sameEpochSecrets.size, reloadedSameEpoch.size)
            sameEpochSecrets.indices.forEach { idx ->
                assertContentEquals(sameEpochSecrets[idx], reloadedSameEpoch[idx])
            }

            // Advance B onto branch A cleanly from epoch E and confirm both devices advance on the next Commit after restart.
            assertIs<MarmotIngestResult.Commit>(b.manager.ingest(commitA.signedEvent))
            val followUp = assertNotNull(reopenedA.groups.applyStaged(reopenedA.groups.stageAnnouncement("cc".repeat(32))).event)
            assertIs<MarmotIngestResult.Commit>(b.manager.ingest(followUp.signedEvent))
            reopenedA.db.close()
            b.db.close()
        } finally {
            closeOpenDatabases()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `legacy mixed-case DB rows recover and canonicalize on preflightRecovery while corrupt or duplicate rows fail closed`() = runBlocking {
        val dir = Files.createTempDirectory("giza-dg-legacy-migration").toFile()
        JvmKeyStore.unlock("giza-dg-legacy-migration".toCharArray(), dir)
        keyStoreEncryption("PHOENIX_KEY_NO_AUTH", byteArrayOf(0))
        try {
            val account = KeyPair()
            val ownerLower = account.pubKey.toHexKey().lowercase()
            val ownerUpper = ownerLower.uppercase()

            // Produce genuine valid device-group state, trust, key packages, rotation snapshot, and convergence window.
            val seedA = PersistentDevice(account, openPersistentDb(dir.resolve("seed-a")))
            val seedB = PersistentDevice(account, openPersistentDb(dir.resolve("seed-b")))
            seedA.engine.ensureRestored()
            seedB.engine.ensureRestored()
            val groupIdLower = linkDevices(seedA, seedB, 1_800_000_000L)
            val groupIdMixed = groupIdLower.mapIndexed { idx, ch ->
                if (idx % 2 == 0) ch.uppercaseChar() else ch.lowercaseChar()
            }.joinToString("")

            val trustBytes = assertNotNull(seedA.db.marmotDeviceGroupBlobDao().get(ownerLower, "trust")).bytes
            val privKpBytes = com.vitorpamplona.marmot.features.deviceGroup.PrivateKeyPackages().encode()
            val rotBytes = assertNotNull(seedB.db.marmotDeviceGroupBlobDao().get(ownerLower, "key_package_rotation")).bytes
            val stateRow = assertNotNull(seedA.db.marmotDeviceGroupStateDao().get(ownerLower, groupIdLower))
            val retained1 = retainedBytes(1L, seed = 0x11)
            val pendingWelcome = """{"id":"${"a".repeat(64)}","pubkey":"$ownerLower","created_at":1,"kind":1059,"tags":[],"content":"","sig":"${"0".repeat(128)}"}"""
            val pendingBytes = TlsWriter().apply {
                putUint16(1)
                putUint32(1)
                putOpaque2("a".repeat(64).encodeToByteArray())
                putOpaque2(groupIdMixed.encodeToByteArray())
                putUint64(1L)
                putUint32(0)
                putUint64(1_900_000_000L)
                putOpaque4(pendingWelcome.encodeToByteArray())
            }.toByteArray()
            seedA.db.close()
            seedB.db.close()

            // Seed a simulated pre-fix DB with uppercase ownerPublicKey and mixed-case nostrGroupId rows using legacy AAD.
            val legacyDir = dir.resolve("legacy")
            openPersistentDb(legacyDir).let { initDb ->
                initDb.marmotDeviceGroupBlobDao().upsert(MarmotDeviceGroupBlob(ownerLower, "init_seed", ByteArray(1)))
                initDb.marmotDeviceGroupBlobDao().delete(ownerLower, "init_seed")
                initDb.close()
            }
            val dek = assertNotNull(DatabaseSecretKeyStore.loadExisting(legacyDir.absolutePath.toPath())).dek
            val rawCipher = DatabaseSecretCipher(dek)

            openPersistentDb(legacyDir).also { databases += it }.let { legacyDb ->
                listOf(
                    "trust" to trustBytes,
                    "private_key_packages" to privKpBytes,
                    "key_package_rotation" to rotBytes,
                    "pending_link_welcomes" to pendingBytes,
                ).forEach { (name, plain) ->
                    legacyDb.rawMarmotDeviceGroupBlobDao().upsert(
                        MarmotDeviceGroupBlob(
                            ownerUpper,
                            name,
                            rawCipher.encryptBytes(plain, "MarmotDeviceGroupBlob", "bytes", "$ownerUpper:$name"),
                        ),
                    )
                }
                legacyDb.rawMarmotDeviceGroupStateDao().upsert(
                    MarmotDeviceGroupState(
                        ownerPublicKey = ownerUpper,
                        nostrGroupId = groupIdMixed,
                        state = stateRow.state?.let { rawCipher.encryptBytes(it, "MarmotDeviceGroupState", "state", "$ownerUpper:$groupIdMixed") },
                        senderRatchet = stateRow.senderRatchet?.let { rawCipher.encryptBytes(it, "MarmotDeviceGroupState", "senderRatchet", "$ownerUpper:$groupIdMixed") },
                        convergenceWindow = stateRow.convergenceWindow?.let { rawCipher.encryptBytes(it, "MarmotDeviceGroupState", "convergenceWindow", "$ownerUpper:$groupIdMixed") },
                    ),
                )
                legacyDb.rawMarmotDeviceGroupRetainedEpochDao().upsert(
                    MarmotDeviceGroupRetainedEpoch(
                        ownerPublicKey = ownerUpper,
                        nostrGroupId = groupIdMixed,
                        epoch = 1L,
                        record = rawCipher.encryptBytes(retained1, "MarmotDeviceGroupRetainedEpoch", "record", "$ownerUpper:$groupIdMixed:1"),
                    ),
                )
                legacyDb.close()
            }

            // Reopen with upgraded client: preflightRecovery canonicalizes legacy rows in SQLite first,
            // then ensureRestored loads and migrates retained epoch into exporterOnly retained_epochs blob.
            PersistentDevice(account, openPersistentDb(legacyDir), ownerArg = ownerLower).let { dev ->
                dev.stores.preflightRecovery()
                assertContentEquals(retained1, dev.stores.mls.loadRetainedEpochs(groupIdLower).single())
                assertEquals(groupIdLower, dev.stores.loadPendingLinkWelcomes().single().nostrGroupId)
                assertNull(dev.db.rawMarmotDeviceGroupStateDao().get(ownerUpper, groupIdMixed))
                assertNotNull(dev.db.rawMarmotDeviceGroupStateDao().get(ownerLower, groupIdLower))
                assertTrue(dev.db.rawMarmotDeviceGroupRetainedEpochDao().get(ownerUpper, groupIdMixed).isEmpty())
                assertEquals(1, dev.db.rawMarmotDeviceGroupRetainedEpochDao().get(ownerLower, groupIdLower).size)
                assertNull(dev.db.rawMarmotDeviceGroupBlobDao().get(ownerUpper, "trust"))
                assertNotNull(dev.db.rawMarmotDeviceGroupBlobDao().get(ownerLower, "trust"))
                assertNull(dev.db.rawMarmotDeviceGroupBlobDao().get(ownerUpper, "private_key_packages"))
                assertNotNull(dev.db.rawMarmotDeviceGroupBlobDao().get(ownerLower, "private_key_packages"))
                assertNull(dev.db.rawMarmotDeviceGroupBlobDao().get(ownerUpper, "key_package_rotation"))
                assertNotNull(dev.db.rawMarmotDeviceGroupBlobDao().get(ownerLower, "key_package_rotation"))

                dev.engine.ensureRestored()
                assertNotNull(dev.manager.groupManager.getGroup(groupIdLower))
                assertEquals(listOf(groupIdLower), dev.stores.mls.listGroups())
                val restoredRetained = RetainedEpochSecrets.decodeTls(
                    TlsReader(dev.stores.mls.loadRetainedEpochs(groupIdLower).single()),
                )
                assertEquals(1L, restoredRetained.epoch)
                assertContentEquals(ByteArray(32) { 0x13 }, restoredRetained.exporterSecret)
                dev.db.close()
            }

            // Second cold reopen succeeds cleanly.
            PersistentDevice(account, openPersistentDb(legacyDir), ownerArg = ownerLower).let { dev ->
                dev.engine.ensureRestored()
                assertNotNull(dev.manager.groupManager.getGroup(groupIdLower))

                // Duplicate case-variant state rows must fail closed rather than silently picking one.
                dev.db.rawMarmotDeviceGroupStateDao().upsert(
                    MarmotDeviceGroupState(
                        ownerPublicKey = ownerUpper,
                        nostrGroupId = groupIdMixed,
                        state = stateRow.state?.let { rawCipher.encryptBytes(it, "MarmotDeviceGroupState", "state", "$ownerUpper:$groupIdMixed") },
                    ),
                )
                assertFailsWith<IllegalStateException> { dev.stores.preflightRecovery() }
                assertFailsWith<IllegalStateException> { dev.db.marmotDeviceGroupStateDao().get(ownerLower, groupIdLower) }
                dev.db.rawMarmotDeviceGroupStateDao().delete(ownerUpper, groupIdMixed)

                // Corrupt legacy mixed-case row (with valid legacy AAD) fails closed on preflightRecovery & ensureRestored().
                dev.db.rawMarmotDeviceGroupStateDao().delete(ownerLower, groupIdLower)
                dev.db.rawMarmotDeviceGroupStateDao().upsert(
                    MarmotDeviceGroupState(
                        ownerPublicKey = ownerUpper,
                        nostrGroupId = groupIdMixed,
                        state = rawCipher.encryptBytes(byteArrayOf(0x01, 0x02), "MarmotDeviceGroupState", "state", "$ownerUpper:$groupIdMixed"),
                    ),
                )
                dev.db.close()
            }

            PersistentDevice(account, openPersistentDb(legacyDir), ownerArg = ownerLower).let { corruptDev ->
                assertFails { corruptDev.stores.preflightRecovery() }
                assertFails { corruptDev.engine.ensureRestored() }
                assertNotNull(corruptDev.db.rawMarmotDeviceGroupStateDao().get(ownerUpper, groupIdMixed))
                corruptDev.db.close()
            }
        } finally {
            closeOpenDatabases()
            dir.deleteRecursively()
        }
    }

    private fun sliceForWalScan(ciphertext: ByteArray): ByteArray {
        val len = minOf(ciphertext.size, 128)
        assertTrue(len >= 48, "Ciphertext too short for reliable raw scan: $len")
        return ciphertext.copyOf(len)
    }

    private fun containsBytes(haystack: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty() || needle.size > haystack.size) return false
        outer@ for (i in 0..(haystack.size - needle.size)) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return true
        }
        return false
    }

    private fun dbFilesContainSlice(directory: File, needle: ByteArray): Boolean =
        listOf("aux.db", "aux.db-wal", "aux.db-shm")
            .map { File(directory, it) }
            .filter { it.isFile }
            .any { containsBytes(it.readBytes(), needle) }

    private fun snapshotHardCrashDirectory(sourceDir: File, crashDir: File) {
        crashDir.mkdirs()
        sourceDir.listFiles()
            ?.filter { it.isFile }
            ?.forEach { file ->
                file.copyTo(File(crashDir, file.name), overwrite = true)
            }
    }

    private fun openBlockingWalReader(directory: File): androidx.sqlite.SQLiteConnection {
        val conn = BundledSQLiteDriver().open(File(directory, "aux.db").absolutePath)
        conn.execSQL("PRAGMA journal_mode = WAL")
        conn.execSQL("BEGIN")
        conn.prepare("SELECT COUNT(*) FROM MarmotDeviceGroupBlob").use { stmt ->
            stmt.step()
        }
        return conn
    }

    private fun closeBlockingWalReader(conn: androidx.sqlite.SQLiteConnection) {
        try {
            conn.execSQL("COMMIT")
        } catch (_: Throwable) {
        }
        conn.close()
    }

    @Test
    fun `retained-epoch replacement and group delete defer epoch finalization under busy reader and scrub on crash recovery`() = runBlocking {
        val dir = Files.createTempDirectory("giza-dg-scrub-crash").toFile()
        JvmKeyStore.unlock("giza-dg-scrub-crash".toCharArray(), dir)
        keyStoreEncryption("PHOENIX_KEY_NO_AUTH", byteArrayOf(0))
        try {
            val account = KeyPair()
            val owner = account.pubKey.toHexKey().lowercase()
            val devDir = dir.resolve("a")
            val dev = PersistentDevice(account, openPersistentDb(devDir))
            val peer = PersistentDevice(account, openPersistentDb(dir.resolve("b")))
            dev.engine.ensureRestored()
            peer.engine.ensureRestored()
            val groupId = linkDevices(dev, peer, 1_800_000_000L)
            peer.db.close()

            val rawRetainedBlob = assertNotNull(dev.db.rawMarmotDeviceGroupBlobDao().get(owner, "retained_epochs:$groupId"))
            val retainedSlice = sliceForWalScan(rawRetainedBlob.bytes)
            val rawStateRow = assertNotNull(dev.db.rawMarmotDeviceGroupStateDao().get(owner, groupId))
            val stateSlice = sliceForWalScan(assertNotNull(rawStateRow.state))
            val anchorId = assertNotNull(dev.db.secretCipherHolder.currentAnchorIdForTest())
            val keyDirPath = devDir.absolutePath.toPath()

            assertTrue(dbFilesContainSlice(devDir, retainedSlice))
            assertTrue(dbFilesContainSlice(devDir, stateSlice))

            // 1. Busy reader blocks verified WAL+VACUUM scrub during saveRetainedEpochs(emptyList()):
            // platform epoch remains pending [C, C+1] until reader releases and flush completes.
            val epochBeforeReplace = dev.db.secretCipherHolder.currentCommittedStateEpoch()
            val reader1 = openBlockingWalReader(devDir)
            try {
                assertFailsWith<DatabaseSecretKeyException> {
                    dev.stores.mls.saveRetainedEpochs(groupId, emptyList())
                }
                val pendingSnapshot = assertNotNull(loadPlatformStateEpoch(anchorId, keyDirPath, KeyStoreNames.KEY_NO_AUTH))
                assertEquals(epochBeforeReplace, pendingSnapshot.committedEpoch)
                assertEquals(epochBeforeReplace + 1L, pendingSnapshot.pendingEpoch)
            } finally {
                closeBlockingWalReader(reader1)
            }

            assertTrue(dev.db.flushPendingStateEpochCommit())
            val finalizedSnapshot = assertNotNull(loadPlatformStateEpoch(anchorId, keyDirPath, KeyStoreNames.KEY_NO_AUTH))
            assertEquals(epochBeforeReplace + 1L, finalizedSnapshot.committedEpoch)
            assertNull(finalizedSnapshot.pendingEpoch)
            assertFalse(dbFilesContainSlice(devDir, retainedSlice))

            // 2. Hard-crash recovery on mls.delete(groupId): capture raw disk files while BOTH writer and
            // blocking reader remain open (preventing sqlite3_close WAL checkpointing), then verify recovery
            // scrubs WAL/DB BEFORE the reopened database is closed.
            val crashDir = dir.resolve("crash-delete")
            val epochBeforeDelete = dev.db.secretCipherHolder.currentCommittedStateEpoch()
            val reader2 = openBlockingWalReader(devDir)
            try {
                assertFailsWith<DatabaseSecretKeyException> {
                    dev.stores.mls.delete(groupId)
                }
                val pendingDeleteSnapshot = assertNotNull(loadPlatformStateEpoch(anchorId, keyDirPath, KeyStoreNames.KEY_NO_AUTH))
                assertEquals(epochBeforeDelete, pendingDeleteSnapshot.committedEpoch)
                assertEquals(epochBeforeDelete + 1L, pendingDeleteSnapshot.pendingEpoch)
                snapshotHardCrashDirectory(devDir, crashDir)
                assertTrue(File(crashDir, "aux.db-wal").isFile)
                assertTrue(dbFilesContainSlice(crashDir, stateSlice))
                dev.db.close()
            } finally {
                closeBlockingWalReader(reader2)
            }

            val crashKeyDirPath = crashDir.absolutePath.toPath()
            val preOpenCrashSnapshot = assertNotNull(loadPlatformStateEpoch(anchorId, crashKeyDirPath, KeyStoreNames.KEY_NO_AUTH))
            assertEquals(epochBeforeDelete, preOpenCrashSnapshot.committedEpoch)
            assertEquals(epochBeforeDelete + 1L, preOpenCrashSnapshot.pendingEpoch)
            assertTrue(dbFilesContainSlice(crashDir, stateSlice))

            val reopened = PersistentDevice(account, openPersistentDb(crashDir))
            reopened.engine.ensureRestored()
            val postCrashSnapshot = assertNotNull(loadPlatformStateEpoch(anchorId, crashKeyDirPath, KeyStoreNames.KEY_NO_AUTH))
            assertEquals(epochBeforeDelete + 1L, postCrashSnapshot.committedEpoch)
            assertNull(postCrashSnapshot.pendingEpoch)
            assertNull(reopened.stores.mls.load(groupId))
            assertFalse(dbFilesContainSlice(crashDir, stateSlice))
            reopened.db.close()
        } finally {
            closeOpenDatabases()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `preflightRecovery canonicalization defers epoch finalization under busy reader and scrubs legacy row on crash recovery`() = runBlocking {
        val dir = Files.createTempDirectory("giza-dg-canon-crash").toFile()
        JvmKeyStore.unlock("giza-dg-canon-crash".toCharArray(), dir)
        keyStoreEncryption("PHOENIX_KEY_NO_AUTH", byteArrayOf(0))
        try {
            val account = KeyPair()
            val ownerLower = account.pubKey.toHexKey().lowercase()
            val ownerUpper = ownerLower.uppercase()

            val seedA = PersistentDevice(account, openPersistentDb(dir.resolve("seed-a")))
            val seedB = PersistentDevice(account, openPersistentDb(dir.resolve("seed-b")))
            seedA.engine.ensureRestored()
            seedB.engine.ensureRestored()
            val groupIdLower = linkDevices(seedA, seedB, 1_800_000_000L)
            val groupIdMixed = groupIdLower.mapIndexed { idx, ch ->
                if (idx % 2 == 0) ch.uppercaseChar() else ch.lowercaseChar()
            }.joinToString("")
            val stateRow = assertNotNull(seedA.db.marmotDeviceGroupStateDao().get(ownerLower, groupIdLower))
            seedA.db.close()
            seedB.db.close()

            val legacyDir = dir.resolve("legacy")
            openPersistentDb(legacyDir).let { initDb ->
                initDb.marmotDeviceGroupBlobDao().upsert(MarmotDeviceGroupBlob(ownerLower, "init_seed", ByteArray(1)))
                initDb.marmotDeviceGroupBlobDao().delete(ownerLower, "init_seed")
                initDb.close()
            }
            val dek = assertNotNull(DatabaseSecretKeyStore.loadExisting(legacyDir.absolutePath.toPath())).dek
            val rawCipher = DatabaseSecretCipher(dek)
            val encryptedLegacyState = rawCipher.encryptBytes(
                assertNotNull(stateRow.state),
                "MarmotDeviceGroupState",
                "state",
                "$ownerUpper:$groupIdMixed",
            )
            val legacyStateSlice = sliceForWalScan(encryptedLegacyState)

            openPersistentDb(legacyDir).also { databases += it }.let { legacyDb ->
                legacyDb.rawMarmotDeviceGroupStateDao().upsert(
                    MarmotDeviceGroupState(
                        ownerPublicKey = ownerUpper,
                        nostrGroupId = groupIdMixed,
                        state = encryptedLegacyState,
                        senderRatchet = stateRow.senderRatchet?.let { rawCipher.encryptBytes(it, "MarmotDeviceGroupState", "senderRatchet", "$ownerUpper:$groupIdMixed") },
                        convergenceWindow = stateRow.convergenceWindow?.let { rawCipher.encryptBytes(it, "MarmotDeviceGroupState", "convergenceWindow", "$ownerUpper:$groupIdMixed") },
                    ),
                )
                legacyDb.close()
            }
            assertTrue(dbFilesContainSlice(legacyDir, legacyStateSlice))

            val keyDirPath = legacyDir.absolutePath.toPath()
            val blockedDev = PersistentDevice(account, openPersistentDb(legacyDir), ownerArg = ownerLower)
            blockedDev.db.marmotDeviceGroupStateDao().listGroups(ownerLower)
            val anchorId = assertNotNull(blockedDev.db.secretCipherHolder.currentAnchorIdForTest())
            val epochBefore = blockedDev.db.secretCipherHolder.currentCommittedStateEpoch()

            val crashDir = dir.resolve("crash-canon")
            val reader = openBlockingWalReader(legacyDir)
            try {
                assertFailsWith<DatabaseSecretKeyException> {
                    blockedDev.stores.preflightRecovery()
                }
                val pendingSnapshot = assertNotNull(loadPlatformStateEpoch(anchorId, keyDirPath, KeyStoreNames.KEY_NO_AUTH))
                assertEquals(epochBefore, pendingSnapshot.committedEpoch)
                assertEquals(epochBefore + 1L, pendingSnapshot.pendingEpoch)
                snapshotHardCrashDirectory(legacyDir, crashDir)
                assertTrue(File(crashDir, "aux.db-wal").isFile)
                assertTrue(dbFilesContainSlice(crashDir, legacyStateSlice))
                blockedDev.db.close()
            } finally {
                closeBlockingWalReader(reader)
            }

            // Hard-crash recovery on crashDir recovers [epochBefore, epochBefore + 1], scrubs legacy ciphertext BEFORE close, and restores group.
            val crashKeyDirPath = crashDir.absolutePath.toPath()
            val preOpenCrashSnapshot = assertNotNull(loadPlatformStateEpoch(anchorId, crashKeyDirPath, KeyStoreNames.KEY_NO_AUTH))
            assertEquals(epochBefore, preOpenCrashSnapshot.committedEpoch)
            assertEquals(epochBefore + 1L, preOpenCrashSnapshot.pendingEpoch)
            assertTrue(dbFilesContainSlice(crashDir, legacyStateSlice))

            val reopened = PersistentDevice(account, openPersistentDb(crashDir), ownerArg = ownerLower)
            reopened.stores.preflightRecovery()
            val finalizedSnapshot = assertNotNull(loadPlatformStateEpoch(anchorId, crashKeyDirPath, KeyStoreNames.KEY_NO_AUTH))
            assertEquals(epochBefore + 1L, finalizedSnapshot.committedEpoch)
            assertNull(finalizedSnapshot.pendingEpoch)
            assertFalse(dbFilesContainSlice(crashDir, legacyStateSlice))

            reopened.engine.ensureRestored()
            assertNotNull(reopened.manager.groupManager.getGroup(groupIdLower))
            reopened.db.close()
        } finally {
            closeOpenDatabases()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `transactional current-profile DM creation defers firstCommitDue, welcome flush, and legacy canonicalization until post-tx restore`() = runBlocking {
        val dir = Files.createTempDirectory("giza-dg-tx-restore").toFile()
        JvmKeyStore.unlock("giza-dg-tx-restore".toCharArray(), dir)
        keyStoreEncryption("PHOENIX_KEY_NO_AUTH", byteArrayOf(0))
        try {
            val account = KeyPair()
            val ownerLower = account.pubKey.toHexKey().lowercase()
            val ownerUpper = ownerLower.uppercase()
            val peerKeys = KeyPair()
            val peerHex = peerKeys.pubKey.toHexKey().lowercase()

            val a = PersistentDevice(account, openPersistentDb(dir.resolve("a")))
            val bDir = dir.resolve("b")
            val b = PersistentDevice(account, openPersistentDb(bDir))
            a.engine.ensureRestored()
            b.engine.ensureRestored()

            // Pair and accept Welcome on B WITHOUT sending stageFirstCommit(), leaving B with firstCommitDue = true.
            val now = 1_800_000_000L
            val kp = b.manager.generateKeyPackageEvent(relays = emptyList())
            val kpBytes = Base64.decode(kp.content)
            val kpRef = KeyPackageUtils.decodeKeyPackage(kpBytes).reference().toHexKey()
            val newDevice = NewDevicePairing.start(b.manager.signer.pubKey, kp.id, kpRef, now)
            val existing = ExistingDevicePairing(a.manager.signer.pubKey, a.slot())
            existing.receive(newDevice.requestMessage, now, now)
            val answer = existing.answer(newDevice.sessionId, ExistingDevicePairing.PublishedKeyPackage(kp.id, kpRef), now)
            val reveal = assertIs<NewDevicePairing.Event.Reveal>(newDevice.receive(answer, now)).reveal
            existing.receive(reveal, now, now)
            val (confirmGroupId, signatureKey) = a.groups.confirmTarget()
            newDevice.receive(existing.confirmLink(newDevice.sessionId, confirmGroupId, signatureKey, now), now)
            val linked = assertIs<NewDevicePairing.Confirmation.Linked>(newDevice.confirmMatch(now))
            b.groups.recordLink(linked.link, now)
            assertIs<ExistingDevicePairing.Event.Linked>(existing.receive(linked.confirm, now, now))

            val founding = a.groups.approve(linked.link, kpBytes, b.slot(), "B", now)
            val welcome = assertNotNull(a.groups.applyStaged(founding).welcome)
            assertIs<MarmotIngestResult.JoinedGroup>(b.manager.ingest(welcome.giftWrapEvent))
            assertTrue(b.groups.firstCommitDue())

            val groupIdLower = founding.nostrGroupId.lowercase()
            val groupIdMixed = groupIdLower.mapIndexed { idx, ch ->
                if (idx % 2 == 0) ch.uppercaseChar() else ch.lowercaseChar()
            }.joinToString("")

            // Also queue a PendingLinkWelcome and re-key B's state + legacy retained epoch row with mixed-case legacy AAD.
            b.stores.savePendingLinkWelcome(
                PendingLinkWelcome(
                    eventId = "e".repeat(64),
                    nostrGroupId = groupIdMixed,
                    minEpoch = 0L,
                    relays = listOf("wss://relay.invalid"),
                    expiresAt = 2_000_000_000L,
                    eventJson = """{"id":"${"e".repeat(64)}","pubkey":"$ownerLower","created_at":1,"kind":1059,"tags":[],"content":"","sig":"${"0".repeat(128)}"}""",
                ),
            )
            val plainStateRow = assertNotNull(b.db.marmotDeviceGroupStateDao().get(ownerLower, groupIdLower))
            val dek = assertNotNull(DatabaseSecretKeyStore.loadExisting(bDir.absolutePath.toPath())).dek
            val rawCipher = DatabaseSecretCipher(dek)
            b.db.rawMarmotDeviceGroupStateDao().delete(ownerLower, groupIdLower)
            b.db.rawMarmotDeviceGroupStateDao().upsert(
                MarmotDeviceGroupState(
                    ownerPublicKey = ownerUpper,
                    nostrGroupId = groupIdMixed,
                    state = plainStateRow.state?.let { rawCipher.encryptBytes(it, "MarmotDeviceGroupState", "state", "$ownerUpper:$groupIdMixed") },
                    senderRatchet = plainStateRow.senderRatchet?.let { rawCipher.encryptBytes(it, "MarmotDeviceGroupState", "senderRatchet", "$ownerUpper:$groupIdMixed") },
                    convergenceWindow = plainStateRow.convergenceWindow?.let { rawCipher.encryptBytes(it, "MarmotDeviceGroupState", "convergenceWindow", "$ownerUpper:$groupIdMixed") },
                ),
            )
            val legacyRetained = retainedBytes(0L, seed = 0x21)
            b.db.rawMarmotDeviceGroupRetainedEpochDao().upsert(
                MarmotDeviceGroupRetainedEpoch(
                    ownerPublicKey = ownerUpper,
                    nostrGroupId = groupIdMixed,
                    epoch = 0L,
                    record = rawCipher.encryptBytes(legacyRetained, "MarmotDeviceGroupRetainedEpoch", "record", "$ownerUpper:$groupIdMixed:0"),
                ),
            )
            b.db.close()
            a.db.close()

            // Cold-reopen B with its production database.marmotEngine wired to a recording publisher,
            // BEFORE calling ensureRestored(). Then invoke persistCreatedMlsDirectMessageChatRoom directly (@Transaction).
            val publishedKinds = mutableListOf<Int>()
            val dbB = openPersistentDb(bDir).also { databases += it }
            lateinit var managerOnDb: MarmotManager
            var storesOnDb: DeviceGroupStores? = null
            dbB.prepareMarmotEngineForIdentity(
                deviceGroupOwner = ownerLower,
                identityToken = account,
                factory = { database ->
                    val s = DeviceGroupStores(database, ownerLower).also { storesOnDb = it }
                    MarmotEngine(
                        database = database,
                        deviceStores = s,
                        managerFactory = { store, obligations ->
                            MarmotManager(
                                signer = NostrSignerInternal(account),
                                store = store,
                                messageStore = null,
                                keyPackageStore = s.keyPackageRotation,
                                publisher = MarmotPublisher { event, _ ->
                                    publishedKinds += event.kind
                                    true
                                },
                                publishObligationStore = obligations,
                                deviceGroupConfig = s.config(listOf("wss://relay.invalid")),
                            ).also { managerOnDb = it }
                        },
                    )
                },
            )

            // Seed Profile + NostrEvent + peer KeyPackage needed by persistCreatedMlsDirectMessageChatRoom.
            listOf(ownerLower, peerHex).forEach { pk ->
                val eid = pk.take(32).padEnd(64, 'e')
                dbB.nostrEventDao().upsert(NostrEvent(id = eid, pubKey = pk, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)))
                dbB.profileDao().upsert(Profile(publicKey = pk, userName = pk.take(6), nostrEventId = eid))
            }
            val peerKpId = peerHex.take(60) + "0001"
            val peerBundle = CurrentProfileGroupFactory.createKeyPackage(NostrSignerInternal(peerKeys))
            val peerKp = MarmotKeyPackage(
                id = peerKpId,
                publicKey = peerHex,
                tlsEncodedMarmotKeyPackage = peerBundle.keyPackage.toTlsBytes(),
                profile = MarmotProfile.CURRENT.wireName,
            )
            dbB.marmotKeyPackageDao().upsert(peerKp)

            val dmRelays = Relays.DefaultDMRelayList.map { it.url }
            val dmRoomId = "1".repeat(64)
            val createdDm = MarmotGroupFactory.create(
                creator = account,
                roomId = dmRoomId,
                name = "DM",
                description = null,
                adminPublicKeys = listOf(ownerLower),
                relays = dmRelays,
                profile = MarmotProfile.CURRENT,
            )

            // Must NOT throw inside @Transaction, and must NOT publish hidden firstCommitDue or remove pending welcome in tx.
            val persistedId = dbB.marmotOutboundDao().persistCreatedMlsDirectMessageChatRoom(
                nostrGroupId = dmRoomId,
                userPublicKey = ownerLower,
                created = createdDm,
                name = "DM",
                description = null,
                peerPublicKey = peerHex,
                peerKeyPackage = peerKp,
                relays = dmRelays,
            )
            assertEquals(dmRoomId, persistedId)
            assertNotNull(dbB.chatRoomDao().findChatRoomById(dmRoomId))
            assertTrue(445 !in publishedKinds, "Hidden device-group commit must not publish inside enclosing @Transaction")
            assertTrue(managerOnDb.deviceGroups!!.firstCommitDue())
            assertTrue(dbB.flushPendingStateEpochCommit())

            val activeStores = assertNotNull(storesOnDb)
            assertEquals(1, activeStores.loadPendingLinkWelcomes().size)
            assertNotNull(dbB.rawMarmotDeviceGroupStateDao().get(ownerUpper, groupIdMixed))

            // Top-level ensureRestored() outside any transaction completes canonicalization, pending welcomes, and firstCommitDue.
            dbB.marmotEngine.ensureRestored()
            assertFalse(managerOnDb.deviceGroups!!.firstCommitDue())
            assertTrue(445 in publishedKinds)
            assertTrue(1059 in publishedKinds)
            assertNull(dbB.rawMarmotDeviceGroupStateDao().get(ownerUpper, groupIdMixed))
            assertNotNull(dbB.rawMarmotDeviceGroupStateDao().get(ownerLower, groupIdLower))
            assertTrue(activeStores.loadPendingLinkWelcomes().isEmpty())

            // createMlsDirectMessageChatRoom also runs top-level ensureRestored before @Transaction cleanly.
            val dmRoomId2 = dbB.marmotOutboundDao().createMlsDirectMessageChatRoom(
                name = "DM2",
                creator = account,
                peerPublicKey = peerHex,
                peerKeyPackage = peerKp,
                relays = dmRelays,
                profile = MarmotProfile.CURRENT,
            )
            assertNotNull(dbB.chatRoomDao().findChatRoomById(dmRoomId2))
            dbB.close()
        } finally {
            closeOpenDatabases()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `encrypted DeviceGroupWorkStore persists v2 deferred work across restart and fails preflight on tamper`() = runBlocking {
        val dir = Files.createTempDirectory("giza-dg-work-store").toFile()
        JvmKeyStore.unlock("giza-dg-work-store".toCharArray(), dir)
        keyStoreEncryption("PHOENIX_KEY_NO_AUTH", byteArrayOf(0))
        try {
            val account = KeyPair()
            val owner = account.pubKey.toHexKey().lowercase()
            val device = PersistentDevice(account, openPersistentDb(dir))
            device.engine.ensureRestored()

            val pendingKp = DeviceGroupWork.PendingKeyPackageRequest(
                senderSlot = "11".repeat(32),
                requestEventId = "22".repeat(32),
                want = 3,
                ciphersuite = 0x0001,
                requestedAt = 1_800_000_000L,
            )
            val work = DeviceGroupWork(
                owed = emptyList(),
                kept = emptyList(),
                edits = emptyList(),
                attachmentKeys = emptyList(),
                pendingKeyPackageRequests = listOf(pendingKp),
                rewindBroadcastPending = true,
                broadcastRequestPending = false,
            )
            device.stores.work.save(work)

            val rawBlob = assertNotNull(device.db.rawMarmotDeviceGroupBlobDao().get(owner, "work"))
            assertTrue(DatabaseSecretCipher.isEncryptedBytes(rawBlob.bytes))
            device.engine.awaitDrained()
            assertFailsWith<IllegalStateException> {
                device.stores.work.save(work)
            }
            device.db.close()

            // Reopen and verify v2 work survives intact in the encrypted store before startup reconciliation.
            val reopenedDb = openPersistentDb(dir).also { databases += it }
            val loaded = assertNotNull(DeviceGroupStores(reopenedDb, owner).work.load())
            assertEquals(listOf(pendingKp), loaded.pendingKeyPackageRequests)
            assertTrue(loaded.rewindBroadcastPending)
            assertFalse(loaded.broadcastRequestPending)
            reopenedDb.close()

            // Tamper with work blob and confirm preflightRecovery fails closed.
            val tamperedDb = openPersistentDb(dir).also { databases += it }
            val tamperedBytes = rawBlob.bytes.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0x01).toByte() }
            tamperedDb.rawMarmotDeviceGroupBlobDao().upsert(rawBlob.copy(bytes = tamperedBytes))
            assertFailsWith<DatabaseSecretDecryptionException> {
                DeviceGroupStores(tamperedDb, owner).preflightRecovery()
            }
            tamperedDb.close()
        } finally {
            closeOpenDatabases()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `expireM9PendingSiblingAdd defers epoch finalization under busy reader and scrubs rejectedObligationBytes after flush`() = runBlocking {
        val dir = Files.createTempDirectory("giza-dg-expire-m9-scrub").toFile()
        JvmKeyStore.unlock("giza-dg-expire-m9-scrub".toCharArray(), dir)
        keyStoreEncryption("PHOENIX_KEY_NO_AUTH", byteArrayOf(0))
        try {
            val account = KeyPair()
            val owner = account.pubKey.toHexKey().lowercase()
            val devDir = dir.resolve("a")
            val dev = PersistentDevice(account, openPersistentDb(devDir))
            dev.engine.ensureRestored()

            val now = 1_800_000_000L
            val obligationId = "11".repeat(32)
            val carrierId = "22".repeat(32)
            val routingId = "33".repeat(32)
            val slot = "44".repeat(32)
            val kpRef = "55".repeat(32)
            val rejectedBytes = ByteArray(96) { idx -> (idx * 7 + 13).toByte() }
            val commitRow = MarmotCommitResult(
                id = carrierId,
                userPublicKey = owner,
                peerKeyPackageEventId = kpRef,
                chatRoomId = routingId,
                isOneMemberInitialGroupCreation = false,
                commitBytes = byteArrayOf(1, 2, 3),
                welcomeBytes = null,
                groupInfoBytes = null,
                obligationId = obligationId,
                rejectedObligationBytes = rejectedBytes,
                confirmedAt = null,
                createdAt = Instant.fromEpochSeconds(now),
                updatedAt = Instant.fromEpochSeconds(now),
                savedAt = Instant.fromEpochSeconds(now),
                deletedAt = null,
            )

            dev.stores.privateKeyPackages.save(
                PrivateKeyPackages(
                    held = listOf(
                        PrivateKeyPackages.Held(
                            fromSlot = slot,
                            ref = kpRef,
                            notBefore = now - 60L,
                            notAfter = now + 3_600L,
                            keyPackage = byteArrayOf(9, 8, 7),
                        ),
                    ),
                ),
            )
            dev.db.withMonotonicStateAdvance {
                dev.db.marmotCommitResultDao().upsert(commitRow)
                dev.stores.reserveKeyPackageAndSavePendingSiblingAddInTx(
                    entry = PendingSiblingAdd(
                        obligationId = obligationId,
                        carrierId = carrierId,
                        routingId = routingId,
                        mlsGroupIdHex = routingId,
                        slot = slot,
                        keyPackageRef = kpRef,
                        keyPackageNotAfter = now + 3_600L,
                        welcomeBytes = byteArrayOf(4, 5, 6),
                        relayUrls = listOf("wss://relay.invalid"),
                        createdAt = now,
                    ),
                    now = now,
                )
            }

            val rawRow = assertNotNull(dev.db.rawMarmotCommitResultDao().getMarmotCommitRequestById(carrierId))
            val slice = sliceForWalScan(assertNotNull(rawRow.rejectedObligationBytes))
            val anchorId = assertNotNull(dev.db.secretCipherHolder.currentAnchorIdForTest())
            val keyDirPath = devDir.absolutePath.toPath()
            assertTrue(dbFilesContainSlice(devDir, slice))

            val epochBefore = dev.db.secretCipherHolder.currentCommittedStateEpoch()
            val reader = openBlockingWalReader(devDir)
            try {
                assertFailsWith<DatabaseSecretKeyException> {
                    dev.stores.expireM9PendingSiblingAdd(
                        obligationId = obligationId,
                        carrierId = carrierId,
                        expiredAt = Instant.fromEpochSeconds(now + 100L),
                    )
                }
                val pendingSnapshot = assertNotNull(loadPlatformStateEpoch(anchorId, keyDirPath, KeyStoreNames.KEY_NO_AUTH))
                assertEquals(epochBefore, pendingSnapshot.committedEpoch)
                assertEquals(epochBefore + 1L, pendingSnapshot.pendingEpoch)
            } finally {
                closeBlockingWalReader(reader)
            }

            assertTrue(dev.db.flushPendingStateEpochCommit())
            val finalizedSnapshot = assertNotNull(loadPlatformStateEpoch(anchorId, keyDirPath, KeyStoreNames.KEY_NO_AUTH))
            assertEquals(epochBefore + 1L, finalizedSnapshot.committedEpoch)
            assertNull(finalizedSnapshot.pendingEpoch)
            assertFalse(dbFilesContainSlice(devDir, slice))

            val expiredRow = assertNotNull(dev.db.marmotCommitResultDao().getMarmotCommitRequestById(carrierId))
            assertNull(expiredRow.rejectedObligationBytes)
            assertNotNull(expiredRow.deletedAt)
            assertTrue(dev.stores.loadPendingSiblingAdds().isEmpty())
            dev.db.close()
        } finally {
            closeOpenDatabases()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `confirmed no-op expireM9PendingSiblingAdd under busy reader does not run scrub or latch pendingFlushFailure`() = runBlocking {
        val dir = Files.createTempDirectory("giza-dg-expire-noop-scrub").toFile()
        JvmKeyStore.unlock("giza-dg-expire-noop-scrub".toCharArray(), dir)
        keyStoreEncryption("PHOENIX_KEY_NO_AUTH", byteArrayOf(0))
        try {
            val account = KeyPair()
            val owner = account.pubKey.toHexKey().lowercase()
            val devDir = dir.resolve("a")
            val dev = PersistentDevice(account, openPersistentDb(devDir))
            dev.engine.ensureRestored()

            val now = 1_800_000_000L
            val confirmedAt = Instant.fromEpochSeconds(now)
            val obligationId = "aa".repeat(32)
            val carrierId = "bb".repeat(32)
            val routingId = "cc".repeat(32)
            val slot = "dd".repeat(32)
            val kpRef = "ee".repeat(32)
            val rejectedBytes = ByteArray(96) { idx -> (idx * 5 + 3).toByte() }
            val commitRow = MarmotCommitResult(
                id = carrierId,
                userPublicKey = owner,
                peerKeyPackageEventId = kpRef,
                chatRoomId = routingId,
                isOneMemberInitialGroupCreation = false,
                commitBytes = byteArrayOf(1, 2, 3),
                welcomeBytes = null,
                groupInfoBytes = null,
                obligationId = obligationId,
                rejectedObligationBytes = rejectedBytes,
                confirmedAt = confirmedAt,
                createdAt = confirmedAt,
                updatedAt = confirmedAt,
                savedAt = confirmedAt,
                deletedAt = null,
            )

            dev.stores.privateKeyPackages.save(
                PrivateKeyPackages(
                    held = listOf(
                        PrivateKeyPackages.Held(
                            fromSlot = slot,
                            ref = kpRef,
                            notBefore = now - 60L,
                            notAfter = now + 3_600L,
                            keyPackage = byteArrayOf(9, 8, 7),
                        ),
                    ),
                ),
            )
            dev.db.withMonotonicStateAdvance {
                dev.db.marmotCommitResultDao().upsert(commitRow)
                dev.stores.reserveKeyPackageAndSavePendingSiblingAddInTx(
                    entry = PendingSiblingAdd(
                        obligationId = obligationId,
                        carrierId = carrierId,
                        routingId = routingId,
                        mlsGroupIdHex = routingId,
                        slot = slot,
                        keyPackageRef = kpRef,
                        keyPackageNotAfter = now + 3_600L,
                        welcomeBytes = byteArrayOf(4, 5, 6),
                        relayUrls = listOf("wss://relay.invalid"),
                        createdAt = now,
                    ),
                    now = now,
                )
            }
            val pendingBefore = dev.stores.loadPendingSiblingAdds()
            assertEquals(1, pendingBefore.size)

            val anchorId = assertNotNull(dev.db.secretCipherHolder.currentAnchorIdForTest())
            val keyDirPath = devDir.absolutePath.toPath()
            val epochBefore = dev.db.secretCipherHolder.currentCommittedStateEpoch()

            // A confirmed no-op expiry under a busy reader must not run verified scrub or latch pendingFlushFailure.
            val reader = openBlockingWalReader(devDir)
            try {
                val expired = dev.stores.expireM9PendingSiblingAdd(
                    obligationId = obligationId,
                    carrierId = carrierId,
                    expiredAt = Instant.fromEpochSeconds(now + 100L),
                )
                assertFalse(expired)
                val snapshot = assertNotNull(loadPlatformStateEpoch(anchorId, keyDirPath, KeyStoreNames.KEY_NO_AUTH))
                assertEquals(epochBefore, snapshot.committedEpoch)
                assertNull(snapshot.pendingEpoch)
            } finally {
                closeBlockingWalReader(reader)
            }

            // Outer-tx monotonic write must succeed without DatabaseStateRollbackException from a latched pendingFlushFailure.
            val outerWriteOk = dev.db.useWriterConnection { transactor ->
                transactor.immediateTransaction {
                    dev.db.withMonotonicStateAdvance { true }
                }
            }
            assertTrue(outerWriteOk)
            assertTrue(dev.db.flushPendingStateEpochCommit())
            val afterSnapshot = assertNotNull(loadPlatformStateEpoch(anchorId, keyDirPath, KeyStoreNames.KEY_NO_AUTH))
            assertEquals(epochBefore + 1L, afterSnapshot.committedEpoch)
            assertNull(afterSnapshot.pendingEpoch)

            val rowAfter = assertNotNull(dev.db.marmotCommitResultDao().getMarmotCommitRequestById(carrierId))
            assertEquals(confirmedAt, rowAfter.confirmedAt)
            assertNull(rowAfter.deletedAt)
            assertContentEquals(rejectedBytes, rowAfter.rejectedObligationBytes)
            assertEquals(pendingBefore, dev.stores.loadPendingSiblingAdds())
            dev.db.close()
        } finally {
            closeOpenDatabases()
            dir.deleteRecursively()
        }
    }
}
