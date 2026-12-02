package com.hrfloat.ble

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
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import com.hrfloat.data.HrRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.UUID

data class HrDevice(
    val name: String,
    val address: String,
    val rssi: Int,
    val hasHeartService: Boolean,
    val bonded: Boolean = false
)

enum class ConnectionState { DISCONNECTED, CONNECTING, CONNECTED }

data class BleState(
    val connection: ConnectionState = ConnectionState.DISCONNECTED,
    val deviceName: String = "",
    val bpm: Int? = null,
    val updatedAt: Long = 0L,
    val message: String? = null
)

object BleManager {

    val HR_SERVICE: UUID = UUID.fromString("0000180d-0000-1000-8000-00805f9b34fb")
    val HR_MEASUREMENT: UUID = UUID.fromString("00002a37-0000-1000-8000-00805f9b34fb")
    private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    private val _state = MutableStateFlow(BleState())
    val state: StateFlow<BleState> = _state

    private val _devices = MutableStateFlow<List<HrDevice>>(emptyList())
    val devices: StateFlow<List<HrDevice>> = _devices

    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning

    private val _foundCount = MutableStateFlow(0)
    val foundCount: StateFlow<Int> = _foundCount

    private var appContext: Context? = null
    private var gatt: BluetoothGatt? = null
    private var scanner: BluetoothLeScanner? = null
    private var filterHeartOnly = false
    private var lastRecordedAt = 0L
    private var lastDevicePublishAt = 0L
    private val found = LinkedHashMap<String, HrDevice>()
    private val mainHandler = Handler(Looper.getMainLooper())

    fun init(context: Context) {
        if (appContext == null) appContext = context.applicationContext
    }

    fun hasPermissions(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }

    private fun adapter(): BluetoothAdapter? =
        appContext?.let { (it.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter }

    @SuppressLint("MissingPermission")
    fun startScan() {
        val context = appContext ?: return
        if (!hasPermissions(context)) return
        val bluetoothAdapter = adapter() ?: run {
            _state.value = _state.value.copy(message = "此设备不支持蓝牙")
            return
        }
        if (!bluetoothAdapter.isEnabled) {
            _state.value = _state.value.copy(message = "请先开启蓝牙")
            return
        }
        stopScan()
        found.clear()
        lastDevicePublishAt = 0L
        _devices.value = emptyList()
        _foundCount.value = 0

        val leScanner = bluetoothAdapter.bluetoothLeScanner ?: return
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        try {
            // 不过滤服务 UUID：部分手表不在广播包中声明 0x180D，过滤会漏设备
            leScanner.startScan(emptyList(), settings, scanCallback)
            scanner = leScanner
            _scanning.value = true
            _state.value = _state.value.copy(message = null)
        } catch (e: SecurityException) {
            _state.value = _state.value.copy(message = "蓝牙权限受限，请重新授权")
        }
    }

    fun setHeartOnlyFilter(enabled: Boolean) {
        if (filterHeartOnly == enabled) return
        filterHeartOnly = enabled
        publishDevices()
    }

    private fun publishDevices() {
        _devices.value = found.values
            .filter { !filterHeartOnly || it.hasHeartService }
            .sortedByDescending { it.rssi }
        _foundCount.value = found.size
    }

    @SuppressLint("MissingPermission")
    fun bondedDevices(): List<HrDevice> {
        val context = appContext ?: return emptyList()
        if (!hasPermissions(context)) return emptyList()
        val bluetoothAdapter = adapter() ?: return emptyList()
        return runCatching {
            bluetoothAdapter.bondedDevices.orEmpty().map { device ->
                val name = runCatching { device.name }.getOrNull()
                HrDevice(
                    name = name?.takeIf { it.isNotBlank() } ?: "未知设备",
                    address = device.address,
                    rssi = 0,
                    hasHeartService = false,
                    bonded = true
                )
            }
        }.getOrDefault(emptyList())
    }

    @SuppressLint("MissingPermission")
    fun stopScan() {
        scanner?.let { leScanner -> runCatching { leScanner.stopScan(scanCallback) } }
        scanner = null
        _scanning.value = false
    }

    @SuppressLint("MissingPermission")
    fun connect(address: String, name: String) {
        val context = appContext ?: return
        if (!hasPermissions(context)) {
            _state.value = _state.value.copy(message = "缺少蓝牙权限")
            return
        }
        val bluetoothAdapter = adapter() ?: return
        stopScan()
        clearGatt()
        _state.value = BleState(connection = ConnectionState.CONNECTING, deviceName = name)

        val device = try {
            bluetoothAdapter.getRemoteDevice(address)
        } catch (e: IllegalArgumentException) {
            null
        }
        if (device == null) {
            _state.value = BleState(message = "无法获取该设备")
            return
        }
        try {
            gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
            if (gatt == null) {
                _state.value = BleState(message = "连接失败，请重试")
            } else {
                mainHandler.postDelayed({
                    if (_state.value.connection == ConnectionState.CONNECTING && gatt?.device?.address == address) {
                        clearGatt()
                        _state.value = BleState(message = "连接超时：请先在系统蓝牙中取消与手表的连接，并确认手表处于运动/心率广播模式")
                    }
                }, 15_000L)
            }
        } catch (e: SecurityException) {
            _state.value = BleState(message = "蓝牙权限不足")
        }
    }

    fun disconnect() {
        stopScan()
        clearGatt()
        _state.value = BleState()
    }

    @SuppressLint("MissingPermission")
    private fun clearGatt() {
        gatt?.let { g ->
            runCatching { g.disconnect() }
            runCatching { g.close() }
        }
        gatt = null
    }

    @SuppressLint("MissingPermission")
    private fun fail(g: BluetoothGatt, message: String) {
        if (gatt === g) clearGatt() else runCatching { g.close() }
        _state.value = _state.value.copy(
            connection = ConnectionState.DISCONNECTED,
            bpm = null,
            message = message
        )
    }

    private val scanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val record = result.scanRecord
            val hasHr = record?.serviceUuids?.any { it.uuid == HR_SERVICE } == true
            val device = result.device
            val name = record?.deviceName?.takeIf { it.isNotBlank() }
                ?: runCatching { device.name }.getOrNull()?.takeIf { it.isNotBlank() }
                ?: "未知设备"
            val isNew = !found.containsKey(device.address)
            found[device.address] = HrDevice(name, device.address, result.rssi, hasHr)
            val now = System.currentTimeMillis()
            if (isNew || now - lastDevicePublishAt >= 500L) {
                lastDevicePublishAt = now
                publishDevices()
            }
        }

