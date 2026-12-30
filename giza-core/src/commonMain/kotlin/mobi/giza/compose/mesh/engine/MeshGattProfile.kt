package mobi.giza.compose.mesh.engine

/**
 * bitchat's GATT profile, which every radio driver speaks (D2): one service with one characteristic
 * that is written to by a central and notified to it by a peripheral, both carrying whole frames.
 * Every phone is both: it advertises and serves the characteristic, and it scans and dials.
 */
object MeshGattProfile {
    const val SERVICE_UUID: String = "F47B5E2D-4A9E-4C5A-9B3F-8E1D2C3A4B5C"
    const val CHARACTERISTIC_UUID: String = "A1B2C3D4-E5F6-4A5B-8C9D-0E1F2A3B4C5D"

    /** The Client Characteristic Configuration descriptor: its base is `…-8000-…`, not `…-0000-…`. */
    const val CCC_DESCRIPTOR_UUID: String = "00002902-0000-1000-8000-00805f9b34fb"

    /** What a driver asks for; stock iOS settles at 512, and frames stay inside 256 anyway (MeshConfig). */
    const val REQUESTED_MTU: Int = 517

    /** A GATT operation that has not completed by then never will: the queue moves on (Sonar's recovery). */
    const val STUCK_OPERATION_MS: Long = 10_000

    /**
     * Frames one link may hold waiting to be written: about 32 KB of 256-byte frames, a few seconds
     * of a healthy link. Past it the oldest go, since a mesh is lossy anyway and a stuck peer must not
     * grow the heap.
     */
    const val MAX_QUEUED_FRAMES: Int = 128

    /** How long a dial may take from connecting to subscribing before it is closed as failed. */
    const val DIAL_SETUP_MS: Long = 15_000

    /** How long before scanning or advertising is tried again after the platform refused to start it. */
    const val RETRY_START_MS: Long = 30_000
}
