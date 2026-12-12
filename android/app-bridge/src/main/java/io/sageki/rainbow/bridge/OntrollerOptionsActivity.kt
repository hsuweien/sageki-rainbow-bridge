package io.sageki.rainbow.bridge

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import io.sageki.rainbow.core.OntrollerOptionsClient
import io.sageki.rainbow.core.OntrollerOptionsProtocol
import io.sageki.rainbow.core.OntrollerOptionsProtocol.BUTTON_COLOR_COUNT
import io.sageki.rainbow.core.OntrollerOptionsProtocol.DEADZONE_MIN
import io.sageki.rainbow.core.OntrollerOptionsProtocol.GlobalConfig
import io.sageki.rainbow.core.OntrollerOptionsProtocol.KEY_MAP_COUNT
import io.sageki.rainbow.core.OntrollerOptionsProtocol.LightTestColor
import io.sageki.rainbow.core.OntrollerOptionsProtocol.OntrollerConfig
import io.sageki.rainbow.core.RainbowManagerProtocol.RgbColor
import io.sageki.rainbow.core.UsbOntrollerTransport
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

class OntrollerOptionsActivity : AppCompatActivity() {

    private lateinit var txtStatus: TextView
    private lateinit var txtFirmware: TextView
    private lateinit var rgMode: RadioGroup
    private lateinit var rbWinusb: RadioButton
    private lateinit var rbKeyboard: RadioButton
    private lateinit var rbHid: RadioButton
    private lateinit var switchOutLight: SwitchCompat
    private lateinit var switchBulbs: SwitchCompat
    private lateinit var txtWadBrightLabel: TextView
    private lateinit var seekWadBright: SeekBar
    private lateinit var rgWadLightMode: RadioGroup
    private lateinit var txtBtnBrightLabel: TextView
    private lateinit var seekBtnBright: SeekBar
    private lateinit var rgBtnLightMode: RadioGroup
    private lateinit var spinnerMenuProtect: Spinner
    private lateinit var txtCalibInfo: TextView
    private lateinit var progressCalib: ProgressBar
    private lateinit var btnCalibStart: Button
    private lateinit var btnCalibSave: Button
    private lateinit var txtDeadzoneLabel: TextView
    private lateinit var seekDeadzone: SeekBar
    private lateinit var colorListContainer: LinearLayout
    private lateinit var keyMapContainer: LinearLayout

    private var config = OntrollerConfig()
    private var configLoaded = false
    private val calibrating = AtomicBoolean(false)
    private var calibPollThread: Thread? = null

    private var bridgeService: BridgeForegroundService? = null
    private var serviceBound = false
    private var receiverRegistered = false

