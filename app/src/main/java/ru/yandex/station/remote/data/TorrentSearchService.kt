package ru.yandex.station.remote.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.regex.Pattern

data class TorrentRelease(
    val title: String,
    val size: String,
    val seeds: Int,
    val peers: Int = 0,
    val magnetUrl: String
) {
    val infoHash: String? get() = RemotePreferences.extractInfoHash(magnetUrl)

    val containerBadge: String get() {
        val lower = title.lowercase()
        return when {
            lower.contains(".mkv") || Regex("\\bmkv\\b").containsMatchIn(lower) -> "MKV"
            lower.contains(".mp4") || Regex("\\bmp4\\b").containsMatchIn(lower) -> "MP4"
            lower.contains(".avi") || Regex("\\b(avi|xvid|divx)\\b").containsMatchIn(lower) -> "AVI"
            lower.contains("avc") || lower.contains("x264") || lower.contains("h264") || lower.contains("h.264") -> "MKV"
            else -> ""
        }
    }

    val isLegacyAvi: Boolean get() {
        val lower = title.lowercase()
        return lower.contains(".avi") || Regex("\\b(avi|xvid|divx)\\b").containsMatchIn(lower)
    }

    val isHeavyForStation: Boolean get() {
        val lower = title.lowercase()
        val hasHeavyFormat = lower.contains("2160") ||
            lower.contains("4k") ||
            lower.contains("1080i") ||
            lower.contains("remux") ||
            lower.contains("bdmv") ||
            lower.contains(".ts") ||
            Regex("\\bts\\b").containsMatchIn(lower)
        if (hasHeavyFormat) return true
        val sizeLower = size.lowercase().replace(",", ".")
        val gbMatch = Regex("([0-9]+(?:\\.[0-9]+)?)\\s*(?:gb|гб)").find(sizeLower)
        val gbVal = gbMatch?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0
        return gbVal > 6.0
    }

    val isPreferredContainer: Boolean get() {
        if (isLegacyAvi) return false
        val lower = title.lowercase()
        return lower.contains(".mkv") ||
            lower.contains(".mp4") ||
            Regex("\\b(mkv|mp4|avc|x264|h264|h\\.264|hevc|x265)\\b").containsMatchIn(lower)
    }
}

object TorrentSearchService {

    private val MIRRORS = listOf(
        "http://rutor.info",
        "https://rutor.is"
    )

    // Запоминаем последнее рабочее зеркало, чтобы не ждать таймаут на заблокированном адресе
    @Volatile
    private var lastWorkingMirror: String? = null

    private val rowPattern = Pattern.compile("<tr class=\"[gt]um\">(.*?)</tr>", Pattern.DOTALL)
    private val magPattern = Pattern.compile("href=\"(magnet:\\?xt=[^\"]+)\"")
    private val titlePattern = Pattern.compile("<a href=\"/torrent/\\d+/[^\"]*\">([^<]+)</a>")
    private val sizePattern = Pattern.compile("<td align=\"right\">([^<]+)</td>")
    private val seedsPattern = Pattern.compile("<span class=\"green\">.*?(\\d+)</span>", Pattern.DOTALL)

    suspend fun searchReleases(movieTitle: String, originalTitle: String = "", year: String = ""): List<TorrentRelease> = withContext(Dispatchers.IO) {
        val results = mutableListOf<TorrentRelease>()

        // 1. Поиск по русскому названию (с годом или без)
        val query1 = if (year.length == 4 && movieTitle.isNotBlank()) "$movieTitle $year" else movieTitle
        val found1 = queryMirror(query1)
        results.addAll(found1)

        // 2. Если по точному названию с годом мало результатов, пробуем без года
        if (results.size < 5 && year.isNotBlank() && movieTitle.isNotBlank()) {
            val foundWithoutYear = queryMirror(movieTitle)
            for (item in foundWithoutYear) {
                if (results.none { it.magnetUrl.substringBefore("&") == item.magnetUrl.substringBefore("&") }) {
                    results.add(item)
                }
            }
        }

        // 3. Если мало результатов и есть оригинальное название, ищем по оригинальному
        if (results.size < 3 && originalTitle.isNotBlank() && !originalTitle.equals(movieTitle, ignoreCase = true)) {
            val queryOrig = if (year.length == 4) "$originalTitle $year" else originalTitle
            val foundOrig = queryMirror(queryOrig)
            for (item in foundOrig) {
                if (results.none { it.magnetUrl.substringBefore("&") == item.magnetUrl.substringBefore("&") }) {
                    results.add(item)
                }
            }
        }

        // Сортировка: приоритет MKV/MP4 над старыми AVI, затем по сидам
        sortReleasesForStation(results, emptySet())
    }

