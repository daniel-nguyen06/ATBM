package com.example.ghichu

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.security.SecureRandom
import java.security.MessageDigest

/** Lỗi nghiệp vụ có thông điệp an toàn để hiển thị cho người dùng. */
class AuthException(message: String) : Exception(message)

/** Lưu phiên đăng nhập có thời hạn (chỉ giữ id người dùng, tuyệt đối không lưu mật khẩu). */
class SessionManager(context: Context, private val dao: SessionDao) {
    private val prefs = context.applicationContext
        .getSharedPreferences("session_v2", Context.MODE_PRIVATE)

    private companion object {
        const val KEY_TOKEN = "token"
        const val AAD = "session"
        const val ABSOLUTE_TTL_MS = 30L * 60 * 1000   // 30 minutes
    }

    private fun sha256(bytes: ByteArray) =
        Codec.encode(MessageDigest.getInstance("SHA-256").digest(bytes))

    fun hasToken(): Boolean = prefs.getString(KEY_TOKEN, null) != null

    /** Tạo phiên mới (thay phiên cũ nếu có). */
    suspend fun create(userId: Long) = withContext(Dispatchers.Default) {
        revoke()
        val token = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val now = System.currentTimeMillis()
        dao.deleteExpired(now)
        dao.insert(SessionEntity(
            userId = userId, tokenHash = sha256(token),
            createdAt = now, expiresAt = now + ABSOLUTE_TTL_MS
        ))
        // Token gốc chỉ nằm trong prefs, đã mã hóa bằng khóa Keystore
        prefs.edit().putString(KEY_TOKEN, NoteCipher.encrypt(Codec.encode(token), AAD)).apply()
    }

    /** Trả về userId nếu phiên còn hợp lệ, ngược lại null (và dọn sạch). */
    suspend fun validate(): Long? = withContext(Dispatchers.Default) {
        val enc = prefs.getString(KEY_TOKEN, null) ?: return@withContext null
        val token = try {
            Codec.decode(NoteCipher.decrypt(enc, AAD))
        } catch (e: Exception) {
            prefs.edit().clear().apply(); return@withContext null
        }
        val hash = sha256(token)
        val s = dao.findByHash(hash)
        if (s == null || s.expiresAt <= System.currentTimeMillis()) {
            dao.deleteByHash(hash)
            prefs.edit().clear().apply()
            return@withContext null
        }
        s.userId
    }

    /** Thu hồi phiên hiện tại (đăng xuất). */
    suspend fun revoke() = withContext(Dispatchers.Default) {
        prefs.getString(KEY_TOKEN, null)?.let { enc ->
            runCatching { dao.deleteByHash(sha256(Codec.decode(NoteCipher.decrypt(enc, AAD)))) }
        }
        prefs.edit().clear().apply()
    }

    /** Thu hồi mọi phiên của user (dùng khi đổi mật khẩu). */
    suspend fun revokeAll(userId: Long) = withContext(Dispatchers.Default) {
        dao.deleteAllForUser(userId)
        prefs.edit().clear().apply()
    }
}

class AuthRepository(private val dao: UserDao) {

    private companion object {
        const val MAX_ATTEMPTS = 5          // sai 5 lần thì khóa tạm
        const val LOCK_MS = 30_000L         // khóa 30 giây
        const val GENERIC_LOGIN_ERROR = "Email hoặc mật khẩu không đúng"
        val DUMMY_SALT = ByteArray(16)
    }

    suspend fun register(name: String, email: String, password: String): Result<Long> =
        withContext(Dispatchers.Default) {
            runCatching {
                val cleanEmail = email.trim().lowercase()
                if (name.isBlank()) throw AuthException("Vui lòng nhập tên")
                Validators.emailError(cleanEmail)?.let { throw AuthException(it) }
                Validators.passwordError(password)?.let { throw AuthException(it) }
                if (dao.findByEmail(cleanEmail) != null) throw AuthException("Email đã được đăng ký")

                val salt = PasswordHasher.newSalt()
                val hash = PasswordHasher.hash(password, salt, PasswordHasher.ITERATIONS)
                dao.insert(
                    UserEntity(
                        email = cleanEmail,
                        displayName = name.trim(),
                        passwordHash = Codec.encode(hash),
                        salt = Codec.encode(salt),
                        iterations = PasswordHasher.ITERATIONS,
                        createdAt = System.currentTimeMillis()
                    )
                )
            }
        }

