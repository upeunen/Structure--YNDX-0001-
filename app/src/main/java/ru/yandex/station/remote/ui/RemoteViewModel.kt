package ru.yandex.station.remote.ui

import android.app.Application
import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import ru.yandex.station.remote.adb.AdbClient
import ru.yandex.station.remote.adb.MediaPlaybackInfo
import ru.yandex.station.remote.adb.StationMediaManager
import ru.yandex.station.remote.data.*

enum class StationConnectionStatus {
    IDLE,
    CHECKING,
    CONNECTED,
    UNAVAILABLE
}

enum class AppScreen {
    CINEMA,
    SHOWCASE,
    COLLECTIONS,
    YOUTUBE,
    CHIPLDOUK
}

enum class RemoteTab {
    REMOTE,
    KEYBOARD
}

data class RemoteUiState(
    val ip: String = RemotePreferences.DEFAULT_IP,
    val port: Int = RemotePreferences.DEFAULT_PORT,
    val torrServerPort: Int = 8090,
    val connectionStatus: StationConnectionStatus = StationConnectionStatus.IDLE,
    val lastMessage: String? = null,
    val activeAppScreen: AppScreen = AppScreen.CINEMA,
    val isRemoteModalOpen: Boolean = false,
    val activeTab: RemoteTab = RemoteTab.REMOTE,
    val keyboardInput: String = "",
    val rutrackerLogin: String = "",
    val rutrackerPass: String = "",
    // Раздел «YouTube»
    val youtubeUrlInput: String = "",
    val youtubeHistory: List<YouTubeItem> = emptyList(),
    // Раздел «Кинозал»
    val cinemaSearchQuery: String = "",
    val selectedCinemaCategory: String = "🕒 История",
    val cinemaMovies: List<MovieItem> = emptyList(),
    val isCinemaLoading: Boolean = false,
    val cinemaStatusMessage: String? = null,
    val activeMoviePlaying: MovieItem? = null,
    val activePlaybackSec: Long = 0L,
    val isPlaying: Boolean = false,
    val hasSeries: Boolean = false,
    val currentEpisodeTitle: String? = null,
    val hasNextEpisode: Boolean = false,
    val hasPrevEpisode: Boolean = false,
    val isCleaningMemory: Boolean = false,
    val pendingEpisodeSelection: PendingEpisodeSelection? = null,
    val pendingPeerRetry: PendingPeerRetry? = null,
    val bufferingStatus: BufferingStatus = BufferingStatus(),
    val torrServerLiveStats: TorrServerClient.ActiveTorrentStats? = null,
    // Витрина онлайн-кинотеатра и подборки
    val movieSections: List<MovieSection> = emptyList(),
    val isMovieCatalogLoading: Boolean = false,
    val selectedCatalogMovie: MovieCatalogItem? = null,
    val movieReleases: List<TorrentRelease> = emptyList(),
    val isLoadingReleases: Boolean = false,
    val releasesError: String? = null,
    val catalogSearchQuery: String = "",
    val catalogSearchResults: List<MovieCatalogItem> = emptyList(),
    val isSearchingCatalog: Boolean = false,
    val isShowcaseFilterOpen: Boolean = false,
    val enabledShowcaseCategories: Set<String> = emptySet(),
    val customAddedCategories: Set<String> = emptySet(),
    val showcaseCategorySearchQuery: String = "",
    val isRuTrackerCaptchaWaiting: Boolean = false,
    val pendingBrowserUrl: String? = null,
    val currentMovieReviews: List<MovieReview> = emptyList(),
    val isLoadingReviews: Boolean = false,
    val voiceBeepEnabled: Boolean = true,
    val voiceBeepStyle: Int = 3,
    // Раздел «4duk» (радио Чипльдук)
    val isChiplPlaying: Boolean = false,
    val chiplQuality: Int = 128,
    val isChiplLoading: Boolean = false
)

class RemoteViewModel(application: Application) : AndroidViewModel(application) {
    private val prefs = RemotePreferences(application)
    private val historyRepo = HistoryRepository(application)
    private val showcaseRepo = ShowcaseRepository(application)
    private val youtubeHistoryRepo = YouTubeHistoryRepository(application)

    private val _uiState = MutableStateFlow(
        RemoteUiState(
            ip = prefs.ip,
            port = prefs.port,
            rutrackerLogin = prefs.rutrackerLogin,
            rutrackerPass = prefs.rutrackerPassword,
            youtubeHistory = youtubeHistoryRepo.getHistory(),
            cinemaMovies = historyRepo.getHistory(),
            customAddedCategories = prefs.customAddedCategories,
            enabledShowcaseCategories = prefs.enabledRuTrackerCategories,
            voiceBeepEnabled = prefs.voiceBeepEnabled,
            voiceBeepStyle = prefs.voiceBeepStyle
        )
    )
    val uiState: StateFlow<RemoteUiState> = _uiState.asStateFlow()

