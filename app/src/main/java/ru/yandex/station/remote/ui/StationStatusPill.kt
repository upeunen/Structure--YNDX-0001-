package ru.yandex.station.remote.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp

// Единая живая пилюля статуса Станции: связь, пинг и состояние TorrServer
@Composable
fun StationStatusPill(
    connectionStatus: StationConnectionStatus,
    ip: String,
    pingMs: Long = 0L,
    isTorrServerOnline: Boolean = false,
    showTorrServerBadge: Boolean = true,
    onClick: () -> Unit
) {
    val (dotColor, statusText) = when (connectionStatus) {
        StationConnectionStatus.CONNECTED -> {
            val pingSuffix = if (pingMs > 0L) " · ${pingMs} мс" else ""
            StatusGreen to "На связи$pingSuffix"
        }
        StationConnectionStatus.CHECKING -> AccentYandex to "Проверка..."
        StationConnectionStatus.UNAVAILABLE -> StatusRed to "Не в сети · $ip"
        StationConnectionStatus.IDLE -> TextSecondary to ip
    }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(top = 2.dp, end = 6.dp, bottom = 2.dp)
    ) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(dotColor)
        )
        Text(
            text = statusText,
            style = MaterialTheme.typography.bodySmall,
            color = TextSecondary,
            maxLines = 1
        )
        if (showTorrServerBadge && connectionStatus == StationConnectionStatus.CONNECTED) {
            Surface(
                shape = RoundedCornerShape(6.dp),
                color = if (isTorrServerOnline) StatusGreenSoft else AccentRedSoft
            ) {
                Text(
                    text = if (isTorrServerOnline) "TS" else "TS off",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (isTorrServerOnline) StatusGreen else StatusRed,
                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                )
            }
        }
    }
}
