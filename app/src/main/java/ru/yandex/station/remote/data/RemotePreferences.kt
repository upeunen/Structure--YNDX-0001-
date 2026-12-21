package ru.yandex.station.remote.data

import android.content.Context
import android.content.SharedPreferences

class RemotePreferences(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("yandex_station_remote_prefs", Context.MODE_PRIVATE)

    companion object {
        private const val KEY_IP = "station_ip"
        private const val KEY_PORT = "station_port"
        private const val KEY_RUTRACKER_LOGIN = "rutracker_login"
        private const val KEY_RUTRACKER_PASS = "rutracker_pass"
        private const val KEY_LAST_RUTRACKER_URL = "last_rutracker_url"
        private const val KEY_RUTRACKER_COOKIES = "rutracker_cookies"
        private const val KEY_RUTRACKER_USER_AGENT = "rutracker_ua"
        private const val KEY_RUTRACKER_LAST_SYNC = "rutracker_last_sync"
        private const val KEY_ENABLED_CATEGORIES = "rutracker_enabled_categories"
        private const val KEY_CUSTOM_CATEGORIES = "rutracker_custom_categories"
        private const val KEY_VOICE_BEEP_ENABLED = "voice_beep_enabled"
        private const val KEY_VOICE_BEEP_STYLE = "voice_beep_style"
        private const val KEY_BAD_TORRENT_HASHES = "bad_torrent_hashes"
        private const val KEY_BACKUP_MAGNETS_PREFIX = "backup_magnets_"
        private const val MAX_BAD_TORRENT_HASHES = 100
        private const val MAX_BACKUPS_PER_MOVIE = 3

        const val DEFAULT_IP = "192.168.100.6"
        const val DEFAULT_PORT = 5555

        private val BTIH_REGEX = Regex("(?i)urn:btih:([a-f0-9]{32,40})")

        fun extractInfoHash(hashOrMagnet: String): String? {
            val trimmed = hashOrMagnet.trim()
            if (trimmed.isEmpty()) return null
            val fromMagnet = BTIH_REGEX.find(trimmed)?.groupValues?.get(1)
            if (!fromMagnet.isNullOrBlank()) return fromMagnet.lowercase()
            if (trimmed.matches(Regex("(?i)^[a-f0-9]{32,40}$"))) return trimmed.lowercase()
            return null
        }
    }

    var ip: String
        get() = prefs.getString(KEY_IP, DEFAULT_IP) ?: DEFAULT_IP
        set(value) = prefs.edit().putString(KEY_IP, value.trim()).apply()

    var port: Int
        get() = prefs.getInt(KEY_PORT, DEFAULT_PORT)
        set(value) = prefs.edit().putInt(KEY_PORT, value).apply()

    var rutrackerLogin: String
        get() = prefs.getString(KEY_RUTRACKER_LOGIN, "") ?: ""
        set(value) = prefs.edit().putString(KEY_RUTRACKER_LOGIN, value).apply()

    var rutrackerPassword: String
        get() = prefs.getString(KEY_RUTRACKER_PASS, "") ?: ""
        set(value) = prefs.edit().putString(KEY_RUTRACKER_PASS, value).apply()

    var lastRutrackerUrl: String
        get() = prefs.getString(KEY_LAST_RUTRACKER_URL, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LAST_RUTRACKER_URL, value).apply()

    var rutrackerCookies: String
        get() = prefs.getString(KEY_RUTRACKER_COOKIES, "") ?: ""
        set(value) = prefs.edit().putString(KEY_RUTRACKER_COOKIES, value).apply()

    var rutrackerUserAgent: String
        get() = prefs.getString(KEY_RUTRACKER_USER_AGENT, "") ?: ""
        set(value) = prefs.edit().putString(KEY_RUTRACKER_USER_AGENT, value).apply()

    var rutrackerLastSyncTimestamp: Long
        get() = prefs.getLong(KEY_RUTRACKER_LAST_SYNC, 0L)
        set(value) = prefs.edit().putLong(KEY_RUTRACKER_LAST_SYNC, value).apply()

    var customAddedCategories: Set<String>
        get() = prefs.getStringSet(KEY_CUSTOM_CATEGORIES, emptySet()) ?: emptySet()
        set(value) = prefs.edit().putStringSet(KEY_CUSTOM_CATEGORIES, value).apply()

    var enabledRuTrackerCategories: Set<String>
        get() {
            val defaultSet = RuTrackerScraper.DEFAULT_CATEGORIES.map { it.id }.toSet()
            return prefs.getStringSet(KEY_ENABLED_CATEGORIES, null) ?: defaultSet
        }
        set(value) = prefs.edit().putStringSet(KEY_ENABLED_CATEGORIES, value).apply()

    var voiceBeepEnabled: Boolean
        get() = prefs.getBoolean(KEY_VOICE_BEEP_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_VOICE_BEEP_ENABLED, value).apply()

    var voiceBeepStyle: Int
        get() = prefs.getInt(KEY_VOICE_BEEP_STYLE, 3)
        set(value) = prefs.edit().putInt(KEY_VOICE_BEEP_STYLE, value).apply()

    var badTorrentHashes: Set<String>
        get() = prefs.getStringSet(KEY_BAD_TORRENT_HASHES, emptySet())?.toSet() ?: emptySet()
        set(value) = prefs.edit().putStringSet(KEY_BAD_TORRENT_HASHES, value.toSet()).apply()

    fun markTorrentBad(hashOrMagnet: String): Set<String> {
        val hash = extractInfoHash(hashOrMagnet) ?: return badTorrentHashes
        val current = badTorrentHashes.toMutableList()
        current.remove(hash)
        current.add(hash)
        while (current.size > MAX_BAD_TORRENT_HASHES) {
            current.removeAt(0)
        }
        val updated = current.toSet()
        badTorrentHashes = updated
        return updated
    }

    fun isTorrentBad(hashOrMagnet: String): Boolean {
        val hash = extractInfoHash(hashOrMagnet) ?: return false
        return badTorrentHashes.contains(hash)
    }

    fun clearBadTorrentHashes() {
        badTorrentHashes = emptySet()
    }

    private fun movieBackupKey(title: String, year: String): String {
        val normTitle = title.lowercase().replace(Regex("[^a-zа-я0-9]+"), "_").trim('_').take(48)
        val normYear = year.trim().take(4)
        return "$KEY_BACKUP_MAGNETS_PREFIX${normTitle}_$normYear"
    }

    fun getBackupMagnets(title: String, year: String): List<String> {
        val raw = prefs.getString(movieBackupKey(title, year), null) ?: return emptyList()
        return try {
            val arr = org.json.JSONArray(raw)
            (0 until arr.length()).mapNotNull { idx ->
                arr.optString(idx).takeIf { it.startsWith("magnet:?") }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun saveBackupMagnets(title: String, year: String, magnets: List<String>) {
        val unique = magnets
            .filter { it.startsWith("magnet:?") }
            .distinctBy { extractInfoHash(it) ?: it }
            .take(MAX_BACKUPS_PER_MOVIE)
        val key = movieBackupKey(title, year)
        if (unique.isEmpty()) {
            prefs.edit().remove(key).apply()
            return
        }
        val arr = org.json.JSONArray()
        unique.forEach { arr.put(it) }
        prefs.edit().putString(key, arr.toString()).apply()
    }

    fun toggleBackupMagnet(title: String, year: String, magnetUrl: String): Set<String> {
        val targetHash = extractInfoHash(magnetUrl) ?: return getBackupHashes(title, year)
        val current = getBackupMagnets(title, year).toMutableList()
        val existingIdx = current.indexOfFirst { extractInfoHash(it) == targetHash }
        if (existingIdx >= 0) {
            current.removeAt(existingIdx)
        } else {
            if (current.size >= MAX_BACKUPS_PER_MOVIE) {
                current.removeAt(0)
            }
            current.add(magnetUrl)
        }
        saveBackupMagnets(title, year, current)
        return current.mapNotNull { extractInfoHash(it) }.toSet()
    }

    fun getBackupHashes(title: String, year: String): Set<String> {
        return getBackupMagnets(title, year).mapNotNull { extractInfoHash(it) }.toSet()
    }
}
