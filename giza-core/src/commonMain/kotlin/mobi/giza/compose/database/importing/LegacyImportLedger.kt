package mobi.giza.compose.database.importing

/**
 * Where an adopting host stands with its old database (docs/giza-library.md, D11): not imported
 * yet, imported and waiting for one more launch, ready to retire, or retired.
 *
 * The old file is deleted only after a confirmed import *and* one more launch: the launch after an
 * import is the one that proves the library database opens on its own. Until then the old file
 * stays, so a crash between the import and that launch still has it to fall back on.
 *
 * The host owns the old file and where this is written ([Store]); the library owns the order. A
 * host calls [onLaunch] once per process start, before deciding whether to import, and acts on
 * what it returns.
 */
public class LegacyImportLedger(private val store: Store) {

    /** Somewhere a host keeps one short string: a file beside its old database, or a preference. */
    public interface Store {
        public fun read(): String?
        public fun write(value: String)
    }

    public enum class State {
        /** Nothing imported. The host imports, if there is an old database. */
        NOT_IMPORTED,

        /** Imported this launch. The old file stays until the next one. */
        IMPORTED,

        /** Imported on an earlier launch, and this one opened. The host may delete the old file. */
        READY_TO_RETIRE,

        /** The old file is gone. Nothing more to do. */
        RETIRED,
    }

    public val state: State
        get() = store.read()?.let { raw -> State.entries.firstOrNull { it.name == raw.trim() } } ?: State.NOT_IMPORTED

    /**
     * Advances on a new launch: a launch after an import makes the old file ready to retire.
     * Returns the state the host acts on.
     */
    public fun onLaunch(): State {
        if (state == State.IMPORTED) store.write(State.READY_TO_RETIRE.name)
        return state
    }

    /** Call once [GizaDatabase.importLegacy] has returned, or when it is found to have committed unrecorded. */
    public fun recordImported() {
        check(state == State.NOT_IMPORTED) { "Already $state" }
        store.write(State.IMPORTED.name)
    }

    /** Call once the old file is deleted. */
    public fun recordRetired() {
        check(state == State.READY_TO_RETIRE) { "The old database is not ready to retire: $state" }
        store.write(State.RETIRED.name)
    }
}
