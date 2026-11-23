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

    private const val FAVICON_B64 = "data:image/x-icon;base64,AAABAAQAMDAQAAEABABoBgAARgAAACAgEAABAAQA6AIAAK4GAAAYGBAAAQAEAOgBAACWCQAAEBAQAAEABAAoAQAAfgsAACgAAAAwAAAAYAAAAAEABAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAACffsAFoj7ACiR/ABBnfwAUqb8AG61/QCBvv0Aksf9AK7W/QDA3v4Ax+P9ANfq/gDg7v4A6PP+AP7+/gAAAAAA7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7LzNzN7u7u7u7u7u7u7u7u7u7u7sqJ7ukiMiIkRVd63u7u7u7u7u7u7u7IZDIF7uoCIiIhERESNE7u7u7u7u7u63QiEREU7u0xIiIiIiIhER7u7u7u7u7YUhISIiIT3u5QIiIiIiIiIi7u7u7u7tcxEiIiIiIiju7DASIiIiIiIi7u7u7uxyESIiIiIiIhXu7rUgEiIiIiIi7u7u7uYCIiIiIiIiIiGe7u6mMRIiIiIi7u7u7u1iERERIiIiIiE77u7u2DEiIiIi7u7ph3dzIjIyIQASIiITnu7u7tURIiIi7u62Z4mru7u5iHZDIREhFZ7u7u6BIiIi7u7u7u7u7u7u7u7tuWUiISRt7u7oEiIi7r7u7u7u7u7u7u7u7u7bq5dDfu7ucSIi507u7u7u3d3u7u7u7u7u7u7u7NN7u5BIikRa5dlREeHh3hnnd7u7u7u7u5D3u6yEiMSEiEREQXe7c1yEW7u7u7u7u7jXu7kEiIiIiIiIiFL7u7sQq7u62M1nu7rKe7oEiIiIiIiIiISju7u7O7ugTeVF+7uVO7rIiIiIiIiIiIhFd7u7u7pFu7ugJ7ug97tMSIiIiIiIiIiITju7u7jPu7u5E7uoc7uIiIiESIiIiIiIhFL7u6iju7u407uoc7tMiISQhARIiIiIiISfu6CruxnMZ7ug97tMSI66odUIRERERIQTu6Cru1TOO7uRe7rIiB+7u7typh2ZlREbu6yju7t7u7rGO7oEiFu7u7u7u7u7u7u7u7jPu7u7u7jPu7lEiInre7u7u7u7u7u7u7qFe7u7usyvu7CEiIhJEZ5ze7u7u7u7u7ugTfN2VIr7u5hIiIiIREiIkRWZmiIdb7u7FMiIibe7uohIiIiIiIiIiEhERERET3u7u6Yie7u7rMiIiIiIiIiIiIiIiIiIhTe7u7u7u7u6yEiIiIiIiIiIiIiIiIiIiAq7u7u7u7tciIiIiIiIiIiIiIiIiIiIRJq7u7u7ut0EiIiIiIiIiIiIiIiIiERJHzu7u6URUISIiIiIiIiIiIiIiIhEBNGru7u7rUhEREiIiIiIiIiIiIiIhEjVovu7u7upSEiIiIiIiIiIiIiIiIiIjm97u7u7u6VICIiIiIiIiIiIiIiIiIiIZ7u7u7u64QhIiIiIiIiIiIiIiIiIiIiIa7u7u2nUhEiIiIiIiIiIiIiIiIiIiIiIk3ZhkMgEiIiIiIiIiIiIiIiIiIiIiIiIiIiIRESIiIiIiIiIiIiIiIiIiIiIiIiIiISIiIiIiIiIiIiIiIiIiIiIiIiIiIiIiIiIiIiIiIiIiIiIiIiIiIiIiAAAAAAAAIiIAAAAAAAAiIgAAAAAAACIiAAAAAAAAIiIAAAAAAAAiIgAAAAAAACIiAAAAAAAAIiIAAAAAAAAiIgAAAAAAACIiAAAAAAAAIiIAAAAAAAAiIgAAAAAAACIiAAAAAAAAIiIAAAAAAAAiIgAAAAAAACIiAAAAAAAAIiIAAAAAAAAiIgAAAAAAACIiAAAAAAAAIiIAAAAAAAAiIgAAAAAAACIiAAAAAAAAIiIAAAAAAAAiIgAAAAAAACIiAAAAAAAAIiIAAAAAAAAiIgAAAAAAACIiAAAAAAAAIiIAAAAAAAAiIgAAAAAAACIiAAAAAAAAIiIAAAAAAAAiIgAAAAAAACIiAAAAAAAAIiIAAAAAAAAiIgAAAAAAACIiAAAAAAAAIiIAAAAAAAAiIgAAAAAAACIiAAAAAAAAIiIAAAAAAAAiIgAAAAAAACIiAAAAAAAAIiIAAAAAAAAiIgAAAAAAACIiAAAAAAAAIiIAAAAAAAAiIgAAAAAAACIiAAAAAAAAIiIAAAAAAAAiIgAAAAAAACIiKAAAACAAAABAAAAAAQAEAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAJ7+wAShvsAKJH8AEOe/ABQpfwAbrX8AIC+/QCSx/0ArdX9AMHf/QDJ4/0A2Ov+AODv/gDo8/4A/v7+AAAAAADu7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7qiIiazu7u7u7u7u7up2Ne5gEBESJGfu7u7u7pYxAAPukCIiISEQ7u7u7oQQEiIizuQBIiIiIu7u7oIAIiIiIG7uYgEiIiLu7u5wARESIiIa7u6DAiIi7ul4h0VUMiEBAX7u7mESIu7qvN7u7u65dTETau7nEiLq7u7u7u7u7u7tunVu7nAicZyXdpmZiK3u7u7uZO7jEiESEABd7LUF7u157uZe6BIiISIiE87uiu5zZU3uS+whIiIiIiEn7u7oK+5k7lftMSERIiIiEEru5I7uku5m7iIUYyEAAREAjuPOpCjuWO4hLu7Zh2VUQn7jntie7T3qIivu7u7u7u7u5z7u7uNu5wIiR4re7u7u7u5EjMcl7uISIhASI0VFZkfu51REju5gIiIiIhERERAAfu7t3u7mAiIiIiIiIiIiIAju7u7rQSIiIiIiIiIRACWN7uhnQgIiIiIiIiIBI1jO7ugwABIiIiIiIiIieM7u7ugwEiIiIiIiIiIiB+7u7qYxEiIiIiIiIiIiIhXdl1MQEiIiIiIiIiIiIiIiIhARIiIiIiIiIiIiIiIiIhIiIiIiIiIiIiIiIgAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAKAAAABgAAAAwAAAAAQAEAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAJ6+wARhfsAKZH8AEKe/ABQpfwAcLX8AIK+/QCSx/0AsNb9AMDf/gDH4v4A1+r+AODv/wDo8/4A/v7+AAAAAADu7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u7u6t6FZ3it7u7u7ut0MI5QEBESTu7u6EEBEH6xAiIhHu7tMAEiIS7sQgIiLuyYMSIhEATe7FESLuub7t26dkEmnucSK67u7u7u7u3Idt5gIyZTN9uEfu7e6G7iESARAp7nfsVmvnjmEhIiIQXu7kjrTqbnAiIRAQAX6V62XqbnBO2HVUQj6V623mjmA87u7u7u7lfu507jEhNWeJq5vsVmVd5wIiEQARERGO6ovugSIiIiIiEQA97u62ESIiIiIBE1ju5jMgIiIiIiJYru7nMBEiIiIiIgbu7oUgEiIiIiIiIhN2QhESIiIiIiIiIiIAESIiIiIiIiIAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAoAAAAEAAAACAAAAABAAQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAFr6AAF4+wAVh/sAKZH8AEae/ABSpvwAb7X9AJLH/QCx1v0AwN/+ANHn/gDi7/8A6/T+AP3+/gAAAAAA////AP///////////////93///////3Ij2RmeP/9hTEtYBES/8UBERf4QTP9qoiHQmvXE3mq/bvdmX9hIjFdl9mMicIhEROfh5bIxGp1Uyx7qLfTWt//37aZbZEhI1VDqojbIjMyERKP2YIjMzNnv8YiEjMzJfyWISMzMzMzMhEzMzMzAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=="

    fun generateRandomChiplHtml(context: Context): String {
        val rand = java.util.Random()
        val phrases = generatePelevinPhrases(context, count = 6)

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

            val delaySec = i * 75
            quoteStyles.append("""
  .q$qIdx {
    top: ${topPercent}%;
    left: ${leftPercent}%;
    animation-delay: ${delaySec}s;
  }
""")
            quotesHtml.append("  <div class=\"floating-quote q$qIdx\">«${phrases[i]}»</div>\n")
        }

        // 4 случайные разношерстные фигурки крупного размера (48-74px), вписанные в экран
        val figuresPool = listOf(
            "🐱", "🫖", "🍕", "🛸", "🧦", "🍌", "🐌", "🍞", "🐧", "🐟", "🍳", "🌵", "⏰", "🎩", "🧀", "🦆", "🥕", "☕", "🍩"
        ).shuffled().take(4)

        val orbitHtml = StringBuilder()
        val orbitStyles = StringBuilder()

        val baseDiameters = listOf(260, 410, 560, 710)

        for (i in figuresPool.indices) {
            val idx = i + 1
            val figure = figuresPool[i]
            val diameter = baseDiameters[i] + rand.nextInt(30)
            val duration = 9.0 + rand.nextDouble() * 25.0
            val delay = -(rand.nextDouble() * duration)
            val isClockwise = rand.nextBoolean()
            val animName = if (isClockwise) "orbitClockwise" else "orbitCounter"
            val fontSize = 48 + rand.nextInt(26) // достаточно большие, чтобы было отлично видно (48-74px)

            orbitStyles.append("""
  .o$idx { width: ${diameter}px; height: ${diameter}px; animation: $animName ${String.format(java.util.Locale.US, "%.1f", duration)}s linear infinite; animation-delay: ${String.format(java.util.Locale.US, "%.1f", delay)}s; }
  .o$idx .figure { font-size: ${fontSize}px; }
""")
            orbitHtml.append("  <div class=\"orbit o$idx\"><div class=\"figure\">$figure</div></div>\n")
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

  /* Центральный минималистичный круг без теней */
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
    border: 2px solid #FFCC00;
    display: flex;
    align-items: center;
    justify-content: center;
    animation: breathPulse 7s ease-in-out infinite alternate;
  }

  @keyframes breathPulse {
    0% { transform: scale(0.92); }
    100% { transform: scale(1.08); }
  }

  .favicon-img {
    width: 64px;
    height: 64px;
    image-rendering: pixelated;
    animation: slowSpin 24s linear infinite;
  }

  @keyframes slowSpin {
    from { transform: rotate(0deg); }
    to { transform: rotate(360deg); }
  }

  /* Сверхлегкие орбиты без теней */
  .orbit {
    position: absolute;
    top: 45%;
    left: 50%;
    border-radius: 50%;
    pointer-events: none;
    z-index: 10;
  }

  .figure {
    position: absolute;
    top: 50%;
    left: 100%;
    transform: translate(-50%, -50%);
  }

  @keyframes orbitClockwise {
    from { transform: translate(-50%, -50%) rotate(0deg); }
    to { transform: translate(-50%, -50%) rotate(360deg); }
  }

  @keyframes orbitCounter {
    from { transform: translate(-50%, -50%) rotate(360deg); }
    to { transform: translate(-50%, -50%) rotate(0deg); }
  }

