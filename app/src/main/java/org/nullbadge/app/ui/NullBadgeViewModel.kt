package org.nullbadge.app.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.nullbadge.app.ble.BadgeBleClient
import org.nullbadge.app.ble.ConnectionPhase
import org.nullbadge.app.ble.QrMacParser
import org.nullbadge.app.ble.ScannedBadge
import org.nullbadge.app.ble.UploadCanceledException
import org.nullbadge.app.ble.UploadProgress
import org.nullbadge.app.data.BadgePreferences
import org.nullbadge.app.data.ClipRepository
import org.nullbadge.app.data.RememberedBadge
import org.nullbadge.app.data.SavedClip
import org.nullbadge.app.media.EncodeConfig
import org.nullbadge.app.media.MediaConverter
import org.nullbadge.app.media.TextStyleMode
import org.nullbadge.app.protocol.BadgeFile

sealed interface CreatorSheetMode {
    data object Closed : CreatorSheetMode
    data class VideoOrImage(val uris: List<Uri>, val isVideo: Boolean) : CreatorSheetMode
    data class Slideshow(val uris: List<Uri>) : CreatorSheetMode
    data object ScrollingText : CreatorSheetMode
}

class NullBadgeViewModel(application: Application) : AndroidViewModel(application) {
    private val ble = BadgeBleClient(application)
    private val prefs = BadgePreferences(application)
    private val repo = ClipRepository(application)

    val phase: StateFlow<ConnectionPhase> = ble.phase
    val isScanning: StateFlow<Boolean> = ble.isScanning
    val scannedDevices: StateFlow<List<ScannedBadge>> = ble.scannedDevices
    val uploadProgress: StateFlow<UploadProgress?> = ble.uploadProgress

    private val _rememberedBadge = MutableStateFlow(prefs.getRememberedBadge())
    val rememberedBadge: StateFlow<RememberedBadge?> = _rememberedBadge.asStateFlow()

    private val _savedClips = MutableStateFlow<List<SavedClip>>(emptyList())
    val savedClips: StateFlow<List<SavedClip>> = _savedClips.asStateFlow()

    private val _selectedTab = MutableStateFlow(0)
    val selectedTab: StateFlow<Int> = _selectedTab.asStateFlow()

    private val _showScanner = MutableStateFlow(false)
    val showScanner: StateFlow<Boolean> = _showScanner.asStateFlow()

    private val _showSettings = MutableStateFlow(false)
    val showSettings: StateFlow<Boolean> = _showSettings.asStateFlow()

    private val _defaultEncodeConfig = MutableStateFlow(loadEncodeConfig())
    val defaultEncodeConfig: StateFlow<EncodeConfig> = _defaultEncodeConfig.asStateFlow()

    private val _creatorMode = MutableStateFlow<CreatorSheetMode>(CreatorSheetMode.Closed)
    val creatorMode: StateFlow<CreatorSheetMode> = _creatorMode.asStateFlow()

    private val _encodeFraction = MutableStateFlow<Float?>(null)
    val encodeFraction: StateFlow<Float?> = _encodeFraction.asStateFlow()

    private val _bannerMessage = MutableStateFlow<String?>(null)
    val bannerMessage: StateFlow<String?> = _bannerMessage.asStateFlow()

    private val _pendingFreeSpaceClip = MutableStateFlow<SavedClip?>(null)
    val pendingFreeSpaceClip: StateFlow<SavedClip?> = _pendingFreeSpaceClip.asStateFlow()

    @Volatile
    private var uploadRequestActive = false

    internal var pendingBleAction: (() -> Unit)? = null

    internal fun consumePendingBleAction(): (() -> Unit)? {
        val action = pendingBleAction
        pendingBleAction = null
        return action
    }

    init {
        viewModelScope.launch {
            runCatching { repo.loadAll() }
                .onSuccess { _savedClips.value = it }
                .onFailure { err ->
                    _bannerMessage.value = err.message ?: "Failed to load local clip library"
                }
        }
    }

