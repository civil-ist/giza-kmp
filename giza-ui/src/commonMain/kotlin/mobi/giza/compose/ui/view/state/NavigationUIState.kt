package mobi.giza.compose.ui.view.state

abstract class NavigationUIState {
    data object Error: NavigationUIState()

    data class StorageIntegrityError(
        val failure: StorageIntegrityFailure,
    ) : NavigationUIState()

    data class Loading(
        val text: String? = null
    ): NavigationUIState()

    data object StartupPhoenix: NavigationUIState()
    data object Landing: NavigationUIState()

    data class UnsignedProfile(
        val unsignedNostrEvent: mobi.giza.compose.database.model.UnsignedNostrEvent,
    ) : NavigationUIState()

    data class UnsyncedProfile(
        val unsignedNostrEvent: mobi.giza.compose.database.model.UnsignedNostrEvent,
    ) : NavigationUIState()

    data class UnqueuedProfileSynchronization(
        val unsignedNostrEvent: mobi.giza.compose.database.model.UnsignedNostrEvent,
    ) : NavigationUIState()

    data class UnindexedProfile(
        val nostrEvent: mobi.giza.compose.database.model.NostrEvent,
    ) : NavigationUIState()

    data class UnqueuedProfile(
        val profile: mobi.giza.compose.database.model.Profile,
    ) : NavigationUIState()


    data class UnannouncedProfile(
        val broadcastNostrEventRequest: mobi.giza.compose.database.model.BroadcastNostrEventRequest,
    ) : NavigationUIState()



    data class ProfileLoaded(
        val publicKey: String
    ) : NavigationUIState()
}