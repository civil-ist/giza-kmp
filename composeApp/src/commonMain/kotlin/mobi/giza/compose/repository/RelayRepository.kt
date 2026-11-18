package mobi.giza.compose.repository

import kotlinx.coroutines.flow.Flow

interface RelayRepository {
    suspend fun observePublicKeyRelays(publicKey: String): Flow<List<mobi.giza.compose.database.model.Relay>>
}