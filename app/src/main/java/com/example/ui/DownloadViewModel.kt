package com.example.ui

import android.app.Application
import android.content.ClipboardManager
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.api.ApiHealthResponse
import com.example.data.api.FormatInfo
import com.example.data.api.SecureTokenStore
import com.example.data.api.TelegramBotClient
import com.example.data.api.TelegramBotInfo
import com.example.data.api.TelegramBotResult
import com.example.data.api.VideoFrameThumbnailHelper
import com.example.data.api.VideoInfoResponse
import com.example.data.api.YtDlpClient
import com.example.data.api.formatMediaSize
import com.example.data.local.AppDatabase
import com.example.data.local.DownloadEntity
import com.example.data.local.DownloadStatus
import com.example.data.local.MediaType
import com.example.data.repository.AppSettings
import com.example.data.repository.DownloadRepository
import com.example.data.repository.SettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class DownloadViewModel(application: Application) : AndroidViewModel(application) {

    private val db = AppDatabase.getInstance(application)
    private val downloadDao = db.downloadDao()
    private val downloadRepo = DownloadRepository.getInstance(application, downloadDao)
    private val settingsRepo = SettingsRepository(application)
    private val ytDlpClient = YtDlpClient()
    private val telegramBotClient = TelegramBotClient()
    private var fetchJob: Job? = null
    private var sizeEnrichJob: Job? = null
    private var metaEnrichJob: Job? = null

    private val _isLoadingThumbnail = MutableStateFlow(false)
    val isLoadingThumbnail: StateFlow<Boolean> = _isLoadingThumbnail.asStateFlow()

    init {
        viewModelScope.launch {
            ytDlpClient.warmUpConnections()
        }
    }

    val settings: StateFlow<AppSettings> = settingsRepo.settings

    private val _telegramBotInfo = MutableStateFlow<TelegramBotInfo?>(null)
    val telegramBotInfo: StateFlow<TelegramBotInfo?> = _telegramBotInfo.asStateFlow()

    private val _isVerifyingBot = MutableStateFlow(false)
    val isVerifyingBot: StateFlow<Boolean> = _isVerifyingBot.asStateFlow()

    private val _botVerificationStatus = MutableStateFlow<String?>(null)
    val botVerificationStatus: StateFlow<String?> = _botVerificationStatus.asStateFlow()

    private val _urlInput = MutableStateFlow("")
    val urlInput: StateFlow<String> = _urlInput.asStateFlow()

    private val _isFetching = MutableStateFlow(false)
    val isFetching: StateFlow<Boolean> = _isFetching.asStateFlow()

    private val _fetchError = MutableStateFlow<String?>(null)
    val fetchError: StateFlow<String?> = _fetchError.asStateFlow()

    private val _videoInfo = MutableStateFlow<VideoInfoResponse?>(null)
    val videoInfo: StateFlow<VideoInfoResponse?> = _videoInfo.asStateFlow()

    private val _selectedFormat = MutableStateFlow<FormatInfo?>(null)
    val selectedFormat: StateFlow<FormatInfo?> = _selectedFormat.asStateFlow()

    private val _apiHealth = MutableStateFlow<ApiHealthResponse?>(null)
    val apiHealth: StateFlow<ApiHealthResponse?> = _apiHealth.asStateFlow()

    private val _isTestingApi = MutableStateFlow(false)
    val isTestingApi: StateFlow<Boolean> = _isTestingApi.asStateFlow()

    private val _downloadsFilter = MutableStateFlow("ALL")
    val downloadsFilter: StateFlow<String> = _downloadsFilter.asStateFlow()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _previewItem = MutableStateFlow<DownloadEntity?>(null)
    val previewItem: StateFlow<DownloadEntity?> = _previewItem.asStateFlow()

    private val _statusMessage = MutableStateFlow<String?>(null)
    val statusMessage: StateFlow<String?> = _statusMessage.asStateFlow()

    // Filtered downloads
    val filteredDownloads: StateFlow<List<DownloadEntity>> = combine(
        downloadRepo.allDownloads,
        _downloadsFilter,
        _searchQuery
    ) { downloads, filter, query ->
        downloads.filter { item ->
            val matchesFilter = when (filter) {
                "DOWNLOADING" -> item.status == DownloadStatus.DOWNLOADING || item.status == DownloadStatus.QUEUED
                "COMPLETED" -> item.status == DownloadStatus.COMPLETED
                "VIDEO" -> item.mediaType == MediaType.VIDEO
                "AUDIO" -> item.mediaType == MediaType.AUDIO
                else -> true
            }
            val matchesQuery = query.isBlank() ||
                    item.title.contains(query, ignoreCase = true) ||
                    item.authorOrChannel.contains(query, ignoreCase = true) ||
                    item.resolution.contains(query, ignoreCase = true)
            matchesFilter && matchesQuery
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = emptyList()
    )

    init {
        // Initial health check of API
        testApiHealth()
        verifyTelegramBot()
    }

    fun verifyTelegramBot(customToken: String? = null, customSecret: String? = null) {
        viewModelScope.launch {
            _isVerifyingBot.value = true
            _botVerificationStatus.value = null
            val secretToUse = customSecret?.trim()?.ifBlank { null } ?: settings.value.workerApiSecret
            var tokenToUse = customToken?.trim() ?: settings.value.telegramBotToken
            if (tokenToUse.isBlank() || SecureTokenStore.isKnownRevokedToken(tokenToUse)) {
                tokenToUse = SecureTokenStore.resolveBotToken(forceRefresh = true, workerSecret = secretToUse)
            }
            if (tokenToUse.isBlank()) {
                val err = SecureTokenStore.lastWorkerError ?: "Bot token could not be retrieved. Please check your Worker Authorization Password."
                _botVerificationStatus.value = "Error: $err"
                _isVerifyingBot.value = false
                return@launch
            }
            when (val result = telegramBotClient.verifyBotToken(tokenToUse, workerSecret = secretToUse)) {
                is TelegramBotResult.Success -> {
                    _telegramBotInfo.value = result.botInfo
                    _botVerificationStatus.value = "Connected to @${result.botInfo.username} (${result.botInfo.firstName})"
                    val finalToken = if (result.tokenUsed.isNotBlank()) result.tokenUsed else tokenToUse
                    settingsRepo.updateSettings(
                        settings.value.copy(
                            telegramBotToken = finalToken,
                            telegramBotUsername = result.botInfo.username,
                            telegramBotName = result.botInfo.firstName,
                            workerApiSecret = secretToUse
                        )
                    )
                }
                is TelegramBotResult.Error -> {
                    _botVerificationStatus.value = "Error: ${result.message}"
                }
            }
            _isVerifyingBot.value = false
        }
    }

    fun sendTestTelegramMessage(targetChatId: String? = null) {
        viewModelScope.launch {
            val s = settings.value
            val chatId = targetChatId?.trim()?.ifBlank { s.telegramChatId } ?: s.telegramChatId
            if (chatId.isBlank()) {
                _statusMessage.value = "Please enter your Telegram Chat ID first"
                return@launch
            }
            val activeToken = if (s.telegramBotToken.isBlank() || SecureTokenStore.isKnownRevokedToken(s.telegramBotToken)) {
                SecureTokenStore.resolveBotToken(forceRefresh = true, workerSecret = s.workerApiSecret)
            } else {
                s.telegramBotToken
            }
            val botUser = if (s.telegramBotUsername.isNotBlank()) s.telegramBotUsername else "OmniStream34_bot"
            val botTitle = if (s.telegramBotName.isNotBlank()) s.telegramBotName else "OmniStream"
            val testMsg = """
                🚀 <b>OmniStream Pro Connected!</b>
                🤖 <b>Bot:</b> @$botUser ($botTitle)
                ✅ <b>Status:</b> Operational & Ready
                📱 OmniStream Android Downloader is successfully linked to your Telegram Bot.
            """.trimIndent()
            val result = telegramBotClient.sendMessage(activeToken, chatId, testMsg, workerSecret = s.workerApiSecret)
            if (result.isSuccess) {
                _statusMessage.value = "Test message sent to Telegram successfully!"
                if (activeToken.isNotBlank() && activeToken != s.telegramBotToken) {
                    settingsRepo.updateSettings(s.copy(telegramBotToken = activeToken))
                }
            } else {
                _statusMessage.value = "Failed to send: ${result.exceptionOrNull()?.message}"
            }
        }
    }

    fun notifyDownloadOnTelegram(item: DownloadEntity) {
        viewModelScope.launch {
            val s = settings.value
            if (!s.telegramSyncEnabled || s.telegramChatId.isBlank()) return@launch
            val activeToken = if (s.telegramBotToken.isBlank() || SecureTokenStore.isKnownRevokedToken(s.telegramBotToken)) {
                SecureTokenStore.resolveBotToken(forceRefresh = true, workerSecret = s.workerApiSecret)
            } else {
                s.telegramBotToken
            }
            val sizeLabel = formatMediaSize(item.totalBytes).ifEmpty { "Unknown" }
            val caption = """
                🎬 <b>${item.title.take(60)}</b>
                👤 <b>Creator:</b> ${item.authorOrChannel}
                📊 <b>Quality:</b> ${item.resolution} (${item.ext})
                💾 <b>Size:</b> $sizeLabel
                ⚡ <i>Downloaded via OmniStream (@OmniStream34_bot)</i>
            """.trimIndent()

            if (item.mediaType == MediaType.VIDEO && item.downloadUrl.startsWith("http")) {
                val videoResult = telegramBotClient.sendVideo(
                    token = activeToken,
                    chatId = s.telegramChatId,
                    videoUrl = item.downloadUrl,
                    caption = caption,
                    workerSecret = s.workerApiSecret
                )
                if (videoResult.isSuccess) return@launch
            }

            telegramBotClient.sendMessage(activeToken, s.telegramChatId, caption, workerSecret = s.workerApiSecret)
        }
    }

    fun setUrlInput(newUrl: String) {
        _urlInput.value = newUrl
        if (_fetchError.value != null) {
            _fetchError.value = null
        }
    }

    fun pasteFromClipboard() {
        val clipboard = getApplication<Application>().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = clipboard.primaryClip
        if (clip != null && clip.itemCount > 0) {
            val text = clip.getItemAt(0).text?.toString()?.trim()
            if (!text.isNullOrEmpty()) {
                _urlInput.value = text
                _statusMessage.value = "Pasted URL from clipboard"
                fetchInfo()
            }
        }
    }

    fun loadSampleUrl(url: String) {
        _urlInput.value = url
        fetchInfo()
    }

    fun fetchInfo() {
        val url = _urlInput.value.trim()
        if (url.isEmpty()) {
            _fetchError.value = "Please enter or paste a media link"
            return
        }

        // Cancel any previous in-flight analysis so the newest pasted link runs immediately
        fetchJob?.cancel()
        sizeEnrichJob?.cancel()
        metaEnrichJob?.cancel()

        fetchJob = viewModelScope.launch {
            _isFetching.value = true
            _isLoadingThumbnail.value = false
            _fetchError.value = null
            _videoInfo.value = null
            _selectedFormat.value = null

            try {
                val currentSettings = settings.value
                val info = ytDlpClient.fetchVideoInfo(
                    url = url,
                    baseUrl = currentSettings.customApiUrl,
                    authToken = currentSettings.authToken,
                    extraArgs = currentSettings.extraCliFlags,
                    includeSizeProbe = false
                )
                _videoInfo.value = info

                // Auto-select preferred format based on user settings
                val defaultPref = currentSettings.defaultVideoQuality
                val matching = info.formats.find { it.displayQualityBadge.contains(defaultPref, ignoreCase = true) }
                    ?: info.formats.firstOrNull { !it.isAudioOnly }
                    ?: info.formats.firstOrNull()
                _selectedFormat.value = matching

                // Mark fetching done IMMEDIATELY so the user sees the card & buttons right away
                _isFetching.value = false

                // 1. Background metadata/thumbnail enrichment (zero delay to initial card, guarantees real banner + title!)
                if (ytDlpClient.needsMetadataOrThumbnailEnrichment(info)) {
                    _isLoadingThumbnail.value = info.thumbnail.isNullOrBlank()
                    metaEnrichJob = launch {
                        try {
                            val enrichedMeta = ytDlpClient.enrichMetadataAndThumbnailInBackground(info)
                            val current = _videoInfo.value
                            if (current != null && current.webpageUrl == info.webpageUrl) {
                                // Preserve any already-probed file sizes
                                val mergedFormats = enrichedMeta.formats.map { f ->
                                    val existingSize = current.formats.find { it.formatId == f.formatId }?.filesize
                                    if ((f.filesize ?: 0L) <= 0L && (existingSize ?: 0L) > 0L) {
                                        f.copy(filesize = existingSize)
                                    } else f
                                }
                                var finalInfo = enrichedMeta.copy(formats = mergedFormats)

                                // Universal fallback: if still no thumbnail URL, grab a REAL video frame from the stream!
                                if (finalInfo.thumbnail.isNullOrBlank()) {
                                    val framePath = extractBestVideoFrame(finalInfo)
                                    if (!framePath.isNullOrBlank()) {
                                        finalInfo = finalInfo.copy(thumbnail = framePath)
                                    }
                                }

                                _videoInfo.value = finalInfo
                                val currentSelId = _selectedFormat.value?.formatId
                                if (currentSelId != null) {
                                    _selectedFormat.value = finalInfo.formats.find { it.formatId == currentSelId }
                                        ?: finalInfo.formats.firstOrNull { !it.isAudioOnly }
                                        ?: finalInfo.formats.firstOrNull()
                                }
                            }
                        } catch (_: CancellationException) {
                        } catch (_: Exception) {
                        } finally {
                            _isLoadingThumbnail.value = false
                        }
                    }
                }

                // 2. Silently fill in real CDN file sizes in the background
                sizeEnrichJob = launch {
                    try {
                        val enrichedSizes = ytDlpClient.enrichVideoSizesInBackground(info)
                        val current = _videoInfo.value
                        if (current != null && current.webpageUrl == info.webpageUrl) {
                            val sizeByUrl = enrichedSizes.formats
                                .mapNotNull { f -> val u = f.url; val s = f.filesize; if (u != null && s != null && s > 0L) u to s else null }
                                .toMap()
                            val sizeById = enrichedSizes.formats
                                .mapNotNull { f -> val s = f.filesize; if (s != null && s > 0L) f.formatId to s else null }
                                .toMap()
                            val updatedFormats = current.formats.map { f ->
                                val realSize = sizeByUrl[f.url] ?: sizeById[f.formatId]
                                if ((f.filesize ?: 0L) <= 0L && realSize != null && realSize > 0L) {
                                    f.copy(filesize = realSize, filesizeApprox = null)
                                } else f
                            }
                            val updated = current.copy(formats = updatedFormats)
                            _videoInfo.value = updated
                            val currentSelId = _selectedFormat.value?.formatId
                            if (currentSelId != null) {
                                _selectedFormat.value = updated.formats.find { it.formatId == currentSelId } ?: _selectedFormat.value
                            }
                        }
                    } catch (_: CancellationException) {
                    } catch (_: Exception) {}
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                _fetchError.value = e.localizedMessage ?: "Failed to extract media information"
                _isFetching.value = false
                _isLoadingThumbnail.value = false
            }
        }
    }

    /**
     * Triggered when Coil fails to load a remote thumbnail URL (e.g. HTTP 403/404 or expired CDN signature).
     * Automatically extracts and caches a real frame from the playable video stream.
     */
    fun resolveThumbnailFallbackOnError(info: VideoInfoResponse) {
        viewModelScope.launch {
            if (_videoInfo.value?.webpageUrl != info.webpageUrl) return@launch
            if (VideoFrameThumbnailHelper.isLocalFilePath(info.thumbnail)) return@launch

            _isLoadingThumbnail.value = true
            try {
                // First try extracting a real frame straight from the stream URL (works offline-style for any CDN/Cobalt tunnel)
                var fallbackThumb = extractBestVideoFrame(info)

                // If frame extraction didn't yield a bitmap, try refreshing metadata from source platform
                if (fallbackThumb.isNullOrBlank()) {
                    val refreshed = ytDlpClient.enrichMetadataAndThumbnailInBackground(info.copy(thumbnail = null))
                    if (!refreshed.thumbnail.isNullOrBlank() && refreshed.thumbnail != info.thumbnail) {
                        fallbackThumb = refreshed.thumbnail
                    }
                }

                val current = _videoInfo.value
                if (!fallbackThumb.isNullOrBlank() && current != null && current.webpageUrl == info.webpageUrl) {
                    _videoInfo.value = current.copy(thumbnail = fallbackThumb)
                }
            } catch (_: Exception) {
            } finally {
                _isLoadingThumbnail.value = false
            }
        }
    }

    private suspend fun extractBestVideoFrame(info: VideoInfoResponse): String? {
        val candidateStreams = info.formats
            .filter { !it.isAudioOnly }
            .mapNotNull { it.url }
            .filter { (it.startsWith("http://") || it.startsWith("https://")) && !it.startsWith("yt_loader:") }
            .distinct()
            .take(2)
        for (stream in candidateStreams) {
            val frame = VideoFrameThumbnailHelper.extractAndCacheFrame(
                context = getApplication(),
                streamUrl = stream,
                pageUrl = info.webpageUrl
            )
            if (!frame.isNullOrBlank()) return frame
        }
        return null
    }

    fun selectFormat(format: FormatInfo) {
        _selectedFormat.value = format
    }

    fun getStorageLocationText(): String {
        return "Internal Storage/Download/${DownloadRepository.APP_FOLDER_NAME}"
    }

    fun startDownload(
        customExt: String? = null,
        audioOnlyOverride: Boolean = false
    ) {
        val info = _videoInfo.value ?: return
        val format = _selectedFormat.value ?: return

        viewModelScope.launch {
            val targetFormat = if (audioOnlyOverride && !format.isAudioOnly) {
                info.formats.firstOrNull {
                    it.isAudioOnly && (customExt == null || it.ext.equals(customExt, ignoreCase = true))
                } ?: info.formats.firstOrNull { it.isAudioOnly } ?: format
            } else {
                format
            }

            val isAudio = audioOnlyOverride || targetFormat.isAudioOnly
            val mediaType = if (isAudio) MediaType.AUDIO else MediaType.VIDEO
            val ext = customExt ?: (if (isAudio) "mp3" else targetFormat.ext)
            val downloadUrl = targetFormat.url ?: format.url ?: info.webpageUrl ?: _urlInput.value.trim()
            val estimatedSize = if (audioOnlyOverride && !format.isAudioOnly && targetFormat === format) {
                0L
            } else {
                targetFormat.estimatedBytes
            }

            downloadRepo.enqueueDownload(
                title = info.title,
                sourceUrl = info.webpageUrl ?: _urlInput.value,
                downloadUrl = downloadUrl,
                formatId = targetFormat.formatId,
                formatNote = targetFormat.formatNote ?: targetFormat.displayQualityBadge,
                resolution = if (isAudio) "Audio HQ" else (targetFormat.resolution ?: targetFormat.displayQualityBadge),
                fps = targetFormat.fps ?: 30,
                ext = ext,
                mediaType = mediaType,
                thumbnailUrl = info.thumbnail ?: "",
                durationFormatted = info.displayDuration,
                authorOrChannel = info.author,
                platformName = info.extractor ?: "Web",
                totalBytesEstimated = estimatedSize
            )

            _statusMessage.value = "Saving to ${DownloadRepository.APP_FOLDER_NAME}: ${info.title.take(28)}..."
        }
    }

    fun pauseDownload(id: Long) {
        viewModelScope.launch {
            downloadRepo.pauseDownload(id)
        }
    }

    fun resumeDownload(id: Long) {
        viewModelScope.launch {
            downloadRepo.resumeDownload(id)
        }
    }

    fun cancelDownload(id: Long) {
        viewModelScope.launch {
            downloadRepo.cancelDownload(id)
        }
    }

    fun deleteDownload(id: Long, deleteFile: Boolean = true) {
        viewModelScope.launch {
            downloadRepo.deleteDownload(id, deleteFile)
            _statusMessage.value = "Download removed"
        }
    }

    fun clearCompleted() {
        viewModelScope.launch {
            downloadRepo.clearCompleted()
            _statusMessage.value = "Cleared completed downloads"
        }
    }

    fun testApiHealth() {
        viewModelScope.launch {
            _isTestingApi.value = true
            try {
                val current = settings.value
                val result = ytDlpClient.testApiHealth(current.customApiUrl, current.authToken)
                _apiHealth.value = result
            } catch (e: Exception) {
                _apiHealth.value = ApiHealthResponse(
                    status = "error",
                    message = "Connection failed: ${e.localizedMessage}"
                )
            } finally {
                _isTestingApi.value = false
            }
        }
    }

    fun updateSettings(newSettings: AppSettings) {
        settingsRepo.updateSettings(newSettings)
        _statusMessage.value = "Settings updated successfully"
        testApiHealth()
    }

    fun setDownloadsFilter(filter: String) {
        _downloadsFilter.value = filter
    }

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun setPreviewItem(item: DownloadEntity?) {
        _previewItem.value = item
    }

    fun clearStatusMessage() {
        _statusMessage.value = null
    }
}
