package mobi.giza.compose.database.repository

class DatabaseSearchRepository(
    private val database: mobi.giza.compose.database.GizaDatabase
): mobi.giza.compose.repository.SearchRepository {

    override suspend fun submitSearch(synchronizeNostrEventRequests: List<mobi.giza.compose.database.model.SynchronizeNostrEventRequest>) {
        database.synchronizeNostrEventRequestDao().insert(
            synchronizeNostrEventRequests = synchronizeNostrEventRequests
        )
    }
}