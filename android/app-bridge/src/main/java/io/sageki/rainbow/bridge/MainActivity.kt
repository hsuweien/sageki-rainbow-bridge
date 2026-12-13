package io.sageki.rainbow.bridge

import android.Manifest
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkRequest
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import io.sageki.rainbow.core.AimeCardParser
import io.sageki.rainbow.core.BridgeSnapshot
import io.sageki.rainbow.core.CardButtonMode
import io.sageki.rainbow.core.ControllerType
import io.sageki.rainbow.core.MagekiMode
import io.sageki.rainbow.core.MagekiProtocol
import io.sageki.rainbow.core.PhoneNfcCardReader
import io.sageki.rainbow.core.UsbIo4Transport
import io.sageki.rainbow.core.UsbOntrollerTransport
import java.net.Inet4Address
import java.net.NetworkInterface
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private lateinit var switchBridgeService: SwitchCompat
    private lateinit var spinnerController: Spinner
    private lateinit var btnOpenManager: Button
    private lateinit var radioTcp: RadioButton
    private lateinit var radioUdp: RadioButton
    private lateinit var editHost: EditText
    private lateinit var editPort: EditText
    private lateinit var switchLed: SwitchCompat
    private lateinit var switchInvertLever: SwitchCompat
    private lateinit var switchCardButton: SwitchCompat
    private lateinit var switchPhoneNfc: SwitchCompat
    private lateinit var btnNfcSettings: Button
    private lateinit var switchKeepScreenOn: SwitchCompat
    private lateinit var editAimeCode: EditText
    private lateinit var txtLocalIps: TextView
    private lateinit var txtStatus: TextView
    private lateinit var progressLever: ProgressBar
    private lateinit var txtTelemetry: TextView

    private var bridgeService: BridgeForegroundService? = null
    private var serviceBound = false
    private var receiverRegistered = false
    private var hotplugReceiverRegistered = false
    private var syncingBridgeSwitch = false
    private var lastSyncedReaderCode: String = ""
    private var nfcAdapter: NfcAdapter? = null
    private var nfcReaderEnabled = false
    private var lastNfcUiNote: String = ""
    private var lastUsbUiNote: String = ""
    private var lastNfcTagKey: String = ""
    private var lastNfcTagAtMs: Long = 0L
    private var latestSnapshot = BridgeSnapshot()

    private val nfcReaderCallback = NfcAdapter.ReaderCallback { tag: Tag? ->
        if (tag == null) return@ReaderCallback
        val tagBytes = tag.id ?: ByteArray(0)
        val tagKey = if (tagBytes.isNotEmpty()) AimeCardParser.formatHex(tagBytes) else ""
        val now = System.currentTimeMillis()
        if (tagKey.isNotEmpty() && tagKey == lastNfcTagKey && (now - lastNfcTagAtMs) < 1000L) {
            return@ReaderCallback
        }
        lastNfcTagKey = tagKey
        lastNfcTagAtMs = now
        val result = PhoneNfcCardReader.readTag(tag)
        runOnUiThread { handlePhoneNfcResult(result) }
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private var ipRefreshRunning = false
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private val ipRefreshRunnable = object : Runnable {
        override fun run() {
            if (!ipRefreshRunning) return
            refreshLocalIps()
            mainHandler.postDelayed(this, 3000L)
        }
    }

    private val snapshotListener: (BridgeSnapshot) -> Unit = { snap ->
        runOnUiThread { renderSnapshot(snap) }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val svc = (service as? BridgeForegroundService.LocalBinder)?.service() ?: return
            bridgeService = svc
            serviceBound = true
            svc.addSnapshotListener(snapshotListener)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            bridgeService?.removeSnapshotListener(snapshotListener)
            bridgeService = null
            serviceBound = false
        }
    }

    private val usbPermissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != ACTION_USB_PERMISSION) return
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            if (granted) {
                val notifyIntent = Intent(this@MainActivity, BridgeForegroundService::class.java).apply {
                    action = BridgeForegroundService.ACTION_NOTIFY_USB_READY
                }
                startService(notifyIntent)
                lastUsbUiNote = "已取得 USB 權限"
            } else {
                lastUsbUiNote = "使用者拒絕 USB 權限"
            }
            renderSnapshot(latestSnapshot)
        }
    }

    private val usbHotplugReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED ||
                intent.action == UsbManager.ACTION_USB_DEVICE_DETACHED
            ) {
                renderSnapshot(latestSnapshot)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val rootScroll = findViewById<ScrollView>(R.id.rootScroll)
        val basePad = (16f * resources.displayMetrics.density).roundToInt()
        ViewCompat.setOnApplyWindowInsetsListener(rootScroll) { view, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            view.setPadding(
                insets.left + basePad,
                insets.top + basePad,
                insets.right + basePad,
                insets.bottom + basePad,
            )
            windowInsets
        }

        switchBridgeService = findViewById(R.id.switchBridgeService)
        spinnerController = findViewById(R.id.spinnerController)
        btnOpenManager = findViewById(R.id.btnOpenManager)
        radioTcp = findViewById(R.id.radioTcp)
        radioUdp = findViewById(R.id.radioUdp)
        editHost = findViewById(R.id.editHost)
        editPort = findViewById(R.id.editPort)
        switchLed = findViewById(R.id.switchLed)
        switchInvertLever = findViewById(R.id.switchInvertLever)
        switchCardButton = findViewById(R.id.switchCardButton)
        switchPhoneNfc = findViewById(R.id.switchPhoneNfc)
        btnNfcSettings = findViewById(R.id.btnNfcSettings)
        switchKeepScreenOn = findViewById(R.id.switchKeepScreenOn)
        editAimeCode = findViewById(R.id.editAimeCode)
        txtLocalIps = findViewById(R.id.txtLocalIps)
        txtStatus = findViewById(R.id.txtStatus)
        progressLever = findViewById(R.id.progressLever)
        txtTelemetry = findViewById(R.id.txtTelemetry)

        nfcAdapter = NfcAdapter.getDefaultAdapter(this)
        if (nfcAdapter == null) {
            switchPhoneNfc.text = "手機／平板 NFC 讀卡（此裝置無 NFC 硬體）"
        }

        spinnerController.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            arrayOf("Rainbow", "ONTROLLER"),
        ).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }

        loadPrefs()
        if (nfcAdapter == null) {
            switchPhoneNfc.isChecked = false
            switchPhoneNfc.isEnabled = false
            btnNfcSettings.visibility = View.GONE
        } else {
            btnNfcSettings.visibility = View.VISIBLE
        }
        updateControllerUi()
        refreshLocalIps()
        requestNotificationPermissionIfNeeded()

        btnNfcSettings.setOnClickListener {
            openSystemNfcSettings()
        }

        switchBridgeService.setOnCheckedChangeListener { _, isChecked ->
            if (syncingBridgeSwitch) return@setOnCheckedChangeListener
            if (isChecked) {
                savePrefs()
                startBridgeService()
            } else {
                stopBridgeService()
            }
        }

        switchPhoneNfc.setOnCheckedChangeListener { _, isChecked ->
            savePrefs()
            updateNfcReaderMode()
            if (latestSnapshot.running) {
                startService(
                    Intent(this, BridgeForegroundService::class.java).apply {
                        action = BridgeForegroundService.ACTION_SET_BG_NFC
                        putExtra(BridgeForegroundService.EXTRA_PHONE_NFC_ENABLED, isChecked && nfcAdapter != null)
                    },
                )
            }
            renderSnapshot(latestSnapshot)
            if (isChecked && nfcAdapter != null && !isNfcPromptSuppressed()) {
                showNfcGuidanceDialog()
            }
        }

        spinnerController.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                updateControllerUi()
                savePrefs()
                renderSnapshot(latestSnapshot)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        switchKeepScreenOn.setOnCheckedChangeListener { _, isChecked ->
            applyKeepScreenOn(isChecked)
            savePrefs()
        }

        ContextCompat.registerReceiver(
            this,
            usbPermissionReceiver,
            IntentFilter(ACTION_USB_PERMISSION),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        receiverRegistered = true

        ContextCompat.registerReceiver(
            this,
            usbHotplugReceiver,
            IntentFilter().apply {
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            },
            ContextCompat.RECEIVER_EXPORTED,
        )
        hotplugReceiverRegistered = true

        findViewById<Button>(R.id.btnRequestUsb).setOnClickListener {
            requestSelectedControllerUsbPermission()
        }
        btnOpenManager.setOnClickListener {
            val target = when (selectedControllerType()) {
                ControllerType.RAINBOW -> RainbowManagerActivity::class.java
                ControllerType.ONTROLLER -> OntrollerOptionsActivity::class.java
            }
            startActivity(Intent(this, target))
        }
    }

    override fun onStart() {
        super.onStart()
        ipRefreshRunning = true
        mainHandler.removeCallbacks(ipRefreshRunnable)
        mainHandler.post(ipRefreshRunnable)
        registerNetworkIpWatcher()
        bindService(
            Intent(this, BridgeForegroundService::class.java),
            serviceConnection,
            Context.BIND_AUTO_CREATE,
        )
    }

    override fun onResume() {
        super.onResume()
        updateNfcReaderMode()
        renderSnapshot(latestSnapshot)
    }

    override fun onPause() {
        lastNfcUiNote = ""
        disableNfcReaderMode()
        super.onPause()
    }

    override fun onStop() {
        ipRefreshRunning = false
        mainHandler.removeCallbacks(ipRefreshRunnable)
        unregisterNetworkIpWatcher()
        if (serviceBound) {
            bridgeService?.removeSnapshotListener(snapshotListener)
            unbindService(serviceConnection)
            serviceBound = false
        }
        super.onStop()
    }

    override fun onDestroy() {
        if (receiverRegistered) {
            unregisterReceiver(usbPermissionReceiver)
            receiverRegistered = false
        }
        if (hotplugReceiverRegistered) {
            unregisterReceiver(usbHotplugReceiver)
            hotplugReceiverRegistered = false
        }
        super.onDestroy()
    }

    private fun startBridgeService() {
        val mode = if (radioUdp.isChecked) MagekiMode.UDP else MagekiMode.TCP
        val host = editHost.text.toString().trim().ifEmpty { "127.0.0.1" }
        val port = editPort.text.toString().toIntOrNull()?.coerceIn(1, 65535)
            ?: MagekiProtocol.DEFAULT_PORT

        val intent = Intent(this, BridgeForegroundService::class.java).apply {
            action = BridgeForegroundService.ACTION_START
            putExtra(BridgeForegroundService.EXTRA_CONTROLLER_TYPE, selectedControllerType().name)
            putExtra(BridgeForegroundService.EXTRA_MODE, mode.name)
            putExtra(BridgeForegroundService.EXTRA_HOST, host)
            putExtra(BridgeForegroundService.EXTRA_PORT, port)
            putExtra(BridgeForegroundService.EXTRA_LED_ENABLED, switchLed.isChecked)
            putExtra(BridgeForegroundService.EXTRA_INVERT_LEVER, switchInvertLever.isChecked)
            putExtra(BridgeForegroundService.EXTRA_AIME_CODE, editAimeCode.text.toString().trim())
            putExtra(
                BridgeForegroundService.EXTRA_CARD_BUTTON_MODE,
                if (switchCardButton.isChecked) CardButtonMode.COIN.name else CardButtonMode.OFF.name,
            )
            putExtra(BridgeForegroundService.EXTRA_PHONE_NFC_ENABLED, switchPhoneNfc.isChecked && nfcAdapter != null)
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun stopBridgeService() {
        val intent = Intent(this, BridgeForegroundService::class.java).apply {
            action = BridgeForegroundService.ACTION_STOP
        }
        startService(intent)
    }

    private fun selectedControllerType(): ControllerType =
        if (spinnerController.selectedItemPosition == 1) ControllerType.ONTROLLER else ControllerType.RAINBOW

    private fun updateControllerUi() {
        when (selectedControllerType()) {
            ControllerType.RAINBOW -> {
                btnOpenManager.text = "Rainbow Manager 手台配置中心（模式／校準／燈效）"
                switchCardButton.text = "長按手台 COIN 鍵模擬刷卡（短按投幣）"
            }

            ControllerType.ONTROLLER -> {
                btnOpenManager.text = "ONTROLLER 設定中心（模式／燈效／校準／按鍵）"
                switchCardButton.text = "長按 FN2 鍵模擬刷卡（短按 COIN/SERVICE，FN1=TEST）"
            }
        }
    }

    private fun requestSelectedControllerUsbPermission() {
        val usbManager = getSystemService(UsbManager::class.java)
        when (selectedControllerType()) {
            ControllerType.RAINBOW -> requestRainbowUsbPermission(usbManager)
            ControllerType.ONTROLLER -> requestOntrollerUsbPermission(usbManager)
        }
        renderSnapshot(latestSnapshot)
    }

    private fun requestRainbowUsbPermission(usbManager: UsbManager) {
        val devices = UsbIo4Transport.findRainbowDevices(usbManager)
        if (devices.isEmpty()) {
            val anyRainbow = UsbIo4Transport.findAnyRainbowVendorDevices(usbManager)
            if (anyRainbow.isNotEmpty()) {
                val dev = anyRainbow.first()
                lastUsbUiNote = "偵測到非 IO4 模式之 Rainbow 裝置 (PID=0x${dev.productId.toString(16)})，請用 Rainbow Manager 切換為 IO4 模式"
                requestUsbPermissionPrompt(usbManager, dev)
            } else {
                lastUsbUiNote = "未偵測到 Rainbow IO4 (0CA3:0021)，請確認手台已接上 OTG"
            }
            return
        }
        grantOrRequestUsbPermission(usbManager, devices.first())
    }

    private fun requestOntrollerUsbPermission(usbManager: UsbManager) {
        val devices = UsbOntrollerTransport.findOntrollerWinUsbDevices(usbManager)
        if (devices.isEmpty()) {
            val anyOntroller = UsbOntrollerTransport.findAnyOntrollerDevices(usbManager)
            if (anyOntroller.isNotEmpty()) {
                val dev = anyOntroller.first()
                lastUsbUiNote = "偵測到非 WINUSB 模式之 ONTROLLER (PID=0x${dev.productId.toString(16)})，請先在 ONTROLLER 設定中心切換為 WINUSB 模式"
                requestUsbPermissionPrompt(usbManager, dev)
            } else {
                lastUsbUiNote = "未偵測到 ONTROLLER (0E8F:1216)，請確認手台已接上 OTG 並切換為 WINUSB 模式"
            }
            return
        }
        grantOrRequestUsbPermission(usbManager, devices.first())
    }

    private fun grantOrRequestUsbPermission(usbManager: UsbManager, dev: UsbDevice) {
        if (usbManager.hasPermission(dev)) {
            lastUsbUiNote = "已擁有 USB 權限 (${dev.productName ?: dev.deviceName})"
            val notifyIntent = Intent(this, BridgeForegroundService::class.java).apply {
                action = BridgeForegroundService.ACTION_NOTIFY_USB_READY
            }
            startService(notifyIntent)
            return
        }
        lastUsbUiNote = "已請求 USB 權限，請於系統彈窗點擊確定"
        requestUsbPermissionPrompt(usbManager, dev)
    }

    private fun describeDetectedController(): String {
        val usbManager = getSystemService(UsbManager::class.java)
        return when (selectedControllerType()) {
            ControllerType.RAINBOW -> {
                val devs = UsbIo4Transport.findRainbowDevices(usbManager)
                val any = UsbIo4Transport.findAnyRainbowVendorDevices(usbManager)
                when {
                    devs.isNotEmpty() -> {
                        val d = devs.first()
                        val perm = if (usbManager.hasPermission(d)) "已授權" else "待授權"
                        "Rainbow IO4 (${d.productName ?: d.deviceName}) [$perm]"
                    }

                    any.isNotEmpty() -> "Rainbow 非 IO4 模式 (PID=0x${any.first().productId.toString(16)})"
                    else -> "未偵測到 Rainbow"
                }
            }

            ControllerType.ONTROLLER -> {
                val devs = UsbOntrollerTransport.findOntrollerWinUsbDevices(usbManager)
                val any = UsbOntrollerTransport.findAnyOntrollerDevices(usbManager)
                when {
                    devs.isNotEmpty() -> {
                        val d = devs.first()
                        val perm = if (usbManager.hasPermission(d)) "已授權" else "待授權"
                        "ONTROLLER WinUSB (${d.productName ?: d.deviceName}) [$perm]"
                    }

                    any.isNotEmpty() -> "ONTROLLER 非 WINUSB 模式 (PID=0x${any.first().productId.toString(16)})"
                    else -> "未偵測到 ONTROLLER"
                }
            }
        }
    }

    private fun requestUsbPermissionPrompt(usbManager: UsbManager, dev: UsbDevice) {
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_MUTABLE
        } else {
            0
        }
        val permIntent = Intent(ACTION_USB_PERMISSION).setPackage(packageName)
        val pi = PendingIntent.getBroadcast(this, 0, permIntent, flags)
        usbManager.requestPermission(dev, pi)
    }

    private fun renderSnapshot(snap: BridgeSnapshot) {
        latestSnapshot = snap
        if (switchBridgeService.isChecked != snap.running) {
            syncingBridgeSwitch = true
            try {
                switchBridgeService.isChecked = snap.running
            } finally {
                syncingBridgeSwitch = false
            }
        }
        val nfcAdapterNow = nfcAdapter
        val nfcStatusLine = when {
            nfcAdapterNow == null -> null
            !switchPhoneNfc.isChecked -> "已關閉"
            !nfcAdapterNow.isEnabled -> "請於系統設定開啟 NFC"
            else -> lastNfcUiNote.ifBlank {
                snap.lastNfcStatus.ifBlank { "待命中（將卡片貼近機背感應）" }
            }
        }
        val statusLines = buildString {
            appendLine("服務運行: ${if (snap.running) "ON" else "OFF"}")
            appendLine("手台偵測: ${describeDetectedController()}")
            appendLine("USB 裝置: ${if (snap.usbConnected) "已連線 (${snap.deviceName})" else "未連線"}")
            if (nfcStatusLine != null) {
                appendLine("NFC 讀卡: $nfcStatusLine")
            }
            appendLine("Mageki  : ${if (snap.magekiConnected) "已連線 SaGEKI" else "等待連線"}")
            appendLine("封包計數: IN=${snap.inputPackets} / LED=${snap.ledPackets}")
            val messages = listOfNotNull(
                lastUsbUiNote.takeIf { it.isNotBlank() },
                snap.lastError?.takeIf { it.isNotBlank() },
            )
            if (messages.isNotEmpty()) {
                append("訊息    : ${messages.joinToString(" / ")}")
            }
        }
        txtStatus.text = statusLines

        if (snap.activeAimeCode.isNotBlank() && snap.activeAimeCode != lastSyncedReaderCode) {
            lastSyncedReaderCode = snap.activeAimeCode
            if (editAimeCode.text.toString().trim() != snap.activeAimeCode) {
                editAimeCode.setText(snap.activeAimeCode)
                savePrefs()
            }
        }

        val st = snap.lastState
        if (st != null) {
            val displayLever = MagekiProtocol.effectiveLever(st.lever, switchInvertLever.isChecked)
            progressLever.progress = (displayLever.toInt() + 32768).coerceIn(0, 65535)
            val btns = MagekiProtocol.toButtonFlags(st)
            val names = arrayOf("L1", "L2", "L3", "LS", "LM", "R1", "R2", "R3", "RS", "RM")
            val activeBtns = names.indices.filter { btns[it] }.joinToString(" ") { names[it] }
            val ops = buildList {
                if ((st.opButtons and io.sageki.rainbow.core.RainbowIo4Protocol.OP_TEST) != 0) add("TEST")
                if ((st.opButtons and io.sageki.rainbow.core.RainbowIo4Protocol.OP_SERVICE) != 0) add("SVC")
                if ((st.opButtons and io.sageki.rainbow.core.RainbowIo4Protocol.OP_COIN) != 0) add("COIN")
            }.joinToString(" ")
            val ledMask = (0 until 6).joinToString(" ") { b ->
                val r = if (snap.lastLedChannels[b * 3].toInt() != 0) "R" else "."
                val g = if (snap.lastLedChannels[b * 3 + 1].toInt() != 0) "G" else "."
                val bl = if (snap.lastLedChannels[b * 3 + 2].toInt() != 0) "B" else "."
                "$r$g$bl"
            }
            txtTelemetry.text = "Lever=$displayLever (raw=0x${st.rawLever.toString(16)})\n" +
                "Btns=[$activeBtns] Ops=[$ops]\nLED=[$ledMask]"
        }
    }

    private fun loadPrefs() {
        val prefs = getSharedPreferences("rainbow_bridge_prefs", MODE_PRIVATE)
        val controllerName = prefs.getString("controller_type", ControllerType.RAINBOW.name)
        val controllerType = runCatching { ControllerType.valueOf(controllerName!!) }.getOrDefault(ControllerType.RAINBOW)
        spinnerController.setSelection(if (controllerType == ControllerType.ONTROLLER) 1 else 0)
        val isUdp = prefs.getString("mode", "TCP") == "UDP"
        radioUdp.isChecked = isUdp
        radioTcp.isChecked = !isUdp
        editHost.setText(prefs.getString("host", "127.0.0.1"))
        editPort.setText(prefs.getInt("port", MagekiProtocol.DEFAULT_PORT).toString())
        switchLed.isChecked = prefs.getBoolean("led", true)
        switchInvertLever.isChecked = prefs.getBoolean("invert_lever", false)
        switchCardButton.isChecked = prefs.getBoolean("card_button", true)
        switchPhoneNfc.isChecked = prefs.getBoolean("phone_nfc", false)
        val keepScreen = prefs.getBoolean("keep_screen_on", false)
        switchKeepScreenOn.isChecked = keepScreen
        applyKeepScreenOn(keepScreen)
        editAimeCode.setText(prefs.getString("aime_code", ""))
    }

    private fun savePrefs() {
        getSharedPreferences("rainbow_bridge_prefs", MODE_PRIVATE).edit()
            .putString("controller_type", selectedControllerType().name)
            .putString("mode", if (radioUdp.isChecked) "UDP" else "TCP")
            .putString("host", editHost.text.toString().trim().ifEmpty { "127.0.0.1" })
            .putInt("port", editPort.text.toString().toIntOrNull() ?: MagekiProtocol.DEFAULT_PORT)
            .putBoolean("led", switchLed.isChecked)
            .putBoolean("invert_lever", switchInvertLever.isChecked)
            .putBoolean("card_button", switchCardButton.isChecked)
            .putBoolean("phone_nfc", switchPhoneNfc.isChecked)
            .putBoolean("keep_screen_on", switchKeepScreenOn.isChecked)
            .putString("aime_code", editAimeCode.text.toString().trim())
            .apply()
    }

    private fun updateNfcReaderMode() {
        val adapter = nfcAdapter
        val shouldEnable = adapter != null && adapter.isEnabled && switchPhoneNfc.isChecked
        if (shouldEnable) {
            if (!nfcReaderEnabled) {
                val ok = runCatching {
                    adapter!!.enableReaderMode(this, nfcReaderCallback, PhoneNfcCardReader.READER_FLAGS, null)
                    true
                }.getOrDefault(false)
                nfcReaderEnabled = ok
            }
        } else {
            disableNfcReaderMode()
        }
    }

    private fun disableNfcReaderMode() {
        if (!nfcReaderEnabled) return
        runCatching { nfcAdapter?.disableReaderMode(this) }
        nfcReaderEnabled = false
    }

    private fun handlePhoneNfcResult(result: PhoneNfcCardReader.ScanResult) {
        when (result) {
            is PhoneNfcCardReader.ScanResult.AimeMifare -> {
                lastSyncedReaderCode = result.accessCode20
                editAimeCode.setText(result.accessCode20)
                savePrefs()
                val sent = bridgeService?.triggerNfcAimeScan(result.accessCode20, result.bcd10) == true
                lastNfcUiNote = if (sent) {
                    "已讀取 Aime 並刷卡: ${result.accessCode20}"
                } else {
                    "已讀取 Aime 卡號: ${result.accessCode20}（服務未啟動，已填入）"
                }
            }

            is PhoneNfcCardReader.ScanResult.FeliCa -> {
                val sent = bridgeService?.triggerNfcFeliCaScan(result.idm, result.pmm, result.systemCode) == true
                val idmHex = AimeCardParser.formatHex(result.idm)
                lastNfcUiNote = if (sent) {
                    "已讀取 FeliCa 並刷卡: $idmHex"
                } else {
                    "已讀取 FeliCa: $idmHex（請先啟動橋接服務再感應）"
                }
            }

            is PhoneNfcCardReader.ScanResult.UnsupportedMifareChip -> {
                lastNfcUiNote = "此裝置 NFC 不支援 MIFARE Classic (UID=${result.uidHex})，請改用 FeliCa 卡或長按 COIN"
            }

            is PhoneNfcCardReader.ScanResult.UnreadableCard -> {
                lastNfcUiNote = result.message
            }
        }
        renderSnapshot(latestSnapshot)
    }

    private fun findConflictingNfcApps(): List<Pair<String, String>> {
        val intent = Intent(NfcAdapter.ACTION_TECH_DISCOVERED)
        val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            packageManager.queryIntentActivities(intent, 0)
        }
        val ignoredPackages = setOf(
            packageName,
            "com.android.apps.tag",
            "com.android.nfc",
            "com.google.android.tag",
        )
        return resolved
            .mapNotNull { info ->
                val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
                if (pkg in ignoredPackages) return@mapNotNull null
                val label = info.loadLabel(packageManager)?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: pkg
                pkg to label
            }
            .distinctBy { it.first }
    }

    private fun isNfcPromptSuppressed(): Boolean =
        getSharedPreferences("rainbow_bridge_prefs", MODE_PRIVATE)
            .getBoolean(PREF_SUPPRESS_NFC_DIALOG, false)

    private fun showNfcGuidanceDialog() {
        val conflicting = findConflictingNfcApps()
        val conflictLine = if (conflicting.isNotEmpty()) {
            val labels = conflicting.joinToString("、") { it.second }
            "\n\n偵測到本機同時安裝了其他 NFC 讀卡 App：$labels"
        } else {
            ""
        }
        val density = resources.displayMetrics.density
        val pad = (16f * density).roundToInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (10f * density).roundToInt(), pad, 0)
        }
        val msgView = TextView(this).apply {
            textSize = 14f
            setLineSpacing(0f, 1.25f)
            text = "Android 系統權限限制，一般 App 無法偵測您是否已在系統設定關閉其他讀卡 App，也無法自動幫您關閉。\n\n" +
                "若在遊玩 SaGEKI 時背景感應卡片跳出「選擇應用程式」視窗，請點「前往系統 NFC 設定」→「透過 NFC 啟動」，將其他讀卡 App 關閉、只保留 SaGEKI Rainbow Bridge 開啟即可。$conflictLine"
        }
        val checkBox = CheckBox(this).apply {
            text = "不再顯示此提示"
            setPadding(0, (10f * density).roundToInt(), 0, 0)
        }
        container.addView(msgView)
        container.addView(checkBox)

        fun persistSuppressionIfChecked() {
            if (checkBox.isChecked) {
                getSharedPreferences("rainbow_bridge_prefs", MODE_PRIVATE)
                    .edit()
                    .putBoolean(PREF_SUPPRESS_NFC_DIALOG, true)
                    .apply()
            }
        }

        AlertDialog.Builder(this)
            .setTitle("手機 NFC 讀卡提醒")
            .setView(container)
            .setCancelable(false)
            .setPositiveButton("知道了") { _, _ ->
                persistSuppressionIfChecked()
            }
            .setNeutralButton("前往系統 NFC 設定") { _, _ ->
                persistSuppressionIfChecked()
                openSystemNfcSettings()
            }
            .show()
    }

    private fun openSystemNfcSettings() {
        val actions = arrayOf(
            Settings.ACTION_NFC_SETTINGS,
            Settings.ACTION_WIRELESS_SETTINGS,
            Settings.ACTION_SETTINGS,
        )
        for (action in actions) {
            val ok = runCatching {
                startActivity(Intent(action))
                true
            }.getOrDefault(false)
            if (ok) return
        }
    }

    private fun applyKeepScreenOn(enabled: Boolean) {
        if (enabled) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun registerNetworkIpWatcher() {
        if (networkCallback != null) return
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                mainHandler.post { refreshLocalIps() }
            }

            override fun onLost(network: Network) {
                mainHandler.post { refreshLocalIps() }
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                mainHandler.post { refreshLocalIps() }
            }
        }
        runCatching {
            cm.registerNetworkCallback(NetworkRequest.Builder().build(), cb)
            networkCallback = cb
        }
    }

    private fun unregisterNetworkIpWatcher() {
        val cb = networkCallback ?: return
        networkCallback = null
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        runCatching { cm.unregisterNetworkCallback(cb) }
    }

    private fun refreshLocalIps() {
        val ips = runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .filter { !it.isLoopbackAddress && !it.isLinkLocalAddress }
                .mapNotNull { it.hostAddress }
                .distinct()
        }.getOrDefault(emptyList())

        val nextText = buildString {
            append("127.0.0.1（本機 SaGEKI 推薦）")
            for (ip in ips) {
                append('\n').append(ip)
            }
        }
        if (nextText != txtLocalIps.text.toString()) {
            txtLocalIps.text = nextText
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 100)
            }
        }
    }

    companion object {
        private const val ACTION_USB_PERMISSION = "app.SaGEKI.RainbowBridge.USB_PERMISSION"
        private const val PREF_SUPPRESS_NFC_DIALOG = "suppress_nfc_guidance_dialog"
    }
}