$orbitStyles

  /* Всплывающие цитаты в случайных местах экрана */
  .floating-quote {
    position: absolute;
    max-width: 540px;
    background: #0A0A0D;
    border: 1px solid #282832;
    border-radius: 16px;
    padding: 16px 26px;
    font-size: 20px;
    font-weight: 500;
    line-height: 1.45;
    color: #FFE082;
    opacity: 0;
    z-index: 25;
    animation: pelevinFade 450s infinite;
    pointer-events: none;
    box-sizing: border-box;
  }

$quoteStyles

  @keyframes pelevinFade {
    0% { opacity: 0; transform: translateY(8px); }
    0.6% { opacity: 1; transform: translateY(0); }
    15.8% { opacity: 1; transform: translateY(0); }
    16.6% { opacity: 0; transform: translateY(-8px); }
    100% { opacity: 0; }
  }
</style>
</head>
<body>

  <!-- 4 случайные разношерстные фигурки случайного размера -->
$orbitHtml

  <!-- Центральный минималистичный круг с официальным фавиконом Чипльдука -->
  <div class="center-stage">
    <div class="pulse-disc">
      <img src="$FAVICON_B64" class="favicon-img" alt="4duk">
    </div>
  </div>

  <!-- Всплывающие фразы Пелевина в случайных координатах -->