    suspend fun login(email: String, password: String): Result<Long> =
        withContext(Dispatchers.Default) {
            runCatching {
                val user = dao.findByEmail(email.trim().lowercase())
                if (user == null) {
                    // Vẫn băm một lần để thời gian phản hồi không lộ email có tồn tại hay không
                    PasswordHasher.hash(password, DUMMY_SALT, PasswordHasher.ITERATIONS)
                    throw AuthException(GENERIC_LOGIN_ERROR)
                }

                val now = System.currentTimeMillis()
                if (user.lockedUntil > now) {
                    val seconds = (user.lockedUntil - now + 999) / 1000
                    throw AuthException("Sai quá nhiều lần. Thử lại sau $seconds giây")
                }

                val ok = PasswordHasher.verify(
                    password,
                    Codec.decode(user.salt),
                    user.iterations,
                    Codec.decode(user.passwordHash)
                )
                if (!ok) {
                    val attempts = user.failedAttempts + 1
                    if (attempts >= MAX_ATTEMPTS) {
                        dao.update(user.copy(failedAttempts = 0, lockedUntil = now + LOCK_MS))
                    } else {
                        dao.update(user.copy(failedAttempts = attempts))
                    }
                    throw AuthException(GENERIC_LOGIN_ERROR)
                }

                if (user.failedAttempts != 0 || user.lockedUntil != 0L) {
                    dao.update(user.copy(failedAttempts = 0, lockedUntil = 0))
                }
                user.id
            }
        }

    suspend fun changePassword(userId: Long, oldPassword: String, newPassword: String): Result<Unit> =
        withContext(Dispatchers.Default) {
            runCatching {
                val user = dao.findById(userId) ?: throw AuthException("Tài khoản không tồn tại")

                val ok = PasswordHasher.verify(
                    oldPassword,
                    Codec.decode(user.salt),
                    user.iterations,
                    Codec.decode(user.passwordHash)
                )
                if (!ok) throw AuthException("Mật khẩu hiện tại không đúng")

                Validators.passwordError(newPassword)?.let { throw AuthException(it) }
                if (newPassword == oldPassword) throw AuthException("Mật khẩu mới phải khác mật khẩu cũ")

                // Salt mới mỗi lần đổi mật khẩu.
                // Ghi chú không cần mã hóa lại vì khóa AES nằm trong Keystore, không phụ thuộc mật khẩu.
                val salt = PasswordHasher.newSalt()
                val hash = PasswordHasher.hash(newPassword, salt, PasswordHasher.ITERATIONS)
                dao.update(
                    user.copy(
                        passwordHash = Codec.encode(hash),
                        salt = Codec.encode(salt),
                        iterations = PasswordHasher.ITERATIONS,
                        failedAttempts = 0,
                        lockedUntil = 0
                    )
                )
            }
        }

    suspend fun profile(userId: Long): UserProfile? =
        dao.findById(userId)?.let { UserProfile(it.displayName, it.email, it.createdAt) }

    suspend fun hasPin(userId: Long): Boolean = dao.findById(userId)?.pinHash != null

    suspend fun setPin(userId: Long, pin: String): Result<Unit> =
        withContext(Dispatchers.Default) {
            runCatching {
                Validators.pinError(pin)?.let { throw AuthException(it) }
                val user = dao.findById(userId) ?: throw AuthException("Tài khoản không tồn tại")
                if (user.pinHash != null) throw AuthException("Đã có mã PIN")
                val salt = PasswordHasher.newSalt()
                val hash = PasswordHasher.hash(pin, salt, PasswordHasher.ITERATIONS)
                dao.update(
                    user.copy(
                        pinHash = Codec.encode(hash),
                        pinSalt = Codec.encode(salt),
                        pinIterations = PasswordHasher.ITERATIONS,
                        pinFailed = 0, pinLockedUntil = 0
                    )
                )
            }
        }

