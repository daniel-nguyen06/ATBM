package com.example.ghichu

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import android.os.SystemClock
import kotlinx.coroutines.delay

/**
 * Cầu nối giữa UI và backend.
 * UI chỉ gọi các hàm ở đây; không có chỗ nào trong UI chạm trực tiếp vào DB hay mã hóa.
 * Các hàm có onResult trả về null nếu thành công, hoặc thông báo lỗi để hiển thị.
 */
class AppViewModel(app: Application) : AndroidViewModel(app) {

    private val db = AppDatabase.get(app)
    private val session = SessionManager(app, db.sessionDao())
    private val auth = AuthRepository(db.userDao())
    private val notesRepo = NotesRepository(db.noteDao())

    private val _userId = MutableStateFlow<Long?>(null)
    val userId: StateFlow<Long?> = _userId

    private val _profile = MutableStateFlow<UserProfile?>(null)
    val profile: StateFlow<UserProfile?> = _profile

    private val _hasPin = MutableStateFlow(false)
    val hasPin: StateFlow<Boolean> = _hasPin

    /** Khởi tạo xong việc kiểm tra phiên chưa? Tránh nháy màn hình đăng nhập lúc mở app. */
    private val _ready = MutableStateFlow(false)
    val ready: StateFlow<Boolean> = _ready

    private val _locked = MutableStateFlow(false)
    val locked: StateFlow<Boolean> = _locked

    private val _sessionExpired = MutableStateFlow(false)
    val sessionExpired: StateFlow<Boolean> = _sessionExpired

    private var backgroundedAt = 0L

    private companion object {
        const val LOCK_AFTER_MS = 60_000L
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    val notes: StateFlow<List<Note>> = _userId
        .flatMapLatest { id ->
            if (id == null) flowOf(emptyList<Note>()) else notesRepo.observe(id)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    init {
        // Kiểm tra phiên đã lưu; có phiên hợp lệ thì vào trạng thái KHÓA (mở app nguội phải nhập mật khẩu)
        viewModelScope.launch {
            val hadToken = session.hasToken()
            val id = session.validate()
            _userId.value = id
            _locked.value = id != null
            if (hadToken && id == null) _sessionExpired.value = true
            _ready.value = true
        }

        // Nạp hồ sơ mỗi khi đổi người dùng; nếu phiên cũ trỏ tới tài khoản không còn thì đăng xuất.
        viewModelScope.launch {
            _userId.collect { id ->
                val loaded = id?.let { auth.profile(it) }
                if (id != null && loaded == null) {
                    session.revoke()
                    _userId.value = null
                }
                _profile.value = loaded
                _hasPin.value = id?.let { auth.hasPin(it) } ?: false
            }
        }

        // Kiểm tra định kỳ để hết giờ là báo ngay
        viewModelScope.launch {
            while (true) {
                delay(30_000)   // 30 giây kiểm tra một lần
                if (_userId.value != null && session.validate() == null) expireSession()
            }
        }
    }

    fun login(email: String, password: String, onResult: (String?) -> Unit) {
        viewModelScope.launch {
            auth.login(email, password)
                .onSuccess { id ->
                    session.create(id)
                    _locked.value = false
                    _userId.value = id
                    onResult(null)
                }
                .onFailure { onResult(it.message ?: "Đăng nhập thất bại") }
        }
    }

    fun register(name: String, email: String, password: String, onResult: (String?) -> Unit) {
        viewModelScope.launch {
            auth.register(name, email, password)
                .onSuccess { id ->
                    session.create(id)
                    _userId.value = id
                    onResult(null)
                }
                .onFailure { onResult(it.message ?: "Đăng ký thất bại") }
        }
    }

    fun logout() {
        viewModelScope.launch { session.revoke() }
        _locked.value = false
        _profile.value = null
        _userId.value = null
    }

    fun changePassword(oldPassword: String, newPassword: String, onResult: (String?) -> Unit) {
        val id = _userId.value ?: return
        viewModelScope.launch {
            auth.changePassword(id, oldPassword, newPassword)
                .onSuccess {
                    session.revokeAll(id)   // đá mọi phiên cũ
                    session.create(id)      // cấp lại phiên cho thiết bị này
                    onResult(null)
                }
                .onFailure { onResult(it.message ?: "Không đổi được mật khẩu") }
        }
    }

    // ---- Khóa theo thời gian ----

    fun onAppBackground() {
        if (_userId.value != null && !_locked.value) backgroundedAt = SystemClock.elapsedRealtime()
    }

    fun onAppForeground() {
        if (_userId.value == null) return
        if (backgroundedAt != 0L &&
            SystemClock.elapsedRealtime() - backgroundedAt > LOCK_AFTER_MS
        ) {
            _locked.value = true
        }
        backgroundedAt = 0L
        // Phiên hết hạn hoặc bị thu hồi trong lúc app ở nền thì đăng xuất
        viewModelScope.launch { if (session.validate() == null) expireSession() }
    }

    /** Mở khóa = nhập lại mật khẩu; tái dùng login nên giữ nguyên cơ chế khóa 5 lần sai. */
    fun unlock(password: String, onResult: (String?) -> Unit) {
        val email = _profile.value?.email ?: return
        viewModelScope.launch {
            auth.login(email, password)
                .onSuccess { id ->
                    if (id == _userId.value) { _locked.value = false; onResult(null) }
                    else onResult("Tài khoản không khớp")
                }
                .onFailure { onResult(it.message ?: "Không mở khóa được") }
        }
    }

    /** Phát hiện hết phiên: chỉ bật cờ để UI hiện hộp thoại. */
    private fun expireSession() {
        if (_userId.value == null || _sessionExpired.value) return
        _sessionExpired.value = true
    }

    /** Người dùng bấm OK: đăng xuất và về trang đăng nhập. */
    fun confirmSessionExpired() {
        _sessionExpired.value = false
        logout()
    }

    fun addNote(title: String, content: String, favorite: Boolean, locked: Boolean) {
        val id = _userId.value ?: return
        viewModelScope.launch { notesRepo.add(id, title, content, favorite, locked) }
    }

    fun toggleFavorite(note: Note) {
        val id = _userId.value ?: return
        viewModelScope.launch { notesRepo.setFavorite(id, note.id, !note.isFavorite) }
    }

    fun updateNote(noteId: Long, title: String, content: String, favorite: Boolean, locked: Boolean) {
        val id = _userId.value ?: return
        viewModelScope.launch { notesRepo.update(id, noteId, title, content, favorite, locked) }
    }

    fun deleteNote(note: Note) {
        val id = _userId.value ?: return
        viewModelScope.launch { notesRepo.delete(id, note.id) }
    }

    fun setPin(pin: String, onResult: (String?) -> Unit) {
        val id = _userId.value ?: return
        viewModelScope.launch {
            auth.setPin(id, pin)
                .onSuccess { _hasPin.value = true; onResult(null) }
                .onFailure { onResult(it.message ?: "Không đặt được mã PIN") }
        }
    }

    fun verifyPin(pin: String, onResult: (String?) -> Unit) {
        val id = _userId.value ?: return
        viewModelScope.launch {
            auth.verifyPin(id, pin)
                .onSuccess { onResult(null) }
                .onFailure { onResult(it.message ?: "Không xác thực được") }
        }
    }

    fun loadContent(noteId: Long, onResult: (String?) -> Unit) {
        val id = _userId.value ?: return
        viewModelScope.launch { onResult(notesRepo.readContent(id, noteId)) }
    }
}