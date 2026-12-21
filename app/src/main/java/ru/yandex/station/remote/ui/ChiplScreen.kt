package ru.yandex.station.remote.ui

import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val ChiplOrange = Color(0xFFFF9800)
private val ChiplAmber = Color(0xFFFFC107)
private val ChiplPurple = Color(0xFF9C27B0)

private val chiplPhrases = listOf(
    "Радио с неограниченной безответственностью",
    "Штуки любимые могут здесь быть",
    "Здесь быть любимые Ваши штуки могут",
    "Спасайся кто может и кто не может",
    "Осторожно, работает воображение!",
    "Деревянный пингвин летит на север",
    "Главное — не перепутать педали с кнопками",
    "Вы слушаете то, чего больше нигде нет"
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChiplScreen(
    viewModel: RemoteViewModel,
    onOpenSettings: () -> Unit = {}
) {
    val uiState by viewModel.uiState.collectAsState()
    var currentPhraseIndex by remember { mutableIntStateOf(0) }

    // Пульсация индикатора эфира запускается только когда радио действительно играет
    val pulseScale = if (uiState.isChiplPlaying) {
        val infiniteTransition = rememberInfiniteTransition(label = "pulse")
        infiniteTransition.animateFloat(
            initialValue = 0.94f,
            targetValue = 1.06f,
            animationSpec = infiniteRepeatable(
                animation = tween(900, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "pulseScale"
        ).value
    } else {
        1.0f
    }

    Scaffold(
        containerColor = OledBlack,
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = "4duk",
                            style = MaterialTheme.typography.titleLarge,
                            color = TextPrimary
                        )
                        StationStatusPill(
                            connectionStatus = uiState.connectionStatus,
                            ip = uiState.ip,
                            pingMs = uiState.lastPingMs,
                            isTorrServerOnline = uiState.isTorrServerOnline,
                            showTorrServerBadge = false,
                            onClick = { viewModel.checkConnection() }
                        )
                    }
                },
                actions = {
                    IconButton(onClick = onOpenSettings) {
                        Icon(
                            imageVector = Icons.Default.Settings,
                            contentDescription = "Настройки",
                            tint = TextPrimary
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = OledBlack)
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            // Главная карточка трансляции
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = DarkSurface),
                shape = RoundedCornerShape(24.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, DarkBorder)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    // Иконка / арт-круг с официальным ярлыком с сайта 4duk
                    Box(
                        modifier = Modifier
                            .size(116.dp)
                            .scale(pulseScale)
                            .clip(CircleShape)
                            .background(
                                Brush.radialGradient(
                                    listOf(Color(0xFF2A2A36), Color(0xFF181822))
                                )
                            )
                            .border(3.dp, if (uiState.isChiplPlaying) AccentYandex else DarkBorder, CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        androidx.compose.foundation.Image(
                            painter = androidx.compose.ui.res.painterResource(id = ru.yandex.station.remote.R.drawable.ic_chipl_logo),
                            contentDescription = "4duk",
                            modifier = Modifier
                                .width(82.dp)
                                .padding(4.dp)
                        )
                    }

                    // Статус эфира
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center
                        ) {
                            if (uiState.isChiplPlaying) {
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(Color(0xFFE53935))
                                        .padding(horizontal = 7.dp, vertical = 2.dp)
                                ) {
                                    Text(
                                        text = "LIVE",
                                        color = Color.White,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Black
                                    )
                                }
                                Spacer(modifier = Modifier.width(8.dp))
                            }
                            Text(
                                text = if (uiState.isChiplPlaying) "ЭФИР ИДЁТ НА СТАНЦИИ" else "ЭФИР НА ПАУЗЕ",
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (uiState.isChiplPlaying) AccentYandex else TextSecondary,
                                letterSpacing = 1.sp
                            )
                        }
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = chiplPhrases[currentPhraseIndex],
                            fontSize = 13.sp,
                            color = TextPrimary,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.clickable {
                                currentPhraseIndex = (currentPhraseIndex + 1) % chiplPhrases.size
                            }
                        )
                    }

                    // Переключатель качества 128 / 256 кбит/с
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(14.dp))
                            .background(DarkSurfaceElevated)
                            .padding(4.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        listOf(128 to "128 kbps (Стандарт)", 256 to "256 kbps (HQ)").forEach { (quality, title) ->
                            val isSelected = uiState.chiplQuality == quality
                            Surface(
                                onClick = { viewModel.setChiplQuality(quality) },
                                shape = RoundedCornerShape(10.dp),
                                color = if (isSelected) AccentYandex else Color.Transparent,
                                contentColor = if (isSelected) Color.Black else TextSecondary
                            ) {
                                Text(
                                    text = title,
                                    fontSize = 12.sp,
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                                )
                            }
                        }
                    }

                    // Основные кнопки управления: Пауза/Плей и Выключить
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Button(
                            onClick = {
                                if (uiState.isChiplPlaying) {
                                    viewModel.pauseChipl()
                                } else {
                                    viewModel.resumeChipl()
                                }
                            },
                            modifier = Modifier
                                .weight(1f)
                                .height(52.dp),
                            shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (uiState.isChiplPlaying) DarkSurfaceElevated else AccentYandex,
                                contentColor = if (uiState.isChiplPlaying) TextPrimary else Color.Black
                            )
                        ) {
                            Icon(
                                imageVector = if (uiState.isChiplPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                                contentDescription = null,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = if (uiState.isChiplPlaying) "Пауза" else "Слушать",
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp
                            )
                        }

                        Button(
                            onClick = { viewModel.stopChipl() },
                            modifier = Modifier
                                .weight(1f)
                                .height(52.dp),
                            shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = AccentRed.copy(alpha = 0.2f),
                                contentColor = AccentRed
                            ),
                            border = androidx.compose.foundation.BorderStroke(1.dp, AccentRed.copy(alpha = 0.5f))
                        ) {
                            Icon(
                                imageVector = Icons.Default.Stop,
                                contentDescription = null,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "Выключить",
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp
                            )
                        }
                    }
                }
            }

            // Блок громкости Станции
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = DarkSurface),
                shape = RoundedCornerShape(18.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, DarkBorder)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.VolumeUp,
                            contentDescription = null,
                            tint = AccentYandex,
                            modifier = Modifier.size(22.dp)
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(
                            text = "Громкость Станции",
                            color = TextPrimary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalIconButton(
                            onClick = { viewModel.sendKeyEvent(25) },
                            colors = IconButtonDefaults.filledTonalIconButtonColors(
                                containerColor = DarkSurfaceElevated,
                                contentColor = TextPrimary
                            ),
                            shape = CircleShape
                        ) {
                            Icon(Icons.Default.Remove, contentDescription = "Тише")
                        }
                        FilledTonalIconButton(
                            onClick = { viewModel.sendKeyEvent(24) },
                            colors = IconButtonDefaults.filledTonalIconButtonColors(
                                containerColor = DarkSurfaceElevated,
                                contentColor = TextPrimary
                            ),
                            shape = CircleShape
                        ) {
                            Icon(Icons.Default.Add, contentDescription = "Громче")
                        }
                    }
                }
            }
        }
    }
}