    suspend fun verifyPin(userId: Long, pin: String): Result<Unit> =
        withContext(Dispatchers.Default) {
            runCatching {
                val user = dao.findById(userId) ?: throw AuthException("Tài khoản không tồn tại")
                val hash = user.pinHash
                val salt = user.pinSalt
                if (hash == null || salt == null) throw AuthException("Chưa thiết lập mã PIN")

                val now = System.currentTimeMillis()
                if (user.pinLockedUntil > now) {
                    val seconds = (user.pinLockedUntil - now + 999) / 1000
                    throw AuthException("Sai quá nhiều lần. Thử lại sau $seconds giây")
                }

                val ok = PasswordHasher.verify(
                    pin, Codec.decode(salt), user.pinIterations, Codec.decode(hash)
                )
                if (!ok) {
                    val attempts = user.pinFailed + 1
                    if (attempts >= MAX_ATTEMPTS) {
                        dao.update(user.copy(pinFailed = 0, pinLockedUntil = now + LOCK_MS))
                    } else {
                        dao.update(user.copy(pinFailed = attempts))
                    }
                    throw AuthException("Mã PIN không đúng")
                }
                if (user.pinFailed != 0 || user.pinLockedUntil != 0L) {
                    dao.update(user.copy(pinFailed = 0, pinLockedUntil = 0))
                }
            }
        }
}

class NotesRepository(private val dao: NoteDao) {

    fun observe(userId: Long): Flow<List<Note>> =
        dao.observe(userId)
            .map { list -> list.map { it.toNote(userId) } }
            .flowOn(Dispatchers.Default)

    suspend fun add(userId: Long, title: String, content: String, favorite: Boolean, locked: Boolean) {
        withContext(Dispatchers.Default) {
            val aad = userId.toString()
            dao.insert(
                NoteEntity(
                    userId = userId,
                    titleEnc = NoteCipher.encrypt(title, aad),
                    contentEnc = NoteCipher.encrypt(content, aad),
                    createdAt = System.currentTimeMillis(),
                    isFavorite = favorite,
                    isLocked = locked
                )
            )
        }
    }

    suspend fun update(
        userId: Long, noteId: Long, title: String, content: String,
        favorite: Boolean, locked: Boolean
    ) {
        withContext(Dispatchers.Default) {
            // Mã hóa lại bằng IV mới; điều kiện userId ở câu lệnh SQL chặn sửa ghi chú của người khác.
            val aad = userId.toString()
            dao.updateContent(
                id = noteId, userId = userId,
                titleEnc = NoteCipher.encrypt(title, aad),
                contentEnc = NoteCipher.encrypt(content, aad),
                favorite = favorite, locked = locked
            )
        }
    }

    /** Giải mã nội dung theo yêu cầu (dùng sau khi đã xác thực mở ghi chú khóa). */
    suspend fun readContent(userId: Long, noteId: Long): String? =
        withContext(Dispatchers.Default) {
            dao.find(noteId, userId)?.let { decryptOrPlaceholder(it.contentEnc, userId.toString()) }
        }

    suspend fun setFavorite(userId: Long, noteId: Long, favorite: Boolean) =
        dao.setFavorite(noteId, userId, favorite)

    suspend fun delete(userId: Long, noteId: Long) = dao.delete(noteId, userId)

    private fun NoteEntity.toNote(userId: Long): Note {
        val aad = userId.toString()
        return Note(
            id = id,
            title = decryptOrPlaceholder(titleEnc, aad),
            // Ghi chú khóa: KHÔNG giải mã, nội dung chỉ được đọc qua readContent() sau khi xác thực
            content = if (isLocked) "" else decryptOrPlaceholder(contentEnc, aad),
            createdAt = createdAt,
            isFavorite = isFavorite,
            isLocked = isLocked
        )
    }

    private fun decryptOrPlaceholder(payload: String, aad: String): String =
        try {
            NoteCipher.decrypt(payload, aad)
        } catch (e: Exception) {
            "[Không giải mã được]"
        }
}