    private fun loadEncodeConfig(): EncodeConfig = EncodeConfig(
        fps = prefs.getDefaultFps(),
        quality = prefs.getDefaultQuality(),
        fitMode = prefs.getDefaultFitMode(),
        boostContrast = prefs.getBoostContrast(),
        includeSilentAudio = prefs.getIncludeSilentAudio()
    )

    fun selectTab(index: Int) {
        _selectedTab.value = index
    }

    fun openScanner() {
        _showScanner.value = true
        ble.startScan()
    }

    fun closeScanner() {
        ble.stopScan()
        _showScanner.value = false
    }

    fun openSettings() {
        _showSettings.value = true
    }

    fun closeSettings() {
        _showSettings.value = false
    }

    fun updateEncodeDefaults(config: EncodeConfig) {
        prefs.setDefaultFps(config.fps)
        prefs.setDefaultQuality(config.quality)
        prefs.setDefaultFitMode(config.fitMode)
        prefs.setIncludeSilentAudio(config.includeSilentAudio)
        prefs.setBoostContrast(config.boostContrast)
        _defaultEncodeConfig.value = config
    }

    fun startScan() = ble.startScan()

    fun connectFromQr(rawPayload: String) {
        val mac = QrMacParser.extractMac(rawPayload)
        if (mac == null) {
            _bannerMessage.value = "No MAC found in QR: $rawPayload"
            return
        }
        connectTo(mac, "Smart Badge")
    }

    fun connectTo(address: String, name: String) {
        closeScanner()
        viewModelScope.launch {
            ble.connect(address, name).onSuccess {
                prefs.saveRememberedBadge(it.address, it.name)
                _rememberedBadge.value = RememberedBadge(it.address, it.name)
                _bannerMessage.value = "Connected to ${it.name}"
            }.onFailure { err ->
                _bannerMessage.value = err.message ?: "Connect failed"
            }
        }
    }

    fun quickConnect() {
        val rem = _rememberedBadge.value
        if (rem != null) {
            connectTo(rem.address, rem.name)
        } else {
            openScanner()
        }
    }

    fun notifyBanner(message: String) {
        _bannerMessage.value = message
    }

    fun forgetBadge() {
        prefs.clearRememberedBadge()
        _rememberedBadge.value = null
    }

    fun disconnect() = ble.disconnect()

    fun refreshBadge() {
        viewModelScope.launch {
            ble.refreshState().onFailure { _bannerMessage.value = it.message }
        }
    }

    fun openMediaCreator(uris: List<Uri>, isVideo: Boolean) {
        if (uris.isEmpty()) return
        _creatorMode.value = if (uris.size > 1 && !isVideo) {
            CreatorSheetMode.Slideshow(uris)
        } else {
            CreatorSheetMode.VideoOrImage(uris, isVideo)
        }
    }

    fun openTextCreator() {
        _creatorMode.value = CreatorSheetMode.ScrollingText
    }

    fun closeCreator() {
        _creatorMode.value = CreatorSheetMode.Closed
        _encodeFraction.value = null
    }

