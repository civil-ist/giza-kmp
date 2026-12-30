package mobi.giza.compose.database.crypto

import kotlinx.coroutines.CancellationException
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.dao.MarmotDeviceGroupBlobDao
import mobi.giza.compose.database.dao.MarmotDeviceGroupRetainedEpochDao
import mobi.giza.compose.database.dao.MarmotDeviceGroupStateDao
import mobi.giza.compose.database.model.MarmotDeviceGroupBlob
import mobi.giza.compose.database.model.MarmotDeviceGroupRetainedEpoch
import mobi.giza.compose.database.model.MarmotDeviceGroupState
import mobi.giza.compose.security.DatabaseSecretCipher

private object DeviceGroupSecretCodec {
    fun encryptBlob(cipher: DatabaseSecretCipher, row: MarmotDeviceGroupBlob): MarmotDeviceGroupBlob {
        val owner = row.ownerPublicKey.lowercase()
        return row.copy(
            ownerPublicKey = owner,
            bytes = cipher.encryptBytes(row.bytes, "MarmotDeviceGroupBlob", "bytes", "$owner:${row.name}"),
        )
    }

    fun decryptBlob(cipher: DatabaseSecretCipher, row: MarmotDeviceGroupBlob) = row.copy(
        bytes = cipher.decryptBytes(row.bytes, "MarmotDeviceGroupBlob", "bytes", "${row.ownerPublicKey}:${row.name}"),
    )

    fun encryptState(cipher: DatabaseSecretCipher, row: MarmotDeviceGroupState): MarmotDeviceGroupState {
        val owner = row.ownerPublicKey.lowercase()
        val groupId = row.nostrGroupId.lowercase()
        val key = "$owner:$groupId"
        return row.copy(
            ownerPublicKey = owner,
            nostrGroupId = groupId,
            state = row.state?.let { cipher.encryptBytes(it, "MarmotDeviceGroupState", "state", key) },
            senderRatchet = row.senderRatchet?.let { cipher.encryptBytes(it, "MarmotDeviceGroupState", "senderRatchet", key) },
            convergenceWindow = row.convergenceWindow?.let { cipher.encryptBytes(it, "MarmotDeviceGroupState", "convergenceWindow", key) },
        )
    }

    fun decryptState(cipher: DatabaseSecretCipher, row: MarmotDeviceGroupState): MarmotDeviceGroupState {
        val key = "${row.ownerPublicKey}:${row.nostrGroupId}"
        return row.copy(
            state = row.state?.let { cipher.decryptBytes(it, "MarmotDeviceGroupState", "state", key) },
            senderRatchet = row.senderRatchet?.let { cipher.decryptBytes(it, "MarmotDeviceGroupState", "senderRatchet", key) },
            convergenceWindow = row.convergenceWindow?.let { cipher.decryptBytes(it, "MarmotDeviceGroupState", "convergenceWindow", key) },
        )
    }

    fun encryptRetained(cipher: DatabaseSecretCipher, row: MarmotDeviceGroupRetainedEpoch): MarmotDeviceGroupRetainedEpoch {
        val owner = row.ownerPublicKey.lowercase()
        val groupId = row.nostrGroupId.lowercase()
        return row.copy(
            ownerPublicKey = owner,
            nostrGroupId = groupId,
            record = cipher.encryptBytes(
                row.record,
                "MarmotDeviceGroupRetainedEpoch",
                "record",
                "$owner:$groupId:${row.epoch}",
            ),
        )
    }

    fun decryptRetained(cipher: DatabaseSecretCipher, row: MarmotDeviceGroupRetainedEpoch) = row.copy(
        record = cipher.decryptBytes(
            row.record,
            "MarmotDeviceGroupRetainedEpoch",
            "record",
            "${row.ownerPublicKey}:${row.nostrGroupId}:${row.epoch}",
        ),
    )
}

