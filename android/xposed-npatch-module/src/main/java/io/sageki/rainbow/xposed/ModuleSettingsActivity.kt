package io.sageki.rainbow.xposed

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import io.sageki.rainbow.core.AimeCardParser
import io.sageki.rainbow.core.CardButtonMode
import io.sageki.rainbow.core.ControllerType
import io.sageki.rainbow.core.MagekiMode
import io.sageki.rainbow.core.MagekiProtocol
import io.sageki.rainbow.core.PhoneNfcCardReader
import io.sageki.rainbow.core.UsbIo4Transport
import io.sageki.rainbow.core.UsbOntrollerTransport
import kotlin.math.roundToInt

class ModuleSettingsActivity : AppCompatActivity() {

    private lateinit var switchBridgeEnabled: SwitchCompat
    private lateinit var spinnerController: Spinner
    private lateinit var radioTcp: RadioButton
    private lateinit var radioUdp: RadioButton
    private lateinit var editHost: EditText
    private lateinit var editPort: EditText
    private lateinit var switchLed: SwitchCompat
    private lateinit var switchInvertLever: SwitchCompat
    private lateinit var switchCardButton: SwitchCompat
    private lateinit var switchPhoneNfc: SwitchCompat
    private lateinit var switchLunaticFix: SwitchCompat
    private lateinit var editAimeCode: EditText
    private lateinit var btnOpenManager: Button
    private lateinit var txtStatus: TextView

    private var nfcAdapter: NfcAdapter? = null
    private var nfcReaderEnabled = false
    private var receiverRegistered = false
    private var hotplugReceiverRegistered = false
    private var lastNfcNote = ""
    private var lastUsbNote = ""
    private var lastSyncNote = ""
    private var lastNfcTagKey = ""
    private var lastNfcTagAtMs = 0L
    private var initializingUi = true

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

