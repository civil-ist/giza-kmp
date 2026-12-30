package mobi.giza.compose.mesh.engine

import kotlinx.coroutines.flow.Flow

/**
 * What a platform radio reports (D9). A driver turns GATT callbacks, in whichever role, into these:
 * a **link** is any connection frames can be written to and read from, named by an opaque handle the
 * driver mints. Never a MAC address: iOS has none to give, and Android's rotate.
 */
sealed interface RadioEvent {
    /** A device advertising the bitchat service was seen. [device] is the driver's handle for dialling it. */
    data class Discovered(val device: String, val rssi: Int) : RadioEvent

    /** A connection is up and can carry frames, in either role. [device] is null for an inbound central. */
    data class LinkUp(val link: String, val device: String?) : RadioEvent

    /** A dial to [device] failed or timed out at the radio. */
    data class DialFailed(val device: String) : RadioEvent

    data class LinkDown(val link: String) : RadioEvent

    class Received(val link: String, bytes: ByteArray) : RadioEvent {
        val bytes: ByteArray = bytes.copyOf()
    }
}

/** What the engine asks the radio to do. The engine keeps no timers: [afterMs] delays are the driver's. */
sealed interface RadioCommand {
    data class Dial(val device: String) : RadioCommand

    data class Disconnect(val link: String) : RadioCommand

    class Write(val link: String, bytes: ByteArray, val afterMs: Long = 0) : RadioCommand {
        val bytes: ByteArray = bytes.copyOf()
    }
}

/**
 * One platform's radio. Only the radio itself lives behind this: scanning, advertising, GATT, the
 * one-operation-at-a-time write queue. Everything else is [MeshEngine], in common code.
 */
interface MeshRadio {
    val events: Flow<RadioEvent>

    fun start()

    fun stop()

    fun execute(command: RadioCommand)
}
