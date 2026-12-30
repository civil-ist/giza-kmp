package mobi.giza.compose.ui.audio

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import mobi.giza.compose.media.audio.OggOpus
import mobi.giza.compose.media.audio.OggOpusReader
import mobi.giza.compose.media.audio.OpusPcmSource
import mobi.giza.compose.media.audio.TimeStretch
import mobi.giza.compose.ui.platform.audio.PlatformAudio
import mobi.giza.compose.ui.platform.audio.PcmSink

/**
 * Plays one Ogg Opus file at a time: decoded a packet at a time, sped up without a pitch change,
 * and written to the platform's output. docs/voice-messages.md, D3 and D6.
 *
 * Every command goes through one channel and is carried out in order by one coroutine, so a seek
 * never races a pause. Playback itself runs on [io], where the output's blocking write belongs.
 */
class VoicePlayer(
    private val audio: PlatformAudio,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    data class State(
        /** What is loaded: the caller's key for it, or null when nothing is. */
        val key: String? = null,
        val positionMillis: Long = 0,
        val durationMillis: Long = 0,
        val playing: Boolean = false,
        /** The file could not be read or played. */
        val failed: Boolean = false,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    /** Called on [io] when a file plays to its end, with its key. */
    var onFinished: ((key: String) -> Unit)? = null

    /** Speed for whatever plays now and next; read by the playback loop as it goes. */
    var speed: Float = 1f
        set(value) {
            require(value in TimeStretch.SPEEDS) { "speed $value is not one the player offers" }
            field = value
        }

    private sealed interface Command {
        class Play(val key: String, val bytes: suspend () -> ByteArray?, val fromMillis: Long?) : Command
        data object Pause : Command
        class Seek(val key: String, val millis: Long) : Command
        data object Stop : Command

        /** The playback loop for [loop] failed; it is released here, where everything else is. */
        class Failed(val loop: Job) : Command
    }

    private val commands = Channel<Command>(Channel.UNLIMITED)
    private var source: OpusPcmSource? = null
    private var sink: PcmSink? = null
    private var loop: Job? = null

    init {
        scope.launch(io) {
            for (command in commands) {
                try {
                    handle(command)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    Logger.withTag("VoicePlayer").w("Playback failed: ${e.message}")
                    release()
                    _state.update { it.copy(playing = false, failed = true) }
                }
            }
        }
    }

    /**
     * Plays the file under [key], from [fromMillis] or from where it was left. [bytes] is read only
     * when the file is not already loaded.
     */
    fun play(key: String, fromMillis: Long? = null, bytes: suspend () -> ByteArray?) {
        commands.trySend(Command.Play(key, bytes, fromMillis))
    }

    fun pause() {
        commands.trySend(Command.Pause)
    }

    /** Moves within the file under [key]; ignored when another is loaded. */
    fun seek(key: String, millis: Long) {
        commands.trySend(Command.Seek(key, millis))
    }

    /** Stops and unloads, as when the screen that played goes away. */
    fun stop() {
        commands.trySend(Command.Stop)
    }

    private suspend fun handle(command: Command) {
        when (command) {
            is Command.Play -> {
                stopLoop()
                if (_state.value.key != command.key || source == null) {
                    release()
                    _state.value = State(key = command.key)
                    val bytes = command.bytes() ?: throw IllegalStateException("the file is not here")
                    val opened = OpusPcmSource(OggOpusReader.read(bytes), audio.codecs::decoder)
                    source = opened
                    _state.value = State(key = command.key, durationMillis = opened.durationMillis)
                }
                val opened = requireNotNull(source)
                val from = command.fromMillis
                    // Played to its end: a tap plays it again from the start.
                    ?: _state.value.positionMillis.takeIf { it < opened.durationMillis } ?: 0
                opened.seek(from * OggOpus.GRANULE_RATE / 1000)
                startLoop(command.key, opened)
            }
            Command.Pause -> {
                stopLoop()
                sink?.flush()
                _state.update { it.copy(playing = false) }
            }
            is Command.Seek -> {
                val opened = source
                if (_state.value.key != command.key || opened == null) return
                val wasPlaying = loop?.isActive == true
                stopLoop()
                sink?.flush()
                opened.seek(command.millis * OggOpus.GRANULE_RATE / 1000)
                _state.update { it.copy(positionMillis = opened.position * 1000 / OggOpus.GRANULE_RATE) }
                if (wasPlaying) startLoop(command.key, opened)
            }
            Command.Stop -> {
                stopLoop()
                release()
                _state.value = State()
            }
            is Command.Failed -> {
                // A later command may already have moved on from the loop that failed. The loop is
                // assigned by startLoop inside handle(), on this coroutine, so a loop that fails at
                // once is assigned before its Failed is taken off the channel.
                if (loop !== command.loop) return
                loop = null
                release()
                _state.update { it.copy(playing = false, failed = true) }
            }
        }
    }

    private fun startLoop(key: String, opened: OpusPcmSource) {
        // Paused, not stopped, when the focus goes elsewhere or the headphones come out (D6).
        val output = sink ?: audio.openSink(onInterrupted = { pause() })?.also { sink = it } ?: throw IllegalStateException("no audio output")
        _state.update { it.copy(playing = true, failed = false) }
        loop = scope.launch(io) {
            try {
                var stretch: TimeStretch? = null
                var published = -1L
                while (isActive) {
                    val chunk = opened.read() ?: break
                    val wanted = speed
                    if (stretch?.speed != wanted) {
                        stretch?.flush()?.let { if (it.isNotEmpty()) output.write(it) }
                        stretch = TimeStretch(OggOpus.GRANULE_RATE, wanted)
                    }
                    val stretched = stretch.process(chunk)
                    if (stretched.isNotEmpty()) output.write(stretched)
                    // A packet is 20 ms; the bubble needs to move a tenth as often as that.
                    val position = opened.position * 1000 / OggOpus.GRANULE_RATE
                    if (published < 0 || position - published >= POSITION_STEP_MILLIS) {
                        published = position
                        _state.update { it.copy(positionMillis = position) }
                    }
                }
                if (isActive) {
                    stretch?.flush()?.let { if (it.isNotEmpty()) output.write(it) }
                    _state.update { it.copy(playing = false, positionMillis = it.durationMillis) }
                    onFinished?.invoke(key)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // A packet the decoder refuses, or an output that went away. The scope is the
                // app's, so nothing may escape it (docs/voice-messages.md, D6).
                Logger.withTag("VoicePlayer").w("Playback failed: ${e.message}")
                _state.update { it.copy(playing = false, failed = true) }
                coroutineContext[Job]?.let { commands.trySend(Command.Failed(it)) }
            }
        }
    }

    private suspend fun stopLoop() {
        loop?.cancelAndJoin()
        loop = null
    }

    private fun release() {
        source?.close()
        source = null
        sink?.close()
        sink = null
    }

    private companion object {
        const val POSITION_STEP_MILLIS = 100L
    }
}
