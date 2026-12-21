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

            val deployRes = adbClient.pushFile(REMOTE_PRELOAD_PATH, bytes)
            if (deployRes.isSuccess) {
                adbClient.execute("chmod 777 $REMOTE_PRELOAD_PATH")
                true
            } else {
                false
            }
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
        val haikuCount = 8
        val phrases = getRandomHaiku(context, count = haikuCount)
        val haikuDurationSec = 70.0
        val totalHaikuCycle = haikuCount * haikuDurationSec
        val fadeSec = 2.0
        val pauseSec = 1.5

        // Палитра оттенков окантовки центрального диска
        val discBorders = listOf(
            Pair("#FFCC00", "255, 204, 0"),
            Pair("#34D399", "52, 211, 153"),
            Pair("#818CF8", "129, 140, 248"),
            Pair("#F472B6", "244, 114, 182"),
            Pair("#38BDF8", "56, 189, 248"),
            Pair("#FBBF24", "251, 191, 36"),
            Pair("#E2E8F0", "226, 232, 240")
        )
        val selectedBorder = discBorders[rand.nextInt(discBorders.size)]
        val activeBorderColor = selectedBorder.first
        val activeRgb = selectedBorder.second
        val pulseSec = 5.5 + rand.nextDouble() * 4.0

        // Палитра оттенков японских хокку
        val haikuColors = listOf("#FFD54F", "#FDE68A", "#E2E8F0", "#A7F3D0", "#BAE6FD", "#FED7AA")
        val activeHaikuColor = haikuColors[rand.nextInt(haikuColors.size)]

        val haikuKeyframes = StringBuilder()
        val haikuItemsHtml = StringBuilder()

        for (i in phrases.indices) {
            val hIdx = i + 1
            val tStart = i * haikuDurationSec
            val tEnd = (i + 1) * haikuDurationSec

            val pctStart = (tStart / totalHaikuCycle) * 100.0
            val pctFadeIn = ((tStart + fadeSec) / totalHaikuCycle) * 100.0
            val pctFadeOut = ((tEnd - pauseSec - fadeSec) / totalHaikuCycle) * 100.0
            val pctHidden = ((tEnd - pauseSec) / totalHaikuCycle) * 100.0
            val pctEnd = (tEnd / totalHaikuCycle) * 100.0

            val animName = "haiku_step_$hIdx"
            if (i == 0) {
                haikuKeyframes.append("""
  @keyframes $animName {
    0% { opacity: 0; transform: translate(-50%, -46%); }
    ${String.format(java.util.Locale.US, "%.2f", pctFadeIn)}% { opacity: 1; transform: translate(-50%, -50%); }
    ${String.format(java.util.Locale.US, "%.2f", pctFadeOut)}% { opacity: 1; transform: translate(-50%, -50%); }
    ${String.format(java.util.Locale.US, "%.2f", pctHidden)}% { opacity: 0; transform: translate(-50%, -54%); }
    ${String.format(java.util.Locale.US, "%.2f", pctEnd)}%, 100% { opacity: 0; transform: translate(-50%, -54%); }
  }
  .haiku-el-$hIdx {
    animation: $animName ${String.format(java.util.Locale.US, "%.1f", totalHaikuCycle)}s infinite;
  }
""")
            } else {
                haikuKeyframes.append("""
  @keyframes $animName {
    0%, ${String.format(java.util.Locale.US, "%.2f", pctStart - 0.04)}% { opacity: 0; transform: translate(-50%, -46%); }
    ${String.format(java.util.Locale.US, "%.2f", pctStart)}% { opacity: 0; transform: translate(-50%, -46%); }
    ${String.format(java.util.Locale.US, "%.2f", pctFadeIn)}% { opacity: 1; transform: translate(-50%, -50%); }
    ${String.format(java.util.Locale.US, "%.2f", pctFadeOut)}% { opacity: 1; transform: translate(-50%, -50%); }
    ${String.format(java.util.Locale.US, "%.2f", pctHidden)}% { opacity: 0; transform: translate(-50%, -54%); }
    ${String.format(java.util.Locale.US, "%.2f", pctEnd)}%, 100% { opacity: 0; transform: translate(-50%, -54%); }
  }
  .haiku-el-$hIdx {
    animation: $animName ${String.format(java.util.Locale.US, "%.1f", totalHaikuCycle)}s infinite;
  }
""")
            }
            haikuItemsHtml.append("      <div class=\"haiku-item haiku-el-$hIdx\">${phrases[i]}</div>\n")
        }

        // Редкий сюрреалистичный гость Чипльдука (раз в 3 минуты)
        val rareGuests = listOf("🛸", "(づ￣ ³￣)づ", "🫖", "🪐", "🦕", "(ツ)_/¯")
        val activeRareGuest = rareGuests[rand.nextInt(rareGuests.size)]
        val guestTop = 20 + rand.nextInt(55)

        // Богатый алфавит из более чем 160 символов, знаков и каомодзи
        val glyphsPool = listOf(
            // Каомодзи (японские эмоции и персонажи)
            "ʕ•ᴥ•ʔ", "(⊙_☉)", "(¬‿¬)", "( ﾟヮﾟ)", "(ಠ_ಠ)", "(づ｡◕‿‿◕｡)づ",
            "(o˘◡˘o)", "(°o°)", "(ツ)", "(^_−)☆", "(•‿•)", "(¬_¬)",
            "(⊙︿⊙)", "(o_O)", "(╯°□°)╯", "(◕‿◕)", "(ง •_•)ง", "(・_・)",
            "(｡♥‿♥｡)", "( ´ ▽ ` )", "(^Д^)", "(ʘ‿ʘ)", "(눈_눈)", "(ʘ言ʘ)",
            "(;´Д`)", "(っ˘ω˘ς)", "(★ω★)", "(´• ω •`)", "( ˘⌣˘)",
            // Астрономия, космос и звезды
            "☼", "☾", "☽", "★", "☆", "✦", "✧", "☄", "🪐", "⯎", "✺", "❂",
            "✬", "✫", "✪", "✩", "✴", "✵", "✶", "🌌",
            // Сакральная геометрия и пиктограммы
            "◈", "◆", "◇", "❖", "▲", "▼", "◀", "▶", "◎", "◍", "●", "○",
            "◐", "◑", "◒", "◓", "⬡", "⬢", "֎", "۞", "⯐", "⯑", "⯒", "⯓",
            // Алхимия, стихии и природа
            "♨", "⚡", "☁", "☂", "❄", "☯", "⚗", "⚛", "☘", "✿", "❀", "❁",
            "❃", "⚓", "⚜", "♾", "⚕", "⚖", "⚘", "⸙",
            // Музыка, игра и Чипльдук
            "♫", "♪", "♬", "♭", "♮", "♯", "𝄞", "𝄢", "🛸", "🫖", "🦆",
            "♠", "♣", "♥", "♦", "♤", "♧", "♡", "♢", "♔", "♕", "♖", "♗", "♘", "♙",
            // Древние руны
            "ᚠ", "ᚢ", "ᚦ", "ᚨ", "ᚱ", "ᚲ", "ᚷ", "ᚹ", "ᚺ", "ᚾ", "ᛁ", "ᛃ", "ᛇ", "ᛈ", "ᛉ", "ᛊ", "ᛏ", "ᛒ", "ᛖ", "ᛗ", "ᛚ", "ᛜ", "ᛞ", "ᛟ",
            // Знаки зодиака
            "♈", "♉", "♊", "♋", "♌", "♍", "♎", "♏", "♐", "♑", "♒", "♓"
        )

        // Мягкая ненавязчивая пастельная палитра для медитативного OLED-экрана
        val pastelColors = listOf(
            "#F4B6C2", "#D1C4E9", "#A7F3D0", "#86EFAC", "#FDE68A",
            "#FED7AA", "#BAE6FD", "#E2E8F0", "#FECDD3", "#FBCFE8",
            "#CBD5E1", "#99F6E4"
        )

        // -------------------------------------------------------------------------
        // ВАРИАНТ А: «Генеративная физика упругих столкновений (2D Elastic Collisions)»
        // 4 частицы непрерывно летают, рикошетят от стен (без смены символа),
        // при соударении друг с другом — отскакивают, и жребием мутирует СТРОГО ОДНА!
        // Чистый аппаратный CSS — ноль JS, ноль белых экранов!
        // -------------------------------------------------------------------------
        val totalSec = 60.0
        val dt = 0.25
        val stepsCount = (totalSec / dt).toInt()

        val radVw = 4.2 // радиус столкновения в vw
        val minX = 6.0 + radVw
        val maxX = 94.0 - radVw
        val minY = 8.0 + radVw
        val maxY = 90.0 - radVw
        val ratioY = 1.777 // поправка 16:9 для равной скорости в пикселях

        // Классы состояния физических частиц
        class SimBody(
            val id: Int,
            var x: Double,
            var y: Double,
            var vx: Double,
            var vy: Double,
            var rot: Double,
            val vRot: Double
        )

        class MutationEvt(val timeSec: Double, val glyph: String, val color: String, val size: Int)
        class SparkEvt(val timeSec: Double, val x: Double, val y: Double)

        val bodies = mutableListOf<SimBody>()
        val startPositions = listOf(
            Pair(18.0 + rand.nextDouble() * 8.0, 20.0 + rand.nextDouble() * 8.0),
            Pair(74.0 + rand.nextDouble() * 8.0, 20.0 + rand.nextDouble() * 8.0),
            Pair(74.0 + rand.nextDouble() * 8.0, 72.0 + rand.nextDouble() * 8.0),
            Pair(18.0 + rand.nextDouble() * 8.0, 72.0 + rand.nextDouble() * 8.0)
        )

        for (i in 0..3) {
            val ang = rand.nextDouble() * Math.PI * 2
            val spd = 1.9 + rand.nextDouble() * 0.8 // спокойный дрейф
            val rotSpd = (14.0 + rand.nextDouble() * 18.0) * (if (rand.nextBoolean()) 1 else -1)
            bodies.add(
                SimBody(
                    id = i,
                    x = startPositions[i].first,
                    y = startPositions[i].second,
                    vx = Math.cos(ang) * spd,
                    vy = (Math.sin(ang) * spd) / ratioY,
                    rot = rand.nextDouble() * 360.0,
                    vRot = rotSpd
                )
            )
        }

        val initialStates = bodies.map { Triple(it.x, it.y, it.rot) }
        val trajectory = List(4) { mutableListOf<Triple<Double, Double, Double>>() } // x, y, rot на каждом шаге
        val bodyMutations = List(4) { mutableListOf<MutationEvt>() }
        val sparkEvents = mutableListOf<SparkEvt>()
        val lastPairCollision = Array(4) { DoubleArray(4) { -10.0 } }

        // Главный физический цикл симуляции
        for (step in 0..stepsCount) {
            val t = step * dt

            // 1. Продвижение тел
            for (b in bodies) {
                b.x += b.vx * dt
                b.y += b.vy * dt
                b.rot += b.vRot * dt

                // Рикошет от 4 краев экрана (символ НЕ МЕНЯЕТСЯ!)
                if (b.x < minX) { b.x = minX; b.vx = Math.abs(b.vx); }
                else if (b.x > maxX) { b.x = maxX; b.vx = -Math.abs(b.vx); }
                if (b.y < minY) { b.y = minY; b.vy = Math.abs(b.vy); }
                else if (b.y > maxY) { b.y = maxY; b.vy = -Math.abs(b.vy); }
            }

            // 2. Проверка упругих столкновений между частицами (все 6 пар)
            for (i in 0..3) {
                for (j in (i + 1)..3) {
                    val b1 = bodies[i]
                    val b2 = bodies[j]
                    val dx = b2.x - b1.x
                    val dy = (b2.y - b1.y) * ratioY
                    val dist = Math.sqrt(dx * dx + dy * dy)
                    val minDist = radVw * 2.1 // соприкосновение

                    // Умеренная частота: соударения каждые 8-12 секунд
                    if (dist < minDist && (t - lastPairCollision[i][j]) > 8.0) {
                        lastPairCollision[i][j] = t
                        lastPairCollision[j][i] = t

                        // Раздвигаем частицы (overlap resolution)
                        val overlap = (minDist - dist) + 0.1
                        val nx = dx / (if (dist > 0.001) dist else 1.0)
                        val ny = dy / (if (dist > 0.001) dist else 1.0)

                        b1.x -= nx * overlap * 0.5
                        b1.y -= (ny / ratioY) * overlap * 0.5
                        b2.x += nx * overlap * 0.5
                        b2.y += (ny / ratioY) * overlap * 0.5

                        // 2D Elastic Collision formula (обмен импульсами)
                        val kx = b2.vx - b1.vx
                        val ky = (b2.vy - b1.vy) * ratioY
                        val p = (nx * kx + ny * ky) // проекция импульса

                        if (p < 0) { // сближаются
                            b1.vx += p * nx
                            b1.vy += (p * ny) / ratioY
                            b2.vx -= p * nx
                            b2.vy -= (p * ny) / ratioY
                        }

                        // ПРАВИЛО: МУТИРУЕТ СТРОГО ОДИН ИЗ ДВУХ УЧАСТНИКОВ!
                        val victim = if (rand.nextBoolean()) i else j
                        val newG = glyphsPool[rand.nextInt(glyphsPool.size)]
                        val newC = pastelColors[rand.nextInt(pastelColors.size)]
                        val newS = 46 + rand.nextInt(24)
                        bodyMutations[victim].add(MutationEvt(t, newG, newC, newS))

                        // Искра соударения
                        sparkEvents.add(SparkEvt(t, (b1.x + b2.x) / 2.0, (b1.y + b2.y) / 2.0))
                    }
                }
            }

            // 3. Бесшовная интерполяция к начальным координатам в последние 4 секунды
            if (t >= 56.0) {
                val lambda = (t - 56.0) / 4.0
                for (i in 0..3) {
                    val b = bodies[i]
                    val (initX, initY, _) = initialStates[i]
                    b.x = (1.0 - lambda) * b.x + lambda * initX
                    b.y = (1.0 - lambda) * b.y + lambda * initY
                }
            }

            for (i in 0..3) {
                trajectory[i].add(Triple(bodies[i].x, bodies[i].y, bodies[i].rot))
            }
        }

        // Трансляция симуляции в чистый аппаратный CSS
        val cssFiguresHtml = StringBuilder()
        val cssKeyframes = StringBuilder()
        val sparksHtml = StringBuilder()

        // Генерация CSS-вспышек столкновений
        for (idx in sparkEvents.indices) {
            val sp = sparkEvents[idx]
            val pct = (sp.timeSec / totalSec) * 100.0
            cssKeyframes.append("""
  @keyframes spark_dyn_$idx {
    0%, ${String.format(java.util.Locale.US, "%.1f", pct - 0.2)}% { opacity: 0; transform: translate(-50%, -50%) scale(0.2); }
    ${String.format(java.util.Locale.US, "%.1f", pct)}% { opacity: 1; transform: translate(-50%, -50%) scale(1.6); }
    ${String.format(java.util.Locale.US, "%.1f", pct + 1.0)}% { opacity: 0; transform: translate(-50%, -50%) scale(2.3); }
    100% { opacity: 0; }
  }
  .spark-el-$idx {
    top: ${String.format(java.util.Locale.US, "%.1f", sp.y)}vh;
    left: ${String.format(java.util.Locale.US, "%.1f", sp.x)}vw;
    animation: spark_dyn_$idx ${totalSec}s infinite;
  }
""")
            sparksHtml.append("    <div class=\"spark-burst spark-el-$idx\">✦</div>\n")
        }

        // Генерация CSS-траекторий и стадий мутаций для 4 фигурок
        for (fIdx in 0..3) {
            val figNum = fIdx + 1
            val kfPoints = StringBuilder()

            // Записываем ключевые кадры полета (каждые 3 шага = 0.75 сек для гладкости и легкости CSS)
            for (step in 0..stepsCount step 3) {
                val pct = (step.toDouble() / stepsCount) * 100.0
                val (x, y, rot) = trajectory[fIdx][step]
                kfPoints.append("    ${String.format(java.util.Locale.US, "%.1f", pct)}% { transform: translate3d(${String.format(java.util.Locale.US, "%.1f", x)}vw, ${String.format(java.util.Locale.US, "%.1f", y)}vh, 0) rotate(${String.format(java.util.Locale.US, "%.1f", rot)}deg); }\n")
            }
            // Точный последний кадр 100%
            val (endX, endY, endRot) = trajectory[fIdx].last()
            kfPoints.append("    100.0% { transform: translate3d(${String.format(java.util.Locale.US, "%.1f", endX)}vw, ${String.format(java.util.Locale.US, "%.1f", endY)}vh, 0) rotate(${String.format(java.util.Locale.US, "%.1f", endRot)}deg); }\n")

            cssKeyframes.append("""
  @keyframes fly_body_$figNum {
$kfPoints  }
  .fig-box-$figNum {
    animation: fly_body_$figNum ${totalSec}s linear infinite;
  }
""")

            // Мутации для этой фигурки: разбиваем 0..100% на интервалы
            val mutations = bodyMutations[fIdx]
            val intervals = mutableListOf<Triple<Double, Double, MutationEvt?>>()
            var lastP = 0.0

            if (mutations.isEmpty()) {
                intervals.add(Triple(0.0, 100.0, null))
            } else {
                for (m in mutations) {
                    val mPct = (m.timeSec / totalSec) * 100.0
                    intervals.add(Triple(lastP, mPct, m))
                    lastP = mPct
                }
                intervals.add(Triple(lastP, 100.0, null))
            }

            val stagesHtml = StringBuilder()
            val initGlyph = glyphsPool[rand.nextInt(glyphsPool.size)]
            val initColor = pastelColors[rand.nextInt(pastelColors.size)]
            val initSize = 44 + rand.nextInt(28)

            for (sIdx in intervals.indices) {
                val sNum = sIdx + 1
                val (stStart, stEnd, mut) = intervals[sIdx]
                val g = mut?.glyph ?: initGlyph
                val c = mut?.color ?: initColor
                val s = mut?.size ?: initSize

                val animName = "stage_body_${figNum}_$sNum"
                if (stStart == 0.0) {
                    cssKeyframes.append("""
  @keyframes $animName {
    0% { opacity: 1; transform: translate(-50%, -50%) scale(1.0); }
    ${String.format(java.util.Locale.US, "%.1f", stEnd - 0.3)}% { opacity: 1; transform: translate(-50%, -50%) scale(1.0); }
    ${String.format(java.util.Locale.US, "%.1f", stEnd)}% { opacity: 0; transform: translate(-50%, -50%) scale(0.3); }
    100% { opacity: 0; }
  }
""")
                } else {
                    cssKeyframes.append("""
  @keyframes $animName {
    0%, ${String.format(java.util.Locale.US, "%.1f", stStart - 0.1)}% { opacity: 0; transform: translate(-50%, -50%) scale(0.3); }
    ${String.format(java.util.Locale.US, "%.1f", stStart)}% { opacity: 1; transform: translate(-50%, -50%) scale(1.28); }
    ${String.format(java.util.Locale.US, "%.1f", stStart + 1.0)}% { opacity: 1; transform: translate(-50%, -50%) scale(1.0); }
    ${String.format(java.util.Locale.US, "%.1f", stEnd - 0.3)}% { opacity: 1; transform: translate(-50%, -50%) scale(1.0); }
    ${String.format(java.util.Locale.US, "%.1f", stEnd)}% { opacity: 0; transform: translate(-50%, -50%) scale(0.3); }
    100% { opacity: 0; }
  }
""")
                }

                cssKeyframes.append("""
  .fig-box-$figNum .stg-$sNum {
    animation: $animName ${totalSec}s infinite;
    font-size: ${s}px;
    color: $c;
  }
""")
                stagesHtml.append("      <div class=\"glyph-stage stg-$sNum\">$g</div>\n")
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

  /* Центральный диск — сцена для японского трехстишия */
  .center-stage {
    position: absolute;
    top: 50%;
    left: 50%;
    transform: translate(-50%, -50%);
    z-index: 20;
    display: flex;
    align-items: center;
    justify-content: center;
    pointer-events: none;
  }

  .pulse-disc {
    width: 380px;
    height: 380px;
    border-radius: 50%;
    background: radial-gradient(circle, #16161D 0%, #0D0D12 70%, #050508 100%);
    border: 2.5px solid $activeBorderColor;
    box-shadow: 0 0 35px rgba($activeRgb, 0.4), inset 0 0 25px rgba($activeRgb, 0.2);
    display: flex;
    align-items: center;
    justify-content: center;
    position: relative;
    padding: 30px;
    animation: discPulse ${String.format(java.util.Locale.US, "%.1f", pulseSec)}s ease-in-out infinite alternate;
  }

  @keyframes discPulse {
    0% { transform: scale(0.96); box-shadow: 0 0 25px rgba($activeRgb, 0.3); }
    100% { transform: scale(1.04); box-shadow: 0 0 45px rgba($activeRgb, 0.5); }
  }

  .haiku-item {
    position: absolute;
    top: 50%;
    left: 50%;
    transform: translate(-50%, -50%);
    width: 310px;
    max-height: 310px;
    display: flex;
    flex-direction: column;
    align-items: center;
    justify-content: center;
    text-align: center;
    font-size: 21px;
    font-weight: 400;
    line-height: 1.65;
    color: $activeHaikuColor;
    font-style: italic;
    text-shadow: 0 2px 14px rgba(0, 0, 0, 0.98);
    opacity: 0;
    pointer-events: none;
    white-space: normal;
  }

$haikuKeyframes
</style>
</head>
<body style="background:#000000 !important; margin:0; padding:0; overflow:hidden;">

  <div id="css-layer">
$cssFiguresHtml
$sparksHtml  </div>

  <div class="rare-guest">$activeRareGuest</div>

  <!-- Центральный круг с последовательно сменяющимися хокку (без наложений) -->
  <div class="center-stage">
    <div class="pulse-disc">
$haikuItemsHtml    </div>
  </div>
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

    private const val SAVER_PKG = "ru.yandex.station.saver"
    private const val SAVER_VERSION = 2
    private const val SAVER_START = "am start -n $SAVER_PKG/.SaverActivity -f 0x10000000"

    /** Заставка 4duk живёт на Станции как маленькое приложение: ставим один раз (и при обновлении версии). */
    suspend fun ensureChiplDeployed(context: Context, adbClient: AdbClient): Boolean = withContext(Dispatchers.IO) {
        try {
            val check = adbClient.execute("dumpsys package $SAVER_PKG | grep versionCode").getOrNull().orEmpty()
            if (Regex("versionCode=$SAVER_VERSION\\b").containsMatchIn(check)) return@withContext true

            val bytes = context.assets.open("station_saver.apk").use { it.readBytes() }
            val b64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
            val tmpB64 = "/data/local/tmp/saver.b64"
            val tmpApk = "/data/local/tmp/saver.apk"
            adbClient.execute("rm -f $tmpB64 $tmpApk")
            var i = 0
            while (i < b64.length) {
                val end = minOf(i + 1500, b64.length)
                adbClient.execute("printf '%s' '${b64.substring(i, end)}' >> $tmpB64")
                i = end
            }
            adbClient.execute("toybox base64 -d $tmpB64 > $tmpApk && rm -f $tmpB64 && chmod 644 $tmpApk")
            val res = adbClient.execute("pm install -r $tmpApk; rm -f $tmpApk").getOrNull().orEmpty()
            res.contains("Success")
        } catch (_: Exception) {
            false
        }
    }

    suspend fun showTvChipl(adbClient: AdbClient, streamUrl: String) = withContext(Dispatchers.IO) {
        try {
            adbClient.execute("echo 1 > /data/local/tmp/current_radio_active")
            // 1. Гасим старые экранные процессы (прелоадер кинозала / старая заставка) и сбрасываем музыку Алисы
            adbClient.execute("am force-stop com.android.htmlviewer; am force-stop $SAVER_PKG; (sh /data/local/tmp/quasar_stop_music.sh) >/dev/null 2>&1 &")
            kotlinx.coroutines.delay(100)
            // 2. Останавливаем лишние приложения и очищаем память
            adbClient.execute("am force-stop org.smarttube.stable; am force-stop org.schabi.newpipe; am force-stop top.rootu.lampa; am force-stop com.softwinner.fireplayer")
            adbClient.execute("su 0 sh -c 'echo 3 > /proc/sys/vm/drop_caches'")
            // 3. Включаем экран, предотвращаем засыпание
            adbClient.execute("svc power stayon true; input keyevent 224")
            // 4. Запускаем надежный фоновый аудиопоток через StartActivity с начальным адаптивным буфером 2000 мс
            adbClient.execute("am force-stop org.videolan.vlc; am start -n org.videolan.vlc/.StartActivity -a android.intent.action.VIEW -d \"$streamUrl\" -t \"audio/*\" --ez from_start true --ei network-caching 2000 --es extra_network_caching 2000 --ei live-caching 2000")
            kotlinx.coroutines.delay(1200)
            // 5. Запускаем автономную заставку поверх плеера
            adbClient.execute(SAVER_START)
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
            adbClient.execute("am force-stop org.videolan.vlc; am start -n org.videolan.vlc/.StartActivity -a android.intent.action.VIEW -d \"$streamUrl\" -t \"audio/*\" --ez from_start true --ei network-caching 2000 --es extra_network_caching 2000 --ei live-caching 2000")
            kotlinx.coroutines.delay(1200)
            adbClient.execute(SAVER_START)
        } catch (_: Exception) {}
    }

    suspend fun hideTvChipl(adbClient: AdbClient) = withContext(Dispatchers.IO) {
        try {
            adbClient.execute("echo 0 > /data/local/tmp/current_radio_active; am force-stop com.android.htmlviewer; am force-stop $SAVER_PKG; am force-stop org.videolan.vlc; input keyevent 86; am start -a android.intent.action.MAIN -c android.intent.category.HOME; input keyevent 3")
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
