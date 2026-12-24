package com.example.data.repository

import android.content.Context
import android.content.SharedPreferences
import com.example.data.api.SecureTokenStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class AppSettings(
    val customApiUrl: String = "https://omnistream-api.alexraselchodhury.workers.dev",
    val authToken: String = "",
    val defaultVideoQuality: String = "4K 60 FPS",
    val defaultAudioFormat: String = "MP3 320 kbps",
    val embedSubtitles: Boolean = true,
    val embedThumbnail: Boolean = true,
    val extraCliFlags: String = "--embed-metadata --embed-thumbnail",
    val maxConcurrentDownloads: Int = 3,
    val telegramBotToken: String = SecureTokenStore.getDecryptedBotToken(),
    val telegramBotUsername: String = "OmniStream34_bot",
    val telegramBotName: String = "OmniStream",
    val telegramChatId: String = "",
    val telegramSyncEnabled: Boolean = true,
    val workerApiSecret: String = SecureTokenStore.DEFAULT_WORKER_API_SECRET
)

class SettingsRepository(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("ytdlp_settings", Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(loadSettings())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    private fun loadSettings(): AppSettings {
        val officialWorkerUrl = "https://omnistream-api.alexraselchodhury.workers.dev"
        val rawSavedUrl = prefs.getString("custom_api_url", officialWorkerUrl)?.trim()?.trimEnd('/')
        val migratedToOfficialWorker = prefs.getBoolean("migrated_official_worker_v4", false)
        val shouldResetToOfficial = rawSavedUrl.isNullOrBlank() ||
            rawSavedUrl.contains(".local") ||
            rawSavedUrl.contains("192.168.") ||
            rawSavedUrl.contains("muddy-scene-0ff7") ||
            (!migratedToOfficialWorker && rawSavedUrl == "https://cobalt-latest-a04h.onrender.com")
        val effectiveUrl = if (shouldResetToOfficial) {
            prefs.edit()
                .putString("custom_api_url", officialWorkerUrl)
                .putBoolean("migrated_official_worker_v4", true)
                .apply()
            officialWorkerUrl
        } else {
            if (!migratedToOfficialWorker) {
                prefs.edit().putBoolean("migrated_official_worker_v4", true).apply()
            }
            rawSavedUrl
        }
        return AppSettings(
            customApiUrl = effectiveUrl,
            authToken = prefs.getString("auth_token", "") ?: "",
            defaultVideoQuality = prefs.getString("default_video_quality", "4K 60 FPS")
                ?: "4K 60 FPS",
            defaultAudioFormat = prefs.getString("default_audio_format", "MP3 320 kbps")
                ?: "MP3 320 kbps",
            embedSubtitles = prefs.getBoolean("embed_subtitles", true),
            embedThumbnail = prefs.getBoolean("embed_thumbnail", true),
            extraCliFlags = prefs.getString("extra_cli_flags", "--embed-metadata --embed-thumbnail")
                ?: "--embed-metadata --embed-thumbnail",
            maxConcurrentDownloads = prefs.getInt("max_concurrent", 3),
            telegramBotToken = run {
                val saved = prefs.getString("telegram_bot_token", "")
                if (!saved.isNullOrBlank() && !SecureTokenStore.isKnownRevokedToken(saved)) {
                    saved
                } else {
                    val defaultToken = SecureTokenStore.getDecryptedBotToken()
                    if (defaultToken.isNotBlank() && !SecureTokenStore.isKnownRevokedToken(defaultToken)) {
                        prefs.edit().putString("telegram_bot_token", defaultToken).apply()
                        defaultToken
                    } else {
                        prefs.edit().remove("telegram_bot_token").apply()
                        ""
                    }
                }
            },
            telegramBotUsername = run {
                val saved = prefs.getString("telegram_bot_username", "OmniStream34_bot")
                if (saved.isNullOrBlank() || saved == "downloadallinonebot") {
                    prefs.edit().putString("telegram_bot_username", "OmniStream34_bot").apply()
                    "OmniStream34_bot"
                } else {
                    saved
                }
            },
            telegramBotName = "OmniStream",
            telegramChatId = prefs.getString("telegram_chat_id", "") ?: "",
            telegramSyncEnabled = prefs.getBoolean("telegram_sync_enabled", true),
            workerApiSecret = prefs.getString("worker_api_secret", SecureTokenStore.DEFAULT_WORKER_API_SECRET)
                ?: SecureTokenStore.DEFAULT_WORKER_API_SECRET
        )
    }

    fun updateSettings(newSettings: AppSettings) {
        val cleanUrl = newSettings.customApiUrl.trim().trimEnd('/').ifBlank {
            "https://omnistream-api.alexraselchodhury.workers.dev"
        }
        val normalized = newSettings.copy(customApiUrl = cleanUrl)
        prefs.edit().apply {
            putString("custom_api_url", normalized.customApiUrl)
            putBoolean("migrated_official_worker_v4", true)
            putString("auth_token", normalized.authToken)
            putString("default_video_quality", normalized.defaultVideoQuality)
            putString("default_audio_format", normalized.defaultAudioFormat)
            putBoolean("embed_subtitles", normalized.embedSubtitles)
            putBoolean("embed_thumbnail", normalized.embedThumbnail)
            putString("extra_cli_flags", normalized.extraCliFlags)
            putInt("max_concurrent", normalized.maxConcurrentDownloads)
            putString("telegram_bot_token", normalized.telegramBotToken)
            putString("telegram_bot_username", normalized.telegramBotUsername)
            putString("telegram_bot_name", normalized.telegramBotName)
            putString("telegram_chat_id", normalized.telegramChatId)
            putBoolean("telegram_sync_enabled", normalized.telegramSyncEnabled)
            putString("worker_api_secret", normalized.workerApiSecret)
            apply()
        }
        _settings.value = normalized
    }
}
