package org.nullbadge.app.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.nullbadge.app.protocol.BadgeBatteryInfo
import org.nullbadge.app.protocol.BadgeFile
import org.nullbadge.app.protocol.BadgeHardwareInfo
import org.nullbadge.app.protocol.BadgeTargetInfo
import org.nullbadge.app.protocol.Crc16Xmodem
import org.nullbadge.app.protocol.Legacy9eCodec
import org.nullbadge.app.protocol.RcspAuth
import org.nullbadge.app.protocol.RcspCodec
import org.nullbadge.app.protocol.RcspPacket
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class ScannedBadge(
    val address: String,
    val name: String,
    val rssi: Int,
    val lastSeenMs: Long,
    val isBadgeCandidate: Boolean = false
)

internal fun isCompatibleBadgeAdvertisement(
    name: String,
    serviceUuids: List<String> = emptyList()
): Boolean {
    val hasBadgeUuid = serviceUuids.any { uuid ->
        uuid.contains("0000ae00", ignoreCase = true) ||
            uuid.contains("c2e6fd00", ignoreCase = true)
    }
    if (hasBadgeUuid) return true
    return name.contains("E87", ignoreCase = true) ||
        name.contains("badge", ignoreCase = true) ||
        name.contains("baji", ignoreCase = true)
}

data class UnsupportedBadgeInfo(
    val address: String,
    val deviceName: String,
    val reason: String,
    val detail: String,
    val discoveredServices: List<String> = emptyList(),
    val sdkName: String? = null
)

class UnsupportedBadgeException(val info: UnsupportedBadgeInfo) : Exception(info.reason)

internal fun formatBadgeDiagnostics(info: UnsupportedBadgeInfo): String = buildString {
    appendLine("Device: ${info.deviceName} (${info.address})")
    appendLine("Reason: ${info.reason}")
    appendLine("Detail: ${info.detail}")
    info.sdkName?.takeIf { it.isNotBlank() }?.let { appendLine("SDK/Target: $it") }
    appendLine(
        "GATT Services (${info.discoveredServices.size}): " +
            if (info.discoveredServices.isEmpty()) "none" else info.discoveredServices.joinToString(", ")
    )
}.trim()

sealed interface ConnectionPhase {
    data object Disconnected : ConnectionPhase
    data class Connecting(val address: String, val name: String, val stage: String) : ConnectionPhase
    data class Connected(
        val address: String,
        val name: String,
        val targetInfo: BadgeTargetInfo,
        val hardwareInfo: BadgeHardwareInfo?,
        val bagFiles: List<BadgeFile>,
        val batteryPercent: Int? = null,
        val isCharging: Boolean = false
    ) : ConnectionPhase
    data class Unsupported(val info: UnsupportedBadgeInfo) : ConnectionPhase
    data class Error(
        val message: String,
        val address: String? = null,
        val name: String? = null
    ) : ConnectionPhase
}

private class RcspAuthMismatchException(message: String) : Exception(message)

internal fun isRawRcspAuthPacket(pkt: ByteArray): Boolean {
    if (pkt.size >= 3 && pkt[0] == 0xFE.toByte() && pkt[1] == 0xDC.toByte() && pkt[2] == 0xBA.toByte()) {
        return false
    }
    return (pkt.size == 17 && (pkt[0] == 0x00.toByte() || pkt[0] == 0x01.toByte())) ||
        (pkt.size == 5 && pkt[0] == 0x02.toByte())
}

class UploadCanceledException : Exception("Upload canceled")

