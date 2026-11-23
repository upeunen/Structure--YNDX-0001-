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

    fun generateRandomChiplHtml(): String {
        val quotes = listOf(
            "«Не шалю, никого не трогаю, починяю примус» — М. Булгаков",
            "«Лёд тронулся, господа присяжные заседатели!» — И. Ильф, Е. Петров",
            "«Юмор — инверсия здравого смысла. Улыбка разума» — С. Довлатов",
            "«Осетрина бывает только одной свежести — первой, она же и последняя» — М. Булгаков",
            "«Спасение утопающих — дело рук самих утопающих» — И. Ильф, Е. Петров",
            "«Штуки любимые могут здесь быть» — Радио Чипльдук",
            "«Командовать парадом буду я!» — И. Ильф, Е. Петров",
            "«Никогда и ничего не просите у тех, кто сильнее вас» — М. Булгаков",
            "«Безумие — это здравый смысл, доведенный до крайности» — С. Довлатов",
            "«Знойная женщина — мечта поэта» — И. Ильф, Е. Петров",
            "«Рукописи не горят» — М. Булгаков",
            "«Автомобиль — не роскошь, а средство передвижения» — И. Ильф, Е. Петров",
            "«Правду говорить легко и приятно» — М. Булгаков",
            "«Пилите, Шура, пилите, они золотые!» — И. Ильф, Е. Петров",
            "«Вы слушаете то, чего больше нигде нет» — Радио Чипльдук",
            "«Почём опиум для народа?» — И. Ильф, Е. Петров",
            "«Помилуйте, королева, разве я позволил бы налить даме водки? Это чистый спирт!» — М. Булгаков",
            "«Утром деньги — вечером стулья» — И. Ильф, Е. Петров",
            "«Слушайте ушами, думайте Чипльдуком» — Радио Чипльдук",
            "«Деревянный пингвин летит строго на север» — Радио Чипльдук"
        ).shuffled().take(6)

        val figuresPool = listOf(
            "🐱", "🫖", "🐟", "🛸", "🎷", "⏰", "🐌", "🐧", "🍳", "☕", "🎩", "🍩",
            "🦆", "🧀", "🚀", "🎭", "🥑", "🎪", "📻", "🍌", "🐸", "🐢", "🍕", "🥕"
        ).shuffled().take(12)

        val rand = java.util.Random()
        val orbitStyles = StringBuilder()
        val orbitHtml = StringBuilder()

        for (i in figuresPool.indices) {
            val idx = i + 1
            val figure = figuresPool[i]
            val diameter = 320 + i * 44 + rand.nextInt(35)
            val duration = 8.0 + rand.nextDouble() * 32.0
            val delay = -(rand.nextDouble() * duration)
            val isClockwise = rand.nextBoolean()
            val animName = if (isClockwise) "orbitClockwise" else "orbitCounter"
            val tumbleType = when (rand.nextInt(3)) {
                0 -> "tumbleA"
                1 -> "tumbleB"
                else -> "tumbleC"
            }
            val tumbleDur = 3.0 + rand.nextDouble() * 3.5
            val fontSize = 34 + rand.nextInt(14)

            orbitStyles.append("""
  .o$idx { width: ${diameter}px; height: ${diameter}px; animation: $animName ${String.format(java.util.Locale.US, "%.1f", duration)}s linear infinite; animation-delay: ${String.format(java.util.Locale.US, "%.1f", delay)}s; }
  .o$idx .figure { animation: $tumbleType ${String.format(java.util.Locale.US, "%.1f", tumbleDur)}s ease-in-out infinite; font-size: ${fontSize}px; }
""")
            orbitHtml.append("""  <div class="orbit o$idx"><div class="figure">$figure</div></div>${"\n"}""")
        }

        val quotesHtml = StringBuilder()
        for (i in quotes.indices) {
            val qIdx = i + 1
            quotesHtml.append("""      <div class="quote q$qIdx">${quotes[i]}</div>${"\n"}""")
        }

        return """<!DOCTYPE html>
<html lang="ru">
<head>
<meta charset="utf-8">
<title>ЧипльДук — Радио с неограниченной безответственностью</title>
<style>
  * { box-sizing: border-box; margin: 0; padding: 0; }
  body {
    background: #000000;
    color: #EEEEEE;
    font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, "Helvetica Neue", sans-serif;
    overflow: hidden;
    width: 100vw;
    height: 100vh;
    user-select: none;
    position: relative;
    display: flex;
    flex-direction: column;
    align-items: center;
    justify-content: center;
  }
  .space-glow {
    position: absolute;
    top: 45%;
    left: 50%;
    width: 900px;
    height: 900px;
    transform: translate(-50%, -50%);
    background: radial-gradient(circle, rgba(255, 179, 0, 0.12) 0%, rgba(171, 71, 188, 0.08) 40%, rgba(30, 136, 229, 0.03) 65%, transparent 75%);
    pointer-events: none;
    z-index: 1;
    animation: glowShift 12s ease-in-out infinite alternate;
  }
  @keyframes glowShift {
    0% { transform: translate(-50%, -50%) scale(0.9); opacity: 0.7; }
    50% { transform: translate(-50%, -50%) scale(1.15); opacity: 1; }
    100% { transform: translate(-50%, -50%) scale(0.95); opacity: 0.8; }
  }
  .center-stage {
    position: absolute;
    top: 45%;
    left: 50%;
    transform: translate(-50%, -50%);
    z-index: 20;
    display: flex;
    align-items: center;
    justify-content: center;
    pointer-events: none;
  }
  .pulse-disc {
    width: 270px;
    height: 270px;
    border-radius: 50%;
    background: radial-gradient(circle, #1F1F28 0%, #121217 65%, #0A0A0D 100%);
    border: 3px solid #FFB300;
    box-shadow: 0 0 35px rgba(255, 179, 0, 0.55), 0 0 80px rgba(171, 71, 188, 0.35), inset 0 0 30px rgba(255, 179, 0, 0.2);
    display: flex;
    align-items: center;
    justify-content: center;
    position: relative;
    animation: breathPulse 4.2s ease-in-out infinite alternate;
  }
  @keyframes breathPulse {
    0% {
      transform: scale(0.92);
      box-shadow: 0 0 25px rgba(255, 179, 0, 0.45), 0 0 60px rgba(171, 71, 188, 0.25), inset 0 0 20px rgba(255, 179, 0, 0.15);
      border-color: #FFB300;
    }
    50% {
      transform: scale(1.08);
      box-shadow: 0 0 50px rgba(255, 179, 0, 0.8), 0 0 110px rgba(171, 71, 188, 0.55), inset 0 0 45px rgba(255, 179, 0, 0.35);
      border-color: #FFA000;
    }
    100% {
      transform: scale(0.95);
      box-shadow: 0 0 30px rgba(255, 179, 0, 0.5), 0 0 75px rgba(171, 71, 188, 0.3), inset 0 0 25px rgba(255, 179, 0, 0.2);
      border-color: #FF8F00;
    }
  }
  .rotating-core {
    width: 190px;
    height: 190px;
    display: flex;
    flex-direction: column;
    align-items: center;
    justify-content: center;
    animation: slowSpin 26s linear infinite;
  }
  @keyframes slowSpin {
    from { transform: rotate(0deg); }
    to { transform: rotate(360deg); }
  }
  .core-brand {
    font-size: 34px;
    font-weight: 900;
    letter-spacing: 2px;
    background: linear-gradient(135deg, #FFF3E0 0%, #FFB300 50%, #FF6F00 100%);
    -webkit-background-clip: text;
    -webkit-text-fill-color: transparent;
    text-shadow: 0 4px 20px rgba(255, 179, 0, 0.4);
    margin-bottom: 2px;
  }
  .core-radio-badge {
    font-size: 13px;
    font-weight: 800;
    letter-spacing: 3px;
    color: #E1BEE7;
    background: rgba(171, 71, 188, 0.25);
    border: 1px solid rgba(171, 71, 188, 0.5);
    padding: 3px 12px;
    border-radius: 20px;
  }
  .orbit {
    position: absolute;
    top: 45%;
    left: 50%;
    transform: translate(-50%, -50%);
    border-radius: 50%;
    pointer-events: none;
    z-index: 10;
  }
  .figure {
    position: absolute;
    top: 50%;
    left: 100%;
    transform: translate(-50%, -50%);
    display: flex;
    align-items: center;
    justify-content: center;
    filter: drop-shadow(0 4px 14px rgba(0,0,0,0.85));
    will-change: transform;
  }
  @keyframes orbitClockwise {
    from { transform: translate(-50%, -50%) rotate(0deg); }
    to { transform: translate(-50%, -50%) rotate(360deg); }
  }
  @keyframes orbitCounter {
    from { transform: translate(-50%, -50%) rotate(360deg); }
    to { transform: translate(-50%, -50%) rotate(0deg); }
  }
  @keyframes tumbleA {
    0% { transform: translate(-50%, -50%) rotate(-15deg) scale(0.9); }
    50% { transform: translate(-50%, -50%) rotate(25deg) scale(1.15); }
    100% { transform: translate(-50%, -50%) rotate(-15deg) scale(0.9); }
  }
  @keyframes tumbleB {
    0% { transform: translate(-50%, -50%) rotate(20deg) scale(1.1); }
    50% { transform: translate(-50%, -50%) rotate(-30deg) scale(0.85); }
    100% { transform: translate(-50%, -50%) rotate(20deg) scale(1.1); }
  }
  @keyframes tumbleC {
    0% { transform: translate(-50%, -50%) rotate(0deg) scale(1); }
    100% { transform: translate(-50%, -50%) rotate(360deg) scale(1); }
  }
$orbitStyles
  .bottom-card {
    position: absolute;
    bottom: 30px;
    left: 50%;
    transform: translateX(-50%);
    z-index: 30;
    max-width: 860px;
    width: 90%;
    background: rgba(18, 18, 24, 0.78);
    border: 1px solid rgba(255, 179, 0, 0.25);
    border-radius: 20px;
    padding: 18px 32px;
    box-shadow: 0 16px 40px rgba(0, 0, 0, 0.85);
    text-align: center;
    backdrop-filter: blur(12px);
    -webkit-backdrop-filter: blur(12px);
  }
  .badge-row {
    display: flex;
    align-items: center;
    justify-content: center;
    gap: 12px;
    margin-bottom: 8px;
  }
  .live-pill {
    background: #E53935;
    color: #FFFFFF;
    font-size: 11px;
    font-weight: 900;
    letter-spacing: 1.5px;
    padding: 3px 10px;
    border-radius: 6px;
    box-shadow: 0 0 12px rgba(229, 57, 53, 0.55);
  }
  .station-name {
    font-size: 13px;
    font-weight: 700;
    color: #FFB300;
    letter-spacing: 1.5px;
    text-transform: uppercase;
  }
  .quote-container {
    height: 48px;
    position: relative;
    overflow: hidden;
    display: flex;
    align-items: center;
    justify-content: center;
  }
  .quote {
    position: absolute;
    width: 100%;
    font-size: 18px;
    font-weight: 500;
    font-style: italic;
    color: #FFE082;
    text-shadow: 0 2px 8px rgba(0,0,0,0.9);
    opacity: 0;
    transform: translateY(10px);
    animation: quoteFade 60s infinite;
  }
  .q1 { animation-delay: 0s; }
  .q2 { animation-delay: 10s; }
  .q3 { animation-delay: 20s; }
  .q4 { animation-delay: 30s; }
  .q5 { animation-delay: 40s; }
  .q6 { animation-delay: 50s; }
  @keyframes quoteFade {
    0% { opacity: 0; transform: translateY(12px); }
    2% { opacity: 1; transform: translateY(0); }
    14% { opacity: 1; transform: translateY(0); }
    16% { opacity: 0; transform: translateY(-12px); }
    100% { opacity: 0; }
  }
</style>
</head>
<body>
  <div class="space-glow"></div>
$orbitHtml
  <div class="center-stage">
    <div class="pulse-disc">
      <div class="rotating-core">
        <div class="core-brand">ЧИПЛЬДУК</div>
        <div class="core-radio-badge">4DUK • LIVE</div>
      </div>
    </div>
  </div>
  <div class="bottom-card">
    <div class="badge-row">
      <span class="live-pill">В ЭФИРЕ</span>
      <span class="station-name">Радио с неограниченной безответственностью</span>
    </div>
    <div class="quote-container">
$quotesHtml    </div>
  </div>
</body>
</html>"""
    }

    suspend fun ensureChiplDeployed(context: Context, adbClient: AdbClient): Boolean = withContext(Dispatchers.IO) {
        try {
            val htmlContent = generateRandomChiplHtml()
            val bytes = htmlContent.toByteArray(Charsets.UTF_8)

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
            adbClient.execute("input keyevent 127; input keyevent 86; am force-stop org.videolan.vlc")
        } catch (_: Exception) {}
    }

    suspend fun resumeChipl(adbClient: AdbClient, streamUrl: String) = withContext(Dispatchers.IO) {
        try {
            adbClient.execute("am force-stop org.videolan.vlc; am start -n org.videolan.vlc/.StartActivity -a android.intent.action.VIEW -d \"$streamUrl\" -t \"audio/*\" --ez from_start true")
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