internal class EncryptedMarmotDeviceGroupBlobDao(
    private val database: GizaDatabase,
    private val delegate: MarmotDeviceGroupBlobDao,
    private val holder: DatabaseSecretCipherHolder,
) : MarmotDeviceGroupBlobDao by delegate {
    override suspend fun get(ownerPublicKey: String, name: String): MarmotDeviceGroupBlob? {
        val rows = delegate.getIgnoringOwnerCase(ownerPublicKey.lowercase(), name)
        if (rows.isEmpty()) return null
        check(rows.size == 1) { "Duplicate case-variant device-group blob rows for $name" }
        return DeviceGroupSecretCodec.decryptBlob(holder.requireCipher(), rows.single())
    }

    override suspend fun getIgnoringOwnerCase(ownerLower: String, name: String): List<MarmotDeviceGroupBlob> =
        delegate.getIgnoringOwnerCase(ownerLower.lowercase(), name)
            .map { DeviceGroupSecretCodec.decryptBlob(holder.requireCipher(), it) }

    override suspend fun getByNameRange(ownerLower: String, prefix: String, prefixEnd: String): List<MarmotDeviceGroupBlob> =
        delegate.getByNameRange(ownerLower.lowercase(), prefix, prefixEnd)
            .map { DeviceGroupSecretCodec.decryptBlob(holder.requireCipher(), it) }

    internal suspend fun getByNameRangeIndividually(
        ownerLower: String,
        prefix: String,
        prefixEnd: String,
    ): List<Pair<MarmotDeviceGroupBlob, Result<MarmotDeviceGroupBlob>>> {
        val rawRows = delegate.getByNameRange(ownerLower.lowercase(), prefix, prefixEnd)
        if (rawRows.isEmpty()) return emptyList()
        val cipher = holder.requireCipher()
        return rawRows.map { raw ->
            raw to try {
                Result.success(DeviceGroupSecretCodec.decryptBlob(cipher, raw))
            } catch (e: CancellationException) {
                throw e
            } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                throw e
            } catch (t: Throwable) {
                Result.failure(t)
            }
        }
    }

    override suspend fun upsert(row: MarmotDeviceGroupBlob) {
        val owner = row.ownerPublicKey.lowercase()
        val cipher = holder.ensureReady(database)
        val existing = delegate.getIgnoringOwnerCase(owner, row.name)
        check(existing.size <= 1) { "Duplicate case-variant device-group blob rows for ${row.name}" }
        val encrypted = DeviceGroupSecretCodec.encryptBlob(cipher, row)
        existing.singleOrNull()?.takeIf { it.ownerPublicKey != owner }?.let { legacy ->
            delegate.delete(legacy.ownerPublicKey, row.name)
        }
        delegate.upsert(encrypted)
    }

    override suspend fun delete(ownerPublicKey: String, name: String) {
        delegate.deleteIgnoringOwnerCase(ownerPublicKey.lowercase(), name)
        database.scrubFreedPages()
    }

    override suspend fun deleteIgnoringOwnerCase(ownerLower: String, name: String) =
        delegate.deleteIgnoringOwnerCase(ownerLower.lowercase(), name)
}