data class UploadProgress(
    val remoteName: String,
    val sentBytes: Int,
    val totalBytes: Int,
    val stage: String,
    val isCancellable: Boolean = true,
    val isCanceling: Boolean = false
) {
    val fraction: Float
        get() = if (totalBytes <= 0) 0f else (sentBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
}

@SuppressLint("MissingPermission")
class BadgeBleClient(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter: BluetoothAdapter? get() = btManager.adapter
    private val ioMutex = Mutex()
    private val snCounter = AtomicInteger(0)
    private val legacySerial = AtomicInteger(0)
    private val random = SecureRandom()

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    private val _scannedDevices = MutableStateFlow<List<ScannedBadge>>(emptyList())
    val scannedDevices: StateFlow<List<ScannedBadge>> = _scannedDevices.asStateFlow()

    private val _phase = MutableStateFlow<ConnectionPhase>(ConnectionPhase.Disconnected)
    val phase: StateFlow<ConnectionPhase> = _phase.asStateFlow()

    private val _uploadProgress = MutableStateFlow<UploadProgress?>(null)
    val uploadProgress: StateFlow<UploadProgress?> = _uploadProgress.asStateFlow()

    private var gatt: BluetoothGatt? = null
    private var charAe01: BluetoothGattCharacteristic? = null
    private var charAe02: BluetoothGattCharacteristic? = null
    private var charFd02: BluetoothGattCharacteristic? = null
    private var charBattery: BluetoothGattCharacteristic? = null

    private var rxAe02Channel = Channel<ByteArray>(Channel.UNLIMITED)
    private var rxLegacyChannel = Channel<ByteArray>(Channel.UNLIMITED)
    private var connectSignal: CompletableDeferred<Unit>? = null
    private var mtuSignal: CompletableDeferred<Int>? = null
    private var servicesSignal: CompletableDeferred<Unit>? = null
    private var descriptorSignal: CompletableDeferred<Int>? = null
    private var writeSignal: CompletableDeferred<Int>? = null
    private var readSignal: CompletableDeferred<ByteArray?>? = null
    private var batterySignal: CompletableDeferred<BadgeBatteryInfo>? = null
    @Volatile
    private var latestBattery: BadgeBatteryInfo? = null

    private val uploadCancelRequested = AtomicBoolean(false)
    private val uploadCommitting = AtomicBoolean(false)
    @Volatile
    private var cancelSignal: CompletableDeferred<Unit>? = null

    private var activeScanCallback: ScanCallback? = null

    fun isBluetoothReady(): Boolean = adapter?.isEnabled == true

    private fun hasScanPermission(): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) ==
            PackageManager.PERMISSION_GRANTED
    } else {
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun hasConnectPermission(): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED
    } else {
        true
    }

    fun cancelUpload() {
        val current = _uploadProgress.value ?: return
        if (uploadCommitting.get() || current.isCanceling) return
        uploadCancelRequested.set(true)
        cancelSignal?.complete(Unit)
        _uploadProgress.value = current.copy(
            stage = "Canceling transfer...",
            isCancellable = false,
            isCanceling = true
        )
    }

    fun startScan() {
        if (!hasScanPermission()) {
            _isScanning.value = false
            _phase.value = ConnectionPhase.Error("Allow Nearby devices permission to scan")
            return
        }
        val bt = adapter ?: return
        if (!bt.isEnabled) {
            _phase.value = ConnectionPhase.Error("Bluetooth is turned off")
            return
        }
        val scanner = bt.bluetoothLeScanner ?: return
        stopScan()
        _scannedDevices.value = emptyList()
        _isScanning.value = true

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val dev = result.device ?: return
                val devName = try {
                    result.scanRecord?.deviceName ?: dev.name ?: ""
                } catch (_: SecurityException) {
                    ""
                }
                if (devName.isBlank() && result.rssi < -90) return
                val serviceUuids = result.scanRecord?.serviceUuids?.map { it.uuid.toString() }.orEmpty()
                val item = ScannedBadge(
                    address = dev.address,
                    name = devName.ifBlank { "BLE Device" },
                    rssi = result.rssi,
                    lastSeenMs = System.currentTimeMillis(),
                    isBadgeCandidate = isCompatibleBadgeAdvertisement(devName, serviceUuids)
                )
                _scannedDevices.update { prev ->
                    val merged = prev.filterNot { it.address == item.address } + item
                    merged.sortedWith(
                        compareByDescending<ScannedBadge> { it.isBadgeCandidate }
                            .thenByDescending { it.rssi }
                    )
                }
            }

            override fun onScanFailed(errorCode: Int) {
                _isScanning.value = false
                _phase.value = ConnectionPhase.Error("BLE scan failed (code $errorCode)")
            }
        }
        activeScanCallback = callback
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        try {
            scanner.startScan(null, settings, callback)
        } catch (se: SecurityException) {
            activeScanCallback = null
            _isScanning.value = false
            _phase.value = ConnectionPhase.Error("Allow Nearby devices permission to scan (${se.message ?: "denied"})")
        }
    }

    fun stopScan() {
        val cb = activeScanCallback ?: return
        runCatching { adapter?.bluetoothLeScanner?.stopScan(cb) }
        activeScanCallback = null
        _isScanning.value = false
    }

    suspend fun connect(address: String, displayName: String = "Smart Badge"): Result<ConnectionPhase.Connected> =
        withContext(Dispatchers.IO) {
            ioMutex.withLock {
            stopScan()
            disconnectInternal()
            if (!hasConnectPermission()) {
                val msg = "Allow Nearby devices permission to connect"
                _phase.value = ConnectionPhase.Error(msg)
                return@withLock Result.failure(SecurityException(msg))
            }
            val bt = adapter ?: return@withLock Result.failure(IllegalStateException("Bluetooth unavailable"))
            if (!bt.isEnabled) return@withLock Result.failure(IllegalStateException("Enable Bluetooth first"))

            return@withLock runCatching {
                val device = bt.getRemoteDevice(address)
                val maxAttempts = 3
                var lastErr: Throwable? = null
                for (outerAttempt in 0 until maxAttempts) {
                    if (outerAttempt > 0) {
                        disconnectInternal()
                        _phase.value = ConnectionPhase.Connecting(
                            address = address,
                            name = displayName,
                            stage = "Retrying connection (${outerAttempt}/${maxAttempts - 1})..."
                        )
                        delay(350)
                    }
                    try {
                        return@runCatching connectAttempt(bt, device, address, displayName)
                    } catch (err: Throwable) {
                        if (err is kotlinx.coroutines.CancellationException &&
                            err !is kotlinx.coroutines.TimeoutCancellationException
                        ) {
                            throw err
                        }
                        if (err is UnsupportedBadgeException) {
                            throw err
                        }
                        lastErr = err
                        Log.w(
                            "BadgeBleClient",
                            "Connect attempt ${outerAttempt + 1}/$maxAttempts failed: ${err.message}"
                        )
                    }
                }
                throw lastErr ?: IllegalStateException("Failed to connect to $address")
            }.onFailure { err ->
                disconnectInternal()
                if (err is UnsupportedBadgeException) {
                    _phase.value = ConnectionPhase.Unsupported(err.info)
                } else {
                    val msg = err.message ?: ""
                    val hint = when {
                        msg.contains("status=133") ->
                            "BLE connection failed (status=133). Make sure the badge is in pairing mode and check that you selected the right device."
                        err is kotlinx.coroutines.TimeoutCancellationException ||
                            msg.contains("timeout", ignoreCase = true) ||
                            msg.contains("timed out", ignoreCase = true) ||
                            msg.contains("Disconnected", ignoreCase = true) ->
                            "Connection timed out. Make sure the badge is in pairing mode and try again."
                        else ->
                            "$msg — Make sure the badge is in pairing mode and try again."
                    }
                    _phase.value = ConnectionPhase.Error(hint, address = address, name = displayName)
                }
            }
        }
        }

    private suspend fun connectAttempt(
        bt: BluetoothAdapter,
        device: BluetoothDevice,
        address: String,
        displayName: String
    ): ConnectionPhase.Connected {
        _phase.value = ConnectionPhase.Connecting(address, displayName, "Opening GATT link...")
        rxAe02Channel = Channel(Channel.UNLIMITED)
        rxLegacyChannel = Channel(Channel.UNLIMITED)
        mtuSignal = CompletableDeferred()
        servicesSignal = CompletableDeferred()

        var connectedAttempt = false
        for (attempt in 0..1) {
            val signal = CompletableDeferred<Unit>()
            connectSignal = signal
            gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
            try {
                withTimeout(3_000) { signal.await() }
                connectedAttempt = true
                break
            } catch (e: Exception) {
                val isGatt133 = e.message?.contains("status=133") == true
                disconnectInternal()
                if (isGatt133 && attempt == 0) {
                    Log.w("BadgeBleClient", "Transient GATT 133 on connect to $address; retrying once")
                    _phase.value = ConnectionPhase.Connecting(address, displayName, "Retrying GATT link...")
                    delay(250)
                    continue
                }
                throw e
            }
        }
        if (!connectedAttempt) error("Failed to open GATT link")

        _phase.value = ConnectionPhase.Connecting(address, displayName, "Negotiating MTU...")
        gatt!!.requestMtu(517)
        runCatching { withTimeout(4_000) { mtuSignal!!.await() } }

        _phase.value = ConnectionPhase.Connecting(address, displayName, "Discovering RCSP services...")
        if (!gatt!!.discoverServices()) error("discoverServices failed")
        withTimeout(8_000) { servicesSignal!!.await() }

        val resolvedName = runCatching { device.name }.getOrNull()?.takeIf { it.isNotBlank() } ?: displayName
        val discoveredUuids = gatt!!.services.map { it.uuid.toString().lowercase() }
        val rcspSvc = gatt!!.getService(RcspCodec.SERVICE_RCSP)
        val txChar = rcspSvc?.getCharacteristic(RcspCodec.CHAR_RCSP_TX)
        val rxChar = rcspSvc?.getCharacteristic(RcspCodec.CHAR_RCSP_RX)
        if (rcspSvc == null || txChar == null || rxChar == null) {
            throw UnsupportedBadgeException(
                UnsupportedBadgeInfo(
                    address = address,
                    deviceName = resolvedName,
                    reason = "Not a compatible Smart Badge",
                    detail = if (rcspSvc == null) {
                        "This device does not expose the JieLi RCSP service (0xAE00)."
                    } else {
                        "RCSP service found, but required TX/RX characteristics (AE01/AE02) are missing."
                    },
                    discoveredServices = discoveredUuids
                )
            )
        }
        charAe01 = txChar
        charAe02 = rxChar

        enableNotify(charAe02!!, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)

        val legacySvc = gatt!!.getService(Legacy9eCodec.SERVICE_LEGACY)
        if (legacySvc != null) {
            charFd02 = legacySvc.getCharacteristic(Legacy9eCodec.CHAR_LEGACY_TX)
            legacySvc.getCharacteristic(Legacy9eCodec.CHAR_LEGACY_RX1)?.let {
                runCatching { enableNotify(it, BluetoothGattDescriptor.ENABLE_INDICATION_VALUE) }
            }
            legacySvc.getCharacteristic(Legacy9eCodec.CHAR_LEGACY_RX2)?.let {
                runCatching { enableNotify(it, BluetoothGattDescriptor.ENABLE_INDICATION_VALUE) }
            }
        }

        charBattery = gatt!!.getService(Legacy9eCodec.SERVICE_BATTERY)
            ?.getCharacteristic(Legacy9eCodec.CHAR_BATTERY_LEVEL)
        charBattery?.let { battChar ->
            runCatching { enableNotify(battChar, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) }
            readBatteryLevel()
        }

        _phase.value = ConnectionPhase.Connecting(address, displayName, "Authenticating RcspAuth...")
        try {
            performRcspAuth()
        } catch (authMismatch: RcspAuthMismatchException) {
            throw UnsupportedBadgeException(
                UnsupportedBadgeInfo(
                    address = address,
                    deviceName = resolvedName,
                    reason = "Unsupported firmware auth",
                    detail = "RCSP handshake failed (${authMismatch.message ?: "challenge mismatch"}). This firmware uses a different auth key or protocol.",
                    discoveredServices = discoveredUuids
                )
            )
        }

        _phase.value = ConnectionPhase.Connecting(address, displayName, "Reading badge info & BAG/...")
        val infoRsp = sendRcspAwaitRsp(
            RcspCodec.OP_GET_TARGET_INFO,
            byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x00)
        )
        val targetInfo = if (infoRsp.status == 0) {
            RcspCodec.parseTargetInfo(infoRsp.payload)
        } else {
            BadgeTargetInfo()
        }

        if (legacySvc == null || charFd02 == null) {
            throw UnsupportedBadgeException(
                UnsupportedBadgeInfo(
                    address = address,
                    deviceName = resolvedName,
                    reason = "Unsupported RCSP device (not a Smart Badge)",
                    detail = "Missing badge media channel (c2e6fd00). Earbuds or generic RCSP devices cannot receive badge video loops.",
                    discoveredServices = discoveredUuids,
                    sdkName = targetInfo.sdkName
                )
            )
        }

        val hwInfo = queryLegacyHardwareInfo()
        if (latestBattery == null && charFd02 != null) {
            requestLegacyBatteryAwait(timeoutMs = 500L)
        }
        val bagFiles = try {
            browseBagInternal()
        } catch (browseErr: Throwable) {
            if (hwInfo == null) {
                throw UnsupportedBadgeException(
                    UnsupportedBadgeInfo(
                        address = address,
                        deviceName = resolvedName,
                        reason = "Unsupported badge storage",
                        detail = "Could not query badge hardware telemetry or BAG/ storage (${browseErr.message ?: "unsupported"}).",
                        discoveredServices = discoveredUuids,
                        sdkName = targetInfo.sdkName
                    )
                )
            }
            throw browseErr
        }

        val connected = ConnectionPhase.Connected(
            address = address,
            name = resolvedName,
            targetInfo = targetInfo,
            hardwareInfo = hwInfo,
            bagFiles = bagFiles,
            batteryPercent = latestBattery?.percent,
            isCharging = latestBattery?.isCharging == true
        )
        _phase.value = connected
        return connected
    }

    suspend fun refreshState(): Result<ConnectionPhase.Connected> = withContext(Dispatchers.IO) {
        ioMutex.withLock {
            val current = _phase.value as? ConnectionPhase.Connected
                ?: return@withLock Result.failure(IllegalStateException("Badge not connected"))
            return@withLock runCatching {
                refreshConnectedState(current, expectFreeMemChange = false)
            }
        }
    }

    private suspend fun refreshConnectedState(
        current: ConnectionPhase.Connected,
        expectFreeMemChange: Boolean
    ): ConnectionPhase.Connected {
        drainAndAckAe02Async()
        val files = browseBagInternal()
        if (expectFreeMemChange) delay(250)
        val prevFreeKb = current.hardwareInfo?.freeMemKb
        var hw = queryLegacyHardwareInfo()
        if (expectFreeMemChange && prevFreeKb != null) {
            var attempt = 0
            while ((hw == null || hw.freeMemKb == prevFreeKb) && attempt < 3) {
                delay(350)
                hw = queryLegacyHardwareInfo() ?: hw
                attempt++
            }
        }
        if (charFd02 != null) {
            requestLegacyBatteryAwait(timeoutMs = 450L)
        }
        val finalHw = hw ?: current.hardwareInfo
        val updated = current.copy(
            hardwareInfo = finalHw,
            bagFiles = files,
            batteryPercent = latestBattery?.percent ?: current.batteryPercent,
            isCharging = latestBattery?.isCharging ?: current.isCharging
        )
        _phase.value = updated
        return updated
    }

    suspend fun uploadAvi(aviBytes: ByteArray, remoteName: String): Result<ConnectionPhase.Connected> =
        withContext(Dispatchers.IO) {
            ioMutex.withLock {
            val current = _phase.value as? ConnectionPhase.Connected
                ?: return@withLock Result.failure(IllegalStateException("Badge not connected"))

            uploadCancelRequested.set(false)
            uploadCommitting.set(false)
            val cancelWake = CompletableDeferred<Unit>()
            cancelSignal = cancelWake

            return@withLock try {
                runCatching {
                    Log.d("BadgeBleClient", "uploadAvi start: name=$remoteName bytes=${aviBytes.size}")
                    drainAndAckAe02Async()
                    _uploadProgress.value = UploadProgress(remoteName, 0, aviBytes.size, "Preparing badge transfer...")
                    setSendFileTypeBadge(cancelWake)
                    if (uploadCancelRequested.get()) throw UploadCanceledException()

                    val rsp21 = sendRcspAwaitRsp(RcspCodec.OP_NOTIFY_PREPARE_ENV, byteArrayOf(0x00))
                    Log.d("BadgeBleClient", "0x21 PrepareEnv status=${rsp21.status}")
                    if (rsp21.status != 0) error("0x21 PrepareEnv failed (status=${rsp21.status})")
                    if (uploadCancelRequested.get()) throw UploadCanceledException()

                    val extPayload = byteArrayOf(0x00, 0x00, 0x00, 0x00, 0x02, 0x01)
                    val rsp27 = sendRcspAwaitRsp(RcspCodec.OP_DEVICE_EXTEND_PARAM, extPayload)
                    Log.d("BadgeBleClient", "0x27 ExtendParam status=${rsp27.status}")
                    if (rsp27.status != 0) error("0x27 ExtendParam failed (status=${rsp27.status})")
                    if (uploadCancelRequested.get()) throw UploadCanceledException()
                    val hasCrc16 = rsp27.payload.getOrNull(1)?.let { it.toInt() != 0 } ?: true

                    val wholeCrc = Crc16Xmodem.compute(aviBytes)
                    val tempName = "%08x.tmp".format(random.nextInt())
                    val startPayload = RcspCodec.buildStartTransferPayload(aviBytes.size, wholeCrc, tempName)
                    val rsp1b = sendRcspAwaitRsp(RcspCodec.OP_START_LARGE_TRANSFER, startPayload)
                    Log.d("BadgeBleClient", "0x1B StartLargeTransfer status=${rsp1b.status} tmp=$tempName")
                    if (rsp1b.status != 0) {
                        error("Badge rejected transfer (0x1B status=${rsp1b.status}) — badge memory may be full")
                    }
                    val transferMtu = if (rsp1b.payload.size >= 2) {
                        ((rsp1b.payload[0].toInt() and 0xFF) shl 8) or (rsp1b.payload[1].toInt() and 0xFF)
                    } else 490

                    var bytesSent = 0
                    if (!uploadCancelRequested.get()) {
                        _uploadProgress.value = UploadProgress(remoteName, 0, aviBytes.size, "Uploading to badge...")
                    }

                    while (!uploadCancelRequested.get()) {
                        val pkt = nextRcspPacketOrCancel(15_000, cancelWake) ?: break
                        if (!pkt.isCmd) continue
                        when (pkt.op) {
                            RcspCodec.OP_LARGE_TRANSFER_OP -> {
                                val pull = RcspCodec.parsePullRequest(pkt.payload)
                                    ?: error("Malformed 0x1D pull request")
                                val start = pull.offset.toInt().coerceIn(0, aviBytes.size)
                                val end = (start + pull.bufSize).coerceIn(start, aviBytes.size)
                                val window = aviBytes.copyOfRange(start, end)
                                var pos = 0
                                var idx = 0
                                while (pos < window.size && !uploadCancelRequested.get()) {
                                    val chunkEnd = (pos + transferMtu).coerceAtMost(window.size)
                                    val chunk = window.copyOfRange(pos, chunkEnd)
                                    val body = if (hasCrc16) {
                                        val crc = Crc16Xmodem.compute(chunk)
                                        byteArrayOf(
                                            (idx and 0xFF).toByte(),
                                            ((crc ushr 8) and 0xFF).toByte(),
                                            (crc and 0xFF).toByte()
                                        ) + chunk
                                    } else {
                                        byteArrayOf((idx and 0xFF).toByte()) + chunk
                                    }
                                    writeAe01(
                                        RcspCodec.packCmd(
                                            op = RcspCodec.OP_DATA,
                                            sn = nextSn(),
                                            data = body,
                                            hasRsp = false,
                                            xmOp = RcspCodec.OP_LARGE_TRANSFER_OP
                                        )
                                    )
                                    delay(4)
                                    idx++
                                    pos = chunkEnd
                                }
                                if (uploadCancelRequested.get()) break
                                bytesSent = (bytesSent + window.size).coerceAtMost(aviBytes.size)
                                if (!uploadCancelRequested.get()) {
                                    _uploadProgress.value = UploadProgress(
                                        remoteName = remoteName,
                                        sentBytes = bytesSent,
                                        totalBytes = aviBytes.size,
                                        stage = "Transferring ($bytesSent / ${aviBytes.size} B)"
                                    )
                                }
                            }
                            RcspCodec.OP_LARGE_TRANSFER_GET_NAME -> {
                                if (uploadCancelRequested.get()) break
                                uploadCommitting.set(true)
                                _uploadProgress.value = UploadProgress(
                                    remoteName = remoteName,
                                    sentBytes = aviBytes.size,
                                    totalBytes = aviBytes.size,
                                    stage = "Committing $remoteName...",
                                    isCancellable = false
                                )
                                val nameData = RcspCodec.encodeRemoteName(remoteName)
                                writeAe01(RcspCodec.packRsp(RcspCodec.OP_LARGE_TRANSFER_GET_NAME, pkt.sn, 0x00, nameData))
                            }
                            RcspCodec.OP_STOP_LARGE_TRANSFER -> {
                                val reason = pkt.payload.firstOrNull()?.toInt()?.and(0xFF) ?: 0
                                writeAe01(RcspCodec.packRsp(RcspCodec.OP_STOP_LARGE_TRANSFER, pkt.sn, 0x00))
                                if (reason != 0) error("Badge stopped transfer (reason=0x%02X)".format(reason))
                                break
                            }
                        }
                    }

                    if (uploadCancelRequested.get() && !uploadCommitting.get()) {
                        abortLargeTransferOnBadge(current, remoteName, bytesSent, aviBytes.size)
                        throw UploadCanceledException()
                    }

                    delay(250)
                    refreshConnectedState(current, expectFreeMemChange = true)
                }.onFailure { err ->
                    Log.e("BadgeBleClient", "uploadAvi failed: ${err.message}", err)
                }
            } finally {
                cancelSignal = null
                uploadCommitting.set(false)
                uploadCancelRequested.set(false)
                _uploadProgress.value = null
            }
            }
        }

    private suspend fun abortLargeTransferOnBadge(
        current: ConnectionPhase.Connected,
        remoteName: String,
        sentBytes: Int,
        totalBytes: Int
    ) {
        _uploadProgress.value = UploadProgress(
            remoteName = remoteName,
            sentBytes = sentBytes,
            totalBytes = totalBytes,
            stage = "Canceling on badge (0x1E)...",
            isCancellable = false,
            isCanceling = true
        )
        runCatching {
            val cancelSn = nextSn()
            writeAe01(RcspCodec.packCmd(RcspCodec.OP_CANCEL_LARGE_TRANSFER, cancelSn, ByteArray(0), hasRsp = true))
            val deadline = System.currentTimeMillis() + 4_000
            while (System.currentTimeMillis() < deadline) {
                val rem = (deadline - System.currentTimeMillis()).coerceAtLeast(100)
                val pkt = nextRcspPacket(rem)
                if (!pkt.isCmd && pkt.op == RcspCodec.OP_CANCEL_LARGE_TRANSFER && pkt.sn == cancelSn) {
                    break
                }
                if (pkt.isCmd && (
                        pkt.op == RcspCodec.OP_STOP_LARGE_TRANSFER ||
                            pkt.op == RcspCodec.OP_STOP_FILE_BROWSE ||
                            pkt.op == RcspCodec.OP_NOTIFY_FILE_CHANGE
                        )
                ) {
                    writeAe01(RcspCodec.packRsp(pkt.op, pkt.sn, 0x00))
                }
            }
        }
        runCatching {
            delay(250)
            refreshConnectedState(current, expectFreeMemChange = false)
        }
    }

    suspend fun deleteBadgeFile(file: BadgeFile): Result<ConnectionPhase.Connected> =
        deleteBadgeFiles(listOf(file))

    suspend fun deleteBadgeFiles(files: List<BadgeFile>): Result<ConnectionPhase.Connected> =
        withContext(Dispatchers.IO) {
            ioMutex.withLock {
                val current = _phase.value as? ConnectionPhase.Connected
                    ?: return@withLock Result.failure(IllegalStateException("Badge not connected"))
                if (files.isEmpty()) return@withLock Result.success(current)

                return@withLock runCatching {
                    files.forEachIndexed { idx, file ->
                        val payload = RcspCodec.buildDeleteFilePayload(
                            cluster = file.cluster,
                            devHandler = file.devIndex.coerceAtLeast(2),
                            isFile = file.isFile,
                            isLast = (idx == files.lastIndex)
                        )
                        val rsp = sendRcspAwaitRsp(RcspCodec.OP_DEL_DEV_FILE, payload)
                        if (rsp.status != 0) error("0x1F delete failed on ${file.name} (status=${rsp.status})")
                        delay(120)
                    }
                    delay(300)
                    refreshConnectedState(current, expectFreeMemChange = true)
                }
            }
        }

    fun disconnect() {
        scope.launch {
            ioMutex.withLock {
                disconnectInternal()
                _phase.value = ConnectionPhase.Disconnected
            }
        }
    }

    private fun disconnectInternal() {
        runCatching {
            gatt?.disconnect()
            gatt?.close()
        }
        gatt = null
        charAe01 = null
        charAe02 = null
        charFd02 = null
        charBattery = null
        latestBattery = null
        snCounter.set(0)
        legacySerial.set(0)
    }

    private suspend fun receiveAuthPacket(timeoutMs: Long = 4_000L): ByteArray =
        withTimeout(timeoutMs) {
            while (true) {
                val pkt = rxAe02Channel.receive()
                if (isRawRcspAuthPacket(pkt)) {
                    return@withTimeout pkt
                }
                // Discard delayed RCSP packets (e.g. 0x06 OP_AUTH_RESET response) arriving during auth
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        }

    private suspend fun performRcspAuth() {
        var lastErr: Throwable? = null
        for (attempt in 0..1) {
            if (attempt > 0) {
                delay(120)
            }
            try {
                performRcspAuthOnce()
                return
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                lastErr = e
            } catch (e: RcspAuthMismatchException) {
                lastErr = e
            }
        }
        throw lastErr ?: error("RcspAuth failed")
    }

    private suspend fun performRcspAuthOnce() {
        // Step 1: 0x06 [01]
        writeAe01(RcspCodec.packCmd(RcspCodec.OP_AUTH_RESET, nextSn(), byteArrayOf(0x01), hasRsp = true))
        delay(60)
        drainAe02Async()

        // Step 2: Host challenge
        val myChal = ByteArray(17).also {
            it[0] = 0x00
            val rnd = ByteArray(16)
            random.nextBytes(rnd)
            System.arraycopy(rnd, 0, it, 1, 16)
        }
        val expectedBadgeEnc = RcspAuth.encryptChallenge(myChal)
        writeAe01(myChal)

        // Step 3: Verify badge encrypted challenge (skipping any delayed 0x06 RCSP RSP)
        val badgeReply = receiveAuthPacket()
        if (!badgeReply.contentEquals(expectedBadgeEnc)) {
            throw RcspAuthMismatchException("Badge RcspAuth challenge mismatch")
        }

        // Step 4: Send 0x02pass
        val passBytes = byteArrayOf(0x02) + "pass".toByteArray(Charsets.US_ASCII)
        writeAe01(passBytes)

        // Step 5-6: Receive badge challenge & encrypt back
        val badgeChal = receiveAuthPacket()
        if (badgeChal.size != 17 || badgeChal[0] != 0x00.toByte()) {
            throw RcspAuthMismatchException("Unexpected badge challenge packet")
        }
        writeAe01(RcspAuth.encryptChallenge(badgeChal))

        // Step 7: Receive badge 0x02pass
        val finalPass = receiveAuthPacket()
        if (!finalPass.contentEquals(passBytes)) {
            throw RcspAuthMismatchException("Badge rejected host auth response")
        }
    }

    private suspend fun browseBagInternal(): List<BadgeFile> {
        val root = browseDir(listOf(0))
        val bagDir = root.firstOrNull { !it.isFile && it.name.equals("BAG", ignoreCase = true) }
        val bagCluster = bagDir?.cluster ?: 2
        return browseDir(listOf(0, bagCluster)).filter { it.isFile }
    }

    private suspend fun browseDir(pathClusters: List<Int>): List<BadgeFile> {
        val all = mutableListOf<BadgeFile>()
        var startIdx = 1
        while (true) {
            val payload = RcspCodec.buildBrowsePayload(
                pathClusters = pathClusters,
                readNum = 10,
                startIndex = startIdx,
                devHandler = 2,
                type = 0
            )
            writeAe01(RcspCodec.packCmd(RcspCodec.OP_START_FILE_BROWSE, nextSn(), payload, hasRsp = true))

            val dataBuf = ByteArrayOutputStream()
            var isEnd = false
            val deadline = System.currentTimeMillis() + 6_000
            while (System.currentTimeMillis() < deadline) {
                val rem = (deadline - System.currentTimeMillis()).coerceAtLeast(100)
                val pkt = nextRcspPacket(rem)
                if (pkt.isCmd && pkt.op == RcspCodec.OP_DATA && pkt.xmOp == RcspCodec.OP_START_FILE_BROWSE) {
                    dataBuf.write(pkt.payload)
                } else if (pkt.isCmd && pkt.op == RcspCodec.OP_STOP_FILE_BROWSE) {
                    val reason = pkt.payload.firstOrNull()?.toInt()?.and(0xFF) ?: 0
                    writeAe01(RcspCodec.packRsp(RcspCodec.OP_STOP_FILE_BROWSE, pkt.sn, 0x00, byteArrayOf(0x01)))
                    isEnd = (reason == 1)
                    break
                } else if (pkt.isCmd && pkt.op == RcspCodec.OP_NOTIFY_FILE_CHANGE) {
                    writeAe01(RcspCodec.packRsp(pkt.op, pkt.sn, 0x00))
                }
            }
            val parsed = RcspCodec.parseFileStructs(dataBuf.toByteArray())
            all += parsed
            if (isEnd || parsed.isEmpty()) break
            startIdx += parsed.size
        }
        return all
    }

    private suspend fun queryLegacyHardwareInfo(): BadgeHardwareInfo? {
        val fd02 = charFd02 ?: return null
        drainLegacyAsync()
        val req = Legacy9eCodec.pack(
            cmd = Legacy9eCodec.CMD_BADGE_INFO_REQ,
            payload = byteArrayOf(0x01),
            serial = legacySerial.getAndIncrement()
        )
        runCatching { writeChar(fd02, req, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) }.getOrNull()
            ?: return null

        return withTimeoutOrNull(2_000) {
            while (true) {
                val pkt = rxLegacyChannel.receive()
                val frame = Legacy9eCodec.parse(pkt) ?: continue
                if (frame.cmd == Legacy9eCodec.CMD_BADGE_INFO_RSP) {
                    val parsed = Legacy9eCodec.parseBadgeInfoSub1(frame.payload)
                    if (parsed != null) return@withTimeoutOrNull parsed
                }
            }
            null
        }
    }

    /** Sets badge file transfer mode (`0xDC [0x0C]`) and awaits `0xFF [0xDC, 0x00]` ACK before RCSP transfer. */
    private suspend fun setSendFileTypeBadge(cancelWake: CompletableDeferred<Unit>) {
        val fd02 = charFd02 ?: error("Legacy control channel (c2e6fd00) missing — cannot arm badge storage mode")
        drainLegacyAsync()
        val req = Legacy9eCodec.pack(
            cmd = Legacy9eCodec.CMD_SET_SEND_FILE_TYPE,
            payload = byteArrayOf(Legacy9eCodec.FILE_TYPE_BADGE.toByte()),
            serial = legacySerial.getAndIncrement(),
            needAck = true
        )
        writeChar(fd02, req, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)

        val status = withTimeoutOrNull(4_000) {
            while (!cancelWake.isCompleted) {
                val pkt = select<ByteArray?> {
                    rxLegacyChannel.onReceive { it }
                    cancelWake.onAwait { null }
                } ?: return@withTimeoutOrNull null
                val frame = Legacy9eCodec.parse(pkt) ?: continue
                val ack = Legacy9eCodec.parseAckResponse(frame) ?: continue
                if (ack.first == Legacy9eCodec.CMD_SET_SEND_FILE_TYPE) {
                    return@withTimeoutOrNull ack.second
                }
            }
            null
        }
        if (uploadCancelRequested.get() || cancelWake.isCompleted) throw UploadCanceledException()
        if (status == null) error("0xDC SetSendFileType ACK timed out")
        Log.d("BadgeBleClient", "0xDC SetSendFileType(BADGE) ACK status=$status")
        if (status != 0) error("0xDC SetSendFileType rejected by badge (status=$status)")
    }

    private suspend fun sendRcspAwaitRsp(op: Int, payload: ByteArray): RcspPacket {
        val sn = nextSn()
        writeAe01(RcspCodec.packCmd(op, sn, payload, hasRsp = true))
        val deadline = System.currentTimeMillis() + 6_000
        while (System.currentTimeMillis() < deadline) {
            val pkt = nextRcspPacket((deadline - System.currentTimeMillis()).coerceAtLeast(100))
            if (!pkt.isCmd && pkt.op == op && pkt.sn == sn) {
                return pkt
            }
            if (pkt.isCmd && (
                    pkt.op == RcspCodec.OP_STOP_FILE_BROWSE ||
                        pkt.op == RcspCodec.OP_NOTIFY_FILE_CHANGE ||
                        pkt.op == RcspCodec.OP_STOP_LARGE_TRANSFER
                    )
            ) {
                writeAe01(RcspCodec.packRsp(pkt.op, pkt.sn, 0x00))
            }
        }
        error("Timed out waiting for RCSP RSP op=0x%02X".format(op))
    }

    private suspend fun nextRcspPacket(timeoutMs: Long): RcspPacket {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val rem = (deadline - System.currentTimeMillis()).coerceAtLeast(50)
            val raw = withTimeout(rem) { rxAe02Channel.receive() }
            val parsed = RcspCodec.parsePacket(raw)
            if (parsed != null) return parsed
        }
    }

    private suspend fun nextRcspPacketOrCancel(timeoutMs: Long, cancelWake: CompletableDeferred<Unit>): RcspPacket? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!cancelWake.isCompleted) {
            val rem = (deadline - System.currentTimeMillis()).coerceAtLeast(50)
            val raw = withTimeout(rem) {
                select<ByteArray?> {
                    rxAe02Channel.onReceive { it }
                    cancelWake.onAwait { null }
                }
            } ?: return null
            val parsed = RcspCodec.parsePacket(raw)
            if (parsed != null) return parsed
        }
        return null
    }

    private suspend fun writeAe01(data: ByteArray) {
        val tx = charAe01 ?: error("AE01 unavailable")
        writeChar(tx, data, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)
    }

    private suspend fun writeChar(
        characteristic: BluetoothGattCharacteristic,
        data: ByteArray,
        writeType: Int
    ) {
        val activeGatt = gatt ?: error("GATT disconnected")
        var lastCode = -1
        for (attempt in 0 until 4) {
            val signal = CompletableDeferred<Int>()
            writeSignal = signal
            val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                lastCode = activeGatt.writeCharacteristic(characteristic, data, writeType)
                lastCode == 0
            } else {
                @Suppress("DEPRECATION")
                run {
                    characteristic.writeType = writeType
                    characteristic.value = data
                    activeGatt.writeCharacteristic(characteristic)
                }
            }
            if (started) {
                runCatching { withTimeout(2_500) { signal.await() } }
                return
            }
            delay(20L * (attempt + 1))
        }
        error("BLE writeCharacteristic failed to start (code=$lastCode)")
    }

    private suspend fun requestLegacyBatteryAwait(timeoutMs: Long) {
        val fd02 = charFd02 ?: return
        val signal = CompletableDeferred<BadgeBatteryInfo>()
        batterySignal = signal
        runCatching {
            val req = Legacy9eCodec.pack(
                cmd = Legacy9eCodec.CMD_REQ_DATA,
                payload = byteArrayOf(0xBF.toByte()),
                serial = legacySerial.getAndIncrement()
            )
            writeChar(fd02, req, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)
            withTimeout(timeoutMs) { signal.await() }
        }
        batterySignal = null
    }

    private suspend fun readBatteryLevel(): Int? {
        val activeGatt = gatt ?: return null
        val battChar = charBattery ?: return null
        val signal = CompletableDeferred<ByteArray?>()
        readSignal = signal
        val started = runCatching { activeGatt.readCharacteristic(battChar) }.getOrDefault(false)
        if (!started) return null
        val bytes = runCatching { withTimeout(1_500) { signal.await() } }.getOrNull() ?: return null
        val raw = bytes.firstOrNull()?.toInt()?.and(0xFF) ?: return null
        val pct = raw.coerceIn(0, 100)
        updateBattery(BadgeBatteryInfo(status = latestBattery?.status ?: 0, percent = pct))
        return pct
    }

    private fun updateBattery(info: BadgeBatteryInfo) {
        Log.d("BadgeBleClient", "Battery updated: ${info.percent}% (status=${info.status}, charging=${info.isCharging})")
        latestBattery = info
        batterySignal?.complete(info)
        _phase.update { phase ->
            if (phase is ConnectionPhase.Connected) {
                phase.copy(batteryPercent = info.percent, isCharging = info.isCharging)
            } else {
                phase
            }
        }
    }

    private suspend fun enableNotify(characteristic: BluetoothGattCharacteristic, cccdValue: ByteArray) {
        val activeGatt = gatt ?: error("GATT disconnected")
        if (!activeGatt.setCharacteristicNotification(characteristic, true)) {
            error("setCharacteristicNotification failed")
        }
        val cccd = characteristic.getDescriptor(RcspCodec.CCCD_UUID) ?: return
        val signal = CompletableDeferred<Int>()
        descriptorSignal = signal
        val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            activeGatt.writeDescriptor(cccd, cccdValue) == 0
        } else {
            @Suppress("DEPRECATION")
            run {
                cccd.value = cccdValue
                activeGatt.writeDescriptor(cccd)
            }
        }
        if (started) withTimeout(3_000) { signal.await() }
    }

    private fun drainAe02Async() {
        while (rxAe02Channel.tryReceive().isSuccess) { /* clear stale frames */ }
    }

    private suspend fun drainAndAckAe02Async() {
        while (true) {
            val raw = rxAe02Channel.tryReceive().getOrNull() ?: break
            val pkt = RcspCodec.parsePacket(raw) ?: continue
            if (pkt.isCmd && (
                    pkt.op == RcspCodec.OP_NOTIFY_FILE_CHANGE ||
                        pkt.op == RcspCodec.OP_STOP_FILE_BROWSE ||
                        pkt.op == RcspCodec.OP_STOP_LARGE_TRANSFER
                    )
            ) {
                runCatching { writeAe01(RcspCodec.packRsp(pkt.op, pkt.sn, 0x00)) }
            }
        }
    }

    private fun drainLegacyAsync() {
        while (rxLegacyChannel.tryReceive().isSuccess) { /* clear stale frames */ }
    }

    private fun nextSn(): Int = snCounter.getAndIncrement() and 0xFF

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (gatt !== this@BadgeBleClient.gatt) {
                runCatching { gatt.close() }
                return
            }
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                connectSignal?.complete(Unit)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                val err = IllegalStateException("Disconnected (status=$status)")
                connectSignal?.completeExceptionally(err)
                servicesSignal?.completeExceptionally(err)
                mtuSignal?.complete(23)
                descriptorSignal?.complete(status)
                writeSignal?.complete(status)
                readSignal?.complete(null)
                if (_phase.value is ConnectionPhase.Connected) {
                    disconnectInternal()
                    _phase.value = ConnectionPhase.Disconnected
                }
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            mtuSignal?.complete(mtu)
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                servicesSignal?.complete(Unit)
            } else {
                servicesSignal?.completeExceptionally(IllegalStateException("Service discovery error $status"))
            }
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            descriptorSignal?.complete(status)
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            writeSignal?.complete(status)
        }

        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int
        ) {
            Log.d("BadgeBleClient", "onCharRead(33+) ${characteristic.uuid} status=$status len=${value.size}")
            readSignal?.complete(if (status == BluetoothGatt.GATT_SUCCESS) value else null)
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            @Suppress("DEPRECATION")
            val value = if (status == BluetoothGatt.GATT_SUCCESS) characteristic.value?.copyOf() else null
            Log.d("BadgeBleClient", "onCharRead(<33) ${characteristic.uuid} status=$status len=${value?.size}")
            readSignal?.complete(value)
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            handleNotify(characteristic, value)
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            val value = characteristic.value ?: return
            handleNotify(characteristic, value.copyOf())
        }

        private fun handleNotify(characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            when (characteristic.uuid) {
                RcspCodec.CHAR_RCSP_RX -> rxAe02Channel.trySend(value)
                Legacy9eCodec.CHAR_LEGACY_RX1,
                Legacy9eCodec.CHAR_LEGACY_RX2 -> {
                    val frame = Legacy9eCodec.parse(value)
                    if (frame != null) {
                        val hex = frame.payload.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
                        Log.d("BadgeBleClient", "Legacy RX cmd=0x%02X len=%d data=%s".format(frame.cmd, frame.payload.size, hex))
                        if (frame.cmd == Legacy9eCodec.CMD_BATTERY) {
                            Legacy9eCodec.parseBattery(frame.payload)?.let(::updateBattery)
                        }
                    }
                    rxLegacyChannel.trySend(value)
                }
                Legacy9eCodec.CHAR_BATTERY_LEVEL -> {
                    val raw = value.firstOrNull()?.toInt()?.and(0xFF) ?: return
                    Log.d("BadgeBleClient", "Battery NTF (2A19): $raw%")
                    updateBattery(BadgeBatteryInfo(status = latestBattery?.status ?: 0, percent = raw.coerceIn(0, 100)))
                }
            }
        }
    }
}