    fun encodeMediaAndSave(
        mode: CreatorSheetMode,
        remoteName: String,
        config: EncodeConfig,
        startMs: Long = 0L,
        endMs: Long? = null,
        secondsPerSlide: Float = 1.5f,
        slideFramings: List<org.nullbadge.app.media.SlideFraming> = emptyList(),
        uploadImmediately: Boolean = false
    ) {
        if (_encodeFraction.value != null) {
            _bannerMessage.value = "An encode is already in progress"
            return
        }
        if (mode is CreatorSheetMode.VideoOrImage && mode.isVideo) {
            updateEncodeDefaults(config)
        }

        _encodeFraction.value = 0.02f
        viewModelScope.launch {
            runCatching {
                val app = getApplication<Application>()
                val encoded = when (mode) {
                    is CreatorSheetMode.VideoOrImage -> {
                        if (mode.isVideo) {
                            MediaConverter.convertVideo(
                                context = app,
                                uri = mode.uris.first(),
                                config = config,
                                startMs = startMs,
                                endMs = endMs
                            ) {
                                _encodeFraction.value = it
                            }
                        } else {
                            MediaConverter.convertImageOrGif(app, mode.uris.first(), config) {
                                _encodeFraction.value = it
                            }
                        }
                    }
                    is CreatorSheetMode.Slideshow -> {
                        MediaConverter.convertSlideshow(
                            context = app,
                            uris = mode.uris,
                            secondsPerSlide = secondsPerSlide,
                            config = config,
                            slideFramings = slideFramings
                        ) {
                            _encodeFraction.value = it
                        }
                    }
                    else -> error("Invalid media mode")
                }
                val sourceLabel = when (mode) {
                    is CreatorSheetMode.Slideshow -> "Slideshow (${mode.uris.size})"
                    is CreatorSheetMode.VideoOrImage -> if (mode.isVideo) "Video" else "Image / GIF"
                    else -> "Clip"
                }
                val saved = repo.saveClip(
                    title = remoteName.removeSuffix(".avi"),
                    remoteName = remoteName,
                    sourceType = sourceLabel,
                    encoded = encoded
                )
                _savedClips.value = repo.loadAll()
                _creatorMode.value = CreatorSheetMode.Closed
                _encodeFraction.value = null
                saved
            }.onSuccess { saved ->
                if (uploadImmediately) {
                    val freeKb = (phase.value as? ConnectionPhase.Connected)?.hardwareInfo?.freeMemKb
                    val needKb = org.nullbadge.app.media.AviSizeEstimator.roundUpToFlashClusterKb(saved.sizeBytes)
                    if (freeKb != null && needKb > freeKb) {
                        _pendingFreeSpaceClip.value = saved
                        _bannerMessage.value = "Saved ${saved.remoteName} (~$needKb KB) — free space on badge ($freeKb KB free)"
                    } else {
                        uploadClip(saved)
                    }
                } else {
                    _bannerMessage.value = "Saved ${saved.remoteName} (${saved.sizeKb} KB)"
                }
            }.onFailure { err ->
                _encodeFraction.value = null
                _bannerMessage.value = "Encode failed: ${err.message}"
            }
        }
    }

    fun encodeTextAndSave(
        text: String,
        remoteName: String,
        textSizePx: Float,
        speedPxPerFrame: Float,
        styleMode: TextStyleMode,
        staticCentered: Boolean,
        config: EncodeConfig,
        uploadImmediately: Boolean
    ) {
        if (_encodeFraction.value != null) {
            _bannerMessage.value = "An encode is already in progress"
            return
        }
        _encodeFraction.value = 0.05f
        viewModelScope.launch {
            runCatching {
                val encoded = MediaConverter.convertScrollingText(
                    text = text,
                    textSizePx = textSizePx,
                    speedPxPerFrame = speedPxPerFrame,
                    styleMode = styleMode,
                    staticCentered = staticCentered,
                    config = config
                ) { _encodeFraction.value = it }
                val saved = repo.saveClip(
                    title = text.take(18).ifBlank { remoteName.removeSuffix(".avi") },
                    remoteName = remoteName,
                    sourceType = if (staticCentered) "Static Text" else "Marquee Text",
                    encoded = encoded
                )
                _savedClips.value = repo.loadAll()
                _creatorMode.value = CreatorSheetMode.Closed
                _encodeFraction.value = null
                saved
            }.onSuccess { saved ->
                if (uploadImmediately) {
                    val freeKb = (phase.value as? ConnectionPhase.Connected)?.hardwareInfo?.freeMemKb
                    val needKb = org.nullbadge.app.media.AviSizeEstimator.roundUpToFlashClusterKb(saved.sizeBytes)
                    if (freeKb != null && needKb > freeKb) {
                        _pendingFreeSpaceClip.value = saved
                        _bannerMessage.value = "Saved ${saved.remoteName} (~$needKb KB) — free space on badge ($freeKb KB free)"
                    } else {
                        uploadClip(saved)
                    }
                } else {
                    _bannerMessage.value = "Saved ${saved.remoteName} (${saved.sizeKb} KB)"
                }
            }.onFailure { err ->
                _encodeFraction.value = null
                _bannerMessage.value = "Text encode failed: ${err.message}"
            }
        }
    }

