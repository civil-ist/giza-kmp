package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.Query
import androidx.room3.Upsert

@Dao
interface PostDao {
    @Query("SELECT * FROM Post")
    suspend fun  getAllPosts(): List<mobi.giza.compose.database.model.intermdiate.LocalPost>

    @Query("SELECT * FROM Post WHERE id = :id")
    suspend fun getPostById(id: String): mobi.giza.compose.database.model.Post?

    @Insert
    suspend fun insert(post: mobi.giza.compose.database.model.Post)

    @Upsert
    suspend fun upsert(post: mobi.giza.compose.database.model.Post)
}