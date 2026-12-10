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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.BufferOverflow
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

private class MissingBagDirectoryException(message: String) : Exception(message)

private class BrowseProtocolException(message: String) : Exception(message)

private sealed interface TransferPacketResult {
    data class Packet(val pkt: RcspPacket) : TransferPacketResult
    data object Canceled : TransferPacketResult
    data object TimedOut : TransferPacketResult
}

private class BleSession(val address: String) {
    private val closedFlag = AtomicBoolean(false)
    val closed: Boolean get() = closedFlag.get()

    @Volatile
    var gatt: BluetoothGatt? = null
    @Volatile
    var charAe01: BluetoothGattCharacteristic? = null
    @Volatile
    var charAe02: BluetoothGattCharacteristic? = null
    @Volatile
    var charFd02: BluetoothGattCharacteristic? = null
    @Volatile
    var charBattery: BluetoothGattCharacteristic? = null

    val negotiatedMtu = AtomicInteger(23)
    val rxAe02Channel = Channel<ByteArray>(capacity = 128, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val rxLegacyChannel = Channel<ByteArray>(capacity = 32, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    val connectSignal = CompletableDeferred<Unit>()
    val mtuSignal = CompletableDeferred<Int>()
    val servicesSignal = CompletableDeferred<Unit>()
    @Volatile
    var descriptorSignal: CompletableDeferred<Int>? = null
    @Volatile
    var writeSignal: CompletableDeferred<Int>? = null
    @Volatile
    var readSignal: CompletableDeferred<ByteArray?>? = null
    @Volatile
    var batterySignal: CompletableDeferred<BadgeBatteryInfo>? = null
    @Volatile
    var latestBattery: BadgeBatteryInfo? = null

    fun close() {
        if (!closedFlag.compareAndSet(false, true)) return
        val activeGatt = gatt
        gatt = null
        charAe01 = null
        charAe02 = null
        charFd02 = null
        charBattery = null
        latestBattery = null

        val closedErr = IllegalStateException("Session closed")
        connectSignal.completeExceptionally(closedErr)
        servicesSignal.completeExceptionally(closedErr)
        mtuSignal.complete(23)
        descriptorSignal?.complete(BluetoothGatt.GATT_FAILURE)
        writeSignal?.complete(BluetoothGatt.GATT_FAILURE)
        readSignal?.complete(null)
        batterySignal?.cancel()
        rxAe02Channel.close()
        rxLegacyChannel.close()

        if (activeGatt != null) {
            try {
                activeGatt.disconnect()
            } finally {
                runCatching { activeGatt.close() }
            }
        }
    }
}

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

    @Volatile
    private var activeSession: BleSession? = null

    private val uploadCancelRequested = AtomicBoolean(false)
    private val uploadCommitting = AtomicBoolean(false)
    @Volatile
    private var cancelSignal: CompletableDeferred<Unit>? = null

    @Volatile
    private var activeScanCallback: ScanCallback? = null

    fun isBluetoothReady(): Boolean = try {
        adapter?.isEnabled == true
    } catch (_: SecurityException) {
        false
    }

    private fun scanPermissionErrorMessage(): String = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        "Allow Nearby devices permission to scan"
    } else {
        "Allow Location permission to scan for badges (required on Android 11 and below)"
    }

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
            _phase.value = ConnectionPhase.Error(scanPermissionErrorMessage())
            return
        }
        val bt = adapter ?: run {
            _isScanning.value = false
            _phase.value = ConnectionPhase.Error("Bluetooth unavailable")
            return
        }
        val btEnabled = try {
            bt.isEnabled
        } catch (_: SecurityException) {
            false
        }
        if (!btEnabled) {
            _isScanning.value = false
            _phase.value = ConnectionPhase.Error("Bluetooth is turned off")
            return
        }
        val scanner = bt.bluetoothLeScanner ?: run {
            _isScanning.value = false
            _phase.value = ConnectionPhase.Error("BLE scanner unavailable")
            return
        }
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
                activeScanCallback = null
                _isScanning.value = false
                if (_phase.value !is ConnectionPhase.Connected && _phase.value !is ConnectionPhase.Connecting) {
                    _phase.value = ConnectionPhase.Error("BLE scan failed (code $errorCode)")
                }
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
            if (_phase.value !is ConnectionPhase.Connected && _phase.value !is ConnectionPhase.Connecting) {
                _phase.value = ConnectionPhase.Error("${scanPermissionErrorMessage()} (${se.message ?: "denied"})")
            }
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
                closeActiveSession()
                if (!hasConnectPermission()) {
                    val msg = "Allow Nearby devices permission to connect"
                    _phase.value = ConnectionPhase.Error(msg)
                    return@withLock Result.failure(SecurityException(msg))
                }
                val bt = adapter ?: run {
                    val msg = "Bluetooth unavailable"
                    _phase.value = ConnectionPhase.Error(msg)
                    return@withLock Result.failure(IllegalStateException(msg))
                }
                val btEnabled = try {
                    bt.isEnabled
                } catch (_: SecurityException) {
                    false
                }
                if (!btEnabled) {
                    val msg = "Enable Bluetooth first"
                    _phase.value = ConnectionPhase.Error(msg)
                    return@withLock Result.failure(IllegalStateException(msg))
                }

                return@withLock try {
                    val device = bt.getRemoteDevice(address)
                    val maxAttempts = 3
                    var lastErr: Throwable? = null
                    for (outerAttempt in 0 until maxAttempts) {
                        if (outerAttempt > 0) {
                            closeActiveSession()
                            _phase.value = ConnectionPhase.Connecting(
                                address = address,
                                name = displayName,
                                stage = "Retrying connection (${outerAttempt}/${maxAttempts - 1})..."
                            )
                            delay(350)
                        }
                        try {
                            return@withLock Result.success(connectAttempt(device, address, displayName))
                        } catch (err: Throwable) {
                            if (err is CancellationException && err !is TimeoutCancellationException) {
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
                } catch (err: Throwable) {
                    closeActiveSession()
                    if (err is CancellationException && err !is TimeoutCancellationException) {
                        _phase.value = ConnectionPhase.Disconnected
                        throw err
                    }
                    if (err is UnsupportedBadgeException) {
                        _phase.value = ConnectionPhase.Unsupported(err.info)
                    } else {
                        val msg = err.message ?: ""
                        val hint = when {
                            msg.contains("status=133") ->
                                "BLE connection failed (status=133). Make sure the badge is in pairing mode and check that you selected the right device."
                            err is TimeoutCancellationException ||
                                msg.contains("timeout", ignoreCase = true) ||
                                msg.contains("timed out", ignoreCase = true) ||
                                msg.contains("Disconnected", ignoreCase = true) ->
                                "Connection timed out. Make sure the badge is in pairing mode and try again."
                            else ->
                                "$msg — Make sure the badge is in pairing mode and try again."
                        }
                        _phase.value = ConnectionPhase.Error(hint, address = address, name = displayName)
                    }
                    Result.failure(err)
                }
            }
        }

    private suspend fun connectAttempt(
        device: BluetoothDevice,
        address: String,
        displayName: String
    ): ConnectionPhase.Connected {
        _phase.value = ConnectionPhase.Connecting(address, displayName, "Opening GATT link...")

        var active: BleSession? = null
        for (attempt in 0..1) {
            val candidate = BleSession(address)
            closeActiveSession()
            activeSession = candidate
            val callback = createGattCallback(candidate)
            val createdGatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
            if (createdGatt == null) {
                candidate.close()
                if (activeSession === candidate) activeSession = null
                if (attempt == 0) {
                    delay(250)
                    continue
                }
                error("connectGatt returned null")
            }
            candidate.gatt = createdGatt
            if (candidate.closed) {
                runCatching { createdGatt.close() }
                error("Disconnected")
            }
            try {
                withTimeout(3_000) { candidate.connectSignal.await() }
                active = candidate
                break
            } catch (e: Throwable) {
                candidate.close()
                if (activeSession === candidate) activeSession = null
                if (e is CancellationException && e !is TimeoutCancellationException) throw e
                val isGatt133 = e.message?.contains("status=133") == true
                if (isGatt133 && attempt == 0) {
                    Log.w("BadgeBleClient", "Transient GATT 133 on connect to $address; retrying once")
                    _phase.value = ConnectionPhase.Connecting(address, displayName, "Retrying GATT link...")
                    delay(250)
                    continue
                }
                throw e
            }
        }
        val session = active ?: error("Failed to open GATT link")
        val sessionGatt = session.gatt ?: error("GATT unavailable")

        _phase.value = ConnectionPhase.Connecting(address, displayName, "Negotiating MTU...")
        if (sessionGatt.requestMtu(517)) {
            val negotiated = try {
                withTimeout(4_000) { session.mtuSignal.await() }
            } catch (ce: CancellationException) {
                if (ce !is TimeoutCancellationException) throw ce
                23
            }
            session.negotiatedMtu.set(negotiated.coerceIn(23, 517))
        }

        _phase.value = ConnectionPhase.Connecting(address, displayName, "Discovering RCSP services...")
        if (!sessionGatt.discoverServices()) error("discoverServices failed")
        withTimeout(8_000) { session.servicesSignal.await() }

        val resolvedName = try {
            device.name?.takeIf { it.isNotBlank() } ?: displayName
        } catch (_: SecurityException) {
            displayName
        }
        val discoveredUuids = sessionGatt.services.map { it.uuid.toString().lowercase() }
        val rcspSvc = sessionGatt.getService(RcspCodec.SERVICE_RCSP)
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
        session.charAe01 = txChar
        session.charAe02 = rxChar

        enableNotify(session, rxChar, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE, required = true)

        val legacySvc = sessionGatt.getService(Legacy9eCodec.SERVICE_LEGACY)
        val fd02 = legacySvc?.getCharacteristic(Legacy9eCodec.CHAR_LEGACY_TX)
        if (legacySvc == null || fd02 == null) {
            throw UnsupportedBadgeException(
                UnsupportedBadgeInfo(
                    address = address,
                    deviceName = resolvedName,
                    reason = "Unsupported RCSP device (not a Smart Badge)",
                    detail = "Missing badge media channel (c2e6fd00). Earbuds or generic RCSP devices cannot receive badge video loops.",
                    discoveredServices = discoveredUuids
                )
            )
        }
        session.charFd02 = fd02
        val rx1 = legacySvc.getCharacteristic(Legacy9eCodec.CHAR_LEGACY_RX1)
        val rx2 = legacySvc.getCharacteristic(Legacy9eCodec.CHAR_LEGACY_RX2)
        val legacyRxCandidates = listOfNotNull(rx1, rx2)
        var legacyNotifyOk = 0
        var lastLegacyErr: Throwable? = null
        for (ch in legacyRxCandidates) {
            val cccdValue = if ((ch.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) {
                BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            } else {
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            }
            try {
                enableNotify(session, ch, cccdValue, required = true)
                legacyNotifyOk++
            } catch (ce: CancellationException) {
                if (ce !is TimeoutCancellationException) throw ce
                lastLegacyErr = ce
            } catch (t: Throwable) {
                lastLegacyErr = t
            }
        }
        if (legacyRxCandidates.isNotEmpty() && legacyNotifyOk == 0) {
            throw lastLegacyErr ?: IllegalStateException("Failed to enable legacy badge control notifications")
        }

        val battChar = sessionGatt.getService(Legacy9eCodec.SERVICE_BATTERY)
            ?.getCharacteristic(Legacy9eCodec.CHAR_BATTERY_LEVEL)
        session.charBattery = battChar
        if (battChar != null) {
            try {
                enableNotify(session, battChar, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE, required = false)
            } catch (ce: CancellationException) {
                if (ce !is TimeoutCancellationException) throw ce
            } catch (_: Throwable) {
            }
            readBatteryLevel(session)
        }

        _phase.value = ConnectionPhase.Connecting(address, displayName, "Authenticating RcspAuth...")
        try {
            performRcspAuth(session)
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
            session,
            RcspCodec.OP_GET_TARGET_INFO,
            byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x00)
        )
        val targetInfo = if (infoRsp.status == 0) {
            RcspCodec.parseTargetInfo(infoRsp.payload)
        } else {
            BadgeTargetInfo()
        }

        val hwInfo = queryLegacyHardwareInfo(session)
        if (session.latestBattery == null && session.charFd02 != null) {
            requestLegacyBatteryAwait(session, timeoutMs = 500L)
        }
        val bagFiles = try {
            browseBagInternal(session)
        } catch (missingBag: MissingBagDirectoryException) {
            throw UnsupportedBadgeException(
                UnsupportedBadgeInfo(
                    address = address,
                    deviceName = resolvedName,
                    reason = "Unsupported badge storage",
                    detail = missingBag.message ?: "Required BAG/ directory missing on badge storage.",
                    discoveredServices = discoveredUuids,
                    sdkName = targetInfo.sdkName
                )
            )
        } catch (protoErr: BrowseProtocolException) {
            throw UnsupportedBadgeException(
                UnsupportedBadgeInfo(
                    address = address,
                    deviceName = resolvedName,
                    reason = "Unsupported badge storage",
                    detail = protoErr.message ?: "Badge rejected file browse command.",
                    discoveredServices = discoveredUuids,
                    sdkName = targetInfo.sdkName
                )
            )
        }

        if (session.closed || session !== activeSession) error("Disconnected")
        val connected = ConnectionPhase.Connected(
            address = address,
            name = resolvedName,
            targetInfo = targetInfo,
            hardwareInfo = hwInfo,
            bagFiles = bagFiles,
            batteryPercent = session.latestBattery?.percent,
            isCharging = session.latestBattery?.isCharging == true
        )
        _phase.value = connected
        return connected
    }

    suspend fun refreshState(): Result<ConnectionPhase.Connected> = withContext(Dispatchers.IO) {
        ioMutex.withLock {
            val session = activeSession?.takeIf { !it.closed }
                ?: return@withLock Result.failure(IllegalStateException("Badge not connected"))
            val current = _phase.value as? ConnectionPhase.Connected
                ?: return@withLock Result.failure(IllegalStateException("Badge not connected"))
            return@withLock try {
                Result.success(refreshConnectedState(session, current, expectFreeMemChange = false))
            } catch (ce: CancellationException) {
                if (ce !is TimeoutCancellationException) throw ce
                Result.failure(ce)
            } catch (t: Throwable) {
                Result.failure(t)
            }
        }
    }

    private suspend fun refreshConnectedState(
        session: BleSession,
        current: ConnectionPhase.Connected,
        expectFreeMemChange: Boolean
    ): ConnectionPhase.Connected {
        ensureSessionActive(session)
        drainAndAckAe02Async(session)
        val files = browseBagInternal(session)
        if (expectFreeMemChange) delay(250)
        val prevFreeKb = current.hardwareInfo?.freeMemKb
        var hw = queryLegacyHardwareInfo(session)
        if (expectFreeMemChange && prevFreeKb != null) {
            var attempt = 0
            while ((hw == null || hw.freeMemKb == prevFreeKb) && attempt < 3) {
                ensureSessionActive(session)
                delay(350)
                hw = queryLegacyHardwareInfo(session) ?: hw
                attempt++
            }
        }
        if (session.charFd02 != null) {
            requestLegacyBatteryAwait(session, timeoutMs = 450L)
        }
        ensureSessionActive(session)
        val finalHw = hw ?: current.hardwareInfo
        val updated = current.copy(
            hardwareInfo = finalHw,
            bagFiles = files,
            batteryPercent = session.latestBattery?.percent ?: current.batteryPercent,
            isCharging = session.latestBattery?.isCharging ?: current.isCharging
        )
        if (session === activeSession && !session.closed && _phase.value is ConnectionPhase.Connected) {
            _phase.value = updated
            return updated
        }
        error("Disconnected")
    }

    suspend fun uploadAvi(aviBytes: ByteArray, remoteName: String): Result<ConnectionPhase.Connected> =
        withContext(Dispatchers.IO) {
            ioMutex.withLock {
                if (aviBytes.isEmpty()) {
                    return@withLock Result.failure(IllegalArgumentException("AVI payload is empty"))
                }
                val session = activeSession?.takeIf { !it.closed }
                    ?: return@withLock Result.failure(IllegalStateException("Badge not connected"))
                val current = _phase.value as? ConnectionPhase.Connected
                    ?: return@withLock Result.failure(IllegalStateException("Badge not connected"))

                uploadCancelRequested.set(false)
                uploadCommitting.set(false)
                val cancelWake = CompletableDeferred<Unit>()
                cancelSignal = cancelWake

                var transferStarted = false
                var committed = false
                var bytesSent = 0

                return@withLock try {
                    Log.d("BadgeBleClient", "uploadAvi start: name=$remoteName bytes=${aviBytes.size}")
                    drainAndAckAe02Async(session)
                    _uploadProgress.value = UploadProgress(remoteName, 0, aviBytes.size, "Preparing badge transfer...")
                    setSendFileTypeBadge(session, cancelWake)
                    if (uploadCancelRequested.get()) throw UploadCanceledException()

                    val rsp21 = sendRcspAwaitRsp(session, RcspCodec.OP_NOTIFY_PREPARE_ENV, byteArrayOf(0x00))
                    Log.d("BadgeBleClient", "0x21 PrepareEnv status=${rsp21.status}")
                    if (rsp21.status != 0) error("0x21 PrepareEnv failed (status=${rsp21.status})")
                    if (uploadCancelRequested.get()) throw UploadCanceledException()

                    val extPayload = byteArrayOf(0x00, 0x00, 0x00, 0x00, 0x02, 0x01)
                    val rsp27 = sendRcspAwaitRsp(session, RcspCodec.OP_DEVICE_EXTEND_PARAM, extPayload)
                    Log.d("BadgeBleClient", "0x27 ExtendParam status=${rsp27.status}")
                    if (rsp27.status != 0) error("0x27 ExtendParam failed (status=${rsp27.status})")
                    if (uploadCancelRequested.get()) throw UploadCanceledException()
                    val hasCrc16 = rsp27.payload.getOrNull(1)?.let { it.toInt() != 0 } ?: true

                    val wholeCrc = Crc16Xmodem.compute(aviBytes)
                    val tempName = "%08x.tmp".format(random.nextInt())
                    val startPayload = RcspCodec.buildStartTransferPayload(aviBytes.size, wholeCrc, tempName)
                    val rsp1b = sendRcspAwaitRsp(session, RcspCodec.OP_START_LARGE_TRANSFER, startPayload)
                    Log.d("BadgeBleClient", "0x1B StartLargeTransfer status=${rsp1b.status} tmp=$tempName")
                    if (rsp1b.status != 0) {
                        error("Badge rejected transfer (0x1B status=${rsp1b.status}) — badge memory may be full")
                    }
                    transferStarted = true

                    val rawBadgeMtu = if (rsp1b.payload.size >= 2) {
                        ((rsp1b.payload[0].toInt() and 0xFF) shl 8) or (rsp1b.payload[1].toInt() and 0xFF)
                    } else 490
                    val maxLinkChunk = (session.negotiatedMtu.get() - 16).coerceAtLeast(20)
                    val transferMtu = rawBadgeMtu.coerceIn(20, maxLinkChunk)

                    if (!uploadCancelRequested.get()) {
                        _uploadProgress.value = UploadProgress(remoteName, 0, aviBytes.size, "Uploading to badge...")
                    }

                    while (!uploadCancelRequested.get() && !session.closed) {
                        when (val next = nextRcspPacketOrCancel(session, 15_000, cancelWake)) {
                            TransferPacketResult.Canceled -> break
                            TransferPacketResult.TimedOut -> error("Transfer timed out waiting for badge response")
                            is TransferPacketResult.Packet -> {
                                val pkt = next.pkt
                                if (!pkt.isCmd) continue
                                when (pkt.op) {
                                    RcspCodec.OP_LARGE_TRANSFER_OP -> {
                                        val pull = RcspCodec.parsePullRequest(pkt.payload)
                                            ?: error("Malformed 0x1D pull request")
                                        val offsetLong = pull.offset
                                        val reqLen = pull.bufSize.coerceAtLeast(0).toLong()
                                        if (offsetLong < 0L || offsetLong >= aviBytes.size.toLong() || reqLen == 0L) {
                                            error("Invalid 0x1D pull range (offset=$offsetLong, len=${pull.bufSize}, size=${aviBytes.size})")
                                        }
                                        val start = offsetLong.toInt()
                                        val end = minOf(aviBytes.size.toLong(), offsetLong + reqLen).toInt()
                                        val window = aviBytes.copyOfRange(start, end)
                                        var pos = 0
                                        var idx = 0
                                        while (pos < window.size && !uploadCancelRequested.get() && !session.closed) {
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
                                                session,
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
                                        writeAe01(session, RcspCodec.packRsp(RcspCodec.OP_LARGE_TRANSFER_GET_NAME, pkt.sn, 0x00, nameData))
                                    }
                                    RcspCodec.OP_STOP_LARGE_TRANSFER -> {
                                        val reason = pkt.payload.firstOrNull()?.toInt()?.and(0xFF)
                                        writeAe01(session, RcspCodec.packRsp(RcspCodec.OP_STOP_LARGE_TRANSFER, pkt.sn, 0x00))
                                        if (reason == null) error("Malformed 0x1C stop packet (empty status)")
                                        if (reason != 0) error("Badge stopped transfer (reason=0x%02X)".format(reason))
                                        committed = true
                                        break
                                    }
                                }
                            }
                        }
                    }

                    if (!committed) {
                        if (uploadCancelRequested.get()) {
                            if (transferStarted && !uploadCommitting.get() && !session.closed) {
                                abortLargeTransferOnBadge(session, current, remoteName, bytesSent, aviBytes.size)
                            }
                            throw UploadCanceledException()
                        }
                        if (session.closed || session !== activeSession) {
                            error("Badge disconnected during transfer")
                        }
                        error("Transfer ended without completion confirmation")
                    }

                    delay(250)
                    val refreshed = try {
                        refreshConnectedState(session, current, expectFreeMemChange = true)
                    } catch (ce: CancellationException) {
                        if (ce !is TimeoutCancellationException) throw ce
                        Log.w("BadgeBleClient", "Post-commit refresh timed out for $remoteName")
                        current
                    } catch (t: Throwable) {
                        Log.w("BadgeBleClient", "Post-commit refresh failed for $remoteName: ${t.message}")
                        current
                    }
                    Result.success(refreshed)
                } catch (err: Throwable) {
                    if (err !is UploadCanceledException &&
                        transferStarted &&
                        !committed &&
                        !uploadCommitting.get() &&
                        !session.closed &&
                        session === activeSession
                    ) {
                        runCatching { abortLargeTransferOnBadge(session, current, remoteName, bytesSent, aviBytes.size) }
                    }
                    if (err is CancellationException && err !is TimeoutCancellationException) {
                        throw err
                    }
                    Log.e("BadgeBleClient", "uploadAvi failed: ${err.message}", err)
                    Result.failure(err)
                } finally {
                    cancelSignal = null
                    uploadCommitting.set(false)
                    uploadCancelRequested.set(false)
                    _uploadProgress.value = null
                }
            }
        }

    private suspend fun abortLargeTransferOnBadge(
        session: BleSession,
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
        try {
            val cancelSn = nextSn()
            writeAe01(session, RcspCodec.packCmd(RcspCodec.OP_CANCEL_LARGE_TRANSFER, cancelSn, ByteArray(0), hasRsp = true))
            withTimeoutOrNull(4_000) {
                while (!session.closed && session === activeSession) {
                    val raw = session.rxAe02Channel.receive()
                    val pkt = RcspCodec.parsePacket(raw) ?: continue
                    if (!pkt.isCmd && pkt.op == RcspCodec.OP_CANCEL_LARGE_TRANSFER && pkt.sn == cancelSn) {
                        break
                    }
                    if (pkt.isCmd && (
                            pkt.op == RcspCodec.OP_STOP_LARGE_TRANSFER ||
                                pkt.op == RcspCodec.OP_STOP_FILE_BROWSE ||
                                pkt.op == RcspCodec.OP_NOTIFY_FILE_CHANGE
                            )
                    ) {
                        writeAe01(session, RcspCodec.packRsp(pkt.op, pkt.sn, 0x00))
                    }
                }
            }
        } catch (ce: CancellationException) {
            if (ce !is TimeoutCancellationException) throw ce
        } catch (_: Throwable) {
        }
        try {
            delay(250)
            refreshConnectedState(session, current, expectFreeMemChange = false)
        } catch (ce: CancellationException) {
            if (ce !is TimeoutCancellationException) throw ce
        } catch (_: Throwable) {
        }
    }

    suspend fun deleteBadgeFile(file: BadgeFile): Result<ConnectionPhase.Connected> =
        deleteBadgeFiles(listOf(file))

    suspend fun deleteBadgeFiles(files: List<BadgeFile>): Result<ConnectionPhase.Connected> =
        withContext(Dispatchers.IO) {
            ioMutex.withLock {
                val session = activeSession?.takeIf { !it.closed }
                    ?: return@withLock Result.failure(IllegalStateException("Badge not connected"))
                val current = _phase.value as? ConnectionPhase.Connected
                    ?: return@withLock Result.failure(IllegalStateException("Badge not connected"))
                if (files.isEmpty()) return@withLock Result.success(current)

                return@withLock try {
                    files.forEachIndexed { idx, file ->
                        val payload = RcspCodec.buildDeleteFilePayload(
                            cluster = file.cluster,
                            devHandler = file.devIndex.coerceAtLeast(2),
                            isFile = file.isFile,
                            isLast = (idx == files.lastIndex)
                        )
                        val rsp = sendRcspAwaitRsp(session, RcspCodec.OP_DEL_DEV_FILE, payload)
                        if (rsp.status != 0) error("0x1F delete failed on ${file.name} (status=${rsp.status})")
                        delay(120)
                    }
                    delay(300)
                    Result.success(refreshConnectedState(session, current, expectFreeMemChange = true))
                } catch (ce: CancellationException) {
                    if (ce !is TimeoutCancellationException) throw ce
                    Result.failure(ce)
                } catch (t: Throwable) {
                    Result.failure(t)
                }
            }
        }

    fun disconnect() {
        uploadCancelRequested.set(true)
        cancelSignal?.complete(Unit)
        closeActiveSession()
        _phase.value = ConnectionPhase.Disconnected
        scope.launch {
            ioMutex.withLock {
                if (activeSession == null) {
                    snCounter.set(0)
                    legacySerial.set(0)
                }
            }
        }
    }

    private fun closeActiveSession() {
        val prev = activeSession
        activeSession = null
        prev?.close()
    }

    private fun ensureSessionActive(session: BleSession) {
        if (session.closed || session !== activeSession || session.gatt == null) {
            error("GATT disconnected")
        }
    }

    private suspend fun receiveAuthPacket(session: BleSession, timeoutMs: Long = 4_000L): ByteArray =
        withTimeout(timeoutMs) {
            while (!session.closed && session === activeSession) {
                val pkt = session.rxAe02Channel.receive()
                if (isRawRcspAuthPacket(pkt)) {
                    return@withTimeout pkt
                }
            }
            error("Session closed")
        }

    private suspend fun performRcspAuth(session: BleSession) {
        var lastErr: Throwable? = null
        for (attempt in 0..1) {
            if (attempt > 0) {
                delay(120)
            }
            try {
                performRcspAuthOnce(session)
                return
            } catch (e: TimeoutCancellationException) {
                lastErr = e
            } catch (e: RcspAuthMismatchException) {
                lastErr = e
            }
        }
        throw lastErr ?: error("RcspAuth failed")
    }

    private suspend fun performRcspAuthOnce(session: BleSession) {
        writeAe01(session, RcspCodec.packCmd(RcspCodec.OP_AUTH_RESET, nextSn(), byteArrayOf(0x01), hasRsp = true))
        delay(60)
        drainAe02Async(session)

        val myChal = ByteArray(17).also {
            it[0] = 0x00
            val rnd = ByteArray(16)
            random.nextBytes(rnd)
            System.arraycopy(rnd, 0, it, 1, 16)
        }
        val expectedBadgeEnc = RcspAuth.encryptChallenge(myChal)
        writeAe01(session, myChal)

        val badgeReply = receiveAuthPacket(session)
        if (!badgeReply.contentEquals(expectedBadgeEnc)) {
            throw RcspAuthMismatchException("Badge RcspAuth challenge mismatch")
        }

        val passBytes = byteArrayOf(0x02) + "pass".toByteArray(Charsets.US_ASCII)
        writeAe01(session, passBytes)

        val badgeChal = receiveAuthPacket(session)
        if (badgeChal.size != 17 || badgeChal[0] != 0x00.toByte()) {
            throw RcspAuthMismatchException("Unexpected badge challenge packet")
        }
        writeAe01(session, RcspAuth.encryptChallenge(badgeChal))

        val finalPass = receiveAuthPacket(session)
        if (!finalPass.contentEquals(passBytes)) {
            throw RcspAuthMismatchException("Badge rejected host auth response")
        }
    }

    private suspend fun browseBagInternal(session: BleSession): List<BadgeFile> {
        val root = browseDir(session, listOf(0))
        val bagDir = root.firstOrNull { !it.isFile && it.name.equals("BAG", ignoreCase = true) }
            ?: throw MissingBagDirectoryException("Root storage does not contain a BAG directory")
        return browseDir(session, listOf(0, bagDir.cluster)).filter { it.isFile }
    }

    private suspend fun browseDir(session: BleSession, pathClusters: List<Int>): List<BadgeFile> {
        val all = mutableListOf<BadgeFile>()
        val seenKeys = HashSet<String>()
        var startIdx = 1
        var page = 0
        val maxPages = 64
        while (page < maxPages) {
            page++
            ensureSessionActive(session)
            val sn = nextSn()
            val payload = RcspCodec.buildBrowsePayload(
                pathClusters = pathClusters,
                readNum = 10,
                startIndex = startIdx,
                devHandler = 2,
                type = 0
            )
            writeAe01(session, RcspCodec.packCmd(RcspCodec.OP_START_FILE_BROWSE, sn, payload, hasRsp = true))

            val dataBuf = ByteArrayOutputStream()
            var isEnd = false
            withTimeout(6_000) {
                while (!session.closed && session === activeSession) {
                    val raw = session.rxAe02Channel.receive()
                    val pkt = RcspCodec.parsePacket(raw) ?: continue
                    if (!pkt.isCmd && pkt.op == RcspCodec.OP_START_FILE_BROWSE && pkt.sn == sn && pkt.status != 0) {
                        throw BrowseProtocolException("Badge rejected file browse (status=${pkt.status})")
                    }
                    if (pkt.isCmd && pkt.op == RcspCodec.OP_DATA && pkt.xmOp == RcspCodec.OP_START_FILE_BROWSE) {
                        dataBuf.write(pkt.payload)
                    } else if (pkt.isCmd && pkt.op == RcspCodec.OP_STOP_FILE_BROWSE) {
                        val reason = pkt.payload.firstOrNull()?.toInt()?.and(0xFF) ?: 0
                        writeAe01(session, RcspCodec.packRsp(RcspCodec.OP_STOP_FILE_BROWSE, pkt.sn, 0x00, byteArrayOf(0x01)))
                        isEnd = (reason == 1)
                        break
                    } else if (pkt.isCmd && pkt.op == RcspCodec.OP_NOTIFY_FILE_CHANGE) {
                        writeAe01(session, RcspCodec.packRsp(pkt.op, pkt.sn, 0x00))
                    }
                }
            }
            val parsed = RcspCodec.parseFileStructs(dataBuf.toByteArray())
            val newlyAdded = parsed.filter { entry ->
                seenKeys.add("${entry.isFile}:${entry.cluster}:${entry.fileNum}:${entry.name}")
            }
            all += newlyAdded
            if (isEnd || parsed.isEmpty() || newlyAdded.isEmpty()) break
            startIdx += parsed.size
        }
        return all
    }

    private suspend fun queryLegacyHardwareInfo(session: BleSession): BadgeHardwareInfo? {
        val fd02 = session.charFd02 ?: return null
        drainLegacyAsync(session)
        val req = Legacy9eCodec.pack(
            cmd = Legacy9eCodec.CMD_BADGE_INFO_REQ,
            payload = byteArrayOf(0x01),
            serial = legacySerial.getAndIncrement()
        )
        try {
            writeChar(session, fd02, req, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)
        } catch (ce: CancellationException) {
            if (ce !is TimeoutCancellationException) throw ce
            return null
        } catch (_: Throwable) {
            return null
        }

        return withTimeoutOrNull(2_000) {
            while (!session.closed && session === activeSession) {
                val pkt = session.rxLegacyChannel.receive()
                val frame = Legacy9eCodec.parse(pkt) ?: continue
                if (frame.cmd == Legacy9eCodec.CMD_BADGE_INFO_RSP) {
                    val parsed = Legacy9eCodec.parseBadgeInfoSub1(frame.payload)
                    if (parsed != null) return@withTimeoutOrNull parsed
                }
            }
            null
        }
    }

    private suspend fun setSendFileTypeBadge(session: BleSession, cancelWake: CompletableDeferred<Unit>) {
        val fd02 = session.charFd02
            ?: error("Legacy control channel (c2e6fd00) missing — cannot arm badge storage mode")
        drainLegacyAsync(session)
        val reqSerial = legacySerial.getAndIncrement() and 0x0F
        val req = Legacy9eCodec.pack(
            cmd = Legacy9eCodec.CMD_SET_SEND_FILE_TYPE,
            payload = byteArrayOf(Legacy9eCodec.FILE_TYPE_BADGE.toByte()),
            serial = reqSerial,
            needAck = true
        )
        writeChar(session, fd02, req, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)

        val status = withTimeoutOrNull(4_000) {
            while (!cancelWake.isCompleted && !session.closed && session === activeSession) {
                val pkt = select<ByteArray?> {
                    session.rxLegacyChannel.onReceive { it }
                    cancelWake.onAwait { null }
                } ?: return@withTimeoutOrNull null
                val frame = Legacy9eCodec.parse(pkt) ?: continue
                val ack = Legacy9eCodec.parseAckResponse(frame) ?: continue
                if (ack.first == Legacy9eCodec.CMD_SET_SEND_FILE_TYPE &&
                    (frame.serial == reqSerial || frame.serial == 0)
                ) {
                    return@withTimeoutOrNull ack.second
                }
            }
            null
        }
        if (uploadCancelRequested.get() || cancelWake.isCompleted) throw UploadCanceledException()
        if (session.closed || session !== activeSession) error("GATT disconnected")
        if (status == null) error("0xDC SetSendFileType ACK timed out")
        Log.d("BadgeBleClient", "0xDC SetSendFileType(BADGE) ACK status=$status")
        if (status != 0) error("0xDC SetSendFileType rejected by badge (status=$status)")
    }

    private suspend fun sendRcspAwaitRsp(session: BleSession, op: Int, payload: ByteArray): RcspPacket {
        val sn = nextSn()
        writeAe01(session, RcspCodec.packCmd(op, sn, payload, hasRsp = true))
        return withTimeout(6_000) {
            while (!session.closed && session === activeSession) {
                val raw = session.rxAe02Channel.receive()
                val pkt = RcspCodec.parsePacket(raw) ?: continue
                if (!pkt.isCmd && pkt.op == op && pkt.sn == sn) {
                    return@withTimeout pkt
                }
                if (pkt.isCmd && (
                        pkt.op == RcspCodec.OP_STOP_FILE_BROWSE ||
                            pkt.op == RcspCodec.OP_NOTIFY_FILE_CHANGE ||
                            pkt.op == RcspCodec.OP_STOP_LARGE_TRANSFER
                        )
                ) {
                    writeAe01(session, RcspCodec.packRsp(pkt.op, pkt.sn, 0x00))
                }
            }
            error("Session closed")
        }
    }

    private suspend fun nextRcspPacketOrCancel(
        session: BleSession,
        timeoutMs: Long,
        cancelWake: CompletableDeferred<Unit>
    ): TransferPacketResult {
        if (cancelWake.isCompleted || uploadCancelRequested.get()) return TransferPacketResult.Canceled
        val result = withTimeoutOrNull(timeoutMs) {
            while (!cancelWake.isCompleted && !session.closed && session === activeSession) {
                val raw = select<ByteArray?> {
                    session.rxAe02Channel.onReceive { it }
                    cancelWake.onAwait { null }
                } ?: return@withTimeoutOrNull TransferPacketResult.Canceled
                val parsed = RcspCodec.parsePacket(raw) ?: continue
                return@withTimeoutOrNull TransferPacketResult.Packet(parsed)
            }
            TransferPacketResult.Canceled
        }
        return result ?: TransferPacketResult.TimedOut
    }

    private suspend fun writeAe01(session: BleSession, data: ByteArray) {
        ensureSessionActive(session)
        val tx = session.charAe01 ?: error("AE01 unavailable")
        writeChar(session, tx, data, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)
    }

    private suspend fun writeChar(
        session: BleSession,
        characteristic: BluetoothGattCharacteristic,
        data: ByteArray,
        writeType: Int
    ) {
        var lastCode = -1
        var lastStatus: Int? = null
        for (attempt in 0 until 4) {
            ensureSessionActive(session)
            val activeGatt = session.gatt ?: error("GATT disconnected")
            val signal = CompletableDeferred<Int>()
            session.writeSignal = signal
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
            if (!started) {
                if (session.writeSignal === signal) session.writeSignal = null
                delay(20L * (attempt + 1))
                continue
            }
            val status = try {
                withTimeout(2_500) { signal.await() }
            } catch (ce: CancellationException) {
                if (session.writeSignal === signal) session.writeSignal = null
                throw ce
            } finally {
                if (session.writeSignal === signal) session.writeSignal = null
            }
            if (status == BluetoothGatt.GATT_SUCCESS) return
            lastStatus = status
            delay(20L * (attempt + 1))
        }
        if (lastStatus != null) {
            error("BLE write failed (status=$lastStatus)")
        } else {
            error("BLE writeCharacteristic failed to start (code=$lastCode)")
        }
    }

    private suspend fun requestLegacyBatteryAwait(session: BleSession, timeoutMs: Long) {
        val fd02 = session.charFd02 ?: return
        val signal = CompletableDeferred<BadgeBatteryInfo>()
        session.batterySignal = signal
        try {
            val req = Legacy9eCodec.pack(
                cmd = Legacy9eCodec.CMD_REQ_DATA,
                payload = byteArrayOf(0xBF.toByte()),
                serial = legacySerial.getAndIncrement()
            )
            writeChar(session, fd02, req, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)
            withTimeout(timeoutMs) { signal.await() }
        } catch (ce: CancellationException) {
            if (ce !is TimeoutCancellationException) throw ce
        } catch (_: Throwable) {
        } finally {
            if (session.batterySignal === signal) session.batterySignal = null
        }
    }

    private suspend fun readBatteryLevel(session: BleSession): Int? {
        val activeGatt = session.gatt ?: return null
        val battChar = session.charBattery ?: return null
        val signal = CompletableDeferred<ByteArray?>()
        session.readSignal = signal
        val started = runCatching { activeGatt.readCharacteristic(battChar) }.getOrDefault(false)
        if (!started) {
            if (session.readSignal === signal) session.readSignal = null
            return null
        }
        val bytes = try {
            withTimeout(1_500) { signal.await() }
        } catch (ce: CancellationException) {
            if (session.readSignal === signal) session.readSignal = null
            if (ce !is TimeoutCancellationException) throw ce
            return null
        } finally {
            if (session.readSignal === signal) session.readSignal = null
        }
        val raw = bytes?.firstOrNull()?.toInt()?.and(0xFF) ?: return null
        val pct = raw.coerceIn(0, 100)
        updateBattery(session, BadgeBatteryInfo(status = session.latestBattery?.status ?: 0, percent = pct))
        return pct
    }

    private fun updateBattery(session: BleSession, info: BadgeBatteryInfo) {
        if (session.closed || session !== activeSession) return
        Log.d("BadgeBleClient", "Battery updated: ${info.percent}% (status=${info.status}, charging=${info.isCharging})")
        session.latestBattery = info
        session.batterySignal?.complete(info)
        _phase.update { phase ->
            if (session === activeSession && !session.closed && phase is ConnectionPhase.Connected) {
                phase.copy(batteryPercent = info.percent, isCharging = info.isCharging)
            } else {
                phase
            }
        }
    }

    private suspend fun enableNotify(
        session: BleSession,
        characteristic: BluetoothGattCharacteristic,
        cccdValue: ByteArray,
        required: Boolean
    ) {
        ensureSessionActive(session)
        val activeGatt = session.gatt ?: error("GATT disconnected")
        if (!activeGatt.setCharacteristicNotification(characteristic, true)) {
            error("setCharacteristicNotification failed for ${characteristic.uuid}")
        }
        val cccd = characteristic.getDescriptor(RcspCodec.CCCD_UUID) ?: run {
            if (required) error("Missing CCCD descriptor (0x2902) on ${characteristic.uuid}")
            return
        }
        val signal = CompletableDeferred<Int>()
        session.descriptorSignal = signal
        val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            activeGatt.writeDescriptor(cccd, cccdValue) == 0
        } else {
            @Suppress("DEPRECATION")
            run {
                cccd.value = cccdValue
                activeGatt.writeDescriptor(cccd)
            }
        }
        if (!started) {
            if (session.descriptorSignal === signal) session.descriptorSignal = null
            error("BLE writeDescriptor failed to start for ${characteristic.uuid}")
        }
        val status = try {
            withTimeout(3_000) { signal.await() }
        } catch (ce: CancellationException) {
            if (session.descriptorSignal === signal) session.descriptorSignal = null
            throw ce
        } finally {
            if (session.descriptorSignal === signal) session.descriptorSignal = null
        }
        if (status != BluetoothGatt.GATT_SUCCESS) {
            error("BLE CCCD write failed for ${characteristic.uuid} (status=$status)")
        }
    }

    private fun drainAe02Async(session: BleSession) {
        while (session.rxAe02Channel.tryReceive().isSuccess) { /* clear stale frames */ }
    }

    private suspend fun drainAndAckAe02Async(session: BleSession) {
        while (!session.closed && session === activeSession) {
            val raw = session.rxAe02Channel.tryReceive().getOrNull() ?: break
            val pkt = RcspCodec.parsePacket(raw) ?: continue
            if (pkt.isCmd && (
                    pkt.op == RcspCodec.OP_NOTIFY_FILE_CHANGE ||
                        pkt.op == RcspCodec.OP_STOP_FILE_BROWSE ||
                        pkt.op == RcspCodec.OP_STOP_LARGE_TRANSFER
                    )
            ) {
                try {
                    writeAe01(session, RcspCodec.packRsp(pkt.op, pkt.sn, 0x00))
                } catch (ce: CancellationException) {
                    if (ce !is TimeoutCancellationException) throw ce
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun drainLegacyAsync(session: BleSession) {
        while (session.rxLegacyChannel.tryReceive().isSuccess) { /* clear stale frames */ }
    }

    private fun nextSn(): Int = snCounter.getAndIncrement() and 0xFF

    private fun createGattCallback(session: BleSession): BluetoothGattCallback = object : BluetoothGattCallback() {
        private fun isCurrent(gatt: BluetoothGatt): Boolean {
            if (session.closed || session !== activeSession) {
                if (gatt !== activeSession?.gatt) {
                    runCatching { gatt.close() }
                }
                return false
            }
            val currentGatt = session.gatt
            if (currentGatt != null && gatt !== currentGatt) {
                if (gatt !== activeSession?.gatt) {
                    runCatching { gatt.close() }
                }
                return false
            }
            return true
        }

        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (!isCurrent(gatt)) return
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                session.connectSignal.complete(Unit)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                val err = IllegalStateException("Disconnected (status=$status)")
                session.connectSignal.completeExceptionally(err)
                session.servicesSignal.completeExceptionally(err)
                session.mtuSignal.complete(23)
                session.descriptorSignal?.complete(status)
                session.writeSignal?.complete(status)
                session.readSignal?.complete(null)
                if (session === activeSession) {
                    val wasConnected = _phase.value is ConnectionPhase.Connected
                    if (wasConnected) {
                        uploadCancelRequested.set(true)
                        cancelSignal?.complete(Unit)
                        closeActiveSession()
                        _phase.value = ConnectionPhase.Disconnected
                    } else {
                        session.close()
                    }
                }
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            if (!isCurrent(gatt)) return
            session.mtuSignal.complete(if (status == BluetoothGatt.GATT_SUCCESS) mtu else 23)
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (!isCurrent(gatt)) return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                session.servicesSignal.complete(Unit)
            } else {
                session.servicesSignal.completeExceptionally(IllegalStateException("Service discovery error $status"))
            }
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (!isCurrent(gatt)) return
            session.descriptorSignal?.complete(status)
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            if (!isCurrent(gatt)) return
            session.writeSignal?.complete(status)
        }

        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int
        ) {
            if (!isCurrent(gatt)) return
            Log.d("BadgeBleClient", "onCharRead(33+) ${characteristic.uuid} status=$status len=${value.size}")
            session.readSignal?.complete(if (status == BluetoothGatt.GATT_SUCCESS) value else null)
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (!isCurrent(gatt)) return
            @Suppress("DEPRECATION")
            val value = if (status == BluetoothGatt.GATT_SUCCESS) characteristic.value?.copyOf() else null
            Log.d("BadgeBleClient", "onCharRead(<33) ${characteristic.uuid} status=$status len=${value?.size}")
            session.readSignal?.complete(value)
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (!isCurrent(gatt)) return
            handleNotify(characteristic, value)
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (!isCurrent(gatt)) return
            @Suppress("DEPRECATION")
            val value = characteristic.value ?: return
            handleNotify(characteristic, value.copyOf())
        }

        private fun handleNotify(characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            when (characteristic.uuid) {
                RcspCodec.CHAR_RCSP_RX -> session.rxAe02Channel.trySend(value)
                Legacy9eCodec.CHAR_LEGACY_RX1,
                Legacy9eCodec.CHAR_LEGACY_RX2 -> {
                    val frame = Legacy9eCodec.parse(value)
                    if (frame != null) {
                        val hex = frame.payload.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
                        Log.d("BadgeBleClient", "Legacy RX cmd=0x%02X len=%d data=%s".format(frame.cmd, frame.payload.size, hex))
                        if (frame.cmd == Legacy9eCodec.CMD_BATTERY) {
                            Legacy9eCodec.parseBattery(frame.payload)?.let { updateBattery(session, it) }
                        }
                    }
                    session.rxLegacyChannel.trySend(value)
                }
                Legacy9eCodec.CHAR_BATTERY_LEVEL -> {
                    val raw = value.firstOrNull()?.toInt()?.and(0xFF) ?: return
                    Log.d("BadgeBleClient", "Battery NTF (2A19): $raw%")
                    updateBattery(
                        session,
                        BadgeBatteryInfo(status = session.latestBattery?.status ?: 0, percent = raw.coerceIn(0, 100))
                    )
                }
            }
        }
    }
}
