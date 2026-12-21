package ru.yandex.station.remote

import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Info
import androidx.compose.ui.text.style.TextOverflow
import kotlinx.coroutines.delay
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.Radio
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.Coil
import coil.ImageLoader
import okhttp3.OkHttpClient
import ru.yandex.station.remote.ui.*

class MainActivity : ComponentActivity() {

    private val viewModel: RemoteViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Настройка загрузчика изображений с поддержкой фотохостингов RuTracker
        try {
            val okHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val original = chain.request()
                    val urlStr = original.url.toString()
                    val builder = original.newBuilder()
                    if (urlStr.contains("fastpic", ignoreCase = true) ||
                        urlStr.contains("imageban", ignoreCase = true) ||
                        urlStr.contains("rutracker", ignoreCase = true) ||
                        urlStr.contains("lostpic", ignoreCase = true) ||
                        urlStr.contains("radikal", ignoreCase = true) ||
                        urlStr.contains("vfl.ru", ignoreCase = true)
                    ) {
                        builder.header("Referer", "https://rutracker.org/")
                        builder.header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36")
                    }
                    chain.proceed(builder.build())
                }
                .build()

            val imageLoader = ImageLoader.Builder(this)
                .okHttpClient(okHttpClient)
                .crossfade(true)
                .build()
            Coil.setImageLoader(imageLoader)
        } catch (_: Exception) {}

        handleShareIntent(intent)

        setContent {
            YandexRemoteTheme {
                var showSettings by remember { mutableStateOf(false) }
                val uiState by viewModel.uiState.collectAsState()

                // Красивый встроенный баннер уведомлений вместо серого системного Toast
                var bannerMessage by remember { mutableStateOf<String?>(null) }
                LaunchedEffect(uiState.lastMessage) {
                    uiState.lastMessage?.let { message ->
                        bannerMessage = message
                        viewModel.clearLastMessage()
                        delay(2800L)
                        if (bannerMessage == message) {
                            bannerMessage = null
                        }
                    }
                }

                Scaffold(
                    containerColor = OledBlack,
                    bottomBar = {
                        Column {
                            HorizontalDivider(color = DarkBorder, thickness = 0.5.dp)
                            NavigationBar(
                                containerColor = DarkSurface,
                                contentColor = AccentYandex,
                                tonalElevation = 0.dp
                            ) {
                                // 1. Кинозал (свои фильмы, закладки, плеер, витрина)
                                NavigationBarItem(
                                    selected = uiState.activeAppScreen == AppScreen.CINEMA ||
                                            uiState.activeAppScreen == AppScreen.SHOWCASE ||
                                            uiState.activeAppScreen == AppScreen.COLLECTIONS,
                                    onClick = { viewModel.setAppScreen(AppScreen.CINEMA) },
                                    icon = {
                                        Icon(
                                            imageVector = Icons.Default.Movie,
                                            contentDescription = "Кинозал"
                                        )
                                    },
                                    label = { Text("Кинозал", maxLines = 1) },
                                    colors = NavigationBarItemDefaults.colors(
                                        selectedIconColor = AccentYandex,
                                        unselectedIconColor = TextSecondary,
                                        selectedTextColor = AccentYandex,
                                        unselectedTextColor = TextSecondary,
                                        indicatorColor = AccentYandexSoft
                                    )
                                )

                                // 2. YouTube
                                NavigationBarItem(
                                    selected = uiState.activeAppScreen == AppScreen.YOUTUBE,
                                    onClick = { viewModel.setAppScreen(AppScreen.YOUTUBE) },
                                    icon = {
                                        Icon(
                                            imageVector = Icons.Default.PlayCircle,
                                            contentDescription = "YouTube"
                                        )
                                    },
                                    label = { Text("YouTube", maxLines = 1) },
                                    colors = NavigationBarItemDefaults.colors(
                                        selectedIconColor = AccentRed,
                                        unselectedIconColor = TextSecondary,
                                        selectedTextColor = AccentRed,
                                        unselectedTextColor = TextSecondary,
                                        indicatorColor = AccentRedSoft
                                    )
                                )

                                // 3. Алиса (быстрый возврат к часам в 1 касание)
                                NavigationBarItem(
                                    selected = false,
                                    onClick = { viewModel.launchAlice() },
                                    icon = {
                                        Icon(
                                            imageVector = Icons.Default.Home,
                                            contentDescription = "Алиса",
                                            tint = AccentYandex
                                        )
                                    },
                                    label = { Text("Алиса", color = AccentYandex, maxLines = 1) },
                                    colors = NavigationBarItemDefaults.colors(
                                        selectedIconColor = AccentYandex,
                                        unselectedIconColor = AccentYandex,
                                        selectedTextColor = AccentYandex,
                                        unselectedTextColor = AccentYandex,
                                        indicatorColor = AccentYandexSoft
                                    )
                                )

                                // 4. 4duk (Радио Чипльдук)
                                NavigationBarItem(
                                    selected = uiState.activeAppScreen == AppScreen.CHIPLDOUK,
                                    onClick = { viewModel.setAppScreen(AppScreen.CHIPLDOUK) },
                                    icon = {
                                        Icon(
                                            painter = painterResource(id = R.drawable.ic_chipl_duck),
                                            contentDescription = "4duk",
                                            modifier = Modifier.size(24.dp)
                                        )
                                    },
                                    label = { Text("4duk", maxLines = 1) },
                                    colors = NavigationBarItemDefaults.colors(
                                        selectedIconColor = AccentYandex,
                                        unselectedIconColor = TextSecondary,
                                        selectedTextColor = AccentYandex,
                                        unselectedTextColor = TextSecondary,
                                        indicatorColor = AccentYandexSoft
                                    )
                                )
                            }
                        }
                    }
                ) { innerPadding ->
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding)
                    ) {
                        Crossfade(
                            targetState = uiState.activeAppScreen,
                            animationSpec = tween(durationMillis = 200),
                            label = "screenCrossfade"
                        ) { screen ->
                            when (screen) {
                                AppScreen.CINEMA -> {
                                    CinemaScreen(
                                        viewModel = viewModel,
                                        onOpenSettings = { showSettings = true },
                                        onOpenCollections = { viewModel.setAppScreen(AppScreen.COLLECTIONS) },
                                        onOpenShowcase = { viewModel.setAppScreen(AppScreen.SHOWCASE) }
                                    )
                                }
                                AppScreen.SHOWCASE -> {
                                    ShowcaseScreen(
                                        viewModel = viewModel,
                                        onBack = { viewModel.setAppScreen(AppScreen.CINEMA) },
                                        onOpenSettings = { showSettings = true },
                                        onOpenCollections = { viewModel.setAppScreen(AppScreen.COLLECTIONS) }
                                    )
                                }
                                AppScreen.COLLECTIONS -> {
                                    CollectionsScreen(
                                        viewModel = viewModel,
                                        onBack = { viewModel.setAppScreen(AppScreen.CINEMA) }
                                    )
                                }
                                AppScreen.YOUTUBE -> {
                                    YouTubeScreen(
                                        viewModel = viewModel,
                                        onOpenSettings = { showSettings = true },
                                        onBackToRemote = { viewModel.openRemoteModal() }
                                    )
                                }
                                AppScreen.CHIPLDOUK -> {
                                    ChiplScreen(
                                        viewModel = viewModel,
                                        onOpenSettings = { showSettings = true }
                                    )
                                }
                            }
                        }

                        // Аккуратная кнопка «Пульт» в правом нижнем углу — не перекрывает заголовки и кнопки шапки
                        val isStationLive = uiState.activeMoviePlaying != null ||
                            uiState.torrServerLiveStats != null ||
                            uiState.isChiplPlaying
                        val hasMiniPlayer = uiState.activeAppScreen == AppScreen.CINEMA &&
                            (uiState.activeMoviePlaying != null || uiState.torrServerLiveStats != null)
                        Surface(
                            onClick = { viewModel.openRemoteModal() },
                            shape = RoundedCornerShape(18.dp),
                            color = AccentYandex,
                            shadowElevation = 8.dp,
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(
                                    end = 16.dp,
                                    bottom = if (hasMiniPlayer) 78.dp else 16.dp
                                )
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 11.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                if (isStationLive) {
                                    Box(
                                        modifier = Modifier
                                            .size(8.dp)
                                            .clip(CircleShape)
                                            .background(StatusGreen)
                                    )
                                }
                                Icon(
                                    imageVector = Icons.Default.TouchApp,
                                    contentDescription = "Пульт",
                                    tint = Color.Black,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = "Пульт",
                                    color = Color.Black,
                                    style = MaterialTheme.typography.labelLarge
                                )
                            }
                        }

                        // Всплывающий стильный баннер статуса (успех / ошибка / инфо)
                        AnimatedVisibility(
                            visible = bannerMessage != null,
                            enter = fadeIn(tween(180)) + slideInVertically { -it / 2 },
                            exit = fadeOut(tween(180)) + slideOutVertically { -it / 2 },
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .padding(horizontal = 16.dp, vertical = 14.dp)
                        ) {
                            val msg = bannerMessage.orEmpty()
                            val lower = msg.lowercase()
                            val isError = listOf("ошиб", "не удал", "не в сети", "недоступ", "пуст", "нет ").any { lower.contains(it) }
                            val isSuccess = listOf("удален", "запущ", "работает", "готов", "сохранен", "подключ", "добавл", "успеш").any { lower.contains(it) }
                            val accent = when {
                                isError -> StatusRed
                                isSuccess -> StatusGreen
                                else -> AccentYandex
                            }
                            val icon = when {
                                isError -> Icons.Default.ErrorOutline
                                isSuccess -> Icons.Default.CheckCircle
                                else -> Icons.Default.Info
                            }
                            Surface(
                                color = DarkSurfaceGlass,
                                shape = RoundedCornerShape(14.dp),
                                border = BorderStroke(1.dp, accent.copy(alpha = 0.55f)),
                                shadowElevation = 10.dp,
                                modifier = Modifier.clickable { bannerMessage = null }
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Icon(
                                        imageVector = icon,
                                        contentDescription = null,
                                        tint = accent,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Text(
                                        text = msg,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = TextPrimary,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }

                        // Модальное окно Пульта поверх всех окон
                        if (uiState.isRemoteModalOpen) {
                            Dialog(
                                onDismissRequest = { viewModel.closeRemoteModal() },
                                properties = DialogProperties(usePlatformDefaultWidth = false)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .background(Color.Black.copy(alpha = 0.72f))
                                        .clickable(
                                            interactionSource = remember { MutableInteractionSource() },
                                            indication = null,
                                            onClick = { viewModel.closeRemoteModal() }
                                        )
                                        .padding(horizontal = 12.dp, vertical = 24.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Surface(
                                        shape = RoundedCornerShape(24.dp),
                                        color = OledBlack,
                                        border = BorderStroke(1.dp, DarkSurfaceElevated),
                                        tonalElevation = 16.dp,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(max = 760.dp)
                                            .clickable(
                                                interactionSource = remember { MutableInteractionSource() },
                                                indication = null,
                                                onClick = {}
                                            )
                                    ) {
                                        RemoteScreen(
                                            viewModel = viewModel,
                                            onOpenSettings = { showSettings = true },
                                            onDismiss = { viewModel.closeRemoteModal() }
                                        )
                                    }
                                }
                            }
                        }

                        // Диалог выбора серий (для многофайловых раздач и сериалов)
                        SeriesSelectionDialog(
                            pending = uiState.pendingEpisodeSelection,
                            onSelectFile = { viewModel.selectEpisodeAndPlay(it) },
                            onDismiss = { viewModel.dismissEpisodeSelection() }
                        )

                        // Крупный счетчик буферизации и диалог продления ожидания
                        BufferingDialog(
                            status = uiState.bufferingStatus,
                            onContinueBuffering = { viewModel.continueBuffering() },
                            onLaunchNow = { viewModel.launchNowFromBuffer() },
                            onCancel = { viewModel.cancelBuffering() },
                            onChangeTargetMb = { viewModel.setTargetBufferMb(it) }
                        )

                        if (showSettings) {
                            val debugLogs by viewModel.debugLogs.collectAsState()
                            SettingsDialog(
                                currentIp = uiState.ip,
                                currentPort = uiState.port,
                                connectionStatus = uiState.connectionStatus,
                                voiceBeepEnabled = uiState.voiceBeepEnabled,
                                voiceBeepStyle = uiState.voiceBeepStyle,
                                onToggleVoiceBeep = { viewModel.setVoiceBeepEnabled(it) },
                                onSelectVoiceBeepStyle = { viewModel.setVoiceBeepStyle(it) },
                                onTestVoiceBeep = { viewModel.testVoiceBeep() },
                                debugLogs = debugLogs,
                                lastPingMs = uiState.lastPingMs,
                                isTorrServerOnline = uiState.isTorrServerOnline,
                                storedTorrents = uiState.storedTorrents,
                                onRestartTorrServer = { viewModel.restartTorrServer() },
                                onDeleteStoredTorrent = { viewModel.deleteStoredTorrent(it) },
                                onTestConnection = { viewModel.checkConnection() },
                                onCleanMemory = { viewModel.cleanStationMemory() },
                                onClearLogs = { viewModel.clearLogs() },
                                onSave = { newIp, newPort ->
                                    viewModel.saveSettings(newIp, newPort)
                                },
                                onDismiss = { showSettings = false }
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.resumeSession()
    }

    override fun onPause() {
        super.onPause()
        viewModel.pauseSession()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> {
                viewModel.sendKeyEvent(24) // KEYCODE_VOLUME_UP на Станции
                true
            }
            KeyEvent.KEYCODE_VOLUME_DOWN -> {
                viewModel.sendKeyEvent(25) // KEYCODE_VOLUME_DOWN на Станции
                true
            }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent == null) return
        val action = intent.action
        val type = intent.type

        if (Intent.ACTION_SEND == action && type != null) {
            if ("text/plain" == type || type.startsWith("text/")) {
                val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT) ?: ""
                if (sharedText.isNotBlank()) {
                    if (sharedText.contains("magnet:?")) {
                        val magnet = if (sharedText.startsWith("magnet:?")) {
                            sharedText.trim()
                        } else {
                            val start = sharedText.indexOf("magnet:?")
                            val sub = sharedText.substring(start)
                            sub.split("\\s+".toRegex())[0].trim()
                        }
                        viewModel.playMagnetUrl(magnet)
                    } else {
                        viewModel.setAppScreen(AppScreen.YOUTUBE)
                        viewModel.launchYouTubeInput(sharedText) { success ->
                            runOnUiThread {
                                if (success) {
                                    Toast.makeText(
                                        applicationContext,
                                        "Запущено на Станции",
                                        Toast.LENGTH_LONG
                                    ).show()
                                } else {
                                    Toast.makeText(
                                        applicationContext,
                                        "Не удалось отправить на Станцию",
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                            }
                        }
                    }
                }
            }
        } else if (Intent.ACTION_VIEW == action) {
            val dataUri = intent.data
            if (dataUri != null) {
                val uriStr = dataUri.toString()
                if (uriStr.startsWith("magnet:?")) {
                    viewModel.playMagnetUrl(uriStr)
                } else {
                    try {
                        contentResolver.openInputStream(dataUri)?.use { inputStream ->
                            val bytes = inputStream.readBytes()
                            val fileName = dataUri.lastPathSegment ?: ("torrent_" + System.currentTimeMillis() + ".torrent")
                            viewModel.uploadTorrentFileAndPlay(bytes, fileName)
                        }
                    } catch (e: Exception) {
                        Toast.makeText(
                            applicationContext,
                            "Ошибка чтения торрента: ${e.message}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
    }
}