    private val usbPermissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != ACTION_USB_PERMISSION) return
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            lastUsbNote = if (granted) "已取得 USB 權限" else "使用者拒絕 USB 權限"
            refreshStatusCard()
        }
    }

    private val usbHotplugReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED ||
                intent.action == UsbManager.ACTION_USB_DEVICE_DETACHED
            ) {
                refreshStatusCard()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_module_settings)

        val root = findViewById<ScrollView>(R.id.moduleRootScroll)
        val basePad = (16f * resources.displayMetrics.density).roundToInt()
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, windowInsets ->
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

        switchBridgeEnabled = findViewById(R.id.switchBridgeEnabled)
        spinnerController = findViewById(R.id.spinnerController)
        radioTcp = findViewById(R.id.radioTcp)
        radioUdp = findViewById(R.id.radioUdp)
        editHost = findViewById(R.id.editHost)
        editPort = findViewById(R.id.editPort)
        switchLed = findViewById(R.id.switchLed)
        switchInvertLever = findViewById(R.id.switchInvertLever)
        switchCardButton = findViewById(R.id.switchCardButton)
        switchPhoneNfc = findViewById(R.id.switchPhoneNfc)
        switchLunaticFix = findViewById(R.id.switchLunaticFix)
        editAimeCode = findViewById(R.id.editAimeCode)
        btnOpenManager = findViewById(R.id.btnOpenManager)
        txtStatus = findViewById(R.id.txtStatus)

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

        loadConfigIntoUi()
        if (nfcAdapter == null) {
            switchPhoneNfc.isChecked = false
            switchPhoneNfc.isEnabled = false
        }
        updateControllerUi()
        initializingUi = false
        refreshStatusCard()

        spinnerController.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (initializingUi) return
                updateControllerUi()
                saveAndSyncConfig(showSyncNote = false)
                refreshStatusCard()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        switchBridgeEnabled.setOnCheckedChangeListener { _, _ ->
            if (initializingUi) return@setOnCheckedChangeListener
            saveAndSyncConfig(showSyncNote = false)
            refreshStatusCard()
        }

        switchPhoneNfc.setOnCheckedChangeListener { _, _ ->
            if (initializingUi) return@setOnCheckedChangeListener
            saveAndSyncConfig(showSyncNote = false)
            updateNfcReaderMode()
            refreshStatusCard()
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

        findViewById<Button>(R.id.btnSaveSync).setOnClickListener {
            saveAndSyncConfig(showSyncNote = true)
            refreshStatusCard()
        }
        findViewById<Button>(R.id.btnLaunchSageki).setOnClickListener {
            val cfg = saveAndSyncConfig(showSyncNote = true)
            launchSageki(cfg)
        }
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

    override fun onResume() {
        super.onResume()
        val storedAime = getSharedPreferences(ModuleConfig.PREFS_NAME, MODE_PRIVATE)
            .getString(ModuleConfig.KEY_AIME_CODE, null)
            ?.trim()
            .orEmpty()
        if (storedAime.isNotEmpty() && editAimeCode.text.toString().trim() != storedAime) {
            editAimeCode.setText(storedAime)
        }
        updateNfcReaderMode()
        refreshStatusCard()
    }

    override fun onPause() {
        disableNfcReaderMode()
        super.onPause()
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

    private fun loadConfigIntoUi() {
        val prefs = getSharedPreferences(ModuleConfig.PREFS_NAME, MODE_PRIVATE)
        val cfg = ModuleConfig.loadFromPrefs(prefs)
        switchBridgeEnabled.isChecked = cfg.bridgeEnabled
        spinnerController.setSelection(if (cfg.controllerType == ControllerType.ONTROLLER) 1 else 0)
        val isUdp = cfg.mode == MagekiMode.UDP
        radioUdp.isChecked = isUdp
        radioTcp.isChecked = !isUdp
        editHost.setText(cfg.host)
        editPort.setText(cfg.port.toString())
        switchLed.isChecked = cfg.ledEnabled
        switchInvertLever.isChecked = cfg.invertLever
        switchCardButton.isChecked = cfg.cardButtonMode != CardButtonMode.OFF
        switchPhoneNfc.isChecked = cfg.phoneNfcEnabled && nfcAdapter != null
        switchLunaticFix.isChecked = cfg.lunaticFixEnabled
        editAimeCode.setText(cfg.aimeCode)
    }

    private fun collectConfigFromUi(): ModuleConfig = ModuleConfig(
        bridgeEnabled = switchBridgeEnabled.isChecked,
        controllerType = selectedControllerType(),
        mode = if (radioUdp.isChecked) MagekiMode.UDP else MagekiMode.TCP,
        host = editHost.text.toString().trim().ifEmpty { "127.0.0.1" },
        port = editPort.text.toString().toIntOrNull()?.coerceIn(1, 65535) ?: MagekiProtocol.DEFAULT_PORT,
        ledEnabled = switchLed.isChecked,
        invertLever = switchInvertLever.isChecked,
        cardButtonMode = if (switchCardButton.isChecked) CardButtonMode.COIN else CardButtonMode.OFF,
        phoneNfcEnabled = switchPhoneNfc.isChecked && nfcAdapter != null,
        lunaticFixEnabled = switchLunaticFix.isChecked,
        aimeCode = editAimeCode.text.toString().trim(),
    )

    private fun saveAndSyncConfig(showSyncNote: Boolean): ModuleConfig {
        val cfg = collectConfigFromUi()
        cfg.saveToPrefs(getSharedPreferences(ModuleConfig.PREFS_NAME, MODE_PRIVATE))
        sendBroadcast(
            Intent(ModuleConfig.ACTION_SYNC_CONFIG).apply {
                setPackage(ModuleConfig.TARGET_PACKAGE)
                putExtra(ModuleConfig.EXTRA_CONFIG_BUNDLE, cfg.toBundle())
            },
        )
        if (showSyncNote) {
            lastSyncNote = "已儲存設定並發送即時同步給 SaGEKI"
        }
        return cfg
    }

    private fun launchSageki(cfg: ModuleConfig) {
        val launchIntent = packageManager.getLaunchIntentForPackage(ModuleConfig.TARGET_PACKAGE)
        if (launchIntent == null) {
            lastSyncNote = "已儲存設定，但本機未安裝 ${ModuleConfig.TARGET_PACKAGE}"
            refreshStatusCard()
            return
        }
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        launchIntent.putExtra(ModuleConfig.EXTRA_CONFIG_BUNDLE, cfg.toBundle())
        runCatching {
            startActivity(launchIntent)
        }.onFailure { t ->
            lastSyncNote = "無法啟動 SaGEKI (${t.message ?: t.javaClass.simpleName})"
            refreshStatusCard()
        }
    }

    private fun requestSelectedControllerUsbPermission() {
        val usbManager = getSystemService(UsbManager::class.java)
        when (selectedControllerType()) {
            ControllerType.RAINBOW -> requestRainbowUsbPermission(usbManager)
            ControllerType.ONTROLLER -> requestOntrollerUsbPermission(usbManager)
        }
        refreshStatusCard()
    }

    private fun requestRainbowUsbPermission(usbManager: UsbManager) {
        val devices = UsbIo4Transport.findRainbowDevices(usbManager)
        if (devices.isEmpty()) {
            val anyRainbow = UsbIo4Transport.findAnyRainbowVendorDevices(usbManager)
            if (anyRainbow.isNotEmpty()) {
                val dev = anyRainbow.first()
                lastUsbNote = "偵測到非 IO4 模式之 Rainbow (PID=0x${dev.productId.toString(16)})，請用 Rainbow Manager 切換為 IO4 模式"
                requestUsbPermissionPrompt(usbManager, dev)
            } else {
                lastUsbNote = "未偵測到 Rainbow IO4 (0CA3:0021)，請確認 OTG 已插好"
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
                lastUsbNote = "偵測到非 WINUSB 模式之 ONTROLLER (PID=0x${dev.productId.toString(16)})，請用 ONTROLLER 設定中心切換為 WINUSB 模式"
                requestUsbPermissionPrompt(usbManager, dev)
            } else {
                lastUsbNote = "未偵測到 ONTROLLER (0E8F:1216)，請確認 OTG 已插好"
            }
            return
        }
        grantOrRequestUsbPermission(usbManager, devices.first())
    }

    private fun grantOrRequestUsbPermission(usbManager: UsbManager, dev: UsbDevice) {
        if (usbManager.hasPermission(dev)) {
            lastUsbNote = "已擁有 USB 權限 (${dev.productName ?: dev.deviceName})"
            return
        }
        lastUsbNote = "已請求 USB 權限，請於系統彈窗點擊確定"
        requestUsbPermissionPrompt(usbManager, dev)
    }

    private fun requestUsbPermissionPrompt(usbManager: UsbManager, dev: UsbDevice) {
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        val permIntent = Intent(ACTION_USB_PERMISSION).setPackage(packageName)
        val pi = PendingIntent.getBroadcast(this, 0, permIntent, flags)
        usbManager.requestPermission(dev, pi)
    }

    private fun updateNfcReaderMode() {
        val adapter = nfcAdapter
        val shouldEnable = adapter != null && adapter.isEnabled && switchPhoneNfc.isChecked
        if (shouldEnable) {
            if (!nfcReaderEnabled) {
                nfcReaderEnabled = runCatching {
                    adapter!!.enableReaderMode(this, nfcReaderCallback, PhoneNfcCardReader.READER_FLAGS, null)
                    true
                }.getOrDefault(false)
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
        lastNfcNote = when (result) {
            is PhoneNfcCardReader.ScanResult.AimeMifare -> {
                editAimeCode.setText(result.accessCode20)
                saveAndSyncConfig(showSyncNote = false)
                "已讀取並填入 Aime 卡號: ${result.accessCode20}"
            }

            is PhoneNfcCardReader.ScanResult.FeliCa -> {
                "已感應 FeliCa (IDm=${AimeCardParser.formatHex(result.idm)})，進入 SaGEKI 後可直接在遊戲內貼卡刷卡"
            }

            is PhoneNfcCardReader.ScanResult.UnsupportedMifareChip -> {
                "此裝置 NFC 不支援 MIFARE Classic (UID=${result.uidHex})，請改用 FeliCa 卡或手動輸入卡號"
            }

            is PhoneNfcCardReader.ScanResult.UnreadableCard -> result.message
        }
        refreshStatusCard()
    }

    private fun refreshStatusCard() {
        val usbManager = getSystemService(UsbManager::class.java)
        val ctrl = selectedControllerType()
        val usbLine = when (ctrl) {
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

        val nfcAdapterNow = nfcAdapter
        val nfcLine = when {
            nfcAdapterNow == null -> "此裝置無 NFC 硬體"
            !switchPhoneNfc.isChecked -> "已關閉"
            !nfcAdapterNow.isEnabled -> "請於系統設定開啟 NFC"
            else -> lastNfcNote.ifBlank { "待命中（可在此預先貼卡讀入卡號，或在遊戲內直接感應刷卡）" }
        }

        val sagekiInstalled = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo(ModuleConfig.TARGET_PACKAGE, PackageManager.PackageInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(ModuleConfig.TARGET_PACKAGE, 0)
            }
            true
        }.getOrDefault(false)

        val prefs = getSharedPreferences(ModuleConfig.PREFS_NAME, Context.MODE_PRIVATE)
        val lunaticStatus = if (!switchLunaticFix.isChecked) {
            "已關閉"
        } else {
            prefs.getString(ModuleConfig.KEY_LUNATIC_STATUS, null)?.takeIf { it.isNotBlank() }
                ?: "尚未啟動 SaGEKI（啟動遊戲後回到此頁可查看掛載結果）"
        }

        val cfgNow = collectConfigFromUi()
        val bridgeLine = if (cfgNow.bridgeEnabled) {
            "已啟用 (${cfgNow.mode.name} ${cfgNow.host}:${cfgNow.port})"
        } else {
            "已關閉（僅保留白譜修補，可使用獨立橋接 App）"
        }

        val notes = listOf(lastUsbNote, lastSyncNote).filter { it.isNotBlank() }
        txtStatus.text = buildString {
            appendLine("目標遊戲: ${ModuleConfig.TARGET_PACKAGE} (${if (sagekiInstalled) "已安裝" else "未安裝"})")
            appendLine("橋接服務: $bridgeLine")
            appendLine("手台偵測: $usbLine")
            appendLine("NFC 狀態: $nfcLine")
            appendLine("白譜修補: $lunaticStatus")
            if (notes.isNotEmpty()) {
                append("訊息    : ${notes.joinToString(" / ")}")
            } else {
                append("訊息    : 修改設定後請點「儲存設定」或「儲存並啟動 SaGEKI」")
            }
        }
    }

    companion object {
        private const val ACTION_USB_PERMISSION = "io.sageki.rainbow.xposed.UI_USB_PERMISSION"
    }
}