        override fun onScanFailed(errorCode: Int) {
            _scanning.value = false
            _state.value = _state.value.copy(message = "扫描失败（错误码 $errorCode）")
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {

        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (gatt !== g) {
                runCatching { g.close() }
                return
            }
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    if (status == BluetoothGatt.GATT_SUCCESS) {
                        g.discoverServices()
                    } else {
                        fail(g, "连接失败（$status）")
                    }
                }

                BluetoothProfile.STATE_DISCONNECTED -> {
                    gatt = null
                    runCatching { g.close() }
                    _state.value = _state.value.copy(
                        connection = ConnectionState.DISCONNECTED,
                        bpm = null,
                        message = "连接已断开"
                    )
                }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (gatt !== g) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                fail(g, "服务发现失败（$status）")
                return
            }
            val characteristic = g.getService(HR_SERVICE)?.getCharacteristic(HR_MEASUREMENT)
            if (characteristic == null) {
                fail(g, "该设备未提供标准心率服务（0x180D）。请确认手表已开启心率广播/运动模式，并先在手机系统蓝牙中取消连接后重试")
                return
            }
            if (!g.setCharacteristicNotification(characteristic, true)) {
                fail(g, "无法订阅心率通知")
                return
            }
            val descriptor = characteristic.getDescriptor(CCCD)
            if (descriptor == null) {
                fail(g, "无法订阅心率通知")
                return
            }
            val notify = characteristic.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0
            val value = if (notify) {
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            } else {
                BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeDescriptor(descriptor, value)
            } else {
                @Suppress("DEPRECATION")
                descriptor.value = value
                @Suppress("DEPRECATION")
                g.writeDescriptor(descriptor)
            }
            _state.value = _state.value.copy(
                connection = ConnectionState.CONNECTED,
                bpm = null,
                message = null
            )
        }

        override fun onDescriptorWrite(
            g: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                fail(g, "订阅心率数据失败（$status）")
            }
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            handleCharacteristic(characteristic, value)
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                @Suppress("DEPRECATION")
                handleCharacteristic(characteristic, characteristic.value)
            }
        }
    }

    private fun handleCharacteristic(characteristic: BluetoothGattCharacteristic, value: ByteArray?) {
        if (characteristic.uuid != HR_MEASUREMENT) return
        val bpm = HeartRateParser.parse(value) ?: return
        val now = System.currentTimeMillis()
        _state.value = _state.value.copy(
            bpm = bpm,
            updatedAt = now,
            connection = ConnectionState.CONNECTED
        )
        if (now - lastRecordedAt >= 900L) {
            lastRecordedAt = now
            HrRepository.insert(now, bpm)
        }
    }
}
