package mobi.giza.compose.calls

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.CallPreferences

/**
 * An identity's call settings: who can call, and which STUN and TURN servers its calls use.
 * docs/p2p-voice-calls.md, D1 and D4.
 */
class CallSettingsStore(private val database: GizaDatabase) {

    fun observe(userPublicKey: HexKey): Flow<CallPreferences> =
        database.callPreferencesDao().observe(userPublicKey).map { it ?: CallPreferences(userPublicKey) }

    suspend fun get(userPublicKey: HexKey): CallPreferences =
        database.callPreferencesDao().get(userPublicKey) ?: CallPreferences(userPublicKey)

    suspend fun setWhoCanCall(userPublicKey: HexKey, who: String) {
        require(who == CallPreferences.WHO_CHATS || who == CallPreferences.WHO_NOBODY) { "not a choice: $who" }
        database.callPreferencesDao().setWhoCanCall(userPublicKey, who)
    }

    /** Whether group calls ring, or are shown quietly (docs/p2p-group-calls.md, G6). */
    suspend fun setRingForGroupCalls(userPublicKey: HexKey, ring: Boolean) {
        database.callPreferencesDao().setRingForGroupCalls(userPublicKey, ring)
    }

    /** Records that the group-call notice was seen (docs/p2p-group-calls.md, G9). */
    suspend fun setGroupNoticeSeen(userPublicKey: HexKey) {
        database.callPreferencesDao().setGroupNoticeSeen(userPublicKey)
    }

    /**
     * Saves the servers, or returns what is wrong with them and saves nothing. Blank fields mean
     * "the default" for STUN and "none" for TURN; a TURN server without a username and password
     * is refused, as WebRTC would refuse it.
     */
    suspend fun setServers(
        userPublicKey: HexKey,
        stunServer: String,
        turnServer: String,
        turnUsername: String,
        turnCredential: String,
    ): CallSettings.Problem? {
        val servers = CallSettings.Servers(
            stun = stunServer.trim().ifEmpty { null },
            turn = turnServer.trim().ifEmpty { null },
            turnUsername = turnUsername.trim().ifEmpty { null },
            turnCredential = turnCredential.ifEmpty { null },
        )
        CallSettings.check(servers)?.let { return it }
        database.callPreferencesDao().setServers(
            userPublicKey,
            stun = servers.stun,
            turn = servers.turn,
            turnUsername = servers.turn?.let { servers.turnUsername },
            turnCredential = servers.turn?.let { servers.turnCredential },
        )
        return null
    }
}

/** The rules call settings keep, without a database. docs/p2p-voice-calls.md, D4. */
object CallSettings {

    data class Servers(val stun: String?, val turn: String?, val turnUsername: String?, val turnCredential: String?)

    enum class Problem { STUN_URL, TURN_URL, TURN_CREDENTIALS }

    /** `scheme:host[:port][?transport=udp|tcp]`, as WebRTC parses an ICE server URL; IPv6 in brackets. */
    private fun isIceUrl(url: String, schemes: Set<String>): Boolean {
        if (url.any { it.isWhitespace() }) return false
        val scheme = url.substringBefore(':', missingDelimiterValue = "")
        if (scheme !in schemes) return false
        val rest = url.substringAfter(':')
        val query = rest.substringAfter('?', missingDelimiterValue = "")
        if (query.isNotEmpty() && query != "transport=udp" && query != "transport=tcp") return false
        val hostPort = rest.substringBefore('?')
        val (host, port) = if (hostPort.startsWith("[")) {
            val close = hostPort.indexOf(']')
            if (close < 2) return false
            val after = hostPort.substring(close + 1)
            if (after.isNotEmpty() && !after.startsWith(":")) return false
            hostPort.substring(0, close + 1) to after.removePrefix(":").ifEmpty { null }
        } else {
            if (hostPort.count { it == ':' } > 1) return false
            hostPort.substringBefore(':') to hostPort.substringAfter(':', missingDelimiterValue = "").let { if (':' in hostPort) it else null }
        }
        if (host.isEmpty() || host.startsWith("/") || host.contains('/') || host.contains('@')) return false
        return port == null || (port.toIntOrNull() ?: 0) in 1..65535
    }

    fun check(servers: Servers): Problem? {
        servers.stun?.let { if (!isIceUrl(it, setOf("stun", "stuns"))) return Problem.STUN_URL }
        servers.turn?.let {
            if (!isIceUrl(it, setOf("turn", "turns"))) return Problem.TURN_URL
            if (servers.turnUsername == null || servers.turnCredential == null) return Problem.TURN_CREDENTIALS
        }
        return null
    }

    /** The ICE servers [preferences] give a call: STUN, the default unless set, and TURN if set. */
    fun iceServersOf(preferences: CallPreferences): List<IceServer> = buildList {
        addAll(preferences.stunServer?.let { listOf(IceServer(it)) } ?: IceServer.DEFAULT_STUN)
        preferences.turnServer?.let { add(IceServer(it, preferences.turnUsername, preferences.turnCredential)) }
    }

    /** Whether [preferences] let a call ring at all; who may ring within that is the runtime's check. */
    fun ringsAtAll(preferences: CallPreferences): Boolean = preferences.whoCanCall != CallPreferences.WHO_NOBODY

    /**
     * [room] as [preferences] have it ring: a group call is shown quietly when the room is muted or
     * group calls are set not to ring (docs/p2p-group-calls.md, G6). Null when nothing rings.
     */
    fun ringing(preferences: CallPreferences, room: CallRoom?): CallRoom? {
        if (room == null || !ringsAtAll(preferences)) return null
        return if (room.group && !preferences.ringForGroupCalls) room.copy(quiet = true) else room
    }
}
