package mobi.giza.compose.security

import okio.Path

private const val IOS_STATE_EPOCH_ACCOUNT_PREFIX = "giza_db_state_epoch_"
private const val IOS_STATE_EPOCH_FORMAT_PREFIX = "v1:"
private val IOS_ANCHOR_ID_REGEX = Regex("^[0-9a-f]{32}$")

internal fun iosEpochAccountFor(anchorId: String): String {
    require(IOS_ANCHOR_ID_REGEX.matches(anchorId)) { "Invalid state epoch anchor id format" }
    return IOS_STATE_EPOCH_ACCOUNT_PREFIX + anchorId
}

internal fun encodeIosStateEpoch(snapshot: PlatformStateEpochSnapshot): String =
    "${IOS_STATE_EPOCH_FORMAT_PREFIX}${snapshot.committedEpoch}:${snapshot.pendingEpoch ?: ""}"

internal fun decodeIosStateEpoch(raw: String): PlatformStateEpochSnapshot {
    if (!raw.startsWith(IOS_STATE_EPOCH_FORMAT_PREFIX)) {
        throw DatabaseStateRollbackException("Unsupported iOS Keychain monotonic state epoch format")
    }
    val parts = raw.removePrefix(IOS_STATE_EPOCH_FORMAT_PREFIX).split(':')
    if (parts.size != 2) {
        throw DatabaseStateRollbackException("Corrupt iOS Keychain monotonic state epoch payload")
    }
    val committed = parts[0].toLongOrNull()
        ?: throw DatabaseStateRollbackException("Corrupt iOS Keychain committed state epoch")
    val pending = if (parts[1].isEmpty()) {
        null
    } else {
        parts[1].toLongOrNull()
            ?: throw DatabaseStateRollbackException("Corrupt iOS Keychain pending state epoch")
    }
    return try {
        PlatformStateEpochSnapshot(committedEpoch = committed, pendingEpoch = pending)
    } catch (err: IllegalArgumentException) {
        throw DatabaseStateRollbackException("Invalid iOS Keychain monotonic state epoch range", err)
    }
}

internal actual fun loadPlatformStateEpoch(
    anchorId: String,
    dir: Path,
    keyName: String,
): PlatformStateEpochSnapshot? {
    val raw = IosStorageHardening.readDeviceOnlyStateEpoch(iosEpochAccountFor(anchorId)) ?: return null
    return decodeIosStateEpoch(raw)
}

internal actual fun initPlatformStateEpoch(
    anchorId: String,
    initialEpoch: Long,
    dir: Path,
    keyName: String,
) {
    val account = iosEpochAccountFor(anchorId)
    val existing = IosStorageHardening.readDeviceOnlyStateEpoch(account)?.let(::decodeIosStateEpoch)
    if (existing != null) {
        val highest = existing.pendingEpoch ?: existing.committedEpoch
        if (highest > initialEpoch) {
            throw DatabaseStateRollbackException(
                "Refusing to initialize iOS Keychain state epoch $initialEpoch below existing $highest",
            )
        }
        return
    }
    IosStorageHardening.writeDeviceOnlyStateEpoch(
        account = account,
        payload = encodeIosStateEpoch(PlatformStateEpochSnapshot(committedEpoch = initialEpoch, pendingEpoch = null)),
    )
}

internal actual fun beginPlatformStateEpochAdvance(
    anchorId: String,
    committedEpoch: Long,
    nextEpoch: Long,
    dir: Path,
    keyName: String,
) {
    require(nextEpoch == committedEpoch + 1L) {
        "Non-monotonic state epoch advance: committed=$committedEpoch, next=$nextEpoch"
    }
    val account = iosEpochAccountFor(anchorId)
    val existing = IosStorageHardening.readDeviceOnlyStateEpoch(account)?.let(::decodeIosStateEpoch)
    if (existing != null) {
        if (existing.committedEpoch == committedEpoch && existing.pendingEpoch == nextEpoch) {
            return
        }
        if (existing.committedEpoch != committedEpoch || existing.pendingEpoch != null) {
            throw DatabaseStateRollbackException(
                "iOS Keychain state epoch (committed=${existing.committedEpoch}, pending=${existing.pendingEpoch}) " +
                    "cannot stage non-contiguous advance [$committedEpoch, $nextEpoch]",
            )
        }
    }
    IosStorageHardening.writeDeviceOnlyStateEpoch(
        account = account,
        payload = encodeIosStateEpoch(PlatformStateEpochSnapshot(committedEpoch = committedEpoch, pendingEpoch = nextEpoch)),
    )
}

internal actual fun commitPlatformStateEpochAdvance(
    anchorId: String,
    committedEpoch: Long,
    dir: Path,
    keyName: String,
) {
    val account = iosEpochAccountFor(anchorId)
    val existing = IosStorageHardening.readDeviceOnlyStateEpoch(account)?.let(::decodeIosStateEpoch)
    if (existing != null) {
        val highest = existing.pendingEpoch ?: existing.committedEpoch
        if (highest > committedEpoch) {
            throw DatabaseStateRollbackException(
                "iOS Keychain state epoch ($highest) is ahead of commit target ($committedEpoch)",
            )
        }
    }
    IosStorageHardening.writeDeviceOnlyStateEpoch(
        account = account,
        payload = encodeIosStateEpoch(PlatformStateEpochSnapshot(committedEpoch = committedEpoch, pendingEpoch = null)),
    )
}
