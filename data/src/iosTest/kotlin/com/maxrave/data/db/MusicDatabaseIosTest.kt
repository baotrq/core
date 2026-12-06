package com.maxrave.data.db

import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.maxrave.domain.data.entities.SearchHistory
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Kotlin/Native has no reflection, so Room can only create the database through the generated
 * `MusicDatabaseConstructor` (`@ConstructedBy`). This opens the whole schema on iOS and round-trips a row.
 */
class MusicDatabaseIosTest {
    @Test
    fun opensTheSchemaAndRoundTripsARow() =
        runBlocking {
            val db =
                Room
                    .inMemoryDatabaseBuilder<MusicDatabase>()
                    .setDriver(BundledSQLiteDriver())
                    .addTypeConverter(Converters())
                    .build()
            try {
                val dao = db.getDatabaseDao()
                dao.insertSearchHistory(SearchHistory("Sơn Tùng M-TP"))
                assertEquals(listOf("Sơn Tùng M-TP"), dao.getSearchHistory().map { it.query })
            } finally {
                db.close()
            }
        }
}