internal class EncryptedMarmotDeviceGroupStateDao(
    private val database: GizaDatabase,
    private val delegate: MarmotDeviceGroupStateDao,
    private val holder: DatabaseSecretCipherHolder,
) : MarmotDeviceGroupStateDao by delegate {
    private suspend fun canonicalizeLegacyRowIfNeeded(ownerLower: String, groupIdLower: String) {
        val rows = delegate.getIgnoringCase(ownerLower, groupIdLower)
        if (rows.isEmpty()) return
        check(rows.size == 1) { "Duplicate case-variant device-group state rows for $groupIdLower" }
        val existing = rows.single()
        if (existing.ownerPublicKey == ownerLower && existing.nostrGroupId == groupIdLower) return
        val cipher = holder.ensureReady(database)
        val decrypted = DeviceGroupSecretCodec.decryptState(cipher, existing)
        val canonical = DeviceGroupSecretCodec.encryptState(
            cipher,
            decrypted.copy(ownerPublicKey = ownerLower, nostrGroupId = groupIdLower),
        )
        delegate.delete(existing.ownerPublicKey, existing.nostrGroupId)
        delegate.upsert(canonical)
    }

    override suspend fun insertIfAbsent(row: MarmotDeviceGroupState) {
        val owner = row.ownerPublicKey.lowercase()
        val groupId = row.nostrGroupId.lowercase()
        canonicalizeLegacyRowIfNeeded(owner, groupId)
        delegate.insertIfAbsent(DeviceGroupSecretCodec.encryptState(holder.ensureReady(database), row))
    }

    override suspend fun upsert(row: MarmotDeviceGroupState) {
        val owner = row.ownerPublicKey.lowercase()
        val groupId = row.nostrGroupId.lowercase()
        val cipher = holder.ensureReady(database)
        val existing = delegate.getIgnoringCase(owner, groupId)
        check(existing.size <= 1) { "Duplicate case-variant device-group state rows for $groupId" }
        val encrypted = DeviceGroupSecretCodec.encryptState(cipher, row)
        existing.singleOrNull()?.takeIf {
            it.ownerPublicKey != owner || it.nostrGroupId != groupId
        }?.let { legacy ->
            delegate.delete(legacy.ownerPublicKey, legacy.nostrGroupId)
        }
        delegate.upsert(encrypted)
    }

    override suspend fun updateState(ownerPublicKey: String, nostrGroupId: String, state: ByteArray) {
        val owner = ownerPublicKey.lowercase()
        val groupId = nostrGroupId.lowercase()
        canonicalizeLegacyRowIfNeeded(owner, groupId)
        val row = DeviceGroupSecretCodec.encryptState(
            holder.ensureReady(database),
            MarmotDeviceGroupState(owner, groupId, state = state),
        )
        delegate.updateState(row.ownerPublicKey, row.nostrGroupId, requireNotNull(row.state))
    }

    override suspend fun updateSenderRatchet(ownerPublicKey: String, nostrGroupId: String, record: ByteArray) {
        val owner = ownerPublicKey.lowercase()
        val groupId = nostrGroupId.lowercase()
        canonicalizeLegacyRowIfNeeded(owner, groupId)
        val row = DeviceGroupSecretCodec.encryptState(
            holder.ensureReady(database),
            MarmotDeviceGroupState(owner, groupId, senderRatchet = record),
        )
        delegate.updateSenderRatchet(row.ownerPublicKey, row.nostrGroupId, requireNotNull(row.senderRatchet))
    }

    override suspend fun updateConvergenceWindow(ownerPublicKey: String, nostrGroupId: String, window: ByteArray) {
        val owner = ownerPublicKey.lowercase()
        val groupId = nostrGroupId.lowercase()
        canonicalizeLegacyRowIfNeeded(owner, groupId)
        val row = DeviceGroupSecretCodec.encryptState(
            holder.ensureReady(database),
            MarmotDeviceGroupState(owner, groupId, convergenceWindow = window),
        )
        delegate.updateConvergenceWindow(row.ownerPublicKey, row.nostrGroupId, requireNotNull(row.convergenceWindow))
    }

    override suspend fun get(ownerPublicKey: String, nostrGroupId: String): MarmotDeviceGroupState? {
        val groupId = nostrGroupId.lowercase()
        val rows = delegate.getIgnoringCase(ownerPublicKey.lowercase(), groupId)
        if (rows.isEmpty()) return null
        check(rows.size == 1) { "Duplicate case-variant device-group state rows for $groupId" }
        return DeviceGroupSecretCodec.decryptState(holder.requireCipher(), rows.single())
    }

    override suspend fun getIgnoringCase(ownerLower: String, groupIdLower: String): List<MarmotDeviceGroupState> =
        delegate.getIgnoringCase(ownerLower.lowercase(), groupIdLower.lowercase())
            .map { DeviceGroupSecretCodec.decryptState(holder.requireCipher(), it) }

    override suspend fun getByOwner(ownerLower: String): List<MarmotDeviceGroupState> =
        delegate.getByOwner(ownerLower.lowercase())
            .map { DeviceGroupSecretCodec.decryptState(holder.requireCipher(), it) }

    override suspend fun listGroups(ownerPublicKey: String): List<String> =
        delegate.listGroupsNormalized(ownerPublicKey.lowercase())

    override suspend fun listGroupsNormalized(ownerLower: String): List<String> =
        delegate.listGroupsNormalized(ownerLower.lowercase())

    override fun observeGroups(ownerPublicKey: String) =
        delegate.observeGroupsNormalized(ownerPublicKey.lowercase())

    override fun observeGroupsNormalized(ownerLower: String) =
        delegate.observeGroupsNormalized(ownerLower.lowercase())

    override suspend fun delete(ownerPublicKey: String, nostrGroupId: String) {
        delegate.deleteIgnoringCase(ownerPublicKey.lowercase(), nostrGroupId.lowercase())
        database.scrubFreedPages()
    }

    override suspend fun deleteIgnoringCase(ownerLower: String, groupIdLower: String) =
        delegate.deleteIgnoringCase(ownerLower.lowercase(), groupIdLower.lowercase())
}