    fun sortReleasesForStation(releases: List<TorrentRelease>, badHashes: Set<String>): List<TorrentRelease> {
        val normalizedBad = badHashes.map { it.lowercase() }.toSet()
        return releases.sortedWith(
            compareBy<TorrentRelease>(
                // 0 = хорошая/новая раздача, 1 = в чёрном списке (уходит в конец)
                { rel ->
                    val h = rel.infoHash
                    if (h != null && normalizedBad.contains(h)) 1 else 0
                },
                // 0 = лёгкий MKV/MP4/H.264, 1 = неизвестный формат, 2 = тяжёлый (4K/1080i/TS/>6 ГБ), 3 = старый AVI/XviD/DivX
                { rel ->
                    when {
                        rel.isLegacyAvi -> 3
                        rel.isHeavyForStation -> 2
                        rel.isPreferredContainer -> 0
                        else -> 1
                    }
                }
            ).thenByDescending { it.seeds }
        )
    }

    private fun queryMirror(query: String): List<TorrentRelease> {
        val trimmed = query.trim()
        if (trimmed.isBlank()) return emptyList()

        val orderedMirrors = lastWorkingMirror?.let { preferred ->
            listOf(preferred) + MIRRORS.filterNot { it == preferred }
        } ?: MIRRORS

        val encoded = URLEncoder.encode(trimmed, "UTF-8")
        for (mirror in orderedMirrors) {
            var conn: HttpURLConnection? = null
            try {
                val searchUrl = "$mirror/search/0/0/0/0/$encoded"
                conn = (URL(searchUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 4500
                    readTimeout = 6500
                    setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
                }
                if (conn.responseCode in 200..299) {
                    val html = conn.inputStream.bufferedReader().use { it.readText() }
                    val parsed = parseRutorHtml(html)
                    if (parsed.isNotEmpty()) {
                        lastWorkingMirror = mirror
                        return parsed
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { conn?.disconnect() } catch (_: Exception) {}
            }
        }
        return emptyList()
    }

    private fun parseRutorHtml(html: String): List<TorrentRelease> {
        val items = mutableListOf<TorrentRelease>()
        val matcher = rowPattern.matcher(html)

        while (matcher.find()) {
            val row = matcher.group(1) ?: continue
            val mMag = magPattern.matcher(row)
            val mTitle = titlePattern.matcher(row)

            if (mMag.find() && mTitle.find()) {
                val rawMag = mMag.group(1) ?: ""
                val fullTitle = mTitle.group(1)
                    ?.replace("&nbsp;", " ")
                    ?.replace("&#039;", "'")
                    ?.replace("&quot;", "\"")
                    ?.trim() ?: ""

                val mSize = sizePattern.matcher(row)
                val sizeStr = if (mSize.find()) {
                    mSize.group(1)?.replace("&nbsp;", " ")?.trim() ?: ""
                } else ""

                val mSeeds = seedsPattern.matcher(row)
                val seedsCount = if (mSeeds.find()) {
                    mSeeds.group(1)?.toIntOrNull() ?: 0
                } else 0

                val enrichedMagnet = RuTrackerCollections.appendDefaultTrackers(rawMag)

                if (fullTitle.isNotBlank() && enrichedMagnet.startsWith("magnet:?")) {
                    items.add(
                        TorrentRelease(
                            title = fullTitle,
                            size = sizeStr,
                            seeds = seedsCount,
                            magnetUrl = enrichedMagnet
                        )
                    )
                }
            }
        }
        return items
    }
}
