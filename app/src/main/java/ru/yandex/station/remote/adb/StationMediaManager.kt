package ru.yandex.station.remote.adb

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.util.Locale

data class MediaPlaybackInfo(
    val packageName: String,
    val state: Int, // 3 = PLAYING, 2 = PAUSED, 6 = BUFFERING
    val positionMs: Long,
    val durationMs: Long,
    val speed: Float,
    val title: String,
    val artist: String
) {
    val isPlaying: Boolean get() = state == 3
    val positionSec: Long get() = (positionMs / 1000L).coerceAtLeast(0L)
    val durationSec: Long get() = (durationMs / 1000L).coerceAtLeast(0L)
}

object StationMediaManager {
    private const val REMOTE_DEX_PATH = "/data/local/tmp/station_media.dex"
    private const val REMOTE_PRELOAD_PATH = "/data/local/tmp/preload.html"
    private const val REMOTE_CHIPL_PATH = "/data/local/tmp/chipl.html"
    private const val REMOTE_CLASS = "ru.yandex.station.media.StationMediaTool"
    private const val SU_PREFIX = "su 0 /system/bin/sh -c 'CLASSPATH=/data/local/tmp/station_media.dex app_process /data/local/tmp ru.yandex.station.media.StationMediaTool"

    @Volatile
    private var isDeployed = false