    fun uploadClip(clip: SavedClip) {
        val current = phase.value as? ConnectionPhase.Connected
        if (current == null) {
            _bannerMessage.value = "Connect badge first (press button to enter pairing mode)"
            return
        }
        if (uploadRequestActive || uploadProgress.value != null) {
            _bannerMessage.value = "Another upload is already in progress"
            return
        }
        val freeKb = current.hardwareInfo?.freeMemKb
        val needKb = org.nullbadge.app.media.AviSizeEstimator.roundUpToFlashClusterKb(clip.sizeBytes)
        if (freeKb != null && needKb > freeKb) {
            _pendingFreeSpaceClip.value = clip
            _bannerMessage.value = "Not enough badge memory ($freeKb KB free, need ~$needKb KB)"
            return
        }
        uploadRequestActive = true
        viewModelScope.launch {
            try {
                runCatching {
                    val bytes = repo.readAviBytes(clip)
                    require(bytes.isNotEmpty()) { "Saved clip AVI file is missing or empty" }
                    val actualNeedKb = org.nullbadge.app.media.AviSizeEstimator.roundUpToFlashClusterKb(bytes.size)
                    val latestFreeKb = (phase.value as? ConnectionPhase.Connected)?.hardwareInfo?.freeMemKb
                    if (latestFreeKb != null && actualNeedKb > latestFreeKb) {
                        _pendingFreeSpaceClip.value = clip
                        error("Not enough badge memory ($latestFreeKb KB free, need ~$actualNeedKb KB)")
                    }
                    ble.uploadAvi(bytes, clip.remoteName).getOrThrow()
                }.onSuccess {
                    _pendingFreeSpaceClip.value = null
                    _bannerMessage.value = "Now playing ${clip.remoteName} on badge"
                }.onFailure { err ->
                    _bannerMessage.value = if (err is UploadCanceledException) {
                        "Upload canceled"
                    } else {
                        "Upload failed: ${err.message}"
                    }
                }
            } finally {
                uploadRequestActive = false
            }
        }
    }

    fun dismissPendingFreeSpace() {
        _pendingFreeSpaceClip.value = null
    }

    suspend fun deleteBadgeFilesForFreeSpace(filesToDelete: List<BadgeFile>): Result<ConnectionPhase.Connected> =
        ble.deleteBadgeFiles(filesToDelete)

    fun cancelUpload() {
        ble.cancelUpload()
    }

    fun renameLocalClip(clip: SavedClip, newRemoteName: String) {
        viewModelScope.launch {
            runCatching { repo.renameClip(clip.id, newRemoteName) }
                .onSuccess { _savedClips.value = it }
                .onFailure { err ->
                    _bannerMessage.value = "Rename failed: ${err.message}"
                }
        }
    }

    fun deleteLocalClip(clip: SavedClip) {
        viewModelScope.launch {
            runCatching { repo.deleteClip(clip.id) }
                .onSuccess { _savedClips.value = it }
                .onFailure { err ->
                    _bannerMessage.value = "Delete failed: ${err.message}"
                }
        }
    }

    fun deleteBadgeFile(file: BadgeFile) {
        viewModelScope.launch {
            ble.deleteBadgeFile(file).onSuccess {
                _bannerMessage.value = "Deleted ${file.name} from badge memory"
            }.onFailure { err ->
                _bannerMessage.value = "Delete failed: ${err.message}"
            }
        }
    }

    fun clearBanner() {
        _bannerMessage.value = null
    }

    override fun onCleared() {
        pendingBleAction = null
        ble.stopScan()
        ble.disconnect()
        super.onCleared()
    }
}

internal fun resolveConfigForHardware(
    base: EncodeConfig,
    hardwareInfo: org.nullbadge.app.protocol.BadgeHardwareInfo?
): EncodeConfig {
    val w = hardwareInfo?.pictureWidth ?: 0
    val h = hardwareInfo?.pictureHeight ?: 0
    return if (w in 64..720 && h in 64..720) {
        base.copy(width = w, height = h)
    } else {
        base
    }
}
