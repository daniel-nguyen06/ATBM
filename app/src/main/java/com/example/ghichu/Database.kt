package com.example.ghichu

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Update
import androidx.room.ColumnInfo
import kotlinx.coroutines.flow.Flow
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Bảng người dùng.
 * KHÔNG lưu mật khẩu: chỉ lưu hash PBKDF2 + salt riêng cho từng người dùng.
 */
@Entity(tableName = "users", indices = [Index(value = ["email"], unique = true)])
data class UserEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val email: String,
    val displayName: String,
    val passwordHash: String,   // Base64 của PBKDF2-HMAC-SHA256
    val salt: String,           // Base64, 16 byte ngẫu nhiên
    val iterations: Int,        // số vòng lặp PBKDF2 (lưu lại để sau này nâng cấp được)
    val createdAt: Long,
    val failedAttempts: Int = 0, // chống dò mật khẩu
    val lockedUntil: Long = 0,
    val pinHash: String? = null,
    val pinSalt: String? = null,
    @ColumnInfo(defaultValue = "0") val pinIterations: Int = 0,
    @ColumnInfo(defaultValue = "0") val pinFailed: Int = 0,
    @ColumnInfo(defaultValue = "0") val pinLockedUntil: Long = 0
)

/**
 * Bảng ghi chú. Tiêu đề và nội dung được mã hóa AES-256-GCM trước khi ghi xuống DB,
 * nên mở file .db ra cũng chỉ thấy chuỗi Base64 vô nghĩa.
 */
@Entity(
    tableName = "notes",
    foreignKeys = [
        ForeignKey(
            entity = UserEntity::class,
            parentColumns = ["id"],
            childColumns = ["userId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index(value = ["userId"])]
)
data class NoteEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val userId: Long,
    val titleEnc: String,
    val contentEnc: String,
    val createdAt: Long,
    val isFavorite: Boolean,
    @ColumnInfo(defaultValue = "0") val isLocked: Boolean = false
)

@Dao
interface UserDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(user: UserEntity): Long

    @Query("SELECT * FROM users WHERE email = :email LIMIT 1")
    suspend fun findByEmail(email: String): UserEntity?

    @Query("SELECT * FROM users WHERE id = :id LIMIT 1")
    suspend fun findById(id: Long): UserEntity?

    @Update
    suspend fun update(user: UserEntity)
}

@Dao
interface NoteDao {
    // Luôn lọc theo userId: người dùng này không thể đọc ghi chú của người khác.
    @Query("SELECT * FROM notes WHERE userId = :userId ORDER BY createdAt DESC")
    fun observe(userId: Long): Flow<List<NoteEntity>>

    @Insert
    suspend fun insert(note: NoteEntity): Long

    @Query("UPDATE notes SET isFavorite = :favorite WHERE id = :id AND userId = :userId")
    suspend fun setFavorite(id: Long, userId: Long, favorite: Boolean)

    @Query("SELECT * FROM notes WHERE id = :id AND userId = :userId LIMIT 1")
    suspend fun find(id: Long, userId: Long): NoteEntity?

    // Sửa ghi chú: không đụng tới createdAt nên ngày tạo được giữ nguyên.
    @Query(
        "UPDATE notes SET titleEnc = :titleEnc, contentEnc = :contentEnc, " +
                "isFavorite = :favorite, isLocked = :locked " +
                "WHERE id = :id AND userId = :userId"
    )
    suspend fun updateContent(
        id: Long, userId: Long, titleEnc: String, contentEnc: String,
        favorite: Boolean, locked: Boolean
    )

    @Query("DELETE FROM notes WHERE id = :id AND userId = :userId")
    suspend fun delete(id: Long, userId: Long)
}

/* Kiểm soát phiên đăng nhập */
@Entity(
    tableName = "sessions",
    foreignKeys = [ForeignKey(
        entity = UserEntity::class,
        parentColumns = ["id"], childColumns = ["userId"],
        onDelete = ForeignKey.CASCADE
    )],
    indices = [Index(value = ["userId"]), Index(value = ["tokenHash"], unique = true)]
)
data class SessionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val userId: Long,
    val tokenHash: String,   // Base64 của SHA-256(token), không lưu token gốc
    val createdAt: Long,
    val expiresAt: Long
)

@Dao
interface SessionDao {
    @Insert suspend fun insert(s: SessionEntity): Long

    @Query("SELECT * FROM sessions WHERE tokenHash = :hash LIMIT 1")
    suspend fun findByHash(hash: String): SessionEntity?

    @Query("DELETE FROM sessions WHERE tokenHash = :hash")
    suspend fun deleteByHash(hash: String)

    @Query("DELETE FROM sessions WHERE userId = :userId")
    suspend fun deleteAllForUser(userId: Long)

    @Query("DELETE FROM sessions WHERE expiresAt < :now")
    suspend fun deleteExpired(now: Long)
}

val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `sessions` (" +
                    "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`userId` INTEGER NOT NULL, `tokenHash` TEXT NOT NULL, " +
                    "`createdAt` INTEGER NOT NULL, `expiresAt` INTEGER NOT NULL, " +
                    "FOREIGN KEY(`userId`) REFERENCES `users`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)"
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_sessions_userId` ON `sessions` (`userId`)")
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_sessions_tokenHash` ON `sessions` (`tokenHash`)")
    }
}

val MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE notes ADD COLUMN isLocked INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE users ADD COLUMN pinHash TEXT")
        db.execSQL("ALTER TABLE users ADD COLUMN pinSalt TEXT")
        db.execSQL("ALTER TABLE users ADD COLUMN pinIterations INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE users ADD COLUMN pinFailed INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE users ADD COLUMN pinLockedUntil INTEGER NOT NULL DEFAULT 0")
    }
}

@Database(
    entities = [UserEntity::class, NoteEntity::class, SessionEntity::class],
    version = 3,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun userDao(): UserDao
    abstract fun noteDao(): NoteDao
    abstract fun sessionDao(): SessionDao

    companion object {
        @Volatile
        private var instance: AppDatabase? = null

        fun get(context: Context): AppDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "ghichu.db"
                )
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                    .build().also { instance = it }
            }
    }
}