    suspend fun ensureDeployed(context: Context, adbClient: AdbClient): Boolean = withContext(Dispatchers.IO) {
        if (isDeployed) return@withContext true
        try {
            val checkRes = adbClient.execute("test -f $REMOTE_DEX_PATH && echo EXISTS")
            if (checkRes.getOrNull()?.contains("EXISTS") == true) {
                isDeployed = true
                return@withContext true
            }

            // Читаем из assets и загружаем
            val assetStream: InputStream = context.assets.open("station_media.dex")
            val bytes = assetStream.use { it.readBytes() }
            val b64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)

            val tmpB64 = "/data/local/tmp/sm.b64"
            adbClient.execute("rm -f $tmpB64 $REMOTE_DEX_PATH")

            val chunkSize = 1500
            var i = 0
            while (i < b64.length) {
                val end = minOf(i + chunkSize, b64.length)
                val part = b64.substring(i, end)
                adbClient.execute("printf '%s' '$part' >> $tmpB64")
                i += chunkSize
            }

            val deployRes = adbClient.execute("toybox base64 -d $tmpB64 > $REMOTE_DEX_PATH && rm -f $tmpB64 && chmod 777 $REMOTE_DEX_PATH")
            isDeployed = deployRes.isSuccess
            isDeployed
        } catch (e: Exception) {
            false
        }
    }

    suspend fun getMediaInfo(adbClient: AdbClient): MediaPlaybackInfo? = withContext(Dispatchers.IO) {
        try {
            val cmd = "$SU_PREFIX info'"
            val res = adbClient.execute(cmd)
            val output = res.getOrNull() ?: return@withContext null
            parseMediaInfo(output)
        } catch (e: Exception) {
            null
        }
    }

    suspend fun seekTo(adbClient: AdbClient, targetMs: Long): MediaPlaybackInfo? = withContext(Dispatchers.IO) {
        try {
            val cmd = "$SU_PREFIX seek $targetMs'"
            val res = adbClient.execute(cmd)
            val output = res.getOrNull() ?: return@withContext null
            parseMediaInfo(output)
        } catch (e: Exception) {
            null
        }
    }

    suspend fun seekRelative(adbClient: AdbClient, currentPosSec: Long, deltaSec: Long): MediaPlaybackInfo? = withContext(Dispatchers.IO) {
        try {
            val deltaMs = deltaSec * 1000L
            val cmd = "$SU_PREFIX seek_relative $deltaMs'"
            val res = adbClient.execute(cmd)
            val output = res.getOrNull()
            if (output != null) {
                val parsed = parseMediaInfo(output)
                if (parsed != null) return@withContext parsed
                if (output.contains("SEEK_SUCCESS")) {
                    return@withContext MediaPlaybackInfo(
                        packageName = "org.videolan.vlc",
                        state = 3,
                        positionMs = (currentPosSec + deltaSec).coerceAtLeast(0L) * 1000L,
                        durationMs = -1L,
                        speed = 1.0f,
                        title = "",
                        artist = ""
                    )
                }
            }
            // Резервный вызов
            val currentInfo = getMediaInfo(adbClient)
            val baseMs = currentInfo?.positionMs ?: (currentPosSec * 1000L)
            val targetMs = (baseMs + deltaMs).coerceAtLeast(0L)
            seekTo(adbClient, targetMs)
        } catch (e: Exception) {
            null
        }
    }

    suspend fun play(adbClient: AdbClient): Boolean = withContext(Dispatchers.IO) {
        try {
            val res = adbClient.execute("$SU_PREFIX play'")
            res.getOrNull()?.contains("PLAY_SUCCESS") == true
        } catch (e: Exception) {
            false
        }
    }

    suspend fun pause(adbClient: AdbClient): Boolean = withContext(Dispatchers.IO) {
        try {
            val res = adbClient.execute("$SU_PREFIX pause'")
            res.getOrNull()?.contains("PAUSE_SUCCESS") == true
        } catch (e: Exception) {
            false
        }
    }

    suspend fun ensurePreloadDeployed(context: Context, adbClient: AdbClient): Boolean = withContext(Dispatchers.IO) {
        try {
            val assetStream: InputStream = context.assets.open("preload.html")
            val bytes = assetStream.use { it.readBytes() }
            val checkRes = adbClient.execute("/system/bin/busybox-smp ls -l $REMOTE_PRELOAD_PATH")
            val currentLen = checkRes.getOrNull()?.split(Regex("\\s+"))?.getOrNull(4)?.toLongOrNull() ?: -1L
            if (currentLen == bytes.size.toLong()) {
                return@withContext true
            }

            val b64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
            val tmpB64 = "/data/local/tmp/preload.b64"
            adbClient.execute("rm -f $tmpB64 $REMOTE_PRELOAD_PATH")

            val chunkSize = 1500
            var i = 0
            while (i < b64.length) {
                val end = minOf(i + chunkSize, b64.length)
                val part = b64.substring(i, end)
                adbClient.execute("printf '%s' '$part' >> $tmpB64")
                i += chunkSize
            }

            val deployRes = adbClient.execute("/system/bin/busybox-smp base64 -d $tmpB64 > $REMOTE_PRELOAD_PATH && rm -f $tmpB64 && chmod 777 $REMOTE_PRELOAD_PATH")
            deployRes.isSuccess
        } catch (_: Exception) {
            false
        }
    }

    suspend fun showTvPreload(adbClient: AdbClient, title: String) = withContext(Dispatchers.IO) {
        try {
            adbClient.execute("am force-stop com.android.htmlviewer")
            kotlinx.coroutines.delay(100)
            val safeTitle = title.replace("'", "").replace("\"", "").replace("/", "").trim().take(60)
            val cmd = "/system/bin/busybox-smp sed -i 's|<div class=\"movie-title\">.*</div>|<div class=\"movie-title\">$safeTitle</div>|' $REMOTE_PRELOAD_PATH; " +
                      "am start -n com.android.htmlviewer/.HTMLViewerActivity -f 0x10000000 -d file://$REMOTE_PRELOAD_PATH -t text/html"
            adbClient.execute(cmd)
        } catch (_: Exception) {}
    }

    suspend fun hideTvPreload(adbClient: AdbClient) = withContext(Dispatchers.IO) {
        try {
            adbClient.execute("am force-stop com.android.htmlviewer")
        } catch (_: Exception) {}
    }

    suspend fun ensureChiplDeployed(context: Context, adbClient: AdbClient): Boolean = withContext(Dispatchers.IO) {
        try {
            val assetStream: InputStream = context.assets.open("chipl.html")
            val bytes = assetStream.use { it.readBytes() }
            val checkRes = adbClient.execute("/system/bin/busybox-smp ls -l $REMOTE_CHIPL_PATH")
            val currentLen = checkRes.getOrNull()?.split(Regex("\\s+"))?.getOrNull(4)?.toLongOrNull() ?: -1L
            if (currentLen == bytes.size.toLong()) {
                return@withContext true
            }

            val b64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
            val tmpB64 = "/data/local/tmp/chipl.b64"
            adbClient.execute("rm -f $tmpB64 $REMOTE_CHIPL_PATH")

            val chunkSize = 1500
            var i = 0
            while (i < b64.length) {
                val end = minOf(i + chunkSize, b64.length)
                val part = b64.substring(i, end)
                adbClient.execute("printf '%s' '$part' >> $tmpB64")
                i += chunkSize
            }

            val deployRes = adbClient.execute("/system/bin/busybox-smp base64 -d $tmpB64 > $REMOTE_CHIPL_PATH && rm -f $tmpB64 && chmod 777 $REMOTE_CHIPL_PATH")
            deployRes.isSuccess
        } catch (_: Exception) {
            false
        }
    }

    suspend fun showTvChipl(adbClient: AdbClient, streamUrl: String) = withContext(Dispatchers.IO) {
        try {
            // 1. Принудительно глушим старый экранный процесс (прелоадер кинозала)
            adbClient.execute("am force-stop com.android.htmlviewer")
            kotlinx.coroutines.delay(100)
            // 2. Останавливаем лишние приложения и очищаем память
            adbClient.execute("am force-stop org.smarttube.stable; am force-stop org.schabi.newpipe; am force-stop top.rootu.lampa; am force-stop com.softwinner.fireplayer")
            adbClient.execute("su 0 sh -c 'echo 3 > /proc/sys/vm/drop_caches'")
            // 3. Включаем экран, предотвращаем засыпание
            adbClient.execute("svc power stayon true; input keyevent 224")
            // 4. Запускаем фоном аудиопоток через VLC
            adbClient.execute("am force-stop org.videolan.vlc; am start -n org.videolan.vlc/.StartActivity -a android.intent.action.VIEW -d \"$streamUrl\" -t \"audio/*\" --ez from_start true")
            // Небольшая задержка, чтобы плеер подхватил поток
            kotlinx.coroutines.delay(400)
            // 5. Запускаем чистую заставку chipl.html на весь экран
            adbClient.execute("am start -n com.android.htmlviewer/.HTMLViewerActivity -f 0x10000000 -d file://$REMOTE_CHIPL_PATH -t text/html")
        } catch (_: Exception) {}
    }

    suspend fun pauseChipl(adbClient: AdbClient) = withContext(Dispatchers.IO) {
        try {
            adbClient.execute("input keyevent 127; input keyevent 85")
        } catch (_: Exception) {}
    }

    suspend fun resumeChipl(adbClient: AdbClient, streamUrl: String) = withContext(Dispatchers.IO) {
        try {
            adbClient.execute("am start -n org.videolan.vlc/.StartActivity -a android.intent.action.VIEW -d \"$streamUrl\" -t \"audio/*\"")
        } catch (_: Exception) {}
    }

    suspend fun hideTvChipl(adbClient: AdbClient) = withContext(Dispatchers.IO) {
        try {
            adbClient.execute("am force-stop com.android.htmlviewer; am force-stop org.videolan.vlc; input keyevent 86")
        } catch (_: Exception) {}
    }

    private fun parseMediaInfo(text: String): MediaPlaybackInfo? {
        val line = text.lines().firstOrNull { it.contains("MEDIA_INFO|") } ?: return null
        val parts = line.split("|")
        var pkg = ""
        var state = 0
        var pos = 0L
        var dur = 0L
        var speed = 1.0f
        var title = ""
        var artist = ""

        for (part in parts) {
            val kv = part.split("=", limit = 2)
            if (kv.size != 2) continue
            val k = kv[0].trim()
            val v = kv[1].trim()
            when (k) {
                "pkg" -> pkg = v
                "state" -> state = v.toIntOrNull() ?: 0
                "pos" -> pos = v.toLongOrNull() ?: 0L
                "dur" -> dur = v.toLongOrNull() ?: 0L
                "speed" -> speed = v.toFloatOrNull() ?: 1.0f
                "title" -> title = v
                "artist" -> artist = v
            }
        }

        if (pkg.isEmpty() && state == 0) return null
        return MediaPlaybackInfo(
            packageName = pkg,
            state = state,
            positionMs = pos,
            durationMs = dur,
            speed = speed,
            title = title,
            artist = artist
        )
    }
}
