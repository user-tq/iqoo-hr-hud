package com.hrfloat

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.hrfloat.ble.BleManager
import com.hrfloat.ble.BleState
import com.hrfloat.ble.ConnectionState
import com.hrfloat.ble.HrDevice
import com.hrfloat.data.HrRepository
import com.hrfloat.data.HrSample
import com.hrfloat.databinding.ActivityMainBinding
import com.hrfloat.databinding.ItemDeviceBinding
import com.hrfloat.overlay.OverlayService
import kotlinx.coroutines.launch
import java.util.Calendar

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var rangeMs = 5 * 60 * 1000L
    private var pendingOverlayStart = false
    private var autoScanTried = false

    private val chartHandler = Handler(Looper.getMainLooper())
    private val chartTick = object : Runnable {
        override fun run() {
            refreshChart()
            chartHandler.postDelayed(this, 2000L)
        }
    }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            updatePermissionText()
            refreshBondedDevices()
            if (hasBtPermissions()) {
                startScanIfPossible()
            } else {
                toast(getString(R.string.toast_need_bt_permission))
            }
        }

    private val enableBtLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            refreshBondedDevices()
            startScanIfPossible()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        BleManager.init(applicationContext)
        HrRepository.init(applicationContext)

        binding.btnScan.setOnClickListener { onScanClicked() }
        binding.switchAll.setOnCheckedChangeListener { _, isChecked ->
            BleManager.setHeartOnlyFilter(isChecked)
        }
        binding.btnBtSettings.setOnClickListener { openBluetoothSettings() }
        binding.btnDisconnect.setOnClickListener { BleManager.disconnect() }
        binding.btnOverlay.setOnClickListener { onOverlayClicked() }

        binding.toggleRange.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            rangeMs = when (checkedId) {
                R.id.btnRange30 -> 30 * 60 * 1000L
                R.id.btnRange1h -> 60 * 60 * 1000L
                R.id.btnRangeToday -> 0L
                else -> 5 * 60 * 1000L
            }
            refreshChart()
        }

        observeBleState()
        observeScanning()
        observeDevices()
        observeFoundCount()
        observeOverlay()
        updatePermissionText()
        updateDeviceList(emptyList())
    }

    private fun observeBleState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                BleManager.state.collect { renderState(it) }
            }
        }
    }

    private fun observeScanning() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                BleManager.scanning.collect { scanning ->
                    binding.btnScan.text =
                        getString(if (scanning) R.string.scan_stop else R.string.scan)
                    updateScanEmptyState()
                }
            }
        }
    }

    private fun observeFoundCount() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                BleManager.foundCount.collect { updateScanEmptyState() }
            }
        }
    }

    private fun observeDevices() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                BleManager.devices.collect { devices -> updateDeviceList(devices) }
            }
        }
    }

    private fun observeOverlay() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                OverlayService.running.collect { running ->
                    binding.btnOverlay.text =
                        getString(if (running) R.string.overlay_close else R.string.overlay_open)
                }
            }
        }
    }

    private fun renderState(state: BleState) {
        binding.tvHr.text = state.bpm?.toString() ?: "--"
        binding.tvStatus.text = when (state.connection) {
            ConnectionState.DISCONNECTED -> getString(R.string.status_disconnected)
            ConnectionState.CONNECTING -> getString(R.string.status_connecting)
            ConnectionState.CONNECTED -> getString(R.string.status_connected)
        }
        val dotColor = when (state.connection) {
            ConnectionState.CONNECTED -> R.color.success
            ConnectionState.CONNECTING -> R.color.warning
            ConnectionState.DISCONNECTED -> R.color.text_secondary
        }
        binding.viewStatusDot.backgroundTintList =
            ColorStateList.valueOf(ContextCompat.getColor(this, dotColor))
        binding.tvDevice.text =
            if (state.deviceName.isBlank()) getString(R.string.device_none) else state.deviceName
        binding.btnDisconnect.isEnabled = state.connection != ConnectionState.DISCONNECTED

        val message = state.message
        if (message.isNullOrBlank()) {
            binding.tvError.visibility = View.GONE
        } else {
            binding.tvError.text = message
            binding.tvError.visibility = View.VISIBLE
        }
    }

    private fun updateDeviceList(devices: List<HrDevice>) {
        binding.deviceContainer.removeAllViews()
        val inflater = LayoutInflater.from(this)
        devices.forEach { device ->
            val item = ItemDeviceBinding.inflate(inflater, binding.deviceContainer, false)
            item.tvName.text = device.name
            item.tvAddress.text = device.address
            item.tvRssi.text = getString(R.string.device_rssi, device.rssi)
            item.tvBadge.visibility = if (device.hasHeartService) View.VISIBLE else View.GONE
            item.root.setOnClickListener {
                BleManager.connect(device.address, device.name)
            }
            binding.deviceContainer.addView(item.root)
        }
        updateScanEmptyState()
    }

    private fun updateScanEmptyState() {
        val total = BleManager.foundCount.value
        binding.tvScanSummary.visibility = if (total > 0) View.VISIBLE else View.GONE
        binding.tvScanSummary.text = getString(R.string.scan_summary, total)
        if (binding.deviceContainer.childCount > 0) {
            binding.tvDevicesEmpty.visibility = View.GONE
            return
        }
        binding.tvDevicesEmpty.visibility = View.VISIBLE
        binding.tvDevicesEmpty.text = when {
            binding.switchAll.isChecked && total > 0 ->
                getString(R.string.devices_no_hr_match, total)
            BleManager.scanning.value -> getString(R.string.devices_searching)
            else -> getString(R.string.devices_empty)
        }
    }

    private fun refreshBondedDevices() {
        val devices = BleManager.bondedDevices()
        binding.bondedContainer.removeAllViews()
        binding.tvBondedTitle.visibility = if (devices.isEmpty()) View.GONE else View.VISIBLE
        binding.bondedContainer.visibility = binding.tvBondedTitle.visibility
        val inflater = LayoutInflater.from(this)
        devices.forEach { device ->
            val item = ItemDeviceBinding.inflate(inflater, binding.bondedContainer, false)
            item.tvName.text = device.name
            item.tvAddress.text = device.address
            item.tvRssi.text = getString(R.string.bonded)
            item.tvBadge.visibility = View.GONE
            item.root.setOnClickListener {
                BleManager.connect(device.address, device.name)
            }
            binding.bondedContainer.addView(item.root)
        }
    }

    private fun onScanClicked() {
        if (BleManager.scanning.value) {
            BleManager.stopScan()
            return
        }
        if (!hasBtPermissions()) {
            permissionLauncher.launch(requiredPermissions())
            return
        }
        val adapter = bluetoothAdapter()
        if (adapter == null) {
            toast(getString(R.string.toast_bt_unsupported))
            return
        }
        if (!adapter.isEnabled) {
            toast(getString(R.string.toast_bt_off))
            enableBtLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            return
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.R && !locationServicesEnabled()) {
            toast(getString(R.string.toast_location_off))
            runCatching { startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
            return
        }
        BleManager.startScan()
    }

    private fun startScanIfPossible() {
        if (!hasBtPermissions()) return
        val adapter = bluetoothAdapter() ?: return
        if (!adapter.isEnabled) return
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.R && !locationServicesEnabled()) return
        if (BleManager.state.value.connection != ConnectionState.DISCONNECTED) return
        BleManager.startScan()
    }

    private fun onOverlayClicked() {
        if (OverlayService.running.value) {
            OverlayService.stop(this)
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            pendingOverlayStart = true
            toast(getString(R.string.toast_overlay_permission))
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
            return
        }
        OverlayService.start(this)
    }

    override fun onResume() {
        super.onResume()
        if (pendingOverlayStart && Settings.canDrawOverlays(this)) {
            pendingOverlayStart = false
            OverlayService.start(this)
        } else if (!Settings.canDrawOverlays(this)) {
            pendingOverlayStart = false
        }
        updatePermissionText()
        refreshBondedDevices()
    }

    override fun onStart() {
        super.onStart()
        chartHandler.post(chartTick)
        if (!autoScanTried) {
            autoScanTried = true
            startScanIfPossible()
        }
    }

    override fun onStop() {
        super.onStop()
        chartHandler.removeCallbacks(chartTick)
    }

    override fun onDestroy() {
        BleManager.stopScan()
        super.onDestroy()
    }

    private fun refreshChart() {
        val now = System.currentTimeMillis()
        val from = if (rangeMs == 0L) startOfToday() else now - rangeMs
        HrRepository.query(from) { list ->
            if (isFinishing || isDestroyed) return@query
            binding.chart.setData(list, from, now)
            updateStats(list)
        }
    }

    private fun updateStats(list: List<HrSample>) {
        if (list.isEmpty()) {
            binding.tvStats.text = getString(R.string.stats_empty)
            return
        }
        var min = Int.MAX_VALUE
        var max = Int.MIN_VALUE
        var sum = 0L
        list.forEach { sample ->
            if (sample.bpm < min) min = sample.bpm
            if (sample.bpm > max) max = sample.bpm
            sum += sample.bpm
        }
        val average = (sum / list.size).toInt()
        binding.tvStats.text = getString(R.string.stats_format, min, max, average)
    }

    private fun startOfToday(): Long {
        val calendar = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        return calendar.timeInMillis
    }

    private fun updatePermissionText() {
        val btOk = hasBtPermissions()
        val overlayOk = Settings.canDrawOverlays(this)
        val btText =
            getString(if (btOk) R.string.permission_ok else R.string.permission_missing)
        val overlayText =
            getString(if (overlayOk) R.string.overlay_ok else R.string.overlay_missing)
        binding.tvPermission.text = getString(
            if (btOk && overlayOk) R.string.permission_line_ok else R.string.permission_line_bad,
            btText,
            overlayText
        )
    }

    private fun hasBtPermissions(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) ==
                PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        }

    private fun requiredPermissions(): Array<String> {
        val permissions = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            permissions.add(Manifest.permission.BLUETOOTH_SCAN)
            permissions.add(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            permissions.add(Manifest.permission.ACCESS_COARSE_LOCATION)
            permissions.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return permissions.toTypedArray()
    }

    private fun bluetoothAdapter(): BluetoothAdapter? =
        (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    private fun openBluetoothSettings() {
        runCatching { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
            .onFailure { runCatching { startActivity(Intent(Settings.ACTION_SETTINGS)) } }
    }

    private fun locationServicesEnabled(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            (getSystemService(Context.LOCATION_SERVICE) as? LocationManager)?.isLocationEnabled == true
        } else {
            Settings.Secure.getInt(
                contentResolver,
                Settings.Secure.LOCATION_MODE,
                Settings.Secure.LOCATION_MODE_OFF
            ) != Settings.Secure.LOCATION_MODE_OFF
        }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
