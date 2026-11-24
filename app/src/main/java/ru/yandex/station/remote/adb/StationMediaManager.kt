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

    private const val FAVICON_B64 = "data:image/x-icon;base64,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"

    fun generateRandomChiplHtml(context: Context): String {
        val rand = java.util.Random()
        val phrases = getRandomHaiku(context, count = 6)

        val quotesHtml = StringBuilder()
        val quoteStyles = StringBuilder()

        for (i in phrases.indices) {
            val qIdx = i + 1
            // 4 безопасные зоны: гарантированно не выходят за экран и не наезжают на центр
            val zone = rand.nextInt(4)
            val (topPercent, leftPercent) = when (zone) {
                0 -> Pair(8 + rand.nextInt(12), 10 + rand.nextInt(38))
                1 -> Pair(72 + rand.nextInt(10), 10 + rand.nextInt(38))
                2 -> Pair(25 + rand.nextInt(30), 5 + rand.nextInt(10))
                else -> Pair(25 + rand.nextInt(30), 56 + rand.nextInt(12))
            }

            val delaySec = i * 130
            quoteStyles.append("""
  .q$qIdx {
    top: ${topPercent}%;
    left: ${leftPercent}%;
    animation-delay: ${delaySec}s;
  }
""")
            quotesHtml.append("  <div class=\"floating-quote q$qIdx\">${phrases[i]}</div>\n")
        }

        // Палитра оттенков окантовки центрального диска
        val discBorders = listOf("#FFCC00", "#34D399", "#818CF8", "#F472B6", "#38BDF8", "#FBBF24", "#E2E8F0")
        val activeBorderColor = discBorders[rand.nextInt(discBorders.size)]
        val pulseSec = 5.5 + rand.nextDouble() * 4.5
        val spinSec = 18.0 + rand.nextDouble() * 18.0
        val spinDir = if (rand.nextBoolean()) "360deg" else "-360deg"

        // Палитра оттенков японских хокку
        val haikuColors = listOf("#FFD54F", "#FDE68A", "#E2E8F0", "#A7F3D0", "#BAE6FD", "#FED7AA")
        val activeHaikuColor = haikuColors[rand.nextInt(haikuColors.size)]

        // Редкий сюрреалистичный гость Чипльдука (раз в 3 минуты)
        val rareGuests = listOf("🛸", "(づ￣ ³￣)づ", "🫖", "🪐", "🦕", "(ツ)_/¯")
        val activeRareGuest = rareGuests[rand.nextInt(rareGuests.size)]
        val guestTop = 20 + rand.nextInt(55)

        // Богатая библиотека японских каомодзи и ретро-символов
        val glyphsPool = listOf(
            "ʕ•ᴥ•ʔ", "(⊙_☉)", "(¬‿¬)", "( ﾟヮﾟ)", "(ಠ_ಠ)", "(づ｡◕‿‿◕｡)づ",
            "(o˘◡˘o)", "(°o°)", "(ツ)", "(^_−)☆", "(•‿•)", "(¬_¬)",
            "(⊙︿⊙)", "(o_O)", "(╯°□°)╯", "(◕‿◕)", "(ง •_•)ง", "(・_・)",
            "(｡♥‿♥｡)", "( ´ ▽ ` )", "(^Д^)", "(ʘ‿ʘ)",
            "✦", "◈", "♨", "✿", "☼", "☾", "☯", "☘", "☄", "♫", "⚗", "⯎", "⚓", "⚡", "❖", "❂", "✺", "✧", "☁", "☂"
        )

        // Мягкая ненавязчивая пастельная палитра для медитативного OLED-экрана
        val pastelColors = listOf(
            "#F4B6C2", "#D1C4E9", "#A7F3D0", "#86EFAC", "#FDE68A",
            "#FED7AA", "#BAE6FD", "#E2E8F0", "#FECDD3", "#FBCFE8",
            "#CBD5E1", "#99F6E4"
        )

        val glyphsJson = glyphsPool.joinToString(prefix = "[\"", separator = "\",\"", postfix = "\"]")
        val colorsJson = pastelColors.joinToString(prefix = "[\"", separator = "\",\"", postfix = "\"]")

        // Генерация синхронизированных случайных траекторий столкновений
        val cssFiguresHtml = StringBuilder()
        val cssKeyframes = StringBuilder()
        val sparksHtml = StringBuilder()
        val cycleDuration = 36 + rand.nextInt(10) // 36 - 46 сек

        // Случайные отклонения для уникальности геометрии каждого запуска
        val rx = (rand.nextDouble() * 4.0 - 2.0)
        val ry = (rand.nextDouble() * 4.0 - 2.0)

        // 9 контрольных точек (0..8). В точках 1, 2, 3, 4, 5, 6, 7 происходят соприкосновения
        val waypoints = listOf(
            // 0: Старт из 4 квадрантов
            listOf(Pair(12.0 + rx, 15.0 + ry), Pair(82.0 + rx, 15.0 + ry), Pair(82.0 + rx, 78.0 + ry), Pair(12.0 + rx, 78.0 + ry)),
            // 1 (12.5%): СТОЛКНОВЕНИЕ Ф1 и Ф2 (вверху по центру, дистанция 6vw)
            listOf(Pair(46.0 + rx, 16.0 + ry), Pair(52.0 + rx, 16.0 + ry), Pair(92.0 + rx, 48.0 + ry), Pair(28.0 + rx, 88.0 + ry)),
            // 2 (25.0%): СТОЛКНОВЕНИЕ Ф3 и Ф4 (внизу по центру, дистанция 6vw)
            listOf(Pair(6.0 + rx, 45.0 + ry), Pair(90.0 + rx, 12.0 + ry), Pair(53.0 + rx, 78.0 + ry), Pair(47.0 + rx, 78.0 + ry)),
            // 3 (37.5%): ПАРНОЕ СТОЛКНОВЕНИЕ (Ф1 с Ф4 внизу-слева, Ф2 с Ф3 вверху-справа)
            listOf(Pair(20.0 + rx, 72.0 + ry), Pair(74.0 + rx, 26.0 + ry), Pair(80.0 + rx, 30.0 + ry), Pair(26.0 + rx, 68.0 + ry)),
            // 4 (50.0%): СТОЛКНОВЕНИЕ Ф1 и Ф2 (центр-лево)
            listOf(Pair(35.0 + rx, 48.0 + ry), Pair(41.0 + rx, 48.0 + ry), Pair(70.0 + rx, 88.0 + ry), Pair(8.0 + rx, 25.0 + ry)),
            // 5 (62.5%): ПАРНОЕ СТОЛКНОВЕНИЕ (Ф1 с Ф3, Ф2 с Ф4)
            listOf(Pair(30.0 + rx, 32.0 + ry), Pair(64.0 + rx, 64.0 + ry), Pair(36.0 + rx, 34.0 + ry), Pair(70.0 + rx, 66.0 + ry)),
            // 6 (75.0%): СТОЛКНОВЕНИЕ Ф3 и Ф4 (справа вверху)
            listOf(Pair(8.0 + rx, 14.0 + ry), Pair(92.0 + rx, 70.0 + ry), Pair(72.0 + rx, 22.0 + ry), Pair(78.0 + rx, 22.0 + ry)),
            // 7 (87.5%): ПАРНОЕ СТОЛКНОВЕНИЕ (Ф1 с Ф4 вверху-слева, Ф2 с Ф3 внизу-справа)
            listOf(Pair(22.0 + rx, 26.0 + ry), Pair(78.0 + rx, 70.0 + ry), Pair(72.0 + rx, 74.0 + ry), Pair(28.0 + rx, 28.0 + ry)),
            // 8 (100%): Бесшовный возврат в исходное положение 0
            listOf(Pair(12.0 + rx, 15.0 + ry), Pair(82.0 + rx, 15.0 + ry), Pair(82.0 + rx, 78.0 + ry), Pair(12.0 + rx, 78.0 + ry))
        )

        // Координаты вспышек «эхо удара» в моменты столкновений
        val sparkPoints = listOf(
            Pair(49.0 + rx, 16.0 + ry), // Шаг 1 (12.5%)
            Pair(50.0 + rx, 78.0 + ry), // Шаг 2 (25.0%)
            Pair(23.0 + rx, 70.0 + ry), // Шаг 3a (37.5%)
            Pair(38.0 + rx, 48.0 + ry), // Шаг 4 (50.0%)
            Pair(33.0 + rx, 33.0 + ry), // Шаг 5a (62.5%)
            Pair(75.0 + rx, 22.0 + ry), // Шаг 6 (75.0%)
            Pair(25.0 + rx, 27.0 + ry)  // Шаг 7a (87.5%)
        )

        // Генерация стилей вспышек эхо-удара
        for (i in sparkPoints.indices) {
            val stepNum = i + 1
            val sparkPct = stepNum * 12.5
            val spPt = sparkPoints[i]
            cssKeyframes.append("""
  @keyframes spark_anim_$stepNum {
    0%, ${String.format(java.util.Locale.US, "%.1f", sparkPct - 0.2)}% { opacity: 0; transform: translate(-50%, -50%) scale(0.2); }
    ${String.format(java.util.Locale.US, "%.1f", sparkPct)}% { opacity: 1; transform: translate(-50%, -50%) scale(1.6); }
    ${String.format(java.util.Locale.US, "%.1f", sparkPct + 1.2)}% { opacity: 0; transform: translate(-50%, -50%) scale(2.4); }
    100% { opacity: 0; }
  }
  .spark-idx-$stepNum {
    top: ${String.format(java.util.Locale.US, "%.1f", spPt.second)}vh;
    left: ${String.format(java.util.Locale.US, "%.1f", spPt.first)}vw;
    animation: spark_anim_$stepNum ${cycleDuration}s infinite;
  }
""")
            sparksHtml.append("    <div class=\"spark-burst spark-idx-$stepNum\">✦</div>\n")
        }

        // ПРАВИЛО: в каждой точке столкновения мутирует СТРОГО ОДИН из участников
        // Определяем для каждого шага (1..7), какая именно фигурка мутирует
        val victimsAtStep = mutableMapOf<Int, Int>()
        victimsAtStep[1] = if (rand.nextBoolean()) 0 else 1 // Столкновение Ф1 и Ф2
        victimsAtStep[2] = if (rand.nextBoolean()) 2 else 3 // Столкновение Ф3 и Ф4
        victimsAtStep[3] = if (rand.nextBoolean()) 0 else 3 // Столкновение Ф1 и Ф4
        victimsAtStep[4] = if (rand.nextBoolean()) 0 else 1 // Столкновение Ф1 и Ф2
        victimsAtStep[5] = if (rand.nextBoolean()) 1 else 3 // Столкновение Ф2 и Ф4
        victimsAtStep[6] = if (rand.nextBoolean()) 2 else 3 // Столкновение Ф3 и Ф4
        victimsAtStep[7] = if (rand.nextBoolean()) 1 else 2 // Столкновение Ф2 и Ф3

        // Формирование 4 фигурок с их случайными траекториями и состояниями мутации
        for (fIdx in 0..3) {
            val figNum = fIdx + 1
            val rotSign = if (fIdx % 2 == 0) 1 else -1
            val figOpacity = 0.72 + rand.nextDouble() * 0.28 // Случайная плотность/прозрачность фигурки
            val kfFly = StringBuilder()

            for (step in 0..8) {
                val pct = step * 12.5
                val pt = waypoints[step][fIdx]
                val rot = (step * 45 * rotSign) + (if (step in 1..7) (rand.nextInt(30) - 15) else 0)
                kfFly.append("    ${String.format(java.util.Locale.US, "%.1f", pct)}% { transform: translate3d(${String.format(java.util.Locale.US, "%.1f", pt.first)}vw, ${String.format(java.util.Locale.US, "%.1f", pt.second)}vh, 0) rotate(${rot}deg); }\n")
            }

            cssKeyframes.append("""
  @keyframes fly_anim_$figNum {
$kfFly  }
  .fig-box-$figNum {
    animation: fly_anim_$figNum ${cycleDuration}s ease-in-out infinite;
    opacity: ${String.format(java.util.Locale.US, "%.2f", figOpacity)};
  }
""")

            // Вычисляем моменты мутации строго для этой фигурки
            // Фигурка стартует на стадии 0, и при каждом шаге, где она была выбрана жертвой, переходит на новую стадию
            val mutationSteps = (1..7).filter { victimsAtStep[it] == fIdx }
            val stagesHtml = StringBuilder()

            // Набор временных интервалов для стадий
            val stageIntervals = mutableListOf<Pair<Double, Double>>()
            var lastPct = 0.0
            for (mStep in mutationSteps) {
                val mPct = mStep * 12.5
                stageIntervals.add(Pair(lastPct, mPct))
                lastPct = mPct
            }
            stageIntervals.add(Pair(lastPct, 100.0))

            val shuffledGlyphs = glyphsPool.shuffled(rand)
            val shuffledColors = pastelColors.shuffled(rand)

            for (sIdx in stageIntervals.indices) {
                val sNum = sIdx + 1
                val (stStart, stEnd) = stageIntervals[sIdx]
                val glyph = shuffledGlyphs[sIdx % shuffledGlyphs.size]
                val color = shuffledColors[sIdx % shuffledColors.size]
                val size = 44 + rand.nextInt(28) // 44 - 72 px

                val animName = "stage_anim_${figNum}_$sNum"
                if (stStart == 0.0) {
                    cssKeyframes.append("""
  @keyframes $animName {
    0% { opacity: 1; transform: translate(-50%, -50%) scale(1.0); }
    ${String.format(java.util.Locale.US, "%.1f", stEnd - 0.4)}% { opacity: 1; transform: translate(-50%, -50%) scale(1.0); }
    ${String.format(java.util.Locale.US, "%.1f", stEnd)}% { opacity: 0; transform: translate(-50%, -50%) scale(0.3); }
    100% { opacity: 0; }
  }
""")
                } else {
                    cssKeyframes.append("""
  @keyframes $animName {
    0%, ${String.format(java.util.Locale.US, "%.1f", stStart - 0.1)}% { opacity: 0; transform: translate(-50%, -50%) scale(0.3); }
    ${String.format(java.util.Locale.US, "%.1f", stStart)}% { opacity: 1; transform: translate(-50%, -50%) scale(1.28); }
    ${String.format(java.util.Locale.US, "%.1f", stStart + 1.2)}% { opacity: 1; transform: translate(-50%, -50%) scale(1.0); }
    ${String.format(java.util.Locale.US, "%.1f", stEnd - 0.4)}% { opacity: 1; transform: translate(-50%, -50%) scale(1.0); }
    ${String.format(java.util.Locale.US, "%.1f", stEnd)}% { opacity: 0; transform: translate(-50%, -50%) scale(0.3); }
    100% { opacity: 0; }
  }
""")
                }

                cssKeyframes.append("""
  .fig-box-$figNum .stage-$sNum {
    animation: $animName ${cycleDuration}s infinite;
    font-size: ${size}px;
    color: $color;
  }
""")
                stagesHtml.append("      <div class=\"glyph-stage stage-$sNum\">$glyph</div>\n")
            }

            cssFiguresHtml.append("""    <div class="css-fig-box fig-box-$figNum">
$stagesHtml    </div>
""")
        }

        return """<!DOCTYPE html>
<html lang="ru">
<head>
<meta charset="utf-8">
<title>ЧипльДук</title>
<style>
  * { box-sizing: border-box; margin: 0; padding: 0; }
  body {
    background: #000000;
    color: #EEEEEE;
    font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
    overflow: hidden;
    width: 100vw;
    height: 100vh;
    user-select: none;
    position: relative;
  }

  /* Полноэкранный легкий холст физики 60 FPS */
  #c {
    position: absolute;
    top: 0;
    left: 0;
    width: 100vw;
    height: 100vh;
    z-index: 10;
    pointer-events: none;
  }

  /* Аппаратный CSS-фоллбэк, если JS отключен в HTMLViewer */
  #css-layer {
    position: absolute;
    top: 0;
    left: 0;
    width: 100vw;
    height: 100vh;
    z-index: 10;
    pointer-events: none;
  }

  .css-fig-box {
    position: absolute;
    top: 0;
    left: 0;
    width: 90px;
    height: 90px;
    display: flex;
    align-items: center;
    justify-content: center;
    pointer-events: none;
    z-index: 10;
  }

  .glyph-stage {
    position: absolute;
    top: 50%;
    left: 50%;
    transform: translate(-50%, -50%);
    opacity: 0;
    white-space: nowrap;
    line-height: 1;
    text-shadow: 0 0 14px rgba(0, 0, 0, 0.95);
    user-select: none;
    pointer-events: none;
  }

  /* Вспышки «эхо удара» в точках соприкосновения */
  .spark-burst {
    position: absolute;
    font-size: 26px;
    color: #FFF9C4;
    text-shadow: 0 0 16px rgba(255, 215, 0, 0.9);
    pointer-events: none;
    z-index: 15;
    opacity: 0;
    line-height: 1;
    white-space: nowrap;
  }

  /* Редкий сюрреалистичный гость Чипльдука (раз в 3 минуты) */
  .rare-guest {
    position: absolute;
    top: ${guestTop}vh;
    left: -140px;
    font-size: 68px;
    color: #E0E7FF;
    opacity: 0.38;
    pointer-events: none;
    z-index: 5;
    line-height: 1;
    animation: guestCruise 180s linear infinite;
  }

  @keyframes guestCruise {
    0% { transform: translateX(0vw) translateY(0vh) rotate(0deg); opacity: 0; }
    1.0% { opacity: 0.40; }
    14.0% { transform: translateX(115vw) translateY(6vh) rotate(15deg); opacity: 0.40; }
    15.0% { opacity: 0; }
    100% { opacity: 0; }
  }

$cssKeyframes

  /* Центральный минималистичный круг со случайной окантовкой */
  .center-stage {
    position: absolute;
    top: 45%;
    left: 50%;
    transform: translate(-50%, -50%);
    z-index: 20;
    pointer-events: none;
  }

  .pulse-disc {
    width: 140px;
    height: 140px;
    border-radius: 50%;
    background: #000000;
    border: 2px solid $activeBorderColor;
    box-shadow: 0 0 16px ${activeBorderColor}44;
    display: flex;
    align-items: center;
    justify-content: center;
    animation: breathPulse ${String.format(java.util.Locale.US, "%.1f", pulseSec)}s ease-in-out infinite alternate;
  }

  @keyframes breathPulse {
    0% { transform: scale(0.92); }
    100% { transform: scale(1.08); }
  }

  .favicon-img {
    width: 64px;
    height: 64px;
    image-rendering: pixelated;
    animation: slowSpin ${String.format(java.util.Locale.US, "%.1f", spinSec)}s linear infinite;
  }

  @keyframes slowSpin {
    from { transform: rotate(0deg); }
    to { transform: rotate($spinDir); }
  }

  /* Парящие японские хокку без рамок прямо на черном фоне OLED */
  .floating-quote {
    position: absolute;
    max-width: 500px;
    font-size: 21px;
    font-weight: 400;
    line-height: 1.6;
    color: $activeHaikuColor;
    font-style: italic;
    text-shadow: 0 2px 14px rgba(0, 0, 0, 0.98);
    opacity: 0;
    z-index: 25;
    animation: haikuFade 780s infinite;
    pointer-events: none;
  }

$quoteStyles

  @keyframes haikuFade {
    0% { opacity: 0; transform: translateY(8px); }
    0.8% { opacity: 1; transform: translateY(0); }
    15.8% { opacity: 1; transform: translateY(0); }
    16.6% { opacity: 0; transform: translateY(-8px); }
    100% { opacity: 0; }
  }
</style>
</head>
<body>

  <!-- Холст для честной динамической физики столкновений и мутаций (при активном JS) -->
  <canvas id="c"></canvas>

  <!-- Аппаратный CSS-слой 4 фигурок и вспышек столкновений -->
  <div id="css-layer">
$cssFiguresHtml
$sparksHtml  </div>

  <!-- Редкий проплывающий гость Чипльдука (раз в 3 минуты на заднем плане) -->
  <div class="rare-guest">$activeRareGuest</div>

  <!-- Центральный круг с официальным фавиконом Чипльдука (поверх фигурок) -->
  <div class="center-stage">
    <div class="pulse-disc">
      <img src="$FAVICON_B64" class="favicon-img" alt="4duk">
    </div>
  </div>

  <!-- Всплывающие случайные японские хокку -->
$quotesHtml

<script>
(function() {
  try {
    var cvs = document.getElementById('c');
    if (!cvs) return;
    var ctx = cvs.getContext('2d');
    if (!ctx) return;

    // Скрываем CSS-фоллбэк, так как JS успешно запущен
    var fb = document.getElementById('css-layer');
    if (fb) fb.style.display = 'none';

    var W = window.innerWidth || 1920;
    var H = window.innerHeight || 1080;
    cvs.width = W;
    cvs.height = H;

    window.addEventListener('resize', function() {
      W = window.innerWidth || 1920;
      H = window.innerHeight || 1080;
      cvs.width = W;
      cvs.height = H;
    });

    var glyphs = $glyphsJson;
    var colors = $colorsJson;

    function rnd(min, max) { return min + Math.random() * (max - min); }
    function pick(arr) { return arr[Math.floor(Math.random() * arr.length)]; }

    function Item(id) {
      this.id = id;
      this.size = Math.floor(rnd(42, 74));
      this.radius = this.size * 0.65;
      this.x = rnd(this.radius + 30, W - this.radius - 30);
      this.y = rnd(this.radius + 30, H - this.radius - 30);
      var speed = rnd(1.2, 2.6);
      var dir = rnd(0, Math.PI * 2);
      this.vx = Math.cos(dir) * speed;
      this.vy = Math.sin(dir) * speed;
      this.angle = rnd(0, Math.PI * 2);
      this.vRot = rnd(0.004, 0.015) * (Math.random() < 0.5 ? 1 : -1);
      this.glyph = pick(glyphs);
      this.color = pick(colors);
    }

    Item.prototype.mutate = function() {
      var nextG = pick(glyphs);
      var tries = 0;
      while (nextG === this.glyph && tries < 5) {
        nextG = pick(glyphs);
        tries++;
      }
      this.glyph = nextG;
      this.color = pick(colors);
      this.size = Math.floor(rnd(42, 74));
      this.radius = this.size * 0.65;
      // Случайное легкое обновление импульса
      var curSpeed = Math.sqrt(this.vx * this.vx + this.vy * this.vy);
      var newSpeed = Math.max(1.1, Math.min(3.2, curSpeed * rnd(0.85, 1.25)));
      var curDir = Math.atan2(this.vy, this.vx) + rnd(-0.35, 0.35);
      this.vx = Math.cos(curDir) * newSpeed;
      this.vy = Math.sin(curDir) * newSpeed;
      this.vRot = rnd(0.004, 0.015) * (Math.random() < 0.5 ? 1 : -1);
    };

    Item.prototype.update = function() {
      this.x += this.vx;
      this.y += this.vy;
      this.angle += this.vRot;

      var r = this.radius;
      var hit = false;
      if (this.x - r < 12) {
        this.x = r + 12;
        this.vx = Math.abs(this.vx);
        hit = true;
      } else if (this.x + r > W - 12) {
        this.x = W - 12 - r;
        this.vx = -Math.abs(this.vx);
        hit = true;
      }
      if (this.y - r < 12) {
        this.y = r + 12;
        this.vy = Math.abs(this.vy);
        hit = true;
      } else if (this.y + r > H - 12) {
        this.y = H - 12 - r;
        this.vy = -Math.abs(this.vy);
        hit = true;
      }

      if (hit) {
        this.mutate();
      }
    };

    Item.prototype.draw = function(c) {
      c.save();
      c.translate(this.x, this.y);
      c.rotate(this.angle);
      c.font = this.size + 'px -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif';
      c.fillStyle = this.color;
      c.textAlign = 'center';
      c.textBaseline = 'middle';
      c.fillText(this.glyph, 0, 0);
      c.restore();
    };

    var items = [new Item(0), new Item(1), new Item(2), new Item(3)];

    function checkCollisions() {
      for (var i = 0; i < items.length; i++) {
        for (var j = i + 1; j < items.length; j++) {
          var a = items[i];
          var b = items[j];
          var dx = b.x - a.x;
          var dy = b.y - a.y;
          var dist = Math.sqrt(dx * dx + dy * dy);
          var minDist = a.radius + b.radius;
          if (dist < minDist && dist > 0.01) {
            var nx = dx / dist;
            var ny = dy / dist;
            var overlap = minDist - dist;
            a.x -= nx * overlap * 0.5;
            a.y -= ny * overlap * 0.5;
            b.x += nx * overlap * 0.5;
            b.y += ny * overlap * 0.5;

            var kx = a.vx - b.vx;
            var ky = a.vy - b.vy;
            var p = 2 * (nx * kx + ny * ky) / 2;
            a.vx -= p * nx;
            a.vy -= p * ny;
            b.vx += p * nx;
            b.vy += p * ny;

            a.mutate();
            b.mutate();
          }
        }
      }
    }

    function frame() {
      ctx.clearRect(0, 0, W, H);
      for (var i = 0; i < items.length; i++) {
        items[i].update();
      }
      checkCollisions();
      for (var i = 0; i < items.length; i++) {
        items[i].draw(ctx);
      }
      requestAnimationFrame(frame);
    }
    requestAnimationFrame(frame);
  } catch (e) {}
})();
</script>
</body>
</html>"""
    }

    private fun getRandomHaiku(context: Context, count: Int = 6): List<String> {
        val rand = java.util.Random()
        val text = try {
            context.assets.open("haiku.txt").bufferedReader().use { it.readText() }
        } catch (_: Exception) { "" }

        if (text.isBlank()) {
            return listOf("Старый пруд.<br>Прыгнула в воду лягушка.<br>Всплеск в тишине.<br>— Мацуо Басё")
        }

        val entries = text.split("===")
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .shuffled(rand)

        return entries.take(count).map { it.replace("\n", "<br>") }
    }

    suspend fun ensureChiplDeployed(context: Context, adbClient: AdbClient): Boolean = withContext(Dispatchers.IO) {
        try {
            val htmlContent = generateRandomChiplHtml(context)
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
            adbClient.execute("echo 1 > /data/local/tmp/current_radio_active")
            // 1. Принудительно глушим старый экранный процесс (прелоадер кинозала)
            adbClient.execute("am force-stop com.android.htmlviewer")
            kotlinx.coroutines.delay(100)
            // 2. Останавливаем лишние приложения и очищаем память
            adbClient.execute("am force-stop org.smarttube.stable; am force-stop org.schabi.newpipe; am force-stop top.rootu.lampa; am force-stop com.softwinner.fireplayer")
            adbClient.execute("su 0 sh -c 'echo 3 > /proc/sys/vm/drop_caches'")
            // 3. Включаем экран, предотвращаем засыпание
            adbClient.execute("svc power stayon true; input keyevent 224")
            // 4. Запускаем фоном аудиопоток через надежный VideoPlayerActivity с кэшированием 8 секунд
            adbClient.execute("am force-stop org.videolan.vlc; am start -n org.videolan.vlc/org.videolan.vlc.gui.video.VideoPlayerActivity -a android.intent.action.VIEW -d \"$streamUrl\" --ei network-caching 8000 --es extra_network_caching 8000")
            // Небольшая задержка, чтобы плеер подхватил поток
            kotlinx.coroutines.delay(600)
            // 5. Запускаем чистую заставку chipl.html на весь экран
            adbClient.execute("am start -n com.android.htmlviewer/.HTMLViewerActivity -f 0x10000000 -d file://$REMOTE_CHIPL_PATH -t text/html")
        } catch (_: Exception) {}
    }

    suspend fun pauseChipl(adbClient: AdbClient) = withContext(Dispatchers.IO) {
        try {
            adbClient.execute("echo 0 > /data/local/tmp/current_radio_active; input keyevent 127; input keyevent 86; am force-stop org.videolan.vlc")
        } catch (_: Exception) {}
    }

    suspend fun resumeChipl(adbClient: AdbClient, streamUrl: String) = withContext(Dispatchers.IO) {
        try {
            adbClient.execute("echo 1 > /data/local/tmp/current_radio_active")
            adbClient.execute("am force-stop org.videolan.vlc; am start -n org.videolan.vlc/org.videolan.vlc.gui.video.VideoPlayerActivity -a android.intent.action.VIEW -d \"$streamUrl\" --ei network-caching 8000 --es extra_network_caching 8000")
        } catch (_: Exception) {}
    }

    suspend fun hideTvChipl(adbClient: AdbClient) = withContext(Dispatchers.IO) {
        try {
            adbClient.execute("echo 0 > /data/local/tmp/current_radio_active; am force-stop com.android.htmlviewer; am force-stop org.videolan.vlc; input keyevent 86; am start -a android.intent.action.MAIN -c android.intent.category.HOME; input keyevent 3")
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