    // Вынесенный поток журнала: добавление логов не вызывает перерисовку всех экранов
    private val _debugLogs = MutableStateFlow<List<String>>(emptyList())
    val debugLogs: StateFlow<List<String>> = _debugLogs.asStateFlow()
    private val logTimeFormat = ThreadLocal.withInitial {
        java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault())
    }

    private var showcaseEnrichmentJob: kotlinx.coroutines.Job? = null

    private var adbClient = AdbClient(_uiState.value.ip, _uiState.value.port)
    private var torrServerClient = TorrServerClient(_uiState.value.ip, _uiState.value.torrServerPort)

    private val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val vibratorManager = application.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
        vibratorManager?.defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        application.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    }

    @Volatile
    private var isStartingTorrServer: Boolean = false

    private val fastCommandChannel = kotlinx.coroutines.channels.Channel<String>(capacity = 64)
    @Volatile
    private var lastUserActionTime: Long = 0L

    private var activeSeriesHash: String? = null
    private var activeSeriesMovie: MovieItem? = null
    private var activeSeriesFiles: List<TorrentVideoFile> = emptyList()
    private var activeSeriesIndex: Int = -1
    private var activePositionSec: Long = 0L
    private var isPlaybackPaused: Boolean = false
    private var playbackMonitorJob: kotlinx.coroutines.Job? = null
    private var chiplMonitorJob: kotlinx.coroutines.Job? = null
    private var bufferingJob: kotlinx.coroutines.Job? = null
    private var userRequestedContinue: Boolean = false
    private var targetBufferBytes: Long = 10 * 1024 * 1024L // 10 МБ по умолчанию
    private var heartbeatJob: kotlinx.coroutines.Job? = null
    private var manualCheckJob: kotlinx.coroutines.Job? = null
    // Хэши раздач, вручную удалённых из истории — не подтягивать их обратно, пока та же раздача играет
    private val dismissedHistoryHashes = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private var lastSyncedActiveHash: String? = null
    private val refreshMutex = Mutex()
    @Volatile
    private var isAppInForeground: Boolean = true
    private var youtubeAutoHideJob: kotlinx.coroutines.Job? = null
    private var playerMissCount = 0
    private var seekJob: kotlinx.coroutines.Job? = null
    private var lastSeekTimestamp: Long = 0L

    init {
        resumeSession()
        startCommandQueueProcessor()
        viewModelScope.launch {
            ensureTorrServerRunning(notifyIfStarted = false)
        }
        resolveOldYouTubeHistoryTitles()
        viewModelScope.launch {
            loadMovieCatalog()
        }
    }

    private fun startCommandQueueProcessor() {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            while (isActive) {
                try {
                    for (cmd in fastCommandChannel) {
                        val res = adbClient.executeFast(cmd)
                        if (res.isSuccess) {
                            if (_uiState.value.connectionStatus != StationConnectionStatus.CONNECTED) {
                                _uiState.value = _uiState.value.copy(connectionStatus = StationConnectionStatus.CONNECTED)
                            }
                        }
                    }
                } catch (_: Exception) {
                    kotlinx.coroutines.delay(500)
                }
            }
        }
    }

    fun resumeSession() {
        isAppInForeground = true
        heartbeatJob?.cancel()
        heartbeatJob = viewModelScope.launch {
            // Первая проверка при включении экрана (только если прямо сейчас не идет ручная проверка)
            if (refreshMutex.tryLock()) {
                try {
                    refreshStationStateInternal(isManualCheck = false)
                } finally {
                    refreshMutex.unlock()
                }
            }

            // Фоновый опрос только пока приложение на переднем плане:
            // Если связи нет (или Wi-Fi телефона восстанавливается) — интервал 3.5 сек.
            // При стабильном подключении — спокойный интервал (4 сек для пульта, 8 сек для витрины).
            while (isAppInForeground) {
                val isConnected = _uiState.value.connectionStatus == StationConnectionStatus.CONNECTED
                val delayMs = when {
                    !isConnected -> 3500L
                    _uiState.value.isRemoteModalOpen -> 4000L
                    else -> 8000L
                }
                delay(delayMs)
                if (isAppInForeground) {
                    if (refreshMutex.tryLock()) {
                        try {
                            refreshStationStateInternal(isManualCheck = false)
                        } finally {
                            refreshMutex.unlock()
                        }
                    }
                }
            }
        }
    }

    fun pauseSession() {
        isAppInForeground = false
        heartbeatJob?.cancel()
        heartbeatJob = null
        manualCheckJob?.cancel()
        manualCheckJob = null
    }

    private suspend fun refreshStationStateInternal(isManualCheck: Boolean = false) {
        // Если пользователь недавно нажимал кнопки (меньше 3 сек) и это не ручная проверка, не перегружаем Станцию
        if (!isManualCheck && System.currentTimeMillis() - lastUserActionTime < 3000L) {
            return
        }

        val prevStatus = _uiState.value.connectionStatus
        var res = adbClient.testConnectionDetailed()

        // Защита от единичного сетевого джиттера Wi-Fi:
        // Если первая попытка не удалась, но ранее связь была OK — делаем быстрый повтор
        if (!res.isSuccess && !isManualCheck && prevStatus == StationConnectionStatus.CONNECTED) {
            delay(300)
            val retryRes = adbClient.testConnectionDetailed()
            if (retryRes.isSuccess) {
                res = retryRes
            }
        }

        if (!res.isSuccess) {
            stopPlaybackMonitor()
            _uiState.value = _uiState.value.copy(
                connectionStatus = StationConnectionStatus.UNAVAILABLE
            )
            if (isManualCheck || prevStatus != StationConnectionStatus.UNAVAILABLE) {
                addLog("Связь FAIL (${res.durationMs}мс): ${res.errorMessage ?: "Нет ответа"}")
            }
            return
        }

        if (isManualCheck || prevStatus != StationConnectionStatus.CONNECTED) {
            addLog("Связь OK: пинг ${res.tcpConnectMs}мс, ответ ADB ${res.handshakeMs}мс (всего ${res.durationMs}мс)")
        }

        // Синхронизация реального времени воспроизведения с ТВ (VLC, SmartTube и др.)
        // Выполняем быстрый опрос только если пульт открыт и playbackMonitor еще не активен
        if (_uiState.value.isRemoteModalOpen && playbackMonitorJob == null) {
            val session = readActiveMediaSessionFast()
            if (session != null && (session.first == 3 || session.first == 2 || session.first == 6)) {
                activePositionSec = session.second / 1000L
                val isPlayingNow = session.first == 3
                isPlaybackPaused = session.first == 2
                val isRecentUserAction = (System.currentTimeMillis() - lastUserActionTime < 2500L)
                _uiState.value = _uiState.value.copy(
                    activePlaybackSec = activePositionSec,
                    isPlaying = if (isRecentUserAction) _uiState.value.isPlaying else isPlayingNow
                )
            }
        }

        val liveStats = torrServerClient.getActiveTorrentStats()
        if (liveStats != null) {
            syncActiveTorrentToHistory(liveStats)
        } else {
            lastSyncedActiveHash = null
        }
        var stillPlaying = _uiState.value.activeMoviePlaying
        if (stillPlaying != null && liveStats == null) {
            val psRes = adbClient.execute("ps | grep -i vlc")
            val running = psRes.getOrNull().orEmpty()
            if (psRes.isSuccess && !running.contains("vlc")) {
                playerMissCount++
                if (playerMissCount >= 3) {
                    stopPlaybackMonitor()
                    stillPlaying = null
                    playerMissCount = 0
                }
            } else {
                playerMissCount = 0
            }
        }
        _uiState.value = _uiState.value.copy(
            connectionStatus = StationConnectionStatus.CONNECTED,
            activeMoviePlaying = stillPlaying,
            torrServerLiveStats = liveStats
        )
    }

    fun setAppScreen(screen: AppScreen) {
        vibrate(20)
        _uiState.value = _uiState.value.copy(activeAppScreen = screen)
        if (screen == AppScreen.CINEMA || screen == AppScreen.SHOWCASE) {
            viewModelScope.launch {
                ensureTorrServerRunning(notifyIfStarted = true)
            }
        }
    }

    // Проверка и автозапуск TorrServer на Станции через ADB при входе в Кинозал
    suspend fun ensureTorrServerRunning(notifyIfStarted: Boolean = false): Boolean {
        val hostIp = _uiState.value.ip
        if (torrServerClient.isServerRunning()) {
            addLog("TorrServer $hostIp:8090 уже запущен")
            return true
        }
        addLog("TorrServer $hostIp:8090 не отвечает, пробуем запуск через ADB...")
        if (isStartingTorrServer) {
            repeat(6) {
                delay(500)
                if (torrServerClient.isServerRunning()) return true
            }
            return false
        }

        isStartingTorrServer = true
        return try {
            val startCmd =
                "/system/bin/busybox-smp pidof torrserver >/dev/null 2>&1 || " +
                    "(cd /data/torrserver && /system/bin/busybox-smp setsid /data/local/bin/torrserver " +
                    "-c /data/torrserver/config.yaml </dev/null >>/data/torrserver/torr.log 2>&1 &)"
            val adbResult = adbClient.execute(startCmd)
            if (adbResult.isFailure) {
                addLog("ADB запуск TorrServer ошибка: ${adbResult.exceptionOrNull()?.message}")
                return false
            }

            repeat(6) {
                delay(500)
                if (torrServerClient.isServerRunning()) {
                    addLog("TorrServer запущен успешно!")
                    if (notifyIfStarted) {
                        _uiState.value = _uiState.value.copy(
                            connectionStatus = StationConnectionStatus.CONNECTED,
                            lastMessage = "TorrServer запущен на Станции"
                        )
                    }
                    return true
                }
            }
            addLog("TorrServer не поднялся за 3 сек после ADB команды")
            false
        } finally {
            isStartingTorrServer = false
        }
    }

    fun openRemoteModal() {
        vibrate(25)
        _uiState.value = _uiState.value.copy(isRemoteModalOpen = true)
        checkConnection()
        viewModelScope.launch {
            // Мгновенный системный опрос состояния без тяжелого запуска JVM
            val quickSession = readActiveMediaSessionFast()
            if (quickSession != null && (quickSession.first == 3 || quickSession.first == 2 || quickSession.first == 6)) {
                activePositionSec = quickSession.second / 1000L
                isPlaybackPaused = quickSession.first == 2
                _uiState.value = _uiState.value.copy(
                    activePlaybackSec = activePositionSec,
                    isPlaying = quickSession.first == 3
                )
            }
            StationMediaManager.ensureDeployed(getApplication(), adbClient)
        }
    }

    fun closeRemoteModal() {
        _uiState.value = _uiState.value.copy(isRemoteModalOpen = false)
    }

    fun showMessage(message: String) {
        addLog("MSG: $message")
        _uiState.value = _uiState.value.copy(
            lastMessage = message,
            cinemaStatusMessage = message
        )
    }

    fun addLog(message: String) {
        val time = logTimeFormat.get()?.format(java.util.Date()) ?: ""
        val line = "[$time] $message"
        val updated = (_debugLogs.value + line).takeLast(100)
        _debugLogs.value = updated
    }

    fun clearLogs() {
        _debugLogs.value = emptyList()
    }

    fun setActiveTab(tab: RemoteTab) {
        vibrate(20)
        _uiState.value = _uiState.value.copy(activeTab = tab)
    }

    fun vibrate(durationMs: Long = 35) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator?.vibrate(
                    VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE)
                )
            } else {
                @Suppress("DEPRECATION")
                vibrator?.vibrate(durationMs)
            }
        } catch (_: Exception) {}
    }

    fun setYoutubeUrlInput(text: String) {
        _uiState.value = _uiState.value.copy(youtubeUrlInput = text)
    }

    fun setKeyboardInput(text: String) {
        _uiState.value = _uiState.value.copy(keyboardInput = text)
    }

    fun setRuTrackerCredentials(login: String, pass: String) {
        _uiState.value = _uiState.value.copy(rutrackerLogin = login, rutrackerPass = pass)
        prefs.rutrackerLogin = login
        prefs.rutrackerPassword = pass
    }

    fun saveSettings(newIp: String, newPort: Int) {
        prefs.ip = newIp
        prefs.port = newPort
        _uiState.value = _uiState.value.copy(ip = newIp, port = newPort)
        adbClient = AdbClient(newIp, newPort)
        torrServerClient = TorrServerClient(newIp, _uiState.value.torrServerPort)
        checkConnection()
    }

    fun setVoiceBeepEnabled(enabled: Boolean) {
        prefs.voiceBeepEnabled = enabled
        _uiState.value = _uiState.value.copy(voiceBeepEnabled = enabled)
        viewModelScope.launch {
            val cmd = if (enabled) "echo 1 > /data/local/tmp/voice_beep_enabled" else "echo 0 > /data/local/tmp/voice_beep_enabled"
            adbClient.execute(cmd)
            addLog("Оповещение звуком при передаче на сервер: ${if (enabled) "ВКЛ" else "ВЫКЛ"}")
        }
    }

    fun setVoiceBeepStyle(style: Int) {
        prefs.voiceBeepStyle = style
        _uiState.value = _uiState.value.copy(voiceBeepStyle = style)
        viewModelScope.launch {
            StationMediaManager.ensureDeployed(getApplication(), adbClient)
            adbClient.execute("CLASSPATH=/data/local/tmp/station_media.dex app_process /data/local/tmp ru.yandex.station.media.StationMediaTool set_style $style")
            adbClient.execute("CLASSPATH=/data/local/tmp/station_media.dex app_process /data/local/tmp ru.yandex.station.media.StationMediaTool demo $style")
            val styleName = when (style) {
                1 -> "Тональный"
                2 -> "Перелив"
                3 -> "Рация"
                4 -> "Клик"
                else -> "Стиль $style"
            }
            addLog("Выбран стиль сигнала: $styleName")
        }
    }

    fun testVoiceBeep() {
        viewModelScope.launch {
            StationMediaManager.ensureDeployed(getApplication(), adbClient)
            val style = _uiState.value.voiceBeepStyle
            adbClient.execute("CLASSPATH=/data/local/tmp/station_media.dex app_process /data/local/tmp ru.yandex.station.media.StationMediaTool demo $style")
            addLog("Тестовый сигнал (старт и стоп) отправлен на Станцию")
        }
    }

    fun checkConnection() {
        manualCheckJob?.cancel()
        manualCheckJob = viewModelScope.launch {
            _uiState.value = _uiState.value.copy(connectionStatus = StationConnectionStatus.CHECKING)
            addLog("Проверка связи со Станцией (${_uiState.value.ip}:${_uiState.value.port})...")
            refreshMutex.withLock {
                refreshStationStateInternal(isManualCheck = true)
            }
        }
    }

    private fun cancelYouTubeAutoHide() {
        youtubeAutoHideJob?.cancel()
        youtubeAutoHideJob = null
    }

    private fun scheduleYouTubeAutoHide() {
        cancelYouTubeAutoHide()
        youtubeAutoHideJob = viewModelScope.launch {
            delay(30000L)
            adbClient.execute("dumpsys window windows | grep -q \"mCurrentFocus=.*org.smarttube.stable\" && (input keyevent 19; sleep 0.3; input keyevent 19)")
        }
    }

    fun sendKeyEvent(keyCode: Int) {
        vibrate(30)
        cancelYouTubeAutoHide()
        lastUserActionTime = System.currentTimeMillis()
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val result = adbClient.execute("input keyevent $keyCode")
            if (result.isSuccess) {
                if (_uiState.value.connectionStatus != StationConnectionStatus.CONNECTED) {
                    _uiState.value = _uiState.value.copy(connectionStatus = StationConnectionStatus.CONNECTED)
                }
            }
        }
    }

    // Ввод текста с клавиатуры телефона на ТВ
    fun sendText(rawText: String) {
        vibrate(30)
        cancelYouTubeAutoHide()
        if (rawText.isEmpty()) return
        val escaped = rawText
            .replace(" ", "%s")
            .replace("&", "\\&")
            .replace("\"", "\\\"")
            .replace("'", "\\'")
            .replace("`", "\\`")
            .replace("$", "\\$")
            .replace(";", "\\;")
            .replace("|", "\\|")
            .replace("<", "\\<")
            .replace(">", "\\>")

        executeCommand("input text \"$escaped\"")
    }

    // Авто-ввод логина и пароля для RuTracker
    fun autoFillRuTracker(login: String, pass: String) {
        vibrate(50)
        viewModelScope.launch {
            if (login.isNotEmpty()) {
                sendText(login)
                delay(300)
            }
            sendKeyEvent(61) // Tab
            delay(300)
            if (pass.isNotEmpty()) {
                sendText(pass)
                delay(300)
            }
            sendKeyEvent(66) // Enter
            _uiState.value = _uiState.value.copy(lastMessage = "Данные RuTracker отправлены на ТВ")
        }
    }

    fun tapCenter() {
        vibrate(40)
        lastUserActionTime = System.currentTimeMillis()
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            adbClient.execute("input tap 960 540")
        }
        _uiState.value = _uiState.value.copy(lastMessage = "👆 Тап по центру экрана")
    }

    // Управление медиаплеером YouTube / ТВ (надежное переключение с первого тапа)
    fun mediaPlayPause() {
        vibrate(40)
        cancelYouTubeAutoHide()
        val now = System.currentTimeMillis()
        lastUserActionTime = now
        val targetPlaying = !_uiState.value.isPlaying
        _uiState.value = _uiState.value.copy(
            isPlaying = targetPlaying,
            lastMessage = if (targetPlaying) "▶ Воспроизведение" else "⏸ Пауза"
        )
        isPlaybackPaused = !targetPlaying

        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            // Прямая отправка команды в Android MediaSession (без побочных keyevent)
            val cmd = if (targetPlaying) "media dispatch play" else "media dispatch pause"
            adbClient.executeFast(cmd)

            // Даем плееру 350мс на переключение и считываем подтверждение
            delay(350)
            val session = readActiveMediaSessionFast()
            if (session != null) {
                // Если пользователь не нажимал новые кнопки, сверяем статус
                if (System.currentTimeMillis() - lastUserActionTime < 2500L) {
                    val realPlaying = session.first == 3
                    if (realPlaying == targetPlaying) {
                        _uiState.value = _uiState.value.copy(isPlaying = realPlaying)
                        isPlaybackPaused = !realPlaying
                    }
                }
            }
        }
    }

    fun mediaRewind() {
        seekRelativeSeconds(-10L)
    }

    fun mediaFastForward() {
        seekRelativeSeconds(10L)
    }

    fun parseTimeToSeconds(input: String): Long? {
        val clean = input.trim().lowercase().replace(" ", "").replace("мин", "").replace("m", "").replace("м", "")
        if (clean.isEmpty()) return null
        val parts = clean.split(":").mapNotNull { it.toLongOrNull() }
        return when (parts.size) {
            1 -> {
                val num = parts[0]
                if (num <= 180) num * 60L else num
            }
            2 -> parts[0] * 60L + parts[1]
            3 -> parts[0] * 3600L + parts[1] * 60L + parts[2]
            else -> null
        }
    }

    fun seekToExactTime(timeStr: String) {
        val targetSec = parseTimeToSeconds(timeStr) ?: run {
            _uiState.value = _uiState.value.copy(lastMessage = "Неверный формат времени (пример: 15:30 или 45)")
            return
        }
        vibrate(40)
        cancelYouTubeAutoHide()

        viewModelScope.launch {
            StationMediaManager.ensureDeployed(getApplication(), adbClient)
            val info = StationMediaManager.seekTo(adbClient, targetSec * 1000L)
            if (info != null) {
                activePositionSec = info.positionSec
                _uiState.value = _uiState.value.copy(
                    activePlaybackSec = info.positionSec,
                    lastMessage = "Переход на ${formatSeconds(info.positionSec)}"
                )
            } else {
                val activeMovie = _uiState.value.activeMoviePlaying
                if (activeMovie != null && activeMovie.magnetUrl.startsWith("http")) {
                    val streamUrl = activeMovie.magnetUrl
                    val cmd = "am start -n org.videolan.vlc/org.videolan.vlc.gui.video.VideoPlayerActivity -a android.intent.action.VIEW -d \"$streamUrl\" -t \"video/*\" --el position ${targetSec * 1000L} --ez from_start false --ei network-caching 8000 --es extra_network_caching 8000"
                    adbClient.execute(cmd)
                } else if (_uiState.value.activeAppScreen == AppScreen.YOUTUBE && _uiState.value.youtubeUrlInput.isNotBlank()) {
                    val url = extractUrl(_uiState.value.youtubeUrlInput).ifEmpty { _uiState.value.youtubeUrlInput }
                    val targetUrl = if (url.contains("?")) "$url&t=${targetSec}s" else "$url?t=${targetSec}s"
                    val cmd = "am start -a android.intent.action.VIEW -d \"$targetUrl\" -p org.smarttube.stable"
                    adbClient.execute(cmd)
                }
                activePositionSec = targetSec
                _uiState.value = _uiState.value.copy(
                    activePlaybackSec = targetSec,
                    lastMessage = "Переход на ${formatSeconds(targetSec)}"
                )
            }
        }
    }

    fun seekRelativeSeconds(deltaSec: Long) {
        val now = System.currentTimeMillis()
        if (now - lastSeekTimestamp < 350L) {
            return // Защита от дребезга и повторных нажатий
        }
        lastSeekTimestamp = now

        vibrate(30)
        cancelYouTubeAutoHide()

        seekJob?.cancel()
        seekJob = viewModelScope.launch {
            StationMediaManager.ensureDeployed(getApplication(), adbClient)
            val info = StationMediaManager.seekRelative(adbClient, activePositionSec, deltaSec)
            if (info != null) {
                activePositionSec = info.positionSec
                val sign = if (deltaSec > 0) "+" else ""
                val deltaStr = if (kotlin.math.abs(deltaSec) >= 60) "${deltaSec / 60} мин" else "$deltaSec сек"
                _uiState.value = _uiState.value.copy(
                    activePlaybackSec = info.positionSec,
                    lastMessage = "$sign$deltaStr (${formatSeconds(info.positionSec)})"
                )
            } else {
                activePositionSec = (activePositionSec + deltaSec).coerceAtLeast(0L)
                _uiState.value = _uiState.value.copy(activePlaybackSec = activePositionSec)
                val action = if (deltaSec >= 0) "fast-forward" else "rewind"
                adbClient.execute("media dispatch $action")
            }
        }
    }

    fun mediaPrevious() {
        vibrate(40)
        cancelYouTubeAutoHide()
        if (_uiState.value.activeMoviePlaying != null && activeSeriesFiles.size > 1) {
            playPreviousEpisode()
        } else {
            executeCommand("media dispatch previous")
        }
    }

    fun mediaNext() {
        vibrate(40)
        cancelYouTubeAutoHide()
        if (_uiState.value.activeMoviePlaying != null && activeSeriesFiles.size > 1) {
            playNextEpisode()
        } else {
            executeCommand("media dispatch next")
        }
    }

    fun volumeMute() {
        vibrate(30)
        cancelYouTubeAutoHide()
        executeCommand("input keyevent 164")
    }

    fun doubleTapOnTvScreen(normX: Float, normY: Float) {
        vibrate(50)
        cancelYouTubeAutoHide()
        val x = (normX.coerceIn(0f, 1f) * 1920f).toInt()
        val y = (normY.coerceIn(0f, 1f) * 1080f).toInt()
        executeCommand("input tap $x $y; input tap $x $y")
    }

    fun tapOnTvScreen(normX: Float, normY: Float) {
        vibrate(35)
        cancelYouTubeAutoHide()
        val x = (normX.coerceIn(0f, 1f) * 1920f).toInt()
        val y = (normY.coerceIn(0f, 1f) * 1080f).toInt()
        executeCommand("input tap $x $y")
    }

    private fun saveCurrentPlaybackState() {
        val hash = activeSeriesHash
        val index = activeSeriesIndex
        val files = activeSeriesFiles
        val pos = activePositionSec
        if (!hash.isNullOrBlank() && index in files.indices && pos > 0L) {
            val file = files[index]
            historyRepo.savePlaybackProgress(hash, file.id, file.name, pos)
        }
    }

    fun launchYouTube() {
        vibrate(50)
        saveCurrentPlaybackState()
        stopPlaybackMonitor()
        _uiState.value = _uiState.value.copy(isChiplPlaying = false)
        executeCommand("echo 0 > /data/local/tmp/current_radio_active; am force-stop com.android.htmlviewer; am force-stop ru.yandex.station.saver; am force-stop com.softwinner.fireplayer; am force-stop org.videolan.vlc; svc power stayon true; input keyevent 224; am start -n org.smarttube.stable/com.liskovsoft.smartyoutubetv2.tv.ui.main.SplashActivity")
    }

    fun launchAlice() {
        vibrate(50)
        saveCurrentPlaybackState()
        stopPlaybackMonitor()
        stopChiplPlaybackMonitor()
        val previousTorrentHash = activeSeriesHash
        _uiState.value = _uiState.value.copy(
            activeMoviePlaying = null,
            isPlaying = false,
            isChiplPlaying = false,
            lastMessage = "Остановлено: экран Алисы включен"
        )
        viewModelScope.launch {
            if (!previousTorrentHash.isNullOrBlank()) {
                try { torrServerClient.deleteTorrent(previousTorrentHash) } catch (_: Exception) {}
            }
            val cmd = "echo 0 > /data/local/tmp/current_radio_active; am force-stop com.android.htmlviewer; am force-stop ru.yandex.station.saver; am force-stop org.videolan.vlc; am force-stop com.softwinner.fireplayer; am force-stop org.smarttube.stable; am force-stop org.schabi.newpipe; am force-stop top.rootu.lampa; input keyevent 86; input keyevent 3; am start -a android.intent.action.MAIN -c android.intent.category.HOME; (su 0 sh -c 'echo 3 > /proc/sys/vm/drop_caches' >/dev/null 2>&1 &)"
            val result = adbClient.execute(cmd)
            if (result.isSuccess) {
                _uiState.value = _uiState.value.copy(connectionStatus = StationConnectionStatus.CONNECTED)
            }
        }
    }

    fun mediaStop() {
        stopCinemaAndReturnAlice(cleanMemory = true)
    }

    // ==========================================
    // ЛОГИКА РАЗДЕЛА «4DUK» (РАДИО ЧИПЛЬДУК)
    // ==========================================

    fun setChiplQuality(quality: Int) {
        if (_uiState.value.chiplQuality == quality) return
        _uiState.value = _uiState.value.copy(chiplQuality = quality)
        if (_uiState.value.isChiplPlaying) {
            launchChipl(quality)
        }
    }

    fun launchChipl(quality: Int = _uiState.value.chiplQuality) {
        vibrate(50)
        stopPlaybackMonitor()
        val wasMovieActive = _uiState.value.activeMoviePlaying != null || _uiState.value.isCinemaLoading
        val previousTorrentHash = activeSeriesHash
        bufferingJob?.cancel()
        _uiState.value = _uiState.value.copy(
            activeMoviePlaying = null,
            isPlaying = false,
            bufferingStatus = BufferingStatus(),
            isCinemaLoading = false,
            isChiplLoading = true,
            isChiplPlaying = true,
            chiplQuality = quality,
            lastMessage = if (wasMovieActive) "Фильм остановлен, память очищена, играет радио" else "Запуск радио Чипльдук ($quality кбит/с)..."
        )
        viewModelScope.launch {
            try {
                if (!previousTorrentHash.isNullOrBlank()) {
                    try { torrServerClient.deleteTorrent(previousTorrentHash) } catch (_: Exception) {}
                }
                StationMediaManager.ensureChiplDeployed(getApplication(), adbClient)
                val streamUrl = if (quality == 256) "http://radio.4duk.ru/4duk256.mp3" else "http://radio.4duk.ru/4duk128.mp3"
                StationMediaManager.showTvChipl(adbClient, streamUrl)
                startChiplPlaybackMonitor(streamUrl)
                _uiState.value = _uiState.value.copy(
                    isChiplLoading = false,
                    isChiplPlaying = true,
                    connectionStatus = StationConnectionStatus.CONNECTED,
                    lastMessage = if (wasMovieActive) "Фильм остановлен, память очищена, играет радио" else "Эфир Чипльдук ($quality кбит/с) включен"
                )
            } catch (e: Exception) {
                stopChiplPlaybackMonitor()
                _uiState.value = _uiState.value.copy(
                    isChiplLoading = false,
                    lastMessage = "Ошибка запуска радио: ${e.message}"
                )
            }
        }
    }

    private fun startChiplPlaybackMonitor(streamUrl: String) {
        stopChiplPlaybackMonitor()
        chiplMonitorJob = viewModelScope.launch(Dispatchers.IO) {
            var missCount = 0
            // Даем потоку время на первоначальное подключение и наполнение буфера
            delay(6000)
            while (isActive) {
                delay(4000)
                if (!_uiState.value.isChiplPlaying) break
                val session = readActiveMediaSessionFast()
                if (session != null && session.first == 3) {
                    missCount = 0
                } else {
                    missCount++
                    // Если плеер молчит более 16 секунд (4 проверки подряд), мягко восстанавливаем поток
                    if (missCount >= 4 && _uiState.value.isChiplPlaying) {
                        missCount = 0
                        addLog("Радио 4duk: поток замолчал, сторож автоматически возобновляет воспроизведение...")
                        StationMediaManager.resumeChipl(adbClient, streamUrl)
                    }
                }
            }
        }
    }

    private fun stopChiplPlaybackMonitor() {
        chiplMonitorJob?.cancel()
        chiplMonitorJob = null
    }

    fun pauseChipl() {
        vibrate(40)
        stopChiplPlaybackMonitor()
        _uiState.value = _uiState.value.copy(
            isChiplPlaying = false,
            lastMessage = "Радио Чипльдук приостановлено"
        )
        viewModelScope.launch {
            StationMediaManager.pauseChipl(adbClient)
        }
    }

    fun resumeChipl() {
        launchChipl(_uiState.value.chiplQuality)
    }

    fun stopChipl() {
        vibrate(50)
        stopChiplPlaybackMonitor()
        _uiState.value = _uiState.value.copy(
            isChiplPlaying = false,
            lastMessage = "Радио выключено, экран Алисы"
        )
        launchAlice()
    }

    // ==========================================
    // ЛОГИКА РАЗДЕЛА «YOUTUBE»
    // ==========================================

    fun launchYouTubeInput(rawInput: String, onComplete: ((Boolean) -> Unit)? = null) {
        vibrate(50)
        val text = rawInput.trim()
        if (text.isEmpty()) {
            _uiState.value = _uiState.value.copy(lastMessage = "Введите запрос или ссылку")
            onComplete?.invoke(false)
            return
        }

        saveCurrentPlaybackState()
        stopPlaybackMonitor()
        bufferingJob?.cancel()
        val previousTorrentHash = activeSeriesHash

        val isUrl = text.contains("http://") || text.contains("https://") || text.contains("youtu.be") || text.contains("youtube.com")
        val cmd: String
        val historyItem: YouTubeItem

        if (isUrl) {
            val extractedUrl = extractUrl(text).ifEmpty { text }
            // Если прислано «Поделиться» в формате "Название https://youtu.be/...", берём название из текста
            val textWithoutUrl = text.replace(extractedUrl, "").trim().trim('-', ':', '|', '—')
            val initialTitle = textWithoutUrl.takeIf { it.length >= 2 }
                ?: fallbackYouTubeTitle(extractedUrl)
            cmd = "echo 0 > /data/local/tmp/current_radio_active; am force-stop com.android.htmlviewer; am force-stop ru.yandex.station.saver; am force-stop org.videolan.vlc; am force-stop com.softwinner.fireplayer; (sh /data/local/tmp/quasar_stop_music.sh >/dev/null 2>&1 &); svc power stayon true; input keyevent 224; am start -a android.intent.action.VIEW -d \"$extractedUrl\" -p org.smarttube.stable"
            historyItem = YouTubeItem(
                id = "yt_" + System.currentTimeMillis(),
                title = initialTitle,
                urlOrQuery = extractedUrl,
                isUrl = true
            )
        } else {
            val escaped = text.replace("\"", "\\\"")
            cmd = "echo 0 > /data/local/tmp/current_radio_active; am force-stop com.android.htmlviewer; am force-stop ru.yandex.station.saver; am force-stop org.videolan.vlc; am force-stop com.softwinner.fireplayer; (sh /data/local/tmp/quasar_stop_music.sh >/dev/null 2>&1 &); svc power stayon true; input keyevent 224; am start -a android.intent.action.SEARCH -q \"$escaped\" -p org.smarttube.stable"
            historyItem = YouTubeItem(
                id = "yt_" + System.currentTimeMillis(),
                title = text,
                urlOrQuery = text,
                isUrl = false
            )
        }

        viewModelScope.launch {
            if (!previousTorrentHash.isNullOrBlank()) {
                try { torrServerClient.deleteTorrent(previousTorrentHash) } catch (_: Exception) {}
            }
            try { adbClient.execute("su 0 sh -c 'echo 3 > /proc/sys/vm/drop_caches'") } catch (_: Exception) {}
            val result = adbClient.execute(cmd)
            if (result.isSuccess) {
                youtubeHistoryRepo.addToHistory(historyItem)
                _uiState.value = _uiState.value.copy(
                    connectionStatus = StationConnectionStatus.CONNECTED,
                    youtubeUrlInput = "",
                    youtubeHistory = youtubeHistoryRepo.getHistory(),
                    isPlaying = true,
                    isChiplPlaying = false,
                    lastMessage = if (isUrl) "Видео отправлено на телевизор" else "Поиск «$text» запущен на ТВ"
                )
                onComplete?.invoke(true)
                scheduleYouTubeAutoHide()

                // Подтягиваем реальное название ролика с YouTube для истории
                if (isUrl) {
                    val resolvedTitle = fetchYouTubeTitle(historyItem.urlOrQuery)
                    if (!resolvedTitle.isNullOrBlank()) {
                        youtubeHistoryRepo.addToHistory(historyItem.copy(title = resolvedTitle))
                        _uiState.value = _uiState.value.copy(
                            youtubeHistory = youtubeHistoryRepo.getHistory()
                        )
                    }
                }
            } else {
                _uiState.value = _uiState.value.copy(
                    connectionStatus = StationConnectionStatus.UNAVAILABLE,
                    lastMessage = "Ошибка отправки на Станцию: ${result.exceptionOrNull()?.message}"
                )
                onComplete?.invoke(false)
            }
        }
    }

    fun launchYouTubeHistoryItem(item: YouTubeItem) {
        launchYouTubeInput(item.urlOrQuery)
    }

    fun sendYouTubeUrl(rawUrl: String, onComplete: ((Boolean) -> Unit)? = null) {
        launchYouTubeInput(rawUrl, onComplete)
    }

    fun openSmartTubeSection(section: String) {
        vibrate(35)
        if (section != "menu" && section != "search") {
            saveCurrentPlaybackState()
        }
        val cmd = when (section) {
            "menu" -> "input keyevent 21"
            "search" -> "input keyevent 84"
            else -> "am force-stop org.videolan.vlc; am force-stop com.softwinner.fireplayer; svc power stayon true; input keyevent 224; am start -n org.smarttube.stable/com.liskovsoft.smartyoutubetv2.tv.ui.main.SplashActivity"
        }
        val label = when (section) {
            "menu" -> "Боковое меню"
            "search" -> "Поиск"
            else -> "Главная"
        }
        _uiState.value = _uiState.value.copy(lastMessage = "SmartTube: $label")
        executeCommand(cmd)
    }

    fun bookmarkCurrentYouTubeVideo() {
        vibrate(45)
        viewModelScope.launch {
            val res = adbClient.execute("dumpsys media_session | grep -iE \"description=|metadata\" | head -n 5")
            val raw = res.getOrNull().orEmpty()
            val descMatch = Regex("description=([^,\\n\\r]+)").find(raw)
            val detectedTitle = descMatch?.groupValues?.get(1)?.trim()
                ?.takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) }

            if (detectedTitle != null) {
                val item = YouTubeItem(
                    id = "yt_bm_" + System.currentTimeMillis(),
                    title = "⭐ $detectedTitle",
                    urlOrQuery = detectedTitle,
                    isUrl = false
                )
                youtubeHistoryRepo.addToHistory(item)
                _uiState.value = _uiState.value.copy(
                    youtubeHistory = youtubeHistoryRepo.getHistory(),
                    lastMessage = "Сохранено в закладки: $detectedTitle"
                )
            } else {
                val lastItem = _uiState.value.youtubeHistory.firstOrNull()
                if (lastItem != null) {
                    val cleanTitle = lastItem.title.removePrefix("⭐ ")
                    val bookmarked = lastItem.copy(
                        title = "⭐ $cleanTitle",
                        timestamp = System.currentTimeMillis()
                    )
                    youtubeHistoryRepo.addToHistory(bookmarked)
                    _uiState.value = _uiState.value.copy(
                        youtubeHistory = youtubeHistoryRepo.getHistory(),
                        lastMessage = "Сохранено в закладки: $cleanTitle"
                    )
                } else {
                    _uiState.value = _uiState.value.copy(
                        lastMessage = "Сначала запустите видео, чтобы добавить его в закладки"
                    )
                }
            }
        }
    }

    private fun fallbackYouTubeTitle(url: String): String {
        val idMatch = Regex("(?:youtu\\.be/|v=|shorts/)([A-Za-z0-9_-]{6,})").find(url)
        val vid = idMatch?.groupValues?.get(1)
        return if (!vid.isNullOrBlank()) "Видео YouTube ($vid)" else "Видео YouTube"
    }

    private fun resolveOldYouTubeHistoryTitles() {
        viewModelScope.launch {
            val history = youtubeHistoryRepo.getHistory()
            val toUpdate = history.filter { it.isUrl && it.title.startsWith("http", ignoreCase = true) }
            if (toUpdate.isEmpty()) return@launch
            for (item in toUpdate) {
                val resolved = fetchYouTubeTitle(item.urlOrQuery) ?: fallbackYouTubeTitle(item.urlOrQuery)
                youtubeHistoryRepo.addToHistory(item.copy(title = resolved))
            }
            _uiState.value = _uiState.value.copy(youtubeHistory = youtubeHistoryRepo.getHistory())
        }
    }

    private suspend fun fetchYouTubeTitle(videoUrl: String): String? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val encoded = try {
            java.net.URLEncoder.encode(videoUrl, "UTF-8")
        } catch (_: Exception) {
            return@withContext null
        }
        val endpoints = listOf(
            "https://noembed.com/embed?url=$encoded",
            "https://www.youtube.com/oembed?url=$encoded&format=json"
        )
        for (endpoint in endpoints) {
            var conn: java.net.HttpURLConnection? = null
            try {
                val url = java.net.URL(endpoint)
                conn = (url.openConnection() as java.net.HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 4000
                    readTimeout = 4000
                    setRequestProperty("User-Agent", "Mozilla/5.0")
                }
                if (conn.responseCode in 200..299) {
                    val body = conn.inputStream.bufferedReader().use { it.readText() }
                    val json = org.json.JSONObject(body)
                    val title = json.optString("title").takeIf { it.isNotBlank() }
                    if (title != null) return@withContext title
                }
            } catch (_: Exception) {
            } finally {
                try { conn?.disconnect() } catch (_: Exception) {}
            }
        }
        null
    }

    // ==========================================
    // ЛОГИКА РАЗДЕЛА «КИНОЗАЛ И ТОРРЕНТЫ»
    // ==========================================

    fun setCinemaSearchQuery(query: String) {
        _uiState.value = _uiState.value.copy(cinemaSearchQuery = query)
    }

    fun selectCinemaCategory(category: String) {
        vibrate(18)
        _uiState.value = _uiState.value.copy(selectedCinemaCategory = category)
        when (category) {
            "⭐ Закладки" -> {
                val favs = historyRepo.getFavorites()
                _uiState.value = _uiState.value.copy(cinemaMovies = favs)
            }
            "📌 Смотреть позже" -> {
                val later = historyRepo.getWatchLater()
                _uiState.value = _uiState.value.copy(cinemaMovies = later)
            }
            else -> {
                val hist = historyRepo.getHistory()
                _uiState.value = _uiState.value.copy(cinemaMovies = hist)
            }
        }
    }

    fun searchCinema(query: String) {
        vibrate(30)
        val q = query.trim()
        if (q.startsWith("magnet:?", ignoreCase = true)) {
            playMagnetUrl(q)
            return
        }
        val pool = (historyRepo.getHistory() + historyRepo.getFavorites()).distinctBy { it.id }
        val results = if (q.isBlank()) {
            historyRepo.getHistory()
        } else {
            val words = q.lowercase().split("\\s+".toRegex()).filter { it.isNotBlank() }
            pool.filter { m ->
                val text = "${m.title} ${m.description}".lowercase()
                words.all { text.contains(it) }
            }
        }
        _uiState.value = _uiState.value.copy(
            cinemaMovies = results,
            isCinemaLoading = false,
            cinemaStatusMessage = if (results.isEmpty() && q.isNotBlank()) {
                "В истории не найдено. Для поиска новых раздач откройте «Подборки»."
            } else null
        )
    }

    // Запуск фильма на Станции через TorrServer Silo и ADB
    fun playMovieOnStation(movie: MovieItem) {
        vibrate(60)
        setAppScreen(AppScreen.CINEMA)
        viewModelScope.launch {
            val enrichedMagnet = RuTrackerCollections.appendDefaultTrackers(movie.magnetUrl)
            val targetMovie = movie.copy(magnetUrl = enrichedMagnet)

            _uiState.value = _uiState.value.copy(
                isCinemaLoading = true,
                cinemaStatusMessage = "Подготовка «${targetMovie.title}»...",
                lastMessage = "Подготовка «${targetMovie.title}»..."
            )
            historyRepo.addToHistory(targetMovie)
            if (_uiState.value.selectedCinemaCategory == "🕒 История") {
                _uiState.value = _uiState.value.copy(cinemaMovies = historyRepo.getHistory())
            }

            // 0. Убеждаемся, что TorrServer запущен на Станции
            if (!ensureTorrServerRunning(notifyIfStarted = true)) {
                val errMsg = "TorrServer на Станции (${_uiState.value.ip}) не отвечает"
                _uiState.value = _uiState.value.copy(
                    isCinemaLoading = false,
                    cinemaStatusMessage = errMsg,
                    lastMessage = errMsg
                )
                return@launch
            }

            // Если это сохраненный топик RuTracker (из Витрины или браузера), скачиваем и запускаем с авторизацией
            val directTopicId = if (targetMovie.magnetUrl.startsWith("rutracker_topic_")) {
                targetMovie.magnetUrl.removePrefix("rutracker_topic_").toLongOrNull()
            } else {
                null
            }
            val urlTopicId = Regex("[?&]t=(\\d+)").find(targetMovie.magnetUrl)?.groupValues?.get(1)?.toLongOrNull()
            val topicId = directTopicId ?: if (
                urlTopicId != null &&
                (targetMovie.magnetUrl.contains("dl.php") ||
                    targetMovie.magnetUrl.contains("viewtopic.php") ||
                    targetMovie.magnetUrl.contains("rutracker", ignoreCase = true))
            ) {
                urlTopicId
            } else {
                null
            }
            if (topicId != null) {
                val baseFromUrl = if (targetMovie.magnetUrl.startsWith("http", ignoreCase = true)) {
                    targetMovie.magnetUrl
                } else {
                    null
                }
                playRuTrackerTopic(topicId, targetMovie.title, baseFromUrl)
                return@launch
            }

            // Если у фильма из встроенного каталога нет magnet-ссылки, ищем раздачу автоматически
            val effectiveMovie = if (targetMovie.magnetUrl.isBlank()) {
                _uiState.value = _uiState.value.copy(
                    cinemaStatusMessage = "Поиск раздачи для «${targetMovie.title}»...",
                    lastMessage = "Поиск раздачи для «${targetMovie.title}»..."
                )
                val releases = TorrentSearchService.searchReleases(
                    movieTitle = targetMovie.title,
                    originalTitle = "",
                    year = targetMovie.year
                )
                val bestRelease = releases.firstOrNull { it.magnetUrl.isNotBlank() }
                if (bestRelease == null) {
                    val errMsg = "Для «${targetMovie.title}» не найдена ссылка на раздачу"
                    _uiState.value = _uiState.value.copy(
                        isCinemaLoading = false,
                        cinemaStatusMessage = errMsg,
                        lastMessage = errMsg
                    )
                    return@launch
                }
                val resolvedMagnet = RuTrackerCollections.appendDefaultTrackers(bestRelease.magnetUrl)
                targetMovie.copy(magnetUrl = resolvedMagnet)
            } else {
                targetMovie
            }

            // 1. Отправляем в TorrServer Silo на Станции
            addLog("addTorrent: ${effectiveMovie.title}")
            val addResult = torrServerClient.addTorrent(effectiveMovie.magnetUrl, effectiveMovie.title)
            val torrentHash = addResult.getOrNull()

            if (torrentHash.isNullOrBlank()) {
                val errDetail = addResult.exceptionOrNull()?.let { "${it.javaClass.simpleName}: ${it.message}" } ?: "пустой ответ"
                addLog("addTorrent FAIL: $errDetail")
                val errMsg = "Ошибка TorrServer: $errDetail"
                _uiState.value = _uiState.value.copy(
                    isCinemaLoading = false,
                    cinemaStatusMessage = errMsg,
                    lastMessage = errMsg
                )
                return@launch
            }
            addLog("addTorrent OK: hash=$torrentHash")

            prepareAndPlayTorrent(torrentHash, effectiveMovie)
        }
    }

    fun playMagnetUrl(magnetUrl: String) {
        val enriched = RuTrackerCollections.appendDefaultTrackers(magnetUrl)
        val parsedName = RuTrackerCollections.extractDisplayNameFromMagnet(enriched)
            .ifBlank { "Фильм из Magnet ссылки" }
        val movie = MovieItem(
            id = "magnet_" + System.currentTimeMillis(),
            title = parsedName,
            quality = "HD",
            size = "Онлайн",
            seeds = 100,
            magnetUrl = enriched,
            category = "Вставка",
            description = "Запуск по ссылке"
        )
        playMovieOnStation(movie)
    }

    // Загрузка .torrent файла со смартфона на Станцию в TorrServer Silo
    fun uploadTorrentFileAndPlay(fileBytes: ByteArray, fileName: String) {
        vibrate(50)
        setAppScreen(AppScreen.CINEMA)
        viewModelScope.launch {
            if (fileBytes.isEmpty()) {
                showMessage("Выбранный файл пуст")
                return@launch
            }
            val cleanName = fileName.removeSuffix(".torrent").ifBlank { "Торрент-файл" }
            _uiState.value = _uiState.value.copy(
                isCinemaLoading = true,
                cinemaStatusMessage = "Запуск TorrServer и загрузка «$cleanName»...",
                lastMessage = "Загрузка торрент-файла на Станцию..."
            )
            if (!ensureTorrServerRunning(notifyIfStarted = true)) {
                val errMsg = "TorrServer на Станции (${_uiState.value.ip}) не отвечает"
                _uiState.value = _uiState.value.copy(
                    isCinemaLoading = false,
                    cinemaStatusMessage = errMsg,
                    lastMessage = errMsg
                )
                return@launch
            }
            addLog("uploadTorrentFile: name=$fileName, size=${fileBytes.size} байт, url=http://${_uiState.value.ip}:${_uiState.value.torrServerPort}/api/torrents")
            val uploadResult = torrServerClient.uploadTorrentFile(fileBytes, fileName)
            val uploadedInfo = uploadResult.getOrNull()
            val torrentHash = uploadedInfo?.hash

            if (torrentHash.isNullOrBlank()) {
                val errDetail = uploadResult.exceptionOrNull()?.let { "${it.javaClass.simpleName}: ${it.message}" } ?: "нет ответа"
                addLog("uploadTorrentFile FAIL: $errDetail")
                val errMsg = "Ошибка загрузки торрента: $errDetail"
                _uiState.value = _uiState.value.copy(
                    isCinemaLoading = false,
                    cinemaStatusMessage = errMsg,
                    lastMessage = errMsg
                )
                return@launch
            }
            addLog("uploadTorrentFile OK: hash=$torrentHash, name=${uploadedInfo.name}")

            val isForumPageTitle = cleanName.startsWith("rutracker_") ||
                cleanName.startsWith("movie_") ||
                cleanName.contains("[стр.", ignoreCase = true) ||
                cleanName.contains("форум", ignoreCase = true)
            val displayTitle = if (isForumPageTitle) {
                uploadedInfo.name.ifBlank { cleanName }
            } else {
                cleanName
            }
            val sizeText = when {
                uploadedInfo.sizeBytes >= 1024L * 1024L * 1024L ->
                    String.format(java.util.Locale.US, "%.2f ГБ", uploadedInfo.sizeBytes / (1024.0 * 1024.0 * 1024.0))
                uploadedInfo.sizeBytes >= 1024L * 1024L ->
                    String.format(java.util.Locale.US, "%.0f МБ", uploadedInfo.sizeBytes / (1024.0 * 1024.0))
                else -> "Файл"
            }

            val magnetLink = RuTrackerCollections.buildMagnetWithTrackers(torrentHash, displayTitle)
            val movie = MovieItem(
                id = "torrent_${torrentHash.lowercase()}",
                title = displayTitle,
                quality = "HD",
                size = sizeText,
                seeds = 100,
                magnetUrl = magnetLink,
                category = "Загруженные",
                description = "Загружено из файла $fileName"
            )
            historyRepo.addToHistory(movie)

            _uiState.value = _uiState.value.copy(
                selectedCinemaCategory = "🕒 История",
                cinemaMovies = historyRepo.getHistory()
            )

            prepareAndPlayTorrent(torrentHash, movie)
        }
    }

    // Единый умный пайплайн: ожидание списка файлов -> выбор серии (если их несколько) -> реальная буферизация -> запуск плеера
    private suspend fun prepareAndPlayTorrent(torrentHash: String, movie: MovieItem) {
        if (torrentHash.isNotBlank()) {
            dismissedHistoryHashes.remove(torrentHash.lowercase())
        }
        // Мгновенная остановка радио/старого фильма, очистка памяти/диска
        val previousHash = activeSeriesHash
        viewModelScope.launch(Dispatchers.IO) {
            try {
                adbClient.execute("echo 0 > /data/local/tmp/current_radio_active; am force-stop com.android.htmlviewer; am force-stop ru.yandex.station.saver; am force-stop org.smarttube.stable; input keyevent 127; input keyevent 86; (sh /data/local/tmp/quasar_stop_music.sh) >/dev/null 2>&1 &")
                adbClient.execute("su 0 sh -c 'echo 3 > /proc/sys/vm/drop_caches'")
                if (!previousHash.isNullOrBlank() && previousHash != torrentHash) {
                    torrServerClient.deleteTorrent(previousHash)
                }
            } catch (_: Exception) {}
        }

        _uiState.value = _uiState.value.copy(
            isChiplPlaying = false,
            isCinemaLoading = true,
            cinemaStatusMessage = "Ожидание ответа от пиров и списка файлов...",
            lastMessage = "Поиск файлов раздачи..."
        )
        torrServerClient.wakeTorrent(torrentHash)
        val videoFiles = torrServerClient.waitForVideoFiles(torrentHash, maxWaitSec = 15)
        addLog("waitForVideoFiles($torrentHash): найдено ${videoFiles.size} файлов")

        if (videoFiles.isEmpty()) {
            val errMsg = "Не удалось найти раздачу (нет пиров)"
            _uiState.value = _uiState.value.copy(
                isCinemaLoading = false,
                cinemaStatusMessage = errMsg,
                lastMessage = errMsg,
                pendingPeerRetry = PendingPeerRetry(torrentHash = torrentHash, movie = movie)
            )
            return
        }

        if (videoFiles.size > 1) {
            activeSeriesHash = torrentHash
            activeSeriesMovie = movie
            activeSeriesFiles = videoFiles
            val saved = historyRepo.getLastProgressForTorrent(torrentHash)
            val isMusic = videoFiles.firstOrNull()?.isAudio == true
            val countLabel = if (isMusic) "треков" else "серий/файлов"
            _uiState.value = _uiState.value.copy(
                isCinemaLoading = false,
                cinemaStatusMessage = "Найдено $countLabel: ${videoFiles.size}. Выберите нужный.",
                pendingEpisodeSelection = PendingEpisodeSelection(
                    torrentHash = torrentHash,
                    movie = movie,
                    files = videoFiles,
                    lastFileId = saved?.fileId ?: -1,
                    lastPositionSec = saved?.positionSec ?: 0L
                )
            )
            return
        }

        activeSeriesHash = torrentHash
        activeSeriesMovie = movie
        activeSeriesFiles = videoFiles
        activeSeriesIndex = 0
        bufferAndLaunchFile(torrentHash, videoFiles.first(), movie)
    }

    fun selectEpisodeAndPlay(file: TorrentVideoFile) {
        val pending = _uiState.value.pendingEpisodeSelection ?: return
        vibrate(40)
        activeSeriesHash = pending.torrentHash
        activeSeriesMovie = pending.movie
        activeSeriesFiles = pending.files
        activeSeriesIndex = pending.files.indexOfFirst { it.id == file.id }.coerceAtLeast(0)
        _uiState.value = _uiState.value.copy(
            pendingEpisodeSelection = null,
            isCinemaLoading = true
        )
        viewModelScope.launch {
            bufferAndLaunchFile(pending.torrentHash, file, pending.movie)
        }
    }

    fun dismissEpisodeSelection() {
        _uiState.value = _uiState.value.copy(
            pendingEpisodeSelection = null,
            isCinemaLoading = false,
            cinemaStatusMessage = null
        )
    }

    fun retryPeerSearch() {
        val pending = _uiState.value.pendingPeerRetry ?: return
        vibrate(35)
        _uiState.value = _uiState.value.copy(pendingPeerRetry = null)
        viewModelScope.launch {
            prepareAndPlayTorrent(pending.torrentHash, pending.movie)
        }
    }

    fun dismissPeerRetry() {
        _uiState.value = _uiState.value.copy(
            pendingPeerRetry = null,
            isCinemaLoading = false,
            cinemaStatusMessage = "Запуск отменён"
        )
    }

    fun playNextEpisode() {
        vibrate(35)
        val hash = activeSeriesHash ?: return
        val movie = activeSeriesMovie ?: return
        val isAudio = activeSeriesFiles.firstOrNull()?.isAudio == true
        val itemLabel = if (isAudio) "трек" else "серия"
        if (activeSeriesIndex + 1 >= activeSeriesFiles.size) {
            showMessage("Это последний $itemLabel в списке")
            return
        }
        activeSeriesIndex++
        val nextFile = activeSeriesFiles[activeSeriesIndex]
        addLog("Переключение на следующий $itemLabel: ${nextFile.name}")
        viewModelScope.launch {
            bufferAndLaunchFile(hash, nextFile, movie)
        }
    }

    fun playPreviousEpisode() {
        vibrate(35)
        val hash = activeSeriesHash ?: return
        val movie = activeSeriesMovie ?: return
        val isAudio = activeSeriesFiles.firstOrNull()?.isAudio == true
        val itemLabel = if (isAudio) "трек" else "серия"
        if (activeSeriesIndex - 1 < 0) {
            showMessage("Это первый $itemLabel в списке")
            return
        }
        activeSeriesIndex--
        val prevFile = activeSeriesFiles[activeSeriesIndex]
        addLog("Переключение на предыдущий $itemLabel: ${prevFile.name}")
        viewModelScope.launch {
            bufferAndLaunchFile(hash, prevFile, movie)
        }
    }

    private fun stopPlaybackMonitor() {
        playbackMonitorJob?.cancel()
        playbackMonitorJob = null
    }

    // Быстрое и легкое чтение активной медиасессии на ТВ (VLC, SmartTube, YouTube и др.):
    // (state, positionMs) где state: 3 = PLAYING, 2 = PAUSED, 6 = BUFFERING
    private suspend fun readActiveMediaSessionFast(): Pair<Int, Long>? {
        val res = adbClient.execute("dumpsys media_session")
        if (!res.isSuccess) return null
        val out = res.getOrNull().orEmpty()
        if (out.isEmpty()) return null

        // 1. Приоритетно проверяем VLC (основной плеер фильмов и сериалов)
        val vlcIdx = out.indexOf("org.videolan.vlc")
        if (vlcIdx >= 0) {
            val chunk = out.substring(vlcIdx, minOf(out.length, vlcIdx + 3000))
            val m = Regex("state=PlaybackState \\{state=(\\d+), position=(\\d+)").find(chunk)
            if (m != null) {
                return m.groupValues[1].toInt() to m.groupValues[2].toLong()
            }
        }

        // 2. Проверяем SmartTube / YouTube
        val stIdx = out.indexOf("com.liskovsoft.smarttubetv").takeIf { it >= 0 }
            ?: out.indexOf("com.google.android.youtube.tv").takeIf { it >= 0 }
        if (stIdx != null && stIdx >= 0) {
            val chunk = out.substring(stIdx, minOf(out.length, stIdx + 3000))
            val m = Regex("state=PlaybackState \\{state=(\\d+), position=(\\d+)").find(chunk)
            if (m != null) {
                return m.groupValues[1].toInt() to m.groupValues[2].toLong()
            }
        }

        // 3. Универсальный поиск любой активной медиасессии со state=3 (playing) или state=2 (paused)
        val matches = Regex("state=PlaybackState \\{state=(\\d+), position=(\\d+)").findAll(out)
        for (m in matches) {
            val state = m.groupValues[1].toInt()
            if (state == 3 || state == 2 || state == 6) {
                return state to m.groupValues[2].toLong()
            }
        }

        return null
    }

    private suspend fun readVlcSession(): Pair<Int, Long>? = readActiveMediaSessionFast()

    private fun startPlaybackMonitor(torrentHash: String, file: TorrentVideoFile, movie: MovieItem) {
        stopPlaybackMonitor()
        playbackMonitorJob = viewModelScope.launch {
            var checks = 0
            var endHits = 0
            val isAudioFile = file.isAudio
            // Оценка длительности аудиофайла по размеру (FLAC ~120 КБ/с, MP3 ~40 КБ/с)
            val estimatedDurationSec = if (isAudioFile && file.sizeBytes > 0) {
                val lower = file.name.lowercase()
                val bytesPerSec = if (lower.endsWith(".flac") || lower.endsWith(".wav") || lower.endsWith(".ape")) 120 * 1024L else 40 * 1024L
                (file.sizeBytes / bytesPerSec).coerceIn(45L, 3600L)
            } else 0L

            while (isActive) {
                delay(5000)
                checks++
                val session = readVlcSession()
                if (session != null && (session.first == 3 || session.first == 2 || session.first == 6)) {
                    // Реальная позиция из VLC: запоминаем точно
                    endHits = 0
                    isPlaybackPaused = session.first == 2
                    activePositionSec = session.second / 1000L
                    val liveStats = torrServerClient.getActiveTorrentStats()
                    val isRecentAction = (System.currentTimeMillis() - lastUserActionTime < 3500L)
                    _uiState.value = _uiState.value.copy(
                        activePlaybackSec = activePositionSec,
                        isPlaying = if (isRecentAction) _uiState.value.isPlaying else (session.first == 3),
                        torrServerLiveStats = liveStats
                    )
                    historyRepo.savePlaybackProgress(torrentHash, file.id, file.name, activePositionSec)
                } else {
                    if (session == null && !isPlaybackPaused) {
                        activePositionSec += 5L
                        val liveStats = torrServerClient.getActiveTorrentStats()
                        _uiState.value = _uiState.value.copy(
                            activePlaybackSec = activePositionSec,
                            torrServerLiveStats = liveStats
                        )
                        historyRepo.savePlaybackProgress(torrentHash, file.id, file.name, activePositionSec)
                    }

                    if (activeSeriesFiles.size > 1) {
                        val psRes = adbClient.execute("ps | grep -i vlc")
                        val vlcRunning = psRes.getOrNull().orEmpty().contains("vlc")

                        val stopped = session != null && (session.first == 0 || session.first == 1)
                        val gone = !vlcRunning

                        // Автопереключение:
                        // Для музыки не переключаем на первых секундах ни в коем случае,
                        // только если плеер реально завершил работу (gone) или трек доиграл до расчетного конца
                        val canTriggerEnd = if (isAudioFile) {
                            if (gone && checks >= 4) {
                                true
                            } else if (stopped && (activePositionSec >= (estimatedDurationSec * 0.85).toLong() || checks >= 24)) {
                                true
                            } else {
                                false
                            }
                        } else {
                            checks >= 12 && (stopped || gone)
                        }

                        if (canTriggerEnd) endHits++ else endHits = 0
                        if (endHits >= 2) {
                            val label = if (isAudioFile) "трек" else "серию"
                            addLog("Плеер завершил $label ${file.name}")
                            if (activeSeriesIndex + 1 < activeSeriesFiles.size) {
                                historyRepo.savePlaybackProgress(torrentHash, file.id, file.name, 0L)
                                playNextEpisode()
                            } else {
                                stopPlaybackMonitor()
                            }
                            break
                        }
                    }
                }
            }
        }
    }
    private fun formatSeconds(totalSec: Long): String {
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) String.format(java.util.Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(java.util.Locale.US, "%02d:%02d", m, s)
    }

    fun setTargetBufferMb(mb: Int) {
        vibrate(20)
        targetBufferBytes = mb * 1024 * 1024L
        if (_uiState.value.bufferingStatus.isVisible) {
            _uiState.value = _uiState.value.copy(
                bufferingStatus = _uiState.value.bufferingStatus.copy(targetBytes = targetBufferBytes)
            )
        }
    }

    fun continueBuffering() {
        vibrate(30)
        userRequestedContinue = true
        _uiState.value = _uiState.value.copy(
            bufferingStatus = _uiState.value.bufferingStatus.copy(isSlowWarning = false)
        )
    }

    fun launchNowFromBuffer() {
        vibrate(40)
        val status = _uiState.value.bufferingStatus
        val movie = status.movie
        val file = status.file
        if (movie != null && file != null) {
            bufferingJob?.cancel()
            viewModelScope.launch {
                launchVlcPlayerDirect(status.torrentHash, file, movie)
            }
        }
    }

    fun cancelBuffering() {
        vibrate(25)
        bufferingJob?.cancel()
        _uiState.value = _uiState.value.copy(
            bufferingStatus = BufferingStatus(),
            isCinemaLoading = false,
            cinemaStatusMessage = "Запуск отменён"
        )
    }

    private suspend fun bufferAndLaunchFile(torrentHash: String, file: TorrentVideoFile, movie: MovieItem) {
        stopPlaybackMonitor()
        bufferingJob?.cancel()
        userRequestedContinue = false

        // Для музыки целевой буфер уменьшен (2 МБ), чтобы трек стартовал мгновенно
        val actualTargetBytes = if (file.isAudio) {
            minOf(2 * 1024 * 1024L, if (file.sizeBytes > 0) file.sizeBytes / 4 else targetBufferBytes)
        } else {
            targetBufferBytes
        }

        _uiState.value = _uiState.value.copy(
            isCinemaLoading = true,
            bufferingStatus = BufferingStatus(
                isVisible = true,
                title = movie.title,
                fileName = file.name,
                torrentHash = torrentHash,
                fileId = file.id,
                currentBytes = 0L,
                targetBytes = actualTargetBytes,
                isSlowWarning = false,
                movie = movie,
                file = file
            ),
            cinemaStatusMessage = "Буферизация «${file.name}»..."
        )

        torrServerClient.wakeTorrent(torrentHash)
        torrServerClient.preloadFile(torrentHash, file.id)

        bufferingJob = viewModelScope.launch {
            val startTime = System.currentTimeMillis()
            var lastKeepAliveTime = startTime
            var lastCacheResetRecoveryTime = 0L
            var maxFilledSeen = 0L
            var nearFullZeroSpeedSince = 0L
            var warningShown = false

            while (isActive) {
                val currentTargetBytes = if (file.isAudio) actualTargetBytes else targetBufferBytes
                val filled = torrServerClient.getCacheFilled(torrentHash)
                val liveStats = torrServerClient.getActiveTorrentStats()
                val now = System.currentTimeMillis()

                if (filled > maxFilledSeen) {
                    maxFilledSeen = filled
                }

                // TorrServer Silo усыпляет сессию и очищает RAM-кэш через 60с без активности,
                // поэтому поддерживаем сессию активной каждые 15с и восстанавливаем при сбросе кэша в 0
                val cacheDroppedToZero = maxFilledSeen > 512 * 1024L && filled == 0L && (now - lastCacheResetRecoveryTime > 3000L)
                if (cacheDroppedToZero || (now - lastKeepAliveTime > 15000L)) {
                    lastKeepAliveTime = now
                    if (cacheDroppedToZero) {
                        lastCacheResetRecoveryTime = now
                        addLog("Кэш торрента сбросился на 0 (было $maxFilledSeen байт), перезапуск preload...")
                    }
                    torrServerClient.wakeTorrent(torrentHash)
                    torrServerClient.preloadFile(torrentHash, file.id)
                }

                val elapsed = now - startTime
                // Если прошло более 22 секунд, буфер еще не набран и пользователь еще не подтверждал продолжение
                if (elapsed > 22000L && filled < currentTargetBytes && !userRequestedContinue && !warningShown) {
                    warningShown = true
                    _uiState.value = _uiState.value.copy(
                        bufferingStatus = _uiState.value.bufferingStatus.copy(
                            currentBytes = filled,
                            targetBytes = currentTargetBytes,
                            downloadSpeedBytes = liveStats?.downloadSpeedBytes ?: 0L,
                            activePeers = liveStats?.activePeers ?: 0,
                            totalPeers = liveStats?.totalPeers ?: 0,
                            isSlowWarning = true
                        )
                    )
                } else {
                    _uiState.value = _uiState.value.copy(
                        bufferingStatus = _uiState.value.bufferingStatus.copy(
                            currentBytes = filled,
                            targetBytes = currentTargetBytes,
                            downloadSpeedBytes = liveStats?.downloadSpeedBytes ?: 0L,
                            activePeers = liveStats?.activePeers ?: 0,
                            totalPeers = liveStats?.totalPeers ?: 0,
                            isSlowWarning = if (userRequestedContinue) false else _uiState.value.bufferingStatus.isSlowWarning
                        )
                    )
                }

                val speed = liveStats?.downloadSpeedBytes ?: 0L
                val isNearFull = filled >= (currentTargetBytes * 0.98).toLong()
                if (isNearFull && speed == 0L) {
                    if (nearFullZeroSpeedSince == 0L) nearFullZeroSpeedSince = now
                } else {
                    nearFullZeroSpeedSince = 0L
                }

                if (filled >= currentTargetBytes || (nearFullZeroSpeedSince > 0L && now - nearFullZeroSpeedSince >= 2000L)) {
                    addLog("Буфер успешно набран: $filled байт (цель: $currentTargetBytes байт)")
                    break
                }

                delay(500)
            }

            launchVlcPlayerDirect(torrentHash, file, movie)
        }
    }

    private suspend fun launchVlcPlayerDirect(torrentHash: String, file: TorrentVideoFile, movie: MovieItem) {
        _uiState.value = _uiState.value.copy(
            bufferingStatus = BufferingStatus(),
            isChiplPlaying = false,
            cinemaStatusMessage = "Запуск «${file.name}» на телевизоре..."
        )

        val savedPosSec = historyRepo.getFilePositionSec(torrentHash, file.id)
        val posExtra = if (savedPosSec > 15L) "--ei position ${savedPosSec * 1000L} " else ""
        val cacheExtra = "--ei network-caching 15000 --es extra_network_caching 15000 "
        val streamUrl = torrServerClient.getStreamUrl(torrentHash, file.id)

        // Запуск VLC плеера напрямую: для аудио передаем audio/*, для видео video/*
        val mimeType = if (file.isAudio) "audio/*" else "video/*"
        val adbCmd = "(svc power stayon true; echo 0 > /data/local/tmp/current_radio_active; settings put secure screensaver_enabled 0; settings put secure enabled_accessibility_services ''; settings put secure accessibility_enabled 0; input keyevent 224) >/dev/null 2>&1 & " +
            "am start -n org.videolan.vlc/.StartActivity -a android.intent.action.VIEW -d \"$streamUrl\" -t \"$mimeType\" $posExtra$cacheExtra"
        var adbResult = adbClient.execute(adbCmd)

        if (!adbResult.isSuccess) {
            adbResult = adbClient.execute("am start -a android.intent.action.VIEW -d \"$streamUrl\" -t \"$mimeType\" -p org.videolan.vlc $posExtra$cacheExtra")
        }

        if (adbResult.isSuccess) {
            val out = adbResult.getOrNull().orEmpty()
            addLog("ADB launch OK: ${file.name} (${out.take(80)})")
            activePositionSec = savedPosSec
            isPlaybackPaused = false
            historyRepo.savePlaybackProgress(torrentHash, file.id, file.name, savedPosSec)

            // Сохраняем маркер активной серии на Станцию для голосового демона
            viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                try {
                    val safeName = file.name.replace("'", "").replace("\"", "")
                    val jsonMarker = "{\\\"hash\\\":\\\"$torrentHash\\\",\\\"fileId\\\":${file.id},\\\"fileName\\\":\\\"$safeName\\\",\\\"time\\\":${System.currentTimeMillis()}}"
                    adbClient.execute("echo '$jsonMarker' > /data/local/tmp/current_playing_torrent.json; chmod 777 /data/local/tmp/current_playing_torrent.json")
                } catch (_: Exception) {}
            }
            val updatedMovie = movie.copy(
                description = if (savedPosSec > 15L) "Продолжить с ${formatSeconds(savedPosSec)} • ${file.name}" else file.name
            )
            historyRepo.addToHistory(updatedMovie)

            val okMsg = if (savedPosSec > 15L) {
                "«${file.name}» запущено (с ${formatSeconds(savedPosSec)})!"
            } else {
                "«${file.name}» запущено на телевизоре!"
            }
            val hasMultipleEpisodes = activeSeriesFiles.size > 1
            val epName = if (hasMultipleEpisodes) file.name else null
            val canNext = hasMultipleEpisodes && (activeSeriesIndex + 1 < activeSeriesFiles.size)
            val canPrev = hasMultipleEpisodes && (activeSeriesIndex - 1 >= 0)

            _uiState.value = _uiState.value.copy(
                isCinemaLoading = false,
                activeMoviePlaying = updatedMovie.copy(title = file.name, magnetUrl = streamUrl),
                activePlaybackSec = savedPosSec,
                isPlaying = true,
                hasSeries = hasMultipleEpisodes,
                currentEpisodeTitle = epName,
                hasNextEpisode = canNext,
                hasPrevEpisode = canPrev,
                cinemaMovies = if (_uiState.value.selectedCinemaCategory == "🕒 История") historyRepo.getHistory() else _uiState.value.cinemaMovies,
                cinemaStatusMessage = okMsg,
                lastMessage = okMsg
            )
            startPlaybackMonitor(torrentHash, file, movie)
        } else {
            val adbErr = adbResult.exceptionOrNull()?.message ?: "неизвестно"
            addLog("ADB launch FAIL: $adbErr")
            val errMsg = "Ошибка запуска плеера: $adbErr"
            _uiState.value = _uiState.value.copy(
                isCinemaLoading = false,
                cinemaStatusMessage = errMsg,
                lastMessage = errMsg
            )
        }
    }

    // Пауза, буферизация кэша торрента и возобновление / нормализация
    fun normalizeAndBuffering() {
        vibrate(45)
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(
                isCinemaLoading = true,
                lastMessage = "Пауза: наполнение буфера торрента..."
            )
            // 1. Ставим плеер на паузу
            executeCommand("media dispatch pause")

            // 2. Будим торрент и запрашиваем наполнение кэша для точного fileId
            val activeMovie = _uiState.value.activeMoviePlaying
            var activeHash: String? = null
            if (activeMovie != null) {
                val hash = torrServerClient.extractHashFromMagnet(activeMovie.magnetUrl)
                    ?: if (activeMovie.magnetUrl.contains("/stream/")) {
                        activeMovie.magnetUrl.substringAfter("/stream/").substringBefore("/")
                    } else null
                val exactFileId = if (activeMovie.magnetUrl.contains("/stream/")) {
                    activeMovie.magnetUrl.substringAfter("/stream/").substringAfter("/", "0").toIntOrNull() ?: 0
                } else 0

                if (!hash.isNullOrBlank()) {
                    activeHash = hash
                    torrServerClient.wakeTorrent(hash)
                    torrServerClient.preloadFile(hash, exactFileId)
                }
            }

            // 3. Ожидаем реальное наполнение буфера
            if (activeHash != null) {
                torrServerClient.waitForBuffer(activeHash, minBytes = 1536 * 1024L, maxWaitMs = 8000L)
            } else {
                delay(3000)
            }

            // 4. Проверяем / перезапускаем плеер, если он вылетел
            if (activeMovie != null && activeMovie.magnetUrl.startsWith("http")) {
                val streamUrl = activeMovie.magnetUrl
                val adbCmd = "am start -n org.videolan.vlc/.StartActivity -a android.intent.action.VIEW -d \"$streamUrl\" -t \"video/*\""
                adbClient.execute(adbCmd)
            } else {
                executeCommand("media dispatch play")
            }

            _uiState.value = _uiState.value.copy(
                isCinemaLoading = false,
                lastMessage = "Буфер пополнен, воспроизведение продолжено"
            )
        }
    }

    fun toggleFavoriteMovie(movie: MovieItem) {
        vibrate(25)
        val isFav = historyRepo.toggleFavorite(movie)
        _uiState.value = _uiState.value.copy(
            lastMessage = if (isFav) "Добавлено в закладки" else "Удалено из закладок"
        )
    }

    fun isFavoriteMovie(movieId: String): Boolean {
        return historyRepo.isFavorite(movieId)
    }

    fun stopCinemaAndReturnAlice(cleanMemory: Boolean = true) {
        vibrate(50)
        _uiState.value = _uiState.value.copy(
            activeMoviePlaying = null,
            hasSeries = false,
            currentEpisodeTitle = null,
            hasNextEpisode = false,
            hasPrevEpisode = false,
            isPlaying = false
        )
        launchAlice()
        if (cleanMemory) {
            cleanStationMemory()
        }
    }

    // Быстрая очистка кэша и оперативной памяти Станции (1 клик)
    fun cleanStationMemory() {
        vibrate(40)
        _uiState.value = _uiState.value.copy(
            isCleaningMemory = true,
            lastMessage = "🧹 Очистка памяти Станции..."
        )
        viewModelScope.launch {
            try {
                // Сброс дискового кэша ядра Linux и освобождение неиспользуемых фоновых процессов
                val cleanCmd = "su 0 sh -c 'sync; echo 3 > /proc/sys/vm/drop_caches; am kill-all'; cat /proc/meminfo"
                val res = adbClient.execute(cleanCmd)
                var freeMb = 0
                if (res.isSuccess) {
                    val output = res.getOrNull().orEmpty()
                    val memFreeLine = output.lines().firstOrNull { it.startsWith("MemFree:") }
                    if (memFreeLine != null) {
                        val kb = memFreeLine.replace("MemFree:", "").replace("kB", "").trim().toIntOrNull() ?: 0
                        freeMb = kb / 1024
                    }
                }
                val msg = if (freeMb > 0) {
                    "🧹 Память Станции очищена: свободно $freeMb МБ"
                } else {
                    "🧹 Память Станции успешно очищена!"
                }
                _uiState.value = _uiState.value.copy(
                    isCleaningMemory = false,
                    lastMessage = msg
                )
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    isCleaningMemory = false,
                    lastMessage = "Ошибка очистки памяти: ${e.message}"
                )
            }
        }
    }

    fun clearLastMessage() {
        _uiState.value = _uiState.value.copy(lastMessage = null)
    }

    fun saveLastRutrackerUrl(url: String) {
        if (url.startsWith("http") && !url.contains("dl.php")) {
            prefs.lastRutrackerUrl = url
        }
    }

    fun getLastRutrackerUrl(): String {
        return prefs.lastRutrackerUrl
    }

    fun openRuTrackerTopicInBrowser(topicId: Long) {
        val cleanBase = RuTrackerScraper.getCleanBaseUrl(getLastRutrackerUrl())
        val topicUrl = "$cleanBase/viewtopic.php?t=$topicId"
        saveLastRutrackerUrl(topicUrl)
        dismissMovieReleases()
        _uiState.value = _uiState.value.copy(pendingBrowserUrl = topicUrl)
        setAppScreen(AppScreen.COLLECTIONS)
        addLog("RuTracker: открыта титульная страница темы $topicId")
    }

    fun consumePendingBrowserUrl(): String? {
        val url = _uiState.value.pendingBrowserUrl
        if (url != null) {
            _uiState.value = _uiState.value.copy(pendingBrowserUrl = null)
        }
        return url
    }

    private fun cleanRuTrackerBrowserTitle(pageTitle: String, targetUrl: String): String {
        var clean = pageTitle.trim()
        if (clean.contains(" :: ")) {
            clean = clean.substringBefore(" :: ").trim()
        }
        clean = clean.replace(Regex("""\s*::\s*RuTracker\.org.*""", RegexOption.IGNORE_CASE), "").trim()
        clean = clean.replace(Regex("""\s*-\s*RuTracker\.org.*""", RegexOption.IGNORE_CASE), "").trim()
        clean = clean.replace(Regex("""\s*\[\s*RuTracker\.org\s*\]""", RegexOption.IGNORE_CASE), "").trim()

        if (clean.isBlank() || clean.equals("RuTracker.org", ignoreCase = true) || clean.equals("RuTracker", ignoreCase = true)) {
            val topicId = Regex("[?&]t=(\\d+)").find(targetUrl)?.groupValues?.get(1)
            return if (!topicId.isNullOrBlank()) "Раздача #$topicId" else "Раздача RuTracker"
        }
        return clean
    }

    fun bookmarkFromBrowser(targetUrl: String, pageTitle: String) {
        vibrate(55)
        viewModelScope.launch {
            val cleanTitle = cleanRuTrackerBrowserTitle(pageTitle, targetUrl)
            val movie = MovieItem(
                id = "bm_rt_" + (targetUrl.hashCode().toLong() and 0x7FFFFFFF),
                title = cleanTitle,
                quality = "HD",
                size = "Торрент",
                seeds = 100,
                magnetUrl = targetUrl,
                category = "⭐ Закладки",
                description = "Сохранено из RuTracker",
                isFavorite = true
            )
            historyRepo.toggleFavorite(movie)
            _uiState.value = _uiState.value.copy(
                lastMessage = "⭐ Добавлено в закладки: $cleanTitle"
            )
        }
    }

    fun addToWatchLaterFromBrowser(targetUrl: String, pageTitle: String, forumIdStr: String = "", forumTitle: String = "") {
        vibrate(55)
        viewModelScope.launch {
            val cleanTitle = cleanRuTrackerBrowserTitle(pageTitle, targetUrl)
            val movie = MovieItem(
                id = "wl_rt_" + (targetUrl.hashCode().toLong() and 0x7FFFFFFF),
                title = cleanTitle,
                quality = "HD",
                size = "Торрент",
                seeds = 100,
                magnetUrl = targetUrl,
                category = "Смотреть позже",
                description = "Сохранено из RuTracker",
                isFavorite = false
            )
            historyRepo.addToWatchLater(movie)

            val forumId = forumIdStr.toIntOrNull()
            if (forumId != null && forumId > 0) {
                val fTitle = forumTitle.ifBlank { "раздела RuTracker" }
                showMessage("Фильм сохранен! Раздел «$fTitle» сканируется для Витрины...")
                addLog("RuTracker: пользователь добавил фильм в «Смотреть позже», запускаем сбор раздела «$fTitle» (f=$forumId)")
                scanForumForShowcaseFindings(forumId, fTitle)
            } else {
                showMessage("📌 Добавлено в «Смотреть позже»: $cleanTitle")
            }
        }
    }

    fun scanForumForShowcaseFindings(forumId: Int, forumTitle: String) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                addLog("RuTracker: сканирование раздела «$forumTitle» (f=$forumId) для полки «Находки»...")
                val category = RuTrackerCategory("forum_$forumId", forumTitle, forumId)
                val baseUrl = prefs.lastRutrackerUrl.ifEmpty { RuTrackerScraper.DEFAULT_BASE_URL }
                val items = RuTrackerScraper.fetchCategoryMovies(
                    baseUrl = baseUrl,
                    cookies = prefs.rutrackerCookies,
                    userAgent = prefs.rutrackerUserAgent,
                    category = category,
                    limit = 30
                )
                if (items.isNotEmpty()) {
                    showcaseRepo.addRuTrackerFindings(items)
                    loadMovieCatalog(forceRefreshRuTracker = false)
                    addLog("RuTracker: полка «Находки» пополнена из раздела «$forumTitle» (+${items.size} раздач)")
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                        showMessage("Витрина обновлена: +${items.size} находок из «$forumTitle»! 🎉")
                    }
                }
            } catch (e: Exception) {
                addLog("RuTracker: ошибка сканирования раздела f=$forumId: ${e.message}")
            }
        }
    }

    fun removeFromWatchLater(movieId: String) {
        historyRepo.removeFromWatchLater(movieId)
        if (_uiState.value.selectedCinemaCategory == "📌 Смотреть позже") {
            _uiState.value = _uiState.value.copy(cinemaMovies = historyRepo.getWatchLater())
        }
    }

    private fun extractHashAny(movie: MovieItem): String? {
        val fromMagnet = torrServerClient.extractHashFromMagnet(movie.magnetUrl)
        if (!fromMagnet.isNullOrBlank()) return fromMagnet.lowercase()
        if (movie.id.startsWith("remote_") || movie.id.startsWith("torrent_")) {
            val suffix = movie.id.substringAfter('_').lowercase()
            if (suffix.length == 40 || suffix.length == 32) return suffix
        }
        return null
    }

    private fun formatTorrentSize(bytes: Long): String {
        if (bytes <= 0L) return ""
        val gb = bytes / (1024.0 * 1024.0 * 1024.0)
        return if (gb >= 1.0) {
            String.format(java.util.Locale.US, "%.2f ГБ", gb)
        } else {
            val mb = bytes / (1024.0 * 1024.0)
            String.format(java.util.Locale.US, "%.0f МБ", mb)
        }
    }

    // Если раздача запущена на Станции (например, с другого смартфона) — автоматически подтягиваем её в историю
    private fun syncActiveTorrentToHistory(liveStats: TorrServerClient.ActiveTorrentStats) {
        val hash = liveStats.hash.trim().lowercase()
        if (hash.isBlank()) return
        lastSyncedActiveHash = hash
        if (dismissedHistoryHashes.contains(hash)) return

        val currentHistory = historyRepo.getHistory()
        val alreadyExists = currentHistory.any { existing ->
            extractHashAny(existing) == hash
        }
        if (alreadyExists) return

        val title = liveStats.title.ifBlank { liveStats.fileName }.ifBlank { "Раздача со Станции" }
        val desc = liveStats.fileName
            .takeIf { it.isNotBlank() && it != title }
            ?.let { "Запущено на Станции • $it" }
            ?: "Запущено на Станции"
        val item = MovieItem(
            id = "remote_$hash",
            title = title,
            quality = "HD",
            size = formatTorrentSize(liveStats.torrentSizeBytes),
            seeds = liveStats.totalPeers.coerceAtLeast(0),
            magnetUrl = "magnet:?xt=urn:btih:$hash",
            category = "История",
            description = desc
        )
        historyRepo.addToHistory(item)
        addLog("Подтянута активная раздача со Станции в историю: $title")
        if (_uiState.value.selectedCinemaCategory == "🕒 История") {
            _uiState.value = _uiState.value.copy(
                cinemaMovies = historyRepo.getHistory()
            )
        }
    }

    fun removeMovie(movie: MovieItem) {
        vibrate(25)
        when (_uiState.value.selectedCinemaCategory) {
            "⭐ Закладки" -> {
                historyRepo.removeFromFavorites(movie)
                _uiState.value = _uiState.value.copy(
                    cinemaMovies = historyRepo.getFavorites(),
                    lastMessage = "Удалено из закладок: ${movie.title}"
                )
            }
            "📌 Смотреть позже" -> {
                historyRepo.removeFromWatchLater(movie)
                _uiState.value = _uiState.value.copy(
                    cinemaMovies = historyRepo.getWatchLater(),
                    lastMessage = "Удалено из «Смотреть позже»: ${movie.title}"
                )
            }
            else -> {
                extractHashAny(movie)?.let { dismissedHistoryHashes.add(it) }
                historyRepo.removeFromHistory(movie)
                _uiState.value = _uiState.value.copy(
                    cinemaMovies = historyRepo.getHistory(),
                    lastMessage = "Удалено из истории: ${movie.title}"
                )
            }
        }
    }

    fun removeYouTubeHistoryItem(id: String) {
        vibrate(25)
        val urlOrQuery = _uiState.value.youtubeHistory.firstOrNull { it.id == id }?.urlOrQuery
        youtubeHistoryRepo.removeFromHistory(id, urlOrQuery)
        _uiState.value = _uiState.value.copy(
            youtubeHistory = youtubeHistoryRepo.getHistory(),
            lastMessage = "Запись удалена из списка"
        )
    }

    fun switchAudioTrack() {
        vibrate(30)
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            adbClient.execute("input keyevent 222")
            _uiState.value = _uiState.value.copy(lastMessage = "Меню дорожек на ТВ")
        }
    }

    fun nextAudioTrack() {
        vibrate(35)
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            adbClient.execute("input keyevent 222; sleep 0.25; input keyevent 20; sleep 0.15; input keyevent 66")
            _uiState.value = _uiState.value.copy(lastMessage = "Включена следующая дорожка")
        }
    }

    fun previousAudioTrack() {
        vibrate(35)
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            adbClient.execute("input keyevent 222; sleep 0.25; input keyevent 19; sleep 0.15; input keyevent 66")
            _uiState.value = _uiState.value.copy(lastMessage = "Включена предыдущая дорожка")
        }
    }

    fun toggleSubtitles() {
        vibrate(30)
        viewModelScope.launch {
            // KEYCODE_CAPTIONS = 175, для SmartTube клавиша 'C' = 31
            adbClient.execute("input keyevent 175; input keyevent 31")
            _uiState.value = _uiState.value.copy(lastMessage = "Переключение субтитров")
        }
    }

    fun bookmarkCurrentMedia() {
        vibrate(50)
        viewModelScope.launch {
            val active = _uiState.value.activeMoviePlaying
            if (active != null) {
                historyRepo.toggleFavorite(active)
                _uiState.value = _uiState.value.copy(
                    lastMessage = "⭐ Фильм сохранен в закладки: ${active.title}"
                )
                return@launch
            }
            // Если открыт SmartTube, посылаем горячую клавишу закладки 30 (B) и фиксируем в истории
            adbClient.execute("input keyevent 30")
            bookmarkCurrentYouTubeVideo()
        }
    }

    // === Управление онлайн-витриной и раздачами ===

    fun openShowcaseFilter() {
        _uiState.value = _uiState.value.copy(isShowcaseFilterOpen = true, showcaseCategorySearchQuery = "")
    }

    fun closeShowcaseFilter() {
        _uiState.value = _uiState.value.copy(isShowcaseFilterOpen = false, showcaseCategorySearchQuery = "")
    }

    fun setShowcaseCategorySearchQuery(query: String) {
        _uiState.value = _uiState.value.copy(showcaseCategorySearchQuery = query)
    }

    fun addCategoryFromCatalog(categoryId: String) {
        val custom = _uiState.value.customAddedCategories.toMutableSet()
        custom.add(categoryId)
        prefs.customAddedCategories = custom

        val enabled = _uiState.value.enabledShowcaseCategories.toMutableSet()
        enabled.add(categoryId)
        prefs.enabledRuTrackerCategories = enabled

        _uiState.value = _uiState.value.copy(
            customAddedCategories = custom,
            enabledShowcaseCategories = enabled
        )
        vibrate(30)
        showMessage("Полка добавлена на Витрину")
        addLog("Полки: добавлена полка $categoryId")
    }

    fun removeCategoryFromCatalog(categoryId: String) {
        val custom = _uiState.value.customAddedCategories.toMutableSet()
        custom.remove(categoryId)
        prefs.customAddedCategories = custom

        val enabled = _uiState.value.enabledShowcaseCategories.toMutableSet()
        enabled.remove(categoryId)
        prefs.enabledRuTrackerCategories = enabled

        _uiState.value = _uiState.value.copy(
            customAddedCategories = custom,
            enabledShowcaseCategories = enabled
        )
        vibrate(20)
        showMessage("Полка удалена")
        addLog("Полки: удалена полка $categoryId")
    }

    fun toggleShowcaseCategory(categoryId: String) {
        val current = _uiState.value.enabledShowcaseCategories.toMutableSet()
        if (current.contains(categoryId)) {
            current.remove(categoryId)
        } else {
            current.add(categoryId)
        }
        prefs.enabledRuTrackerCategories = current
        _uiState.value = _uiState.value.copy(enabledShowcaseCategories = current)
    }

    fun selectAllShowcaseCategories() {
        val visible = (RuTrackerScraper.DEFAULT_CATEGORIES.map { it.id } + _uiState.value.customAddedCategories).toSet()
        prefs.enabledRuTrackerCategories = visible
        _uiState.value = _uiState.value.copy(enabledShowcaseCategories = visible)
    }

    fun unselectAllShowcaseCategories() {
        prefs.enabledRuTrackerCategories = emptySet()
        _uiState.value = _uiState.value.copy(enabledShowcaseCategories = emptySet())
    }

    fun applyShowcaseCategories() {
        prefs.enabledRuTrackerCategories = _uiState.value.enabledShowcaseCategories
        closeShowcaseFilter()
        loadMovieCatalog(forceRefreshRuTracker = false)
        syncRuTrackerCategoriesInBackground(force = true)
        showMessage("Полки сохранены и обновляются")
    }

    fun applyShowcaseCategoriesAndOpenBrowser() {
        prefs.enabledRuTrackerCategories = _uiState.value.enabledShowcaseCategories
        closeShowcaseFilter()
        loadMovieCatalog(forceRefreshRuTracker = false)
        syncRuTrackerCategoriesInBackground(force = true)
        setAppScreen(AppScreen.COLLECTIONS)
        showMessage("Полки сохранены. Открыт RuTracker")
    }

    fun clearEntireShowcase() {
        vibrate(30)
        showcaseRepo.clearAllShowcase()
        _uiState.value = _uiState.value.copy(movieSections = emptyList())
        showMessage("Витрина полностью очищена")
        addLog("Витрина: пользователь полностью очистил все подборки")
    }

    fun loadMovieCatalog(forceRefreshRuTracker: Boolean = false) {
        if (_uiState.value.isMovieCatalogLoading) return
        _uiState.value = _uiState.value.copy(isMovieCatalogLoading = true)
        viewModelScope.launch {
            val customSections = mutableListOf<MovieSection>()

            // 1. Личные находки пользователя из открытых тем
            val ruSaved = showcaseRepo.getRuTrackerMovies()
            if (ruSaved.isNotEmpty()) {
                customSections.add(MovieSection("rutracker_saved", "💎 Находки из RuTracker", ruSaved))
            }

            // 2. Распарсенные разделы RuTracker по сессии (только включенные галочками)
            val enabled = _uiState.value.enabledShowcaseCategories.ifEmpty { prefs.enabledRuTrackerCategories }
            for (cat in RuTrackerScraper.CATEGORIES) {
                if (!enabled.contains(cat.id)) continue
                val catMovies = showcaseRepo.getCategoryMovies(cat.id)
                if (catMovies.isNotEmpty()) {
                    customSections.add(MovieSection(cat.id, cat.title, catMovies))
                }
            }

            _uiState.value = _uiState.value.copy(
                movieSections = customSections,
                isMovieCatalogLoading = false
            )
            addLog("Витрина: подборки обновлены (${customSections.size} категорий)")

            // Фоновая синхронизация с RuTracker при наличии сессии
            if (hasRuTrackerAuthCookies()) {
                val now = System.currentTimeMillis()
                if (forceRefreshRuTracker || (now - prefs.rutrackerLastSyncTimestamp > 15 * 60 * 1000L)) {
                    syncRuTrackerCategoriesInBackground(force = forceRefreshRuTracker)
                }
            }
        }
    }

    fun hasRuTrackerAuthCookies(cookies: String = prefs.rutrackerCookies): Boolean {
        return cookies.contains("bb_data") || cookies.contains("bb_session") || cookies.contains("bb_ssl")
    }

    fun onRuTrackerPageVisited(url: String, cookies: String, userAgent: String) {
        if (url.isBlank()) return
        prefs.lastRutrackerUrl = url
        if (cookies.isNotBlank()) {
            prefs.rutrackerCookies = cookies
        }
        if (userAgent.isNotBlank()) {
            prefs.rutrackerUserAgent = userAgent
        }
        val wasCaptchaWaiting = _uiState.value.isRuTrackerCaptchaWaiting
        if (wasCaptchaWaiting) {
            _uiState.value = _uiState.value.copy(isRuTrackerCaptchaWaiting = false)
            addLog("RuTracker: открыта страница трекера, капча пройдена. Возобновляем сбор подборок...")
            syncRuTrackerCategoriesInBackground(force = true)
            return
        }
        val now = System.currentTimeMillis()
        if (hasRuTrackerAuthCookies(cookies) && (now - prefs.rutrackerLastSyncTimestamp > 20 * 60 * 1000L)) {
            syncRuTrackerCategoriesInBackground(force = false)
        }
    }

    fun syncRuTrackerCategoriesInBackground(force: Boolean = false) {
        val cookies = prefs.rutrackerCookies
        if (cookies.isBlank()) return
        val ua = prefs.rutrackerUserAgent
        val baseUrl = prefs.lastRutrackerUrl.ifBlank { RuTrackerScraper.DEFAULT_BASE_URL }

        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            addLog("RuTracker: фоновый сбор подборок (до 100 раздач на полку)...")
            var totalNew = 0
            val enabled = _uiState.value.enabledShowcaseCategories.ifEmpty { prefs.enabledRuTrackerCategories }

            try {
                for (cat in RuTrackerScraper.CATEGORIES) {
                    if (!enabled.contains(cat.id)) continue
                    try {
                        delay(1000) // Бережная пауза между запросами к разделам
                        val items = RuTrackerScraper.fetchCategoryMovies(baseUrl, cookies, ua, cat, limit = 100)
                        if (items.isNotEmpty()) {
                            showcaseRepo.saveCategoryMovies(cat.id, items)
                            totalNew += items.size
                        }
                    } catch (e: RuTrackerCaptchaException) {
                        throw e
                    } catch (e: Exception) {
                        addLog("RuTracker: ошибка сбора ${cat.title}: ${e.message}")
                    }
                }
                prefs.rutrackerLastSyncTimestamp = System.currentTimeMillis()
                _uiState.value = _uiState.value.copy(isRuTrackerCaptchaWaiting = false)

                if (totalNew > 0) {
                    addLog("RuTracker: витрина успешно обновлена ($totalNew раздач)")
                    refreshShowcaseSectionsUi(enabled)
                    // Запускаем фоновую плавную докачку остальных обложек и рейтингов с 20 по 100
                    startBackgroundShowcaseEnricher(baseUrl, cookies, ua)
                }
            } catch (e: RuTrackerCaptchaException) {
                addLog("RuTracker: требуется подтверждение/капча. Фоновый сбор приостановлен.")
                _uiState.value = _uiState.value.copy(
                    isRuTrackerCaptchaWaiting = true,
                    isMovieCatalogLoading = false
                )
            }
        }
    }

    private fun startBackgroundShowcaseEnricher(baseUrl: String, cookies: String, ua: String) {
        showcaseEnrichmentJob?.cancel()
        val cleanBase = RuTrackerScraper.getCleanBaseUrl(baseUrl)

        showcaseEnrichmentJob = viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val enabled = _uiState.value.enabledShowcaseCategories.ifEmpty { prefs.enabledRuTrackerCategories }

            for (cat in RuTrackerScraper.CATEGORIES) {
                if (!enabled.contains(cat.id)) continue
                val movies = showcaseRepo.getCategoryMovies(cat.id).toMutableList()
                if (movies.isEmpty()) continue

                var changedInCat = false

                // Плавно обходим раздачи с 20 по 99, загружая постеры и оценки КП/IMDb
                for (i in 20 until movies.size) {
                    if (!isActive) return@launch
                    val item = movies[i]

                    if (item.posterUrl.isBlank() || item.rating == 0.0) {
                        try {
                            delay(900) // Бережная пауза, чтобы RuTracker не запрашивал капчу
                            val enriched = RuTrackerScraper.enrichTopicDetails(cleanBase, cookies, ua, item)
                            if (enriched.posterUrl != item.posterUrl || enriched.rating != item.rating || enriched.overview != item.overview) {
                                movies[i] = enriched
                                changedInCat = true
                            }
                        } catch (e: RuTrackerCaptchaException) {
                            addLog("RuTracker: фоновая догрузка прервана (требуется капча)")
                            _uiState.value = _uiState.value.copy(isRuTrackerCaptchaWaiting = true)
                            return@launch
                        } catch (_: Exception) {}
                    }

                    // Каждые 4 обновленные карточки сохраняем и мгновенно показываем пользователю
                    if (changedInCat && (i % 4 == 0 || i == movies.size - 1)) {
                        showcaseRepo.saveCategoryMovies(cat.id, movies)
                        refreshShowcaseSectionsUi(enabled)
                    }
                }

                if (changedInCat) {
                    showcaseRepo.saveCategoryMovies(cat.id, movies)
                    refreshShowcaseSectionsUi(enabled)
                }
            }
        }
    }

    private fun refreshShowcaseSectionsUi(enabled: Set<String>) {
        val updatedCustom = mutableListOf<MovieSection>()
        val ruSaved = showcaseRepo.getRuTrackerMovies()
        if (ruSaved.isNotEmpty()) {
            updatedCustom.add(MovieSection("rutracker_saved", "💎 Находки из RuTracker", ruSaved))
        }
        for (cat in RuTrackerScraper.CATEGORIES) {
            if (!enabled.contains(cat.id)) continue
            val catMovies = showcaseRepo.getCategoryMovies(cat.id)
            if (catMovies.isNotEmpty()) {
                updatedCustom.add(MovieSection(cat.id, cat.title, catMovies))
            }
        }
        _uiState.value = _uiState.value.copy(movieSections = updatedCustom)
    }

    fun playRuTrackerTopic(topicId: Long, title: String, preferredBaseUrl: String? = null) {
        val baseUrl = preferredBaseUrl?.takeIf { it.isNotBlank() }
            ?: prefs.lastRutrackerUrl.ifBlank { RuTrackerScraper.DEFAULT_BASE_URL }
        val cleanBase = RuTrackerScraper.getCleanBaseUrl(baseUrl)
        val dlUrl = "$cleanBase/dl.php?t=$topicId"
        val fallbackCookies = prefs.rutrackerCookies
        val ua = prefs.rutrackerUserAgent.ifBlank {
            try {
                android.webkit.WebSettings.getDefaultUserAgent(getApplication())
            } catch (_: Exception) {
                "Mozilla/5.0"
            }
        }

        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(
                isCinemaLoading = true,
                cinemaStatusMessage = "Загрузка раздачи «$title» с RuTracker...",
                lastMessage = "Загрузка раздачи «$title» с RuTracker..."
            )
            val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                try {
                    var currentUrl = dlUrl
                    var currentReferer = "$cleanBase/viewtopic.php?t=$topicId"
                    var responseCode = 0
                    var bytes = ByteArray(0)

                    for (step in 0..5) {
                        val liveCookies = try {
                            android.webkit.CookieManager.getInstance().getCookie(currentUrl).orEmpty()
                        } catch (_: Exception) {
                            ""
                        }
                        val cookies = liveCookies.ifBlank { fallbackCookies }
                        val conn = (java.net.URL(currentUrl).openConnection() as java.net.HttpURLConnection).apply {
                            requestMethod = "GET"
                            connectTimeout = 10000
                            readTimeout = 15000
                            instanceFollowRedirects = false
                            if (cookies.isNotBlank()) setRequestProperty("Cookie", cookies)
                            if (currentReferer.isNotBlank()) setRequestProperty("Referer", currentReferer)
                            if (ua.isNotBlank()) setRequestProperty("User-Agent", ua)
                        }
                        try {
                            responseCode = conn.responseCode
                            if (responseCode in 300..399) {
                                val location = conn.getHeaderField("Location")
                                if (location.isNullOrBlank()) break
                                currentReferer = currentUrl
                                currentUrl = java.net.URL(java.net.URL(currentUrl), location).toString()
                                continue
                            }
                            if (responseCode in 200..299) {
                                bytes = conn.inputStream.use { it.readBytes() }
                            }
                            break
                        } finally {
                            conn.disconnect()
                        }
                    }

                    if (responseCode in 200..299 && bytes.isNotEmpty() && bytes.firstOrNull() == 'd'.code.toByte()) {
                        Result.success(bytes)
                    } else if (responseCode in 200..299) {
                        Result.failure(Exception("Требуется авторизация на RuTracker"))
                    } else if (responseCode == 403) {
                        Result.failure(Exception("Защита RuTracker/Cloudflare (код 403). Откройте «RuTracker» и обновите страницу"))
                    } else {
                        Result.failure(Exception("Не удалось скачать торрент (код $responseCode)"))
                    }
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }

            result.onSuccess { bytes ->
                val cleanName = title.take(50).ifBlank { "RuTracker_$topicId" }
                uploadTorrentFileAndPlay(bytes, "$cleanName.torrent")
            }.onFailure { err ->
                _uiState.value = _uiState.value.copy(
                    isCinemaLoading = true,
                    cinemaStatusMessage = "Загрузка раздачи «$title» через браузер...",
                    lastMessage = "Обход защиты сайта для «$title»..."
                )
                val webResult = fetchRuTrackerTopicViaWebView(cleanBase, topicId, ua)
                when (webResult) {
                    is WebViewTopicResult.Magnet -> {
                        val enriched = RuTrackerCollections.appendDefaultTrackers(webResult.magnetUrl)
                        val movieItem = MovieItem(
                            id = "rt_wv_" + topicId,
                            title = title.ifBlank { "Фильм с RuTracker" },
                            quality = "HD",
                            size = "Торрент",
                            seeds = 100,
                            magnetUrl = enriched,
                            category = "RuTracker",
                            description = "Запуск с RuTracker"
                        )
                        playMovieOnStation(movieItem)
                    }
                    is WebViewTopicResult.TorrentBytes -> {
                        val cleanName = title.take(50).ifBlank { "RuTracker_$topicId" }
                        uploadTorrentFileAndPlay(webResult.bytes, "$cleanName.torrent")
                    }
                    is WebViewTopicResult.NeedLogin, null -> {
                        val parsedYear = Regex("""\b(19\d\d|20\d\d)\b""").find(title)?.value.orEmpty()
                        val mainPart = title.substringBefore('(').substringBefore('[').trim()
                        val ruTitle = mainPart.substringBefore('/').trim().ifBlank { title.take(40) }
                        val origTitle = mainPart.substringAfter('/', "").trim()

                        _uiState.value = _uiState.value.copy(
                            isCinemaLoading = true,
                            cinemaStatusMessage = "RuTracker недоступен, ищем «$ruTitle» на зеркалах...",
                            lastMessage = "Поиск раздачи для «$ruTitle»..."
                        )
                        val fallbackReleases = TorrentSearchService.searchReleases(
                            movieTitle = ruTitle,
                            originalTitle = origTitle,
                            year = parsedYear
                        )
                        val best = fallbackReleases.firstOrNull { it.magnetUrl.isNotBlank() }
                        if (best != null) {
                            val enriched = RuTrackerCollections.appendDefaultTrackers(best.magnetUrl)
                            val movieItem = MovieItem(
                                id = "rt_fb_" + topicId,
                                title = title.ifBlank { best.title },
                                year = parsedYear,
                                quality = best.size.ifBlank { "HD" },
                                size = best.size,
                                seeds = best.seeds,
                                magnetUrl = enriched,
                                category = "RuTracker",
                                description = best.title
                            )
                            playMovieOnStation(movieItem)
                        } else {
                            val errMsg = if (webResult is WebViewTopicResult.NeedLogin) {
                                "Войдите в RuTracker в разделе «RuTracker», чтобы запускать эту раздачу"
                            } else {
                                "Ошибка: ${err.message}. Попробуйте открыть тему в браузере"
                            }
                            _uiState.value = _uiState.value.copy(
                                isCinemaLoading = false,
                                cinemaStatusMessage = errMsg,
                                lastMessage = errMsg
                            )
                        }
                    }
                }
            }
        }
    }

    private sealed class WebViewTopicResult {
        data class Magnet(val magnetUrl: String) : WebViewTopicResult()
        data class TorrentBytes(val bytes: ByteArray) : WebViewTopicResult()
        object NeedLogin : WebViewTopicResult()
    }

    private suspend fun fetchRuTrackerTopicViaWebView(
        cleanBase: String,
        topicId: Long,
        userAgent: String
    ): WebViewTopicResult? = kotlinx.coroutines.withTimeoutOrNull(18_000L) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
            kotlinx.coroutines.suspendCancellableCoroutine { cont ->
                val finished = java.util.concurrent.atomic.AtomicBoolean(false)
                val webView = android.webkit.WebView(getApplication())

                fun finish(res: WebViewTopicResult?) {
                    if (finished.compareAndSet(false, true)) {
                        try {
                            android.webkit.CookieManager.getInstance().flush()
                            val freshCookies = android.webkit.CookieManager.getInstance().getCookie(cleanBase)
                            if (!freshCookies.isNullOrBlank()) {
                                prefs.rutrackerCookies = freshCookies
                            }
                        } catch (_: Exception) {}
                        webView.post {
                            try {
                                webView.stopLoading()
                                webView.destroy()
                            } catch (_: Exception) {}
                        }
                        if (cont.isActive) cont.resume(res) {}
                    }
                }

                cont.invokeOnCancellation {
                    if (finished.compareAndSet(false, true)) {
                        webView.post {
                            try {
                                webView.stopLoading()
                                webView.destroy()
                            } catch (_: Exception) {}
                        }
                    }
                }

                android.webkit.CookieManager.getInstance().setAcceptCookie(true)
                android.webkit.CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

                webView.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    loadsImagesAutomatically = false
                    if (userAgent.isNotBlank()) {
                        userAgentString = userAgent
                    }
                }

                webView.addJavascriptInterface(
                    object {
                        @android.webkit.JavascriptInterface
                        fun onMagnet(magnet: String) {
                            if (magnet.startsWith("magnet:", ignoreCase = true)) {
                                finish(WebViewTopicResult.Magnet(magnet))
                            }
                        }

                        @android.webkit.JavascriptInterface
                        fun onTorrentBase64(b64: String) {
                            try {
                                val bytes = android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
                                if (bytes.isNotEmpty() && bytes.firstOrNull() == 'd'.code.toByte()) {
                                    finish(WebViewTopicResult.TorrentBytes(bytes))
                                } else {
                                    finish(null)
                                }
                            } catch (_: Exception) {
                                finish(null)
                            }
                        }

                        @android.webkit.JavascriptInterface
                        fun onFail(reason: String) {
                            if (reason == "LOGIN") {
                                finish(WebViewTopicResult.NeedLogin)
                            } else {
                                finish(null)
                            }
                        }
                    },
                    "_pultBridge"
                )

                val dlUrl = "$cleanBase/dl.php?t=$topicId"
                val topicUrl = "$cleanBase/viewtopic.php?t=$topicId"

                webView.webViewClient = object : android.webkit.WebViewClient() {
                    override fun onPageFinished(view: android.webkit.WebView?, url: String?) {
                        if (finished.get()) return
                        val js = """
                            (function() {
                                try {
                                    var mag = document.querySelector('a.magnet-link, a[href^="magnet:"]');
                                    if (mag && mag.href) {
                                        window._pultBridge.onMagnet(mag.href);
                                        return;
                                    }
                                    var title = (document.title || '').toLowerCase();
                                    if (title.indexOf('just a moment') !== -1 ||
                                        title.indexOf('один момент') !== -1 ||
                                        title.indexOf('cloudflare') !== -1 ||
                                        document.getElementById('challenge-form') ||
                                        document.getElementById('cf-spinner-please-wait')) {
                                        return;
                                    }
                                    if (document.querySelector('input[name="login_username"]') && !document.querySelector('a[href*="dl.php"]')) {
                                        window._pultBridge.onFail('LOGIN');
                                        return;
                                    }
                                    if (!window._pultFetchStarted) {
                                        window._pultFetchStarted = true;
                                        fetch('$dlUrl', { credentials: 'include' })
                                            .then(function(r) { return r.arrayBuffer(); })
                                            .then(function(buf) {
                                                var bytes = new Uint8Array(buf);
                                                if (bytes.length > 0 && bytes[0] === 100) {
                                                    var bin = '';
                                                    for (var i = 0; i < bytes.length; i++) {
                                                        bin += String.fromCharCode(bytes[i]);
                                                    }
                                                    window._pultBridge.onTorrentBase64(btoa(bin));
                                                } else {
                                                    window._pultBridge.onFail('NOT_TORRENT');
                                                }
                                            })
                                            .catch(function(e) {
                                                window._pultBridge.onFail(String(e));
                                            });
                                    }
                                } catch (e) {
                                    window._pultBridge.onFail(String(e));
                                }
                            })();
                        """.trimIndent()
                        view?.evaluateJavascript(js, null)
                    }
                }

                webView.loadUrl(topicUrl)
            }
        }
    }

    fun saveRuTrackerTopicToShowcase(
        topicId: String,
        rawTitle: String,
        posterUrl: String,
        overview: String,
        year: String,
        category: String
    ) {
        if (rawTitle.isBlank() || !RuTrackerScraper.isValidMovieTopic(rawTitle)) return
        val parsed = RuTrackerScraper.parseRuTrackerTitle(rawTitle)
        val cleanTitle = parsed.title.ifBlank { rawTitle.take(50) }
        var poster = if (posterUrl.isNotBlank()) posterUrl else MovieCatalogService.findPoster(cleanTitle, parsed.originalTitle)

        val movie = MovieCatalogItem(
            id = topicId.toLongOrNull() ?: System.currentTimeMillis(),
            title = cleanTitle,
            originalTitle = parsed.originalTitle,
            overview = if (overview.isNotBlank()) overview.trim().take(500) else parsed.overview,
            posterUrl = poster,
            releaseYear = if (year.isNotBlank()) year.trim() else parsed.year.ifBlank { "2024" },
            rating = 8.5,
            genre = category.ifBlank { "RuTracker" }
        )
        showcaseRepo.addRuTrackerMovie(movie)
        loadMovieCatalog()
        addLog("RuTracker: в витрину добавлен фильм «$cleanTitle»")

        // Если постера нет, пробуем подтянуть его в фоне через открытый кино-сервер
        if (poster.isBlank()) {
            viewModelScope.launch {
                val onlinePoster = MovieCatalogService.fetchOnlinePoster(cleanTitle, parsed.originalTitle, movie.releaseYear)
                if (onlinePoster.isNotBlank()) {
                    showcaseRepo.addRuTrackerMovie(movie.copy(posterUrl = onlinePoster))
                    loadMovieCatalog()
                }
            }
        }
    }

    fun bookmarkCatalogMovie(movie: MovieCatalogItem, asLater: Boolean = false) {
        vibrate(30)
        val item = MovieItem(
            id = "catalog_" + movie.id,
            title = movie.title,
            year = movie.releaseYear,
            quality = "HD",
            size = "",
            seeds = 10,
            category = if (asLater) "Смотреть позже" else "Закладки",
            magnetUrl = if (movie.id > 1000L) "rutracker_topic_${movie.id}" else "",
            description = movie.overview,
            posterUrl = movie.posterUrl
        )
        if (asLater) {
            historyRepo.addToWatchLater(item)
            showMessage("«${movie.title}» добавлено в «Смотреть позже»")
        } else {
            historyRepo.addToFavorites(item)
            showMessage("«${movie.title}» добавлено в закладки Кинозала")
        }
        _uiState.value = _uiState.value.copy(
            cinemaMovies = when (_uiState.value.selectedCinemaCategory) {
                "⭐ Закладки" -> historyRepo.getFavorites()
                "📌 Смотреть позже" -> historyRepo.getWatchLater()
                else -> historyRepo.getHistory()
            }
        )
    }

    fun generateRandomSelection() {
        vibrate(25)
        val randomSec = MovieCatalogService.getRandomSection()
        val existing = _uiState.value.movieSections.filter { !it.id.startsWith("random") }
        _uiState.value = _uiState.value.copy(
            movieSections = listOf(randomSec) + existing
        )
        addLog("Витрина: сгенерирована случайная подборка (${randomSec.movies.size} фильмов)")
    }

    private var reviewsLoadJob: kotlinx.coroutines.Job? = null

    fun loadMovieReviews(topicId: Long) {
        reviewsLoadJob?.cancel()
        _uiState.value = _uiState.value.copy(
            isLoadingReviews = true,
            currentMovieReviews = emptyList()
        )
        val cookies = prefs.rutrackerCookies
        val ua = prefs.rutrackerUserAgent
        val baseUrl = prefs.lastRutrackerUrl.ifBlank { RuTrackerScraper.DEFAULT_BASE_URL }

        reviewsLoadJob = viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                val reviews = RuTrackerScraper.fetchTopicReviews(baseUrl, cookies, ua, topicId)
                _uiState.value = _uiState.value.copy(
                    currentMovieReviews = reviews,
                    isLoadingReviews = false
                )
            } catch (e: RuTrackerCaptchaException) {
                _uiState.value = _uiState.value.copy(
                    isLoadingReviews = false,
                    isRuTrackerCaptchaWaiting = true
                )
            } catch (_: Exception) {
                _uiState.value = _uiState.value.copy(isLoadingReviews = false)
            }
        }
    }

    fun selectMovieForReleases(movie: MovieCatalogItem) {
        vibrate(30)
        val isRuTracker = movie.id > 1000L
        _uiState.value = _uiState.value.copy(
            selectedCatalogMovie = movie,
            isLoadingReleases = true,
            movieReleases = emptyList(),
            releasesError = null,
            currentMovieReviews = emptyList(),
            isLoadingReviews = isRuTracker
        )

        if (isRuTracker) {
            loadMovieReviews(movie.id)

            // Параллельно подгружаем полное описание фильма из темы, если оно еще не загружено
            viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                try {
                    val cookies = prefs.rutrackerCookies
                    val ua = prefs.rutrackerUserAgent
                    val baseUrl = prefs.lastRutrackerUrl.ifBlank { RuTrackerScraper.DEFAULT_BASE_URL }
                    val cleanBase = RuTrackerScraper.getCleanBaseUrl(baseUrl)
                    val enriched = RuTrackerScraper.enrichTopicDetails(cleanBase, cookies, ua, movie)
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                        if (_uiState.value.selectedCatalogMovie?.id == movie.id) {
                            _uiState.value = _uiState.value.copy(selectedCatalogMovie = enriched)
                        }
                    }
                } catch (_: Exception) {}
            }
        }

        viewModelScope.launch {
            val list = TorrentSearchService.searchReleases(
                movieTitle = movie.title,
                originalTitle = movie.originalTitle,
                year = movie.releaseYear
            ).toMutableList()

            // Если фильм получен из RuTracker и есть куки, добавляем прямую раздачу на первое место
            if (isRuTracker && hasRuTrackerAuthCookies()) {
                val ruRelease = TorrentRelease(
                    title = "⚡ Раздача с RuTracker [${movie.genre}]",
                    size = if (movie.torrentSize.isNotBlank()) movie.torrentSize else "RuTracker",
                    seeds = movie.seeds,
                    magnetUrl = "rutracker_topic_${movie.id}"
                )
                list.add(0, ruRelease)
            }

            _uiState.value = _uiState.value.copy(
                movieReleases = list,
                isLoadingReleases = false,
                releasesError = if (list.isEmpty()) "Раздач для «${movie.title}» не найдено" else null
            )
        }
    }

    fun dismissMovieReleases() {
        reviewsLoadJob?.cancel()
        _uiState.value = _uiState.value.copy(
            selectedCatalogMovie = null,
            movieReleases = emptyList(),
            isLoadingReleases = false,
            releasesError = null,
            currentMovieReviews = emptyList(),
            isLoadingReviews = false
        )
    }

    fun playRelease(release: TorrentRelease, movie: MovieCatalogItem) {
        vibrate(40)
        dismissMovieReleases()
        if (release.magnetUrl.startsWith("rutracker_topic_")) {
            val topicId = release.magnetUrl.removePrefix("rutracker_topic_").toLongOrNull() ?: movie.id
            playRuTrackerTopic(topicId, movie.title)
            return
        }
        val movieItem = MovieItem(
            id = "movie_" + System.currentTimeMillis(),
            title = movie.title,
            year = movie.releaseYear,
            quality = release.size,
            size = release.size,
            seeds = release.seeds,
            category = movie.genre.ifBlank { "Кинозал" },
            magnetUrl = release.magnetUrl,
            description = release.title,
            posterUrl = movie.posterUrl
        )
        playMovieOnStation(movieItem)
    }

    fun setCatalogSearchQuery(query: String) {
        _uiState.value = _uiState.value.copy(catalogSearchQuery = query)
        if (query.isBlank()) {
            _uiState.value = _uiState.value.copy(catalogSearchResults = emptyList(), isSearchingCatalog = false)
        }
    }

    fun searchCatalog(query: String) {
        vibrate(25)
        val q = query.trim()
        if (q.isBlank()) {
            _uiState.value = _uiState.value.copy(catalogSearchResults = emptyList(), isSearchingCatalog = false)
            return
        }
        _uiState.value = _uiState.value.copy(isSearchingCatalog = true)
        viewModelScope.launch {
            val results = MovieCatalogService.searchMovies(q)
            _uiState.value = _uiState.value.copy(
                catalogSearchResults = results,
                isSearchingCatalog = false
            )
        }
    }

    private fun executeCommand(command: String) {
        viewModelScope.launch {
            val result = adbClient.execute(command)
            if (result.isSuccess) {
                if (_uiState.value.connectionStatus != StationConnectionStatus.CONNECTED) {
                    _uiState.value = _uiState.value.copy(connectionStatus = StationConnectionStatus.CONNECTED)
                }
            }
        }
    }

    companion object {
        fun extractUrl(text: String): String {
            val regex = Regex("https?://[^\\s]+")
            val match = regex.find(text)
            return match?.value ?: ""
        }
    }
}
