package mobi.giza.compose.database

import androidx.room3.RoomDatabaseConstructor

@Suppress("KotlinNoActualForExpect", "NO_ACTUAL_FOR_EXPECT")
expect object GizaDatabaseConstructor: RoomDatabaseConstructor<GizaDatabase> {

    override fun initialize(): GizaDatabase
}