internal class EncryptedMarmotDeviceGroupRetainedEpochDao(
    private val database: GizaDatabase,
    private val delegate: MarmotDeviceGroupRetainedEpochDao,
    private val holder: DatabaseSecretCipherHolder,
) : MarmotDeviceGroupRetainedEpochDao by delegate {
    override suspend fun upsert(row: MarmotDeviceGroupRetainedEpoch) =
        delegate.upsert(DeviceGroupSecretCodec.encryptRetained(holder.ensureReady(database), row))

    override suspend fun get(ownerPublicKey: String, nostrGroupId: String): List<MarmotDeviceGroupRetainedEpoch> {
        val groupId = nostrGroupId.lowercase()
        val rows = delegate.getIgnoringCase(ownerPublicKey.lowercase(), groupId)
        check(rows.groupBy { it.epoch }.values.none { it.size > 1 }) {
            "Duplicate case-variant device-group retained epoch rows for $groupId"
        }
        return rows.map { DeviceGroupSecretCodec.decryptRetained(holder.requireCipher(), it) }
    }

    override suspend fun getIgnoringCase(ownerLower: String, groupIdLower: String): List<MarmotDeviceGroupRetainedEpoch> =
        delegate.getIgnoringCase(ownerLower.lowercase(), groupIdLower.lowercase())
            .map { DeviceGroupSecretCodec.decryptRetained(holder.requireCipher(), it) }

    override suspend fun getByOwner(ownerPublicKey: String): List<MarmotDeviceGroupRetainedEpoch> =
        delegate.getByOwnerIgnoringCase(ownerPublicKey.lowercase())
            .map { DeviceGroupSecretCodec.decryptRetained(holder.requireCipher(), it) }

    override suspend fun getByOwnerIgnoringCase(ownerLower: String): List<MarmotDeviceGroupRetainedEpoch> =
        delegate.getByOwnerIgnoringCase(ownerLower.lowercase())
            .map { DeviceGroupSecretCodec.decryptRetained(holder.requireCipher(), it) }

    override suspend fun delete(ownerPublicKey: String, nostrGroupId: String) {
        delegate.deleteIgnoringCase(ownerPublicKey.lowercase(), nostrGroupId.lowercase())
        database.scrubFreedPages()
    }

    override suspend fun deleteIgnoringCase(ownerLower: String, groupIdLower: String) =
        delegate.deleteIgnoringCase(ownerLower.lowercase(), groupIdLower.lowercase())
}