$quotesHtml
</body>
</html>"""
    }

    private fun generatePelevinPhrases(context: Context, count: Int = 6): List<String> {
        val rand = java.util.Random()
        val text = try {
            context.assets.open("pelevin.txt").bufferedReader().use { it.readText() }
        } catch (_: Exception) { "" }

        if (text.isBlank()) {
            return listOf("Штуки любимые могут здесь быть.")
        }

        val words = text.split(Regex("\\s+")).filter { it.isNotBlank() }
        if (words.size < 50) return listOf("Штуки любимые могут здесь быть.")

        val index = HashMap<String, MutableList<Int>>()
        val starts = ArrayList<Int>()

        for (i in words.indices) {
            val w = words[i]
            val clean = w.replace(Regex("[^a-zA-Zа-яА-ЯёЁ0-9]"), "").lowercase(Locale.ROOT)
            if (clean.isNotEmpty()) {
                index.getOrPut(clean) { ArrayList() }.add(i)
            }
            if (w.isNotEmpty() && w[0].isUpperCase() && clean.length > 2) {
                starts.add(i)
            }
        }

        if (starts.isEmpty()) return listOf("Штуки любимые могут здесь быть.")

        val phrases = ArrayList<String>()
        for (n in 0 until count) {
            var bestPhrase = ""
            for (attempt in 0..20) {
                val startIdx = starts[rand.nextInt(starts.size)]
                val phrase = ArrayList<String>()
                phrase.add(words[startIdx])
                var currIdx = startIdx

                for (step in 0..22) {
                    val clean = words[currIdx].replace(Regex("[^a-zA-Zа-яА-ЯёЁ0-9]"), "").lowercase(Locale.ROOT)
                    val candidates = index[clean]
                    if (candidates.isNullOrEmpty()) break

                    currIdx = candidates[rand.nextInt(candidates.size)] + 1
                    if (currIdx >= words.size) break

                    val nextWord = words[currIdx]
                    phrase.add(nextWord)

                    if ((nextWord.endsWith(".") || nextWord.endsWith("!") || nextWord.endsWith("?")) && phrase.size >= 8) {
                        bestPhrase = phrase.joinToString(" ").trim()
                        break
                    }
                }
                if (bestPhrase.isNotEmpty()) break
            }
            if (bestPhrase.isEmpty()) {
                val safeStart = rand.nextInt((words.size - 12).coerceAtLeast(1))
                bestPhrase = words.subList(safeStart, (safeStart + 10).coerceAtMost(words.size)).joinToString(" ") + "."
            }
            phrases.add(bestPhrase)
        }
        return phrases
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
