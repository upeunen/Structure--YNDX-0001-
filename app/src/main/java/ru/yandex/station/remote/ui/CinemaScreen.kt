package ru.yandex.station.remote.ui

import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ru.yandex.station.remote.data.MovieItem

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CinemaScreen(
    viewModel: RemoteViewModel,
    onOpenSettings: () -> Unit = {},
    onOpenCollections: () -> Unit = {},
    onOpenShowcase: () -> Unit = {}
) {
    val uiState by viewModel.uiState.collectAsState()
    val context = LocalContext.current
    var movieToDelete by remember { mutableStateOf<MovieItem?>(null) }

    // Диалог подтверждения удаления из истории / закладок
    if (movieToDelete != null) {
        val target = movieToDelete!!
        val listName = when (uiState.selectedCinemaCategory) {
            "⭐ Закладки" -> "закладок"
            "📌 Смотреть позже" -> "«Смотреть позже»"
            else -> "истории"
        }
        AlertDialog(
            onDismissRequest = { movieToDelete = null },
            title = {
                Text(
                    text = "Удаление",
                    fontWeight = FontWeight.Bold,
                    color = TextPrimary
                )
            },
            text = {
                Text(
                    text = "Удалить «${target.title}» из $listName?",
                    color = TextSecondary
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.removeMovie(target)
                        movieToDelete = null
                    }
                ) {
                    Text("Удалить", color = AccentRed, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { movieToDelete = null }) {
                    Text("Отмена", color = TextPrimary)
                }
            },
            containerColor = DarkSurface,
            shape = RoundedCornerShape(16.dp)
        )
    }

    // Лаунчер для выбора .torrent файла на смартфоне через OpenDocument (SAF)
    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        try {
            val fileName = try {
                context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                    val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (cursor.moveToFirst() && nameIndex >= 0) {
                        cursor.getString(nameIndex)
                    } else null
                }
            } catch (_: Exception) { null } ?: ("movie_" + System.currentTimeMillis() + ".torrent")

            val bytes = try {
                val stream = context.contentResolver.openInputStream(uri)
                if (stream != null) {
                    stream.use { it.readBytes() }
                } else {
                    context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                        java.io.FileInputStream(pfd.fileDescriptor).use { it.readBytes() }
                    }
                }
            } catch (e: Exception) {
                viewModel.showMessage("Ошибка чтения файла: ${e.message ?: "неизвестная ошибка"}")
                return@rememberLauncherForActivityResult
            }

            if (bytes == null || bytes.isEmpty()) {
                viewModel.showMessage("Выбранный торрент-файл пуст")
                return@rememberLauncherForActivityResult
            }
            viewModel.uploadTorrentFileAndPlay(bytes, fileName)
        } catch (e: Exception) {
            viewModel.showMessage("Ошибка чтения файла: ${e.message ?: "неизвестная ошибка"}")
        }
    }

    Scaffold(
        containerColor = OledBlack,
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = "Кинозал",
                            style = MaterialTheme.typography.titleLarge,
                            color = TextPrimary
                        )
                        StationStatusPill(
                            connectionStatus = uiState.connectionStatus,
                            ip = uiState.ip,
                            pingMs = uiState.lastPingMs,
                            isTorrServerOnline = uiState.isTorrServerOnline,
                            showTorrServerBadge = true,
                            onClick = { viewModel.checkConnection() }
                        )
                    }
                },
                actions = {
                    IconButton(
                        onClick = { viewModel.cleanStationMemory() },
                        enabled = !uiState.isCleaningMemory
                    ) {
                        if (uiState.isCleaningMemory) {
                            CircularProgressIndicator(
                                color = AccentYandex,
                                strokeWidth = 2.dp,
                                modifier = Modifier.size(18.dp)
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Default.CleaningServices,
                                contentDescription = "Очистить память Станции",
                                tint = TextSecondary
                            )
                        }
                    }
                    IconButton(onClick = onOpenSettings) {
                        Icon(
                            imageVector = Icons.Default.Settings,
                            contentDescription = "Настройки",
                            tint = TextPrimary
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = OledBlack
                )
            )
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 14.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {

                // Сетка из 4 стильных плиток быстрых действий (2×2)
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            CinemaActionTile(
                                icon = Icons.Default.AutoAwesome,
                                iconTint = AccentYandex,
                                iconBg = AccentYandexSoft,
                                title = "Витрина",
                                subtitle = "Подборки и новинки",
                                modifier = Modifier.weight(1f),
                                onClick = onOpenShowcase
                            )
                            CinemaActionTile(
                                icon = Icons.Default.VideoLibrary,
                                iconTint = AccentBlue,
                                iconBg = AccentBlueSoft,
                                title = "RuTracker",
                                subtitle = "Поиск и раздачи",
                                modifier = Modifier.weight(1f),
                                onClick = onOpenCollections
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            CinemaActionTile(
                                icon = Icons.Default.Link,
                                iconTint = StatusGreen,
                                iconBg = StatusGreenSoft,
                                title = "Magnet",
                                subtitle = "Из буфера обмена",
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    val clip = clipboard.primaryClip
                                    if (clip != null && clip.itemCount > 0) {
                                        val text = clip.getItemAt(0).text?.toString() ?: ""
                                        if (text.startsWith("magnet:?")) {
                                            viewModel.playMagnetUrl(text)
                                        } else {
                                            viewModel.showMessage("В буфере нет magnet-ссылки")
                                        }
                                    } else {
                                        viewModel.showMessage("Буфер обмена пуст")
                                    }
                                }
                            )
                            CinemaActionTile(
                                icon = Icons.Default.FileOpen,
                                iconTint = TextPrimary,
                                iconBg = DarkSurfaceElevated,
                                title = ".torrent файл",
                                subtitle = "Открыть с телефона",
                                modifier = Modifier.weight(1f),
                                onClick = { filePickerLauncher.launch(arrayOf("*/*")) }
                            )
                        }
                    }
                }

                // Статус загрузки / запуска файла
                uiState.cinemaStatusMessage?.let { statusMsg ->
                    item {
                        Surface(
                            color = DarkSurface,
                            shape = RoundedCornerShape(12.dp),
                            border = androidx.compose.foundation.BorderStroke(1.dp, DarkSurfaceElevated),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = statusMsg,
                                color = TextPrimary,
                                fontSize = 12.sp,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
                            )
                        }
                    }
                }

                // Живая телеметрия активного фильма с TorrServer (только если есть активный фильм — без чужих названий)
                val activeStats = uiState.torrServerLiveStats
                if (uiState.activeMoviePlaying != null && activeStats != null) {
                    val stats = activeStats
                    item {
                        val speedText = if (stats.downloadSpeedBytes >= 1024L * 1024L) {
                            String.format(java.util.Locale.US, "%.1f МБ/с", stats.downloadSpeedBytes / (1024.0 * 1024.0))
                        } else {
                            "${stats.downloadSpeedBytes / 1024L} КБ/с"
                        }
                        val bufMb = String.format(java.util.Locale.US, "%.1f МБ", stats.preloadedBytes / (1024.0 * 1024.0))
                        Surface(
                            color = Color(0xFF151C16),
                            shape = RoundedCornerShape(12.dp),
                            border = androidx.compose.foundation.BorderStroke(1.dp, StatusGreen.copy(alpha = 0.5f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "⚡ Пиры: ${stats.activePeers}/${stats.totalPeers} • Скорость: $speedText • Буфер: $bufMb",
                                    color = StatusGreen,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                        }
                    }
                }

                // Переключатели: История просмотров, Закладки, Смотреть позже
                item {
                    val categories = listOf("🕒 История", "⭐ Закладки", "📌 Смотреть позже")
                    val scrollState = rememberScrollState()

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(scrollState),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        categories.forEach { cat ->
                            val isSelected = uiState.selectedCinemaCategory == cat
                            Surface(
                                onClick = { viewModel.selectCinemaCategory(cat) },
                                shape = RoundedCornerShape(20.dp),
                                color = if (isSelected) AccentYandex else DarkSurface,
                                border = if (!isSelected) androidx.compose.foundation.BorderStroke(1.dp, DarkSurfaceElevated) else null,
                                modifier = Modifier.height(34.dp)
                            ) {
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier.padding(horizontal = 14.dp)
                                ) {
                                    Text(
                                        text = cat,
                                        fontSize = 12.sp,
                                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                        color = if (isSelected) Color.Black else TextPrimary
                                    )
                                }
                            }
                        }
                    }
                }

                // Поисковая строка по своим фильмам (если в списке есть фильмы)
                if (uiState.cinemaMovies.isNotEmpty() || uiState.cinemaSearchQuery.isNotEmpty()) {
                    item {
                        OutlinedTextField(
                            value = uiState.cinemaSearchQuery,
                            onValueChange = { viewModel.setCinemaSearchQuery(it) },
                            placeholder = {
                                Text("Поиск в разделе «${uiState.selectedCinemaCategory}»...", color = TextSecondary, fontSize = 13.sp)
                            },
                            leadingIcon = {
                                Icon(Icons.Default.Search, contentDescription = null, tint = TextSecondary, modifier = Modifier.size(18.dp))
                            },
                            trailingIcon = {
                                if (uiState.cinemaSearchQuery.isNotEmpty()) {
                                    IconButton(onClick = { viewModel.setCinemaSearchQuery("") }) {
                                        Icon(Icons.Default.Close, contentDescription = "Очистить", tint = TextSecondary, modifier = Modifier.size(18.dp))
                                    }
                                }
                            },
                            singleLine = true,
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = AccentYandex,
                                unfocusedBorderColor = DarkSurfaceElevated,
                                focusedTextColor = TextPrimary,
                                unfocusedTextColor = TextPrimary,
                                cursorColor = AccentYandex
                            ),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }

                // Фильтрованный список сохраненных фильмов
                val filteredMovies = if (uiState.cinemaSearchQuery.isBlank()) {
                    uiState.cinemaMovies
                } else {
                    uiState.cinemaMovies.filter {
                        it.title.contains(uiState.cinemaSearchQuery, ignoreCase = true) ||
                        it.description.contains(uiState.cinemaSearchQuery, ignoreCase = true)
                    }
                }

                if (filteredMovies.isEmpty()) {
                    item {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 36.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Icon(
                                    imageVector = Icons.Default.Movie,
                                    contentDescription = null,
                                    tint = TextSecondary.copy(alpha = 0.4f),
                                    modifier = Modifier.size(48.dp)
                                )
                                Spacer(modifier = Modifier.height(10.dp))
                                Text(
                                    text = if (uiState.cinemaSearchQuery.isNotBlank()) "Ничего не найдено по запросу" else "Список «${uiState.selectedCinemaCategory}» пуст",
                                    color = TextSecondary,
                                    fontSize = 13.sp
                                )
                                if (uiState.cinemaSearchQuery.isBlank()) {
                                    Text(
                                        text = "Сохраняйте находки из RuTracker и Витрины",
                                        color = TextSecondary.copy(alpha = 0.7f),
                                        fontSize = 11.sp,
                                        modifier = Modifier.padding(top = 4.dp)
                                    )
                                }
                            }
                        }
                    }
                } else {
                    val activeHash = uiState.torrServerLiveStats?.hash?.lowercase().orEmpty()
                    itemsIndexed(
                        items = filteredMovies,
                        key = { index, movie -> "${movie.id}_${movie.magnetUrl.hashCode()}_$index" }
                    ) { _, movie ->
                        val isPlayingNow = activeHash.isNotBlank() && (
                            movie.magnetUrl.contains(activeHash, ignoreCase = true) ||
                            movie.id.endsWith(activeHash, ignoreCase = true)
                        )
                        CinemaMovieCard(
                            movie = movie,
                            isPlayingNow = isPlayingNow,
                            onPlay = { viewModel.playMovieOnStation(movie) },
                            onDelete = { movieToDelete = movie }
                        )
                    }
                }

                // Отступ снизу для панели плеера и кнопки «Пульт»
                item {
                    Spacer(modifier = Modifier.height(86.dp))
                }
            }

            // Стильный стеклянный мини-плеер внизу экрана во время воспроизведения (строго один источник правды)
            val activeCinemaTitle = uiState.activeMoviePlaying?.title
            if (activeCinemaTitle != null) {
                val stats = uiState.torrServerLiveStats
                val miniSubtitle = if (stats != null) {
                    val speedMb = stats.downloadSpeedBytes / (1024.0 * 1024.0)
                    val speedLabel = if (speedMb >= 0.1) String.format(java.util.Locale.US, "%.1f МБ/с", speedMb)
                    else "${stats.downloadSpeedBytes / 1024} КБ/с"
                    "На Станции · $speedLabel · пиры ${stats.activePeers}/${stats.totalPeers}"
                } else {
                    "Воспроизводится на Станции"
                }
                Surface(
                    color = DarkSurfaceGlass,
                    shape = RoundedCornerShape(18.dp),
                    border = androidx.compose.foundation.BorderStroke(1.dp, AccentYandex.copy(alpha = 0.45f)),
                    shadowElevation = 10.dp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp)
                        .align(Alignment.BottomCenter)
                        .clickable { viewModel.openRemoteModal() }
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(AccentYandexSoft),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.GraphicEq,
                                contentDescription = null,
                                tint = AccentYandex,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = activeCinemaTitle,
                                style = MaterialTheme.typography.titleSmall,
                                color = TextPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = miniSubtitle,
                                style = MaterialTheme.typography.labelSmall,
                                color = AccentYandex.copy(alpha = 0.9f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        IconButton(
                            onClick = { viewModel.stopCinemaAndReturnAlice(cleanMemory = true) },
                            modifier = Modifier.size(36.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "Остановить и очистить память",
                                tint = AccentRed,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

// Компактная плитка быстрого действия в шапке Кинозала
@Composable
private fun CinemaActionTile(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    iconTint: Color,
    iconBg: Color,
    title: String,
    subtitle: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(14.dp),
        color = DarkSurface,
        border = androidx.compose.foundation.BorderStroke(1.dp, DarkBorder),
        modifier = modifier
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(iconBg),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = iconTint,
                    modifier = Modifier.size(19.dp)
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    color = TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

// Карточка фильма/раздачи в истории просмотров и закладках Кинозала
@Composable
fun CinemaMovieCard(
    movie: MovieItem,
    isPlayingNow: Boolean = false,
    onPlay: () -> Unit,
    onDelete: () -> Unit
) {
    val lowerMeta = "${movie.title} ${movie.description}".lowercase()
    val isAudio = listOf(".flac", ".mp3", ".m4a", ".wav", ".aac", ".ogg", ".ape", "дискография", "album", "ost").any { lowerMeta.contains(it) }
    val resumeLabel = if (movie.description.startsWith("Продолжить с ")) {
        movie.description.substringBefore(" •").trim()
    } else null
    val cardBorderColor = if (isPlayingNow) AccentYandex.copy(alpha = 0.7f) else DarkBorder

    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = DarkSurface),
        border = androidx.compose.foundation.BorderStroke(if (isPlayingNow) 1.5.dp else 1.dp, cardBorderColor),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (isPlayingNow) AccentYandexSoft else DarkSurfaceElevated),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (isPlayingNow) Icons.Default.GraphicEq else if (isAudio) Icons.Default.MusicNote else Icons.Default.Movie,
                        contentDescription = null,
                        tint = if (isPlayingNow) AccentYandex else if (isAudio) AccentBlue else TextSecondary,
                        modifier = Modifier.size(22.dp)
                    )
                }

                Spacer(modifier = Modifier.width(10.dp))

                Column(modifier = Modifier.weight(1f)) {
                    if (isPlayingNow) {
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = AccentYandexSoft,
                            modifier = Modifier.padding(bottom = 4.dp)
                        ) {
                            Text(
                                text = "● Сейчас играет",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = AccentYandex,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    } else if (resumeLabel != null) {
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = AccentBlueSoft,
                            modifier = Modifier.padding(bottom = 4.dp)
                        ) {
                            Text(
                                text = "⏱ $resumeLabel",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = AccentBlue,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                    Text(
                        text = movie.title,
                        style = MaterialTheme.typography.titleSmall,
                        color = TextPrimary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (movie.description.isNotBlank()) {
                        Text(
                            text = movie.description,
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSecondary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 3.dp)
                        )
                    }
                }

                IconButton(
                    onClick = onDelete,
                    modifier = Modifier.size(40.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Удалить",
                        tint = TextSecondary,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (movie.quality.isNotBlank()) {
                        MetaBadge(
                            text = movie.quality,
                            bgColor = AccentBlueSoft,
                            textColor = AccentBlue
                        )
                    }
                    if (movie.size.isNotBlank()) {
                        MetaBadge(text = movie.size)
                    }
                    if (movie.year.isNotBlank()) {
                        MetaBadge(text = movie.year)
                    }
                    if (movie.seeds > 0) {
                        MetaBadge(
                            text = "▲ ${movie.seeds}",
                            bgColor = StatusGreenSoft,
                            textColor = StatusGreen
                        )
                    }
                }

                Button(
                    onClick = onPlay,
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isPlayingNow) DarkSurfaceElevated else AccentYandex,
                        contentColor = if (isPlayingNow) AccentYandex else Color.Black
                    ),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Icon(
                        imageVector = if (isPlayingNow) Icons.Default.Refresh else Icons.Default.PlayArrow,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = if (isPlayingNow) "Открыть" else if (resumeLabel != null) "Продолжить" else "На Станцию",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    }
}

@Composable
private fun MetaBadge(
    text: String,
    bgColor: Color = DarkSurfaceElevated,
    textColor: Color = TextSecondary
) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = bgColor
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = textColor,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp)
        )
    }
}
