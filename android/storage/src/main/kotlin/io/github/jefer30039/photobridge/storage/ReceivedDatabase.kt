package io.github.jefer30039.photobridge.storage

import android.content.Context
import androidx.room.AutoMigration
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/**
 * Lo que ya llegó. La fila se queda aunque el archivo se borre de la tablet: así, liberar espacio
 * después de subirlo a Google Fotos no hace que el iPhone lo vuelva a enviar.
 */
@Entity(tableName = "received", indices = [Index("receivedAt"), Index("sha256"), Index("uri")])
data class ReceivedFile(
    @PrimaryKey val key: String,
    val sha256: String,
    val name: String,
    val uri: String,
    val size: Long,
    val receivedAt: Long,
)

/** Una Live Photo de la que ya se intentó hacer un solo archivo. */
@Entity(tableName = "live_photos")
data class LivePhoto(
    /** El asset y, si está editada, la marca de la edición. */
    @PrimaryKey val asset: String,
    /** `null` si no se pudo unir. */
    val uri: String?,
    val problem: String?,
    /** No queda nada por hacer: está unida y sin los sueltos, o alguien los quitó antes ([uri] es `null`). */
    @ColumnInfo(defaultValue = "0") val finished: Boolean = false,
)

/** Un archivo grande a medio recibir. Android borra por su cuenta los que pasan una semana así. */
@Entity(tableName = "partials")
data class PartialFile(
    @PrimaryKey val key: String,
    val sha256: String,
    val uri: String,
    val name: String,
    val createdAt: Long?,
)

@Dao
interface ReceivedDao {
    @Query("SELECT sha256 FROM received WHERE `key` = :key")
    suspend fun sha256Of(key: String): String?

    @Query("SELECT `key` FROM received WHERE `key` IN (:keys)")
    suspend fun existing(keys: List<String>): List<String>

    @Query("SELECT COUNT(*) FROM received")
    suspend fun count(): Int

    @Query("SELECT COUNT(*) FROM received")
    fun observeCount(): Flow<Int>

    @Query("SELECT * FROM received ORDER BY receivedAt DESC LIMIT :limit")
    fun observeLatest(limit: Int): Flow<List<ReceivedFile>>

    @Upsert
    suspend fun save(file: ReceivedFile)

    @Query("SELECT * FROM received WHERE `key` IN (:keys)")
    suspend fun filesFor(keys: List<String>): List<ReceivedFile>

    @Query("SELECT * FROM received WHERE sha256 = :sha256 ORDER BY receivedAt DESC")
    suspend fun withContent(sha256: String): List<ReceivedFile>

    /** Más de uno si el mismo archivo se reconoció con otra clave. */
    @Query("SELECT * FROM received WHERE uri = :uri")
    suspend fun withUri(uri: String): List<ReceivedFile>

    @Query("SELECT * FROM partials WHERE `key` = :key")
    suspend fun partial(key: String): PartialFile?

    @Upsert
    suspend fun save(partial: PartialFile)

    @Query("DELETE FROM partials WHERE `key` = :key")
    suspend fun forgetPartial(key: String)

    /** Por rango y no con LIKE, que recorrería la tabla entera. «0» es el carácter que sigue a «/». */
    @Query("SELECT * FROM received WHERE `key` > :asset || '/' AND `key` < :asset || '0'")
    suspend fun filesOf(asset: String): List<ReceivedFile>

    @Query("DELETE FROM received WHERE `key` IN (:keys)")
    suspend fun forgetFiles(keys: List<String>)

    @Query("DELETE FROM live_photos WHERE asset = :asset")
    suspend fun forgetLivePhoto(asset: String)

    /** Si el iPhone vuelve a esa versión, se la pedirá otra vez. */
    @Transaction
    suspend fun forget(keys: List<String>, livePhoto: String) {
        forgetFiles(keys)
        forgetLivePhoto(livePhoto)
    }

    /** Los videos de los assets que tienen además otro archivo: casi siempre, Live Photos. */
    @Query(
        "SELECT v.`key` FROM received v WHERE v.`key` LIKE '%.mov' AND EXISTS (SELECT 1 FROM received p " +
            "WHERE p.`key` != v.`key` AND substr(p.`key`, 1, length(v.`key`) - 4) = substr(v.`key`, 1, length(v.`key`) - 4)) " +
            "ORDER BY v.receivedAt DESC",
    )
    suspend fun pairedKeys(): List<String>

    @Query("SELECT asset FROM live_photos WHERE finished")
    suspend fun finishedLivePhotos(): List<String>

    @Query("SELECT * FROM live_photos WHERE asset = :asset")
    suspend fun livePhoto(asset: String): LivePhoto?

    @Query("SELECT COUNT(*) FROM live_photos WHERE uri IS NOT NULL")
    fun observeJoined(): Flow<Int>

    @Query("SELECT problem FROM live_photos WHERE problem IS NOT NULL ORDER BY rowid DESC LIMIT 1")
    fun observeJoinProblem(): Flow<String?>

    @Upsert
    suspend fun save(photo: LivePhoto)
}

@Database(
    entities = [ReceivedFile::class, LivePhoto::class, PartialFile::class],
    version = 4,
    autoMigrations = [AutoMigration(from = 1, to = 2), AutoMigration(from = 2, to = 3), AutoMigration(from = 3, to = 4)],
)
abstract class ReceivedDatabase : RoomDatabase() {
    abstract fun received(): ReceivedDao

    companion object {
        fun open(context: Context): ReceivedDatabase =
            Room.databaseBuilder(context.applicationContext, ReceivedDatabase::class.java, "received.db").build()
    }
}
