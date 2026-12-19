package ru.yandex.station.remote.data

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

class HistoryRepository(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("yandex_station_cinema_history", Context.MODE_PRIVATE)
    private val cacheLock = Any()
    private val listCache = mutableMapOf<String, List<MovieItem>>()

    companion object {
        private const val KEY_HISTORY = "history_list"
        private const val KEY_FAVORITES = "favorites_list"
        private const val KEY_WATCH_LATER = "watch_later_list"
        private const val KEY_PROGRESS_PREFIX = "progress_"
        private const val KEY_LAST_FILE_PREFIX = "last_file_"
    }

    data class SavedProgress(
        val fileId: Int,
        val fileName: String,
        val positionSec: Long
    )

    fun savePlaybackProgress(torrentHash: String, fileId: Int, fileName: String, positionSec: Long) {
        val h = torrentHash.lowercase()
        prefs.edit()
            .putLong("${KEY_PROGRESS_PREFIX}${h}_$fileId", positionSec)
            .putInt("${KEY_LAST_FILE_PREFIX}$h", fileId)
            .putString("${KEY_LAST_FILE_PREFIX}${h}_name", fileName)
            .apply()
    }

    fun getFilePositionSec(torrentHash: String, fileId: Int): Long {
        return prefs.getLong("${KEY_PROGRESS_PREFIX}${torrentHash.lowercase()}_$fileId", 0L)
    }

    fun getLastProgressForTorrent(torrentHash: String): SavedProgress? {
        val h = torrentHash.lowercase()
        val fileId = prefs.getInt("${KEY_LAST_FILE_PREFIX}$h", -1)
        if (fileId < 0) return null
        val fileName = prefs.getString("${KEY_LAST_FILE_PREFIX}${h}_name", "") ?: ""
        val pos = prefs.getLong("${KEY_PROGRESS_PREFIX}${h}_$fileId", 0L)
        return SavedProgress(fileId = fileId, fileName = fileName, positionSec = pos)
    }

    private fun isLegacyCurated(id: String): Boolean {
        return id.startsWith("nov_") || id.startsWith("top_") ||
            id.startsWith("ser_") || id.startsWith("cls_") ||
            id.startsWith("search_help_")
    }

    private fun extractBtihHash(magnetOrId: String): String? {
        if (magnetOrId.isBlank()) return null
        val match = Regex("xt=urn:btih:([a-fA-F0-9]{40}|[a-zA-Z2-7]{32})", RegexOption.IGNORE_CASE).find(magnetOrId)
        if (match != null) return match.groupValues[1].lowercase()
        if (magnetOrId.startsWith("remote_") || magnetOrId.startsWith("torrent_")) {
            val suffix = magnetOrId.substringAfter('_').lowercase()
            if (suffix.length == 40 || suffix.length == 32) return suffix
        }
        return null
    }

    private fun isSameMovie(a: MovieItem, b: MovieItem): Boolean {
        if (a.id.isNotBlank() && a.id == b.id) return true
        if (a.magnetUrl.isNotBlank() && a.magnetUrl.equals(b.magnetUrl, ignoreCase = true)) return true
        val hashA = extractBtihHash(a.magnetUrl) ?: extractBtihHash(a.id)
        val hashB = extractBtihHash(b.magnetUrl) ?: extractBtihHash(b.id)
        if (hashA != null && hashB != null && hashA == hashB) return true
        return false
    }

    fun getHistory(): List<MovieItem> {
        return readList(KEY_HISTORY).filterNot { isLegacyCurated(it.id) }
    }

    fun addToHistory(movie: MovieItem) {
        val current = getHistory().toMutableList()
        current.removeAll { isSameMovie(it, movie) }
        current.add(0, movie)
        if (current.size > 50) {
            current.removeAt(current.size - 1)
        }
        saveList(KEY_HISTORY, current)
    }

    fun removeFromHistory(movieId: String) {
        val current = getHistory().toMutableList()
        current.removeAll { it.id == movieId }
        saveList(KEY_HISTORY, current, commitNow = true)
    }

    fun removeFromHistory(movie: MovieItem) {
        val current = getHistory().toMutableList()
        current.removeAll { isSameMovie(it, movie) }
        saveList(KEY_HISTORY, current, commitNow = true)
    }

    fun getFavorites(): List<MovieItem> {
        return readList(KEY_FAVORITES)
    }

    fun getWatchLater(): List<MovieItem> {
        return readList(KEY_WATCH_LATER)
    }

    fun addToWatchLater(movie: MovieItem) {
        val current = getWatchLater().toMutableList()
        current.removeAll { isSameMovie(it, movie) }
        current.add(0, movie.copy(category = "Смотреть позже"))
        if (current.size > 100) current.removeAt(current.size - 1)
        saveList(KEY_WATCH_LATER, current)
    }

    fun removeFromWatchLater(movieId: String) {
        val current = getWatchLater().toMutableList()
        current.removeAll { it.id == movieId }
        saveList(KEY_WATCH_LATER, current, commitNow = true)
    }

    fun removeFromWatchLater(movie: MovieItem) {
        val current = getWatchLater().toMutableList()
        current.removeAll { isSameMovie(it, movie) }
        saveList(KEY_WATCH_LATER, current, commitNow = true)
    }

    fun isFavorite(movieId: String): Boolean {
        return getFavorites().any { it.id == movieId }
    }

    fun addToFavorites(movie: MovieItem) {
        val current = getFavorites().toMutableList()
        current.removeAll { isSameMovie(it, movie) }
        current.add(0, movie.copy(isFavorite = true, category = "Закладки"))
        if (current.size > 100) current.removeAt(current.size - 1)
        saveList(KEY_FAVORITES, current)
    }

    fun removeFromFavorites(movieId: String) {
        val current = getFavorites().toMutableList()
        current.removeAll { it.id == movieId }
        saveList(KEY_FAVORITES, current, commitNow = true)
    }

    fun removeFromFavorites(movie: MovieItem) {
        val current = getFavorites().toMutableList()
        current.removeAll { isSameMovie(it, movie) }
        saveList(KEY_FAVORITES, current, commitNow = true)
    }

    fun toggleFavorite(movie: MovieItem): Boolean {
        val current = getFavorites().toMutableList()
        val exists = current.any { it.id == movie.id }
        if (exists) {
            current.removeAll { it.id == movie.id }
            saveList(KEY_FAVORITES, current)
            return false
        } else {
            current.add(0, movie.copy(isFavorite = true))
            saveList(KEY_FAVORITES, current)
            return true
        }
    }

    private fun readList(key: String): List<MovieItem> {
        synchronized(cacheLock) {
            listCache[key]?.let { return it }
            val jsonString = prefs.getString(key, null) ?: return emptyList<MovieItem>().also { listCache[key] = it }
            val parsed = try {
                val jsonArray = JSONArray(jsonString)
                val list = mutableListOf<MovieItem>()
                for (i in 0 until jsonArray.length()) {
                    val obj = jsonArray.getJSONObject(i)
                    list.add(
                        MovieItem(
                            id = obj.getString("id"),
                            title = obj.getString("title"),
                            year = obj.optString("year", ""),
                            quality = obj.optString("quality", "1080p"),
                            size = obj.optString("size", ""),
                            seeds = obj.optInt("seeds", 0),
                            magnetUrl = obj.getString("magnetUrl"),
                            category = obj.optString("category", "История"),
                            description = obj.optString("description", ""),
                            isFavorite = obj.optBoolean("isFavorite", false)
                        )
                    )
                }
                list
            } catch (_: Exception) {
                emptyList()
            }
            listCache[key] = parsed
            return parsed
        }
    }

    private fun saveList(key: String, list: List<MovieItem>, commitNow: Boolean = false) {
        val snapshot = list.toList()
        synchronized(cacheLock) {
            listCache[key] = snapshot
            val array = JSONArray()
            for (item in snapshot) {
                val obj = JSONObject().apply {
                    put("id", item.id)
                    put("title", item.title)
                    put("year", item.year)
                    put("quality", item.quality)
                    put("size", item.size)
                    put("seeds", item.seeds)
                    put("magnetUrl", item.magnetUrl)
                    put("category", item.category)
                    put("description", item.description)
                    put("isFavorite", item.isFavorite)
                }
                array.put(obj)
            }
            val editor = prefs.edit().putString(key, array.toString())
            if (commitNow) editor.commit() else editor.apply()
        }
    }
}