    private val pressSwatches = ArrayList<View>(BUTTON_COLOR_COUNT)
    private val releaseSwatches = ArrayList<View>(BUTTON_COLOR_COUNT)
    private val keyMapValueViews = ArrayList<TextView>(KEY_MAP_COUNT)

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            bridgeService = (service as? BridgeForegroundService.LocalBinder)?.service()
            serviceBound = true
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            bridgeService = null
            serviceBound = false
        }
    }

    private val usbPermissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != ACTION_ONTROLLER_USB_PERMISSION) return
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            if (granted) {
                txtStatus.text = "狀態：已取得 USB 權限，正在讀取設定..."
                readFromDevice()
            } else {
                txtStatus.text = "狀態：使用者拒絕 USB 權限"
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_ontroller_options)

        val root = findViewById<ScrollView>(R.id.ontrollerRootScroll)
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

        bindViews()
        setupSpinnersAndSeekBars()
        buildColorRows()
        buildKeyMapRows()
        applyConfigToUi(config)

        ContextCompat.registerReceiver(
            this,
            usbPermissionReceiver,
            IntentFilter(ACTION_ONTROLLER_USB_PERMISSION),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        receiverRegistered = true

        wireClickListeners()

        val usbManager = getSystemService(UsbManager::class.java)
        val dev = UsbOntrollerTransport.findAnyOntrollerDevices(usbManager).firstOrNull()
        if (dev != null && usbManager.hasPermission(dev)) {
            readFromDevice()
        }
    }

    private fun bindViews() {
        txtStatus = findViewById(R.id.txtOntrollerStatus)
        txtFirmware = findViewById(R.id.txtOntrollerFirmware)
        rgMode = findViewById(R.id.rgOntrollerMode)
        rbWinusb = findViewById(R.id.rbOntrollerWinusb)
        rbKeyboard = findViewById(R.id.rbOntrollerKeyboard)
        rbHid = findViewById(R.id.rbOntrollerHid)
        switchOutLight = findViewById(R.id.switchOntrollerOutLight)
        switchBulbs = findViewById(R.id.switchOntrollerBulbs)
        txtWadBrightLabel = findViewById(R.id.txtWadBrightLabel)
        seekWadBright = findViewById(R.id.seekWadBright)
        rgWadLightMode = findViewById(R.id.rgWadLightMode)
        txtBtnBrightLabel = findViewById(R.id.txtBtnBrightLabel)
        seekBtnBright = findViewById(R.id.seekBtnBright)
        rgBtnLightMode = findViewById(R.id.rgBtnLightMode)
        spinnerMenuProtect = findViewById(R.id.spinnerMenuProtect)
        txtCalibInfo = findViewById(R.id.txtOntrollerCalibInfo)
        progressCalib = findViewById(R.id.progressOntrollerCalib)
        btnCalibStart = findViewById(R.id.btnOntrollerCalibStart)
        btnCalibSave = findViewById(R.id.btnOntrollerCalibSave)
        txtDeadzoneLabel = findViewById(R.id.txtOntrollerDeadzoneLabel)
        seekDeadzone = findViewById(R.id.seekOntrollerDeadzone)
        colorListContainer = findViewById(R.id.ontrollerColorList)
        keyMapContainer = findViewById(R.id.ontrollerKeyMapList)
    }

    private fun setupSpinnersAndSeekBars() {
        spinnerMenuProtect.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            arrayOf("0 秒 (關閉)", "1 秒 (預設)", "2 秒", "3 秒", "4 秒", "5 秒"),
        ).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }

        seekWadBright.setOnSeekBarChangeListener(simpleSeekListener { p ->
            txtWadBrightLabel.text = "W.A.D 亮度：$p"
        })
        seekBtnBright.setOnSeekBarChangeListener(simpleSeekListener { p ->
            txtBtnBrightLabel.text = "按鍵亮度：$p"
        })
        seekDeadzone.setOnSeekBarChangeListener(simpleSeekListener { p ->
            txtDeadzoneLabel.text = "搖桿死區 (Deadzone)：${p + DEADZONE_MIN} (範圍 20~200)"
        })
    }

    private fun wireClickListeners() {
        findViewById<Button>(R.id.btnOntrollerBack).setOnClickListener { finish() }
        findViewById<Button>(R.id.btnOntrollerPermission).setOnClickListener { requestUsbPermission() }
        findViewById<Button>(R.id.btnOntrollerRead).setOnClickListener { readFromDevice() }

        findViewById<Button>(R.id.btnOntrollerSwitchMode).setOnClickListener {
            val targetMode = when {
                rbKeyboard.isChecked -> OntrollerOptionsProtocol.MODE_KEYBOARD
                rbHid.isChecked -> OntrollerOptionsProtocol.MODE_HID
                else -> OntrollerOptionsProtocol.MODE_WINUSB
            }
            runClientAction("切換運作模式") { client ->
                client.switchMode(targetMode)
                "模式切換指令已送出！手台將重新枚舉 USB，請稍候並重新授權權限。"
            }
        }

        findViewById<Button>(R.id.btnOntrollerSaveGlobal).setOnClickListener {
            val global = GlobalConfig(
                outputLight = switchOutLight.isChecked,
                bulbsEffect = switchBulbs.isChecked,
                buttonBrightness = seekBtnBright.progress,
                wadBrightness = seekWadBright.progress,
                wadLightMode = if (rgWadLightMode.checkedRadioButtonId == R.id.rbWadRainbow) 1 else 0,
                buttonLightMode = if (rgBtnLightMode.checkedRadioButtonId == R.id.rbBtnRainbow) 1 else 0,
                menuProtectionSec = spinnerMenuProtect.selectedItemPosition.coerceIn(0, 5),
            )
            config = config.copy(global = global)
            runClientAction("套用全域設定") { client ->
                client.writeGlobalConfig(global)
                "全域設定已寫入 ONTROLLER！"
            }
        }

        findViewById<Button>(R.id.btnLightRed).setOnClickListener { sendLightTest(LightTestColor.RED) }
        findViewById<Button>(R.id.btnLightGreen).setOnClickListener { sendLightTest(LightTestColor.GREEN) }
        findViewById<Button>(R.id.btnLightBlue).setOnClickListener { sendLightTest(LightTestColor.BLUE) }
        findViewById<Button>(R.id.btnLightWhite).setOnClickListener { sendLightTest(LightTestColor.WHITE) }
        findViewById<Button>(R.id.btnLightOff).setOnClickListener { sendLightTest(LightTestColor.OFF) }

        btnCalibStart.setOnClickListener { startCalibration() }
        btnCalibSave.setOnClickListener { finishAndSaveCalibration() }

        findViewById<Button>(R.id.btnOntrollerSaveDeadzone).setOnClickListener {
            val dz = seekDeadzone.progress + DEADZONE_MIN
            config = config.copy(deadzone = dz)
            runClientAction("儲存死區") { client ->
                client.writeDeadzone(dz)
                "搖桿死區 ($dz) 已寫入 ONTROLLER！"
            }
        }

        findViewById<Button>(R.id.btnOntrollerSaveColors).setOnClickListener {
            if (!requireLoaded()) return@setOnClickListener
            val press = config.pressColors
            val release = config.releaseColors
            runClientAction("儲存按鍵燈色") { client ->
                client.writePressColors(press)
                client.writeReleaseColors(release)
                "按鍵按下／放開燈色已寫入 ONTROLLER！"
            }
        }

        findViewById<Button>(R.id.btnOntrollerSaveKeys).setOnClickListener {
            if (!requireLoaded()) return@setOnClickListener
            val maps = config.keyMaps.copyOf()
            runClientAction("儲存鍵值映射") { client ->
                client.writeKeyMaps(maps)
                "14 鍵映射已寫入 ONTROLLER！"
            }
        }
    }

    override fun onStart() {
        super.onStart()
        bindService(
            Intent(this, BridgeForegroundService::class.java),
            serviceConnection,
            Context.BIND_AUTO_CREATE,
        )
    }

    override fun onStop() {
        stopLiveCalibrationPoll()
        if (serviceBound) {
            unbindService(serviceConnection)
            serviceBound = false
        }
        super.onStop()
    }

    override fun onDestroy() {
        stopLiveCalibrationPoll()
        if (receiverRegistered) {
            unregisterReceiver(usbPermissionReceiver)
            receiverRegistered = false
        }
        super.onDestroy()
    }

    private fun requireLoaded(): Boolean {
        if (!configLoaded) {
            txtStatus.text = "狀態：請先點擊「讀取手台設定」"
            return false
        }
        return true
    }

    private fun requestUsbPermission() {
        val usbManager = getSystemService(UsbManager::class.java)
        val dev = UsbOntrollerTransport.findAnyOntrollerDevices(usbManager).firstOrNull()
        if (dev == null) {
            txtStatus.text = "狀態：未偵測到 ONTROLLER (VID 0x0E8F)，請確認 OTG 已插好。"
            return
        }
        if (usbManager.hasPermission(dev)) {
            txtStatus.text = "狀態：已擁有 USB 權限 (${dev.deviceName})"
            readFromDevice()
            return
        }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        val pi = PendingIntent.getBroadcast(
            this,
            2,
            Intent(ACTION_ONTROLLER_USB_PERMISSION).setPackage(packageName),
            flags,
        )
        usbManager.requestPermission(dev, pi)
    }

    private fun <T> withOptionsClient(block: (OntrollerOptionsClient) -> T): T {
        bridgeService?.withOntrollerOptionsIfActive(block)?.let { return it }
        val usbManager = getSystemService(UsbManager::class.java)
        val dev = UsbOntrollerTransport.findAnyOntrollerDevices(usbManager).firstOrNull()
            ?: throw IllegalStateException("未偵測到 ONTROLLER (VID 0x0E8F)")
        return UsbOntrollerTransport.openOptionsClientDirect(usbManager, dev).use(block)
    }

    private fun runClientAction(label: String, action: (OntrollerOptionsClient) -> String) {
        txtStatus.text = "狀態：${label}中..."
        Thread({
            try {
                val msg = withOptionsClient(action)
                runOnUiThread { txtStatus.text = "狀態：$msg" }
            } catch (t: Throwable) {
                runOnUiThread {
                    txtStatus.text = "狀態：${label}失敗 (${t.message ?: t.javaClass.simpleName})"
                }
            }
        }, "ONTROLLER-OptAction").start()
    }

    private fun readFromDevice() {
        txtStatus.text = "狀態：讀取 ONTROLLER 設定中..."
        Thread({
            try {
                val loaded = withOptionsClient { it.readFullConfig() }
                runOnUiThread {
                    config = loaded
                    configLoaded = true
                    applyConfigToUi(loaded)
                    val modeName = when (loaded.deviceMode) {
                        OntrollerOptionsProtocol.MODE_KEYBOARD -> "鍵盤模式"
                        OntrollerOptionsProtocol.MODE_HID -> "HID 模式"
                        else -> "WINUSB 模式"
                    }
                    txtStatus.text = "狀態：讀取成功（目前為 $modeName）"
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    txtStatus.text = "狀態：讀取失敗 (${t.message ?: t.javaClass.simpleName})"
                }
            }
        }, "ONTROLLER-Read").start()
    }

    private fun sendLightTest(color: LightTestColor) {
        runClientAction("燈光測試") { client ->
            client.sendLightTest(color)
            "已送出燈光測試 ($color)"
        }
    }

    private fun startCalibration() {
        stopLiveCalibrationPoll()
        txtStatus.text = "狀態：啟動搖桿校準中..."
        Thread({
            try {
                withOptionsClient { it.startLeverCalibration() }
                runOnUiThread {
                    calibrating.set(true)
                    btnCalibSave.isEnabled = true
                    txtStatus.text = "狀態：校準進行中 — 請左右推滿搖桿 3 次後按「2. 儲存並結束」"
                    startCalibPollThread()
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    txtStatus.text = "狀態：啟動校準失敗 (${t.message ?: t.javaClass.simpleName})"
                }
            }
        }, "ONTROLLER-CalibStart").start()
    }

    private fun startCalibPollThread() {
        val thread = Thread({
            while (calibrating.get()) {
                try {
                    val live = withOptionsClient { it.pollLiveState() }
                    if (live != null) {
                        runOnUiThread {
                            if (calibrating.get()) {
                                val lever = OntrollerOptionsProtocol.run {
                                    // Convert unsigned 16-bit raw encoder into 0..65535 progress centered similarly
                                    (live.rawLever and 0xFFFF)
                                }
                                progressCalib.progress = lever
                                txtCalibInfo.text = "校準中：即時 Raw=0x${live.rawLever.toString(16)} (${live.rawLever})"
                            }
                        }
                    }
                    Thread.sleep(90L)
                } catch (_: InterruptedException) {
                    break
                } catch (_: Throwable) {
                    try {
                        Thread.sleep(250L)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
        }, "ONTROLLER-CalibPoll")
        calibPollThread = thread
        thread.start()
    }

    private fun finishAndSaveCalibration() {
        stopLiveCalibrationPoll()
        txtStatus.text = "狀態：儲存搖桿校準中..."
        Thread({
            try {
                val saved = withOptionsClient { it.saveLeverCalibration() }
                runOnUiThread {
                    config = config.copy(calibration = saved)
                    btnCalibSave.isEnabled = false
                    txtCalibInfo.text = "目前參數：MIN=${saved.min} / MAX=${saved.max}"
                    txtStatus.text = "狀態：搖桿校準已儲存！"
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    btnCalibSave.isEnabled = false
                    txtStatus.text = "狀態：儲存校準失敗 (${t.message ?: t.javaClass.simpleName})"
                }
            }
        }, "ONTROLLER-CalibSave").start()
    }

    private fun stopLiveCalibrationPoll() {
        calibrating.set(false)
        calibPollThread?.interrupt()
        calibPollThread = null
    }

    private fun applyConfigToUi(cfg: OntrollerConfig) {
        txtFirmware.text = if (cfg.firmwareVersion.isNotBlank()) "韌體：${cfg.firmwareVersion}" else "韌體：--"
        when (cfg.deviceMode) {
            OntrollerOptionsProtocol.MODE_KEYBOARD -> rbKeyboard.isChecked = true
            OntrollerOptionsProtocol.MODE_HID -> rbHid.isChecked = true
            else -> rbWinusb.isChecked = true
        }
        switchOutLight.isChecked = cfg.global.outputLight
        switchBulbs.isChecked = cfg.global.bulbsEffect
        seekWadBright.progress = cfg.global.wadBrightness.coerceIn(0, 100)
        txtWadBrightLabel.text = "W.A.D 亮度：${seekWadBright.progress}"
        rgWadLightMode.check(if (cfg.global.wadLightMode == 1) R.id.rbWadRainbow else R.id.rbWadSolid)

        seekBtnBright.progress = cfg.global.buttonBrightness.coerceIn(0, 100)
        txtBtnBrightLabel.text = "按鍵亮度：${seekBtnBright.progress}"
        rgBtnLightMode.check(if (cfg.global.buttonLightMode == 1) R.id.rbBtnRainbow else R.id.rbBtnSolid)

        spinnerMenuProtect.setSelection(cfg.global.menuProtectionSec.coerceIn(0, 5))

        txtCalibInfo.text = "目前參數：MIN=${cfg.calibration.min} / MAX=${cfg.calibration.max}"
        val dz = cfg.deadzone.coerceIn(DEADZONE_MIN, OntrollerOptionsProtocol.DEADZONE_MAX)
        seekDeadzone.progress = dz - DEADZONE_MIN
        txtDeadzoneLabel.text = "搖桿死區 (Deadzone)：$dz (範圍 20~200)"

        for (i in 0 until BUTTON_COLOR_COUNT) {
            paintSwatch(pressSwatches[i], cfg.pressColors.getOrElse(i) { RgbColor(255, 0, 0) })
            paintSwatch(releaseSwatches[i], cfg.releaseColors.getOrElse(i) { RgbColor(0, 255, 0) })
        }
        for (i in 0 until KEY_MAP_COUNT) {
            val code = cfg.keyMaps.getOrElse(i) { 0 }.toInt() and 0xFF
            keyMapValueViews[i].text = OntrollerOptionsProtocol.hidKeyLabel(code)
        }
    }

    private fun buildColorRows() {
        val density = resources.displayMetrics.density
        val swatchSize = (28f * density).roundToInt()
        val padV = (7f * density).roundToInt()
        val gap = (10f * density).roundToInt()

        for (i in 0 until BUTTON_COLOR_COUNT) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, padV, 0, padV)
            }
            val label = TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                text = OntrollerOptionsProtocol.COLOR_BUTTON_LABELS[i]
                textSize = 13f
            }
            val pressTag = TextView(this).apply { text = "按"; textSize = 12f }
            val pressView = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(swatchSize, swatchSize).apply { marginStart = gap / 2 }
                setOnClickListener { showColorPicker(i, isPress = true) }
            }
            val releaseTag = TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = gap }
                text = "放"
                textSize = 12f
            }
            val releaseView = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(swatchSize, swatchSize).apply { marginStart = gap / 2 }
                setOnClickListener { showColorPicker(i, isPress = false) }
            }

            row.addView(label)
            row.addView(pressTag)
            row.addView(pressView)
            row.addView(releaseTag)
            row.addView(releaseView)
            colorListContainer.addView(row)
            pressSwatches.add(pressView)
            releaseSwatches.add(releaseView)
        }
    }

    private fun buildKeyMapRows() {
        val density = resources.displayMetrics.density
        val padV = (8f * density).roundToInt()
        for (i in 0 until KEY_MAP_COUNT) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, padV, 0, padV)
                setOnClickListener { showKeyMapDialog(i) }
            }
            val label = TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                text = OntrollerOptionsProtocol.KEY_MAP_LABELS[i]
                textSize = 13f
            }
            val valueView = TextView(this).apply {
                textSize = 13f
                typeface = android.graphics.Typeface.MONOSPACE
            }
            row.addView(label)
            row.addView(valueView)
            keyMapContainer.addView(row)
            keyMapValueViews.add(valueView)
        }
    }

    private fun paintSwatch(view: View, color: RgbColor) {
        view.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color.toArgbInt())
            setStroke((1.5f * resources.displayMetrics.density).roundToInt(), Color.GRAY)
        }
    }

    private fun showColorPicker(index: Int, isPress: Boolean) {
        val currentList = if (isPress) config.pressColors else config.releaseColors
        val current = currentList.getOrElse(index) { RgbColor(255, 255, 255) }
        val density = resources.displayMetrics.density
        val pad = (16f * density).roundToInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        val preview = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (42f * density).roundToInt())
            setBackgroundColor(current.toArgbInt())
        }
        val hexEdit = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            setText(current.toHex().uppercase())
        }
        val barR = SeekBar(this).apply { max = 255; progress = current.red }
        val barG = SeekBar(this).apply { max = 255; progress = current.green }
        val barB = SeekBar(this).apply { max = 255; progress = current.blue }

        var updating = false
        val listener = simpleSeekListener {
            if (updating) return@simpleSeekListener
            updating = true
            val c = RgbColor(barR.progress, barG.progress, barB.progress)
            preview.setBackgroundColor(c.toArgbInt())
            hexEdit.setText(c.toHex().uppercase())
            updating = false
        }
        barR.setOnSeekBarChangeListener(listener)
        barG.setOnSeekBarChangeListener(listener)
        barB.setOnSeekBarChangeListener(listener)

        root.addView(preview)
        root.addView(TextView(this).apply { text = "R (紅)"; setPadding(0, pad / 2, 0, 0) })
        root.addView(barR)
        root.addView(TextView(this).apply { text = "G (綠)"; setPadding(0, pad / 3, 0, 0) })
        root.addView(barG)
        root.addView(TextView(this).apply { text = "B (藍)"; setPadding(0, pad / 3, 0, 0) })
        root.addView(barB)
        root.addView(TextView(this).apply { text = "Hex (#RRGGBB)"; setPadding(0, pad / 2, 0, 0) })
        root.addView(hexEdit)

        val kind = if (isPress) "按下顏色" else "放開顏色"
        AlertDialog.Builder(this)
            .setTitle("${OntrollerOptionsProtocol.COLOR_BUTTON_LABELS[index]} - $kind")
            .setView(root)
            .setPositiveButton("套用") { _, _ ->
                val chosen = RgbColor.fromHex(hexEdit.text.toString())
                    ?: RgbColor(barR.progress, barG.progress, barB.progress)
                val updated = currentList.toMutableList()
                while (updated.size < BUTTON_COLOR_COUNT) updated.add(RgbColor(0, 0, 0))
                updated[index] = chosen
                config = if (isPress) config.copy(pressColors = updated) else config.copy(releaseColors = updated)
                paintSwatch(if (isPress) pressSwatches[index] else releaseSwatches[index], chosen)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showKeyMapDialog(index: Int) {
        val options = OntrollerOptionsProtocol.STANDARD_HID_KEYS
        val labels = options.map { "${it.label} (0x${it.usageId.toString(16).uppercase()})" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("設定鍵位：${OntrollerOptionsProtocol.KEY_MAP_LABELS[index]}")
            .setItems(labels) { _, which ->
                val chosen = options[which]
                val nextMaps = config.keyMaps.copyOf(KEY_MAP_COUNT)
                nextMaps[index] = chosen.usageId.toByte()
                config = config.copy(keyMaps = nextMaps)
                keyMapValueViews[index].text = chosen.label
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun simpleSeekListener(onChanged: (Int) -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
            onChanged(progress)
        }

        override fun onStartTrackingTouch(seekBar: SeekBar?) {}
        override fun onStopTrackingTouch(seekBar: SeekBar?) {}
    }

    companion object {
        private const val ACTION_ONTROLLER_USB_PERMISSION =
            "app.SaGEKI.RainbowBridge.ONTROLLER_USB_PERMISSION"
    }
}
