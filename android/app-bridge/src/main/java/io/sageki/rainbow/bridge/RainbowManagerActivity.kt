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
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import io.sageki.rainbow.core.RainbowManagerProtocol
import io.sageki.rainbow.core.RainbowManagerProtocol.RainbowManagerConfig
import io.sageki.rainbow.core.RainbowManagerProtocol.RgbColor
import io.sageki.rainbow.core.UsbIo4Transport
import kotlin.math.roundToInt

class RainbowManagerActivity : AppCompatActivity() {

    private lateinit var txtManagerStatus: TextView
    private lateinit var txtCalibrationInfo: TextView
    private lateinit var rgDeviceMode: RadioGroup
    private lateinit var rbModeKeyboard: RadioButton
    private lateinit var rbModeIo4: RadioButton
    private lateinit var rgSideLeftMode: RadioGroup
    private lateinit var rgCenterMode: RadioGroup
    private lateinit var rgSideRightMode: RadioGroup
    private lateinit var rgButtonLedMode: RadioGroup
    private lateinit var colorListContainer: LinearLayout
    private lateinit var btnCalibRight: Button

    private var config = RainbowManagerConfig()
    private var configLoaded = false
    private var calibLeftCandidate: Int? = null

    private var bridgeService: BridgeForegroundService? = null
    private var serviceBound = false
    private var receiverRegistered = false

    private val colorSwatches = ArrayList<View>(RainbowManagerProtocol.COLOR_ZONE_COUNT)
    private val colorHexViews = ArrayList<TextView>(RainbowManagerProtocol.COLOR_ZONE_COUNT)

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
            if (intent.action != ACTION_MANAGER_USB_PERMISSION) return
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            if (granted) {
                txtManagerStatus.text = "狀態：已取得 USB 權限，正在讀取設定..."
                readFromDevice()
            } else {
                txtManagerStatus.text = "狀態：使用者拒絕 USB 權限"
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_rainbow_manager)

        val root = findViewById<ScrollView>(R.id.managerRootScroll)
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

        txtManagerStatus = findViewById(R.id.txtManagerStatus)
        txtCalibrationInfo = findViewById(R.id.txtCalibrationInfo)
        rgDeviceMode = findViewById(R.id.rgDeviceMode)
        rbModeKeyboard = findViewById(R.id.rbModeKeyboard)
        rbModeIo4 = findViewById(R.id.rbModeIo4)
        rgSideLeftMode = findViewById(R.id.rgSideLeftMode)
        rgCenterMode = findViewById(R.id.rgCenterMode)
        rgSideRightMode = findViewById(R.id.rgSideRightMode)
        rgButtonLedMode = findViewById(R.id.rgButtonLedMode)
        colorListContainer = findViewById(R.id.colorListContainer)
        btnCalibRight = findViewById(R.id.btnCalibRight)
        btnCalibRight.isEnabled = false

        buildColorZoneRows()
        applyConfigToUi(config)

        ContextCompat.registerReceiver(
            this,
            usbPermissionReceiver,
            IntentFilter(ACTION_MANAGER_USB_PERMISSION),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        receiverRegistered = true

        findViewById<Button>(R.id.btnManagerBack).setOnClickListener { finish() }
        findViewById<Button>(R.id.btnManagerPermission).setOnClickListener { requestUsbPermission() }
        findViewById<Button>(R.id.btnManagerRead).setOnClickListener { readFromDevice() }
        findViewById<Button>(R.id.btnCalibLeft).setOnClickListener { captureCalibrationLeft() }
        btnCalibRight.setOnClickListener { captureCalibrationRight() }
        findViewById<Button>(R.id.btnManagerSave).setOnClickListener { saveToDevice() }

        val usbManager = getSystemService(UsbManager::class.java)
        val dev = UsbIo4Transport.findAnyRainbowVendorDevices(usbManager).firstOrNull()
        if (dev != null && usbManager.hasPermission(dev)) {
            readFromDevice()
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
        if (serviceBound) {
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
        super.onDestroy()
    }

    private fun requestUsbPermission() {
        val usbManager = getSystemService(UsbManager::class.java)
        val dev = UsbIo4Transport.findAnyRainbowVendorDevices(usbManager).firstOrNull()
        if (dev == null) {
            txtManagerStatus.text = "狀態：未偵測到 Rainbow 手台 (VID 0x0CA3)，請確認 OTG 已插好。"
            return
        }
        if (usbManager.hasPermission(dev)) {
            txtManagerStatus.text = "狀態：已擁有 USB 權限 (${dev.deviceName})"
            readFromDevice()
            return
        }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        val pi = PendingIntent.getBroadcast(
            this,
            1,
            Intent(ACTION_MANAGER_USB_PERMISSION).setPackage(packageName),
            flags,
        )
        usbManager.requestPermission(dev, pi)
    }

    private fun readConfigNow(): RainbowManagerConfig {
        bridgeService?.readRainbowConfigIfActive()?.let { return it }
        val usbManager = getSystemService(UsbManager::class.java)
        val dev = UsbIo4Transport.findAnyRainbowVendorDevices(usbManager).firstOrNull()
            ?: throw IllegalStateException("未偵測到 Rainbow 手台 (VID 0x0CA3)")
        return UsbIo4Transport.readRainbowConfigDirect(usbManager, dev)
    }

    private fun writeConfigNow(cfg: RainbowManagerConfig) {
        if (bridgeService?.writeRainbowConfigIfActive(cfg) == true) return
        val usbManager = getSystemService(UsbManager::class.java)
        val dev = UsbIo4Transport.findAnyRainbowVendorDevices(usbManager).firstOrNull()
            ?: throw IllegalStateException("未偵測到 Rainbow 手台 (VID 0x0CA3)")
        UsbIo4Transport.writeRainbowConfigDirect(usbManager, dev, cfg)
    }

    private fun readFromDevice() {
        txtManagerStatus.text = "狀態：讀取手台設定中..."
        Thread({
            try {
                val read = readConfigNow()
                runOnUiThread {
                    config = read
                    configLoaded = true
                    calibLeftCandidate = null
                    btnCalibRight.isEnabled = false
                    applyConfigToUi(read)
                    val modeName = if (read.deviceMode == RainbowManagerProtocol.MODE_IO4) "IO4 模式" else "鍵盤模式"
                    txtManagerStatus.text = "狀態：讀取成功（目前為 $modeName）"
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    txtManagerStatus.text = "狀態：讀取失敗 (${t.message ?: t.javaClass.simpleName})"
                }
            }
        }, "RainbowManager-Read").start()
    }

    private fun captureCalibrationLeft() {
        txtManagerStatus.text = "狀態：正在讀取最左側編碼器數值..."
        Thread({
            try {
                val read = readConfigNow()
                runOnUiThread {
                    config = read
                    configLoaded = true
                    calibLeftCandidate = read.liveEncoder
                    btnCalibRight.isEnabled = true
                    txtCalibrationInfo.text =
                        "步驟 1 完成：已記錄左側極限=${read.liveEncoder}，請把搖桿推至最右側後點步驟 2"
                    txtManagerStatus.text = "狀態：校準步驟 1/2 完成"
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    txtManagerStatus.text = "狀態：校準讀取失敗 (${t.message ?: t.javaClass.simpleName})"
                }
            }
        }, "RainbowManager-CalibLeft").start()
    }

    private fun captureCalibrationRight() {
        val left = calibLeftCandidate ?: return
        txtManagerStatus.text = "狀態：正在讀取最右側編碼器數值..."
        Thread({
            try {
                val read = readConfigNow()
                val right = read.liveEncoder
                runOnUiThread {
                    if (RainbowManagerProtocol.isCalibrationValid(left, right)) {
                        config = collectUiIntoConfig(config).copy(
                            leftValue = left,
                            rightValue = right,
                            liveEncoder = right,
                        )
                        calibLeftCandidate = null
                        btnCalibRight.isEnabled = false
                        txtCalibrationInfo.text =
                            "校準成功！Left=$left, Right=$right (行程=${right - left})；請按下方「儲存並上傳至手台」套用"
                        txtManagerStatus.text = "狀態：搖桿校準完成，記得點擊儲存並上傳"
                    } else {
                        calibLeftCandidate = null
                        btnCalibRight.isEnabled = false
                        txtCalibrationInfo.text =
                            "校準失敗（左側=$left, 右側=$right, 差值須 > ${RainbowManagerProtocol.MIN_CALIBRATION_SPAN}），已保留原參數 (Left=${read.leftValue}, Right=${read.rightValue})"
                        txtManagerStatus.text = "狀態：搖桿校準失敗，請重試步驟 1"
                    }
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    txtManagerStatus.text = "狀態：校準讀取失敗 (${t.message ?: t.javaClass.simpleName})"
                }
            }
        }, "RainbowManager-CalibRight").start()
    }

    private fun saveToDevice() {
        if (!configLoaded) {
            txtManagerStatus.text = "狀態：請先點「讀取手台設定」，避免覆蓋手台原有校準參數"
            return
        }
        val toWrite = collectUiIntoConfig(config)
        config = toWrite
        txtManagerStatus.text = "狀態：寫入設定至手台中..."
        Thread({
            try {
                writeConfigNow(toWrite)
                runOnUiThread {
                    val modeHint = if (toWrite.deviceMode != RainbowManagerProtocol.MODE_IO4) {
                        "（已切為鍵盤模式）"
                    } else {
                        "（已切為 IO4 模式，可返回主畫面啟動橋接）"
                    }
                    txtManagerStatus.text = "狀態：上傳成功！$modeHint"
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    txtManagerStatus.text = "狀態：上傳失敗 (${t.message ?: t.javaClass.simpleName})"
                }
            }
        }, "RainbowManager-Save").start()
    }

    private fun applyConfigToUi(cfg: RainbowManagerConfig) {
        if (cfg.deviceMode == RainbowManagerProtocol.MODE_KEYBOARD) {
            rbModeKeyboard.isChecked = true
        } else {
            rbModeIo4.isChecked = true
        }

        txtCalibrationInfo.text =
            "目前參數：Left=${cfg.leftValue} / Right=${cfg.rightValue} (Encoder=${cfg.liveEncoder})"

        selectStripRadio(rgSideLeftMode, R.id.rbSideLeftOff, R.id.rbSideLeftRainbow, R.id.rbSideLeftPlain, cfg.sideLedLeftMode)
        selectStripRadio(rgCenterMode, R.id.rbCenterOff, R.id.rbCenterRainbow, R.id.rbCenterPlain, cfg.centerLedMode)
        selectStripRadio(rgSideRightMode, R.id.rbSideRightOff, R.id.rbSideRightRainbow, R.id.rbSideRightPlain, cfg.sideLedRightMode)

        when (cfg.buttonLedMode) {
            RainbowManagerProtocol.BTN_LED_WHEN_PRESSED -> rgButtonLedMode.check(R.id.rbBtnLedPressed)
            RainbowManagerProtocol.BTN_LED_ALWAYS_ON -> rgButtonLedMode.check(R.id.rbBtnLedOn)
            else -> rgButtonLedMode.check(R.id.rbBtnLedOff)
        }

        for (i in 0 until RainbowManagerProtocol.COLOR_ZONE_COUNT) {
            val c = cfg.colors.getOrElse(i) { RgbColor(255, 255, 255) }
            updateColorRow(i, c)
        }
    }

    private fun collectUiIntoConfig(base: RainbowManagerConfig): RainbowManagerConfig {
        val mode = if (rbModeKeyboard.isChecked) {
            RainbowManagerProtocol.MODE_KEYBOARD
        } else {
            RainbowManagerProtocol.MODE_IO4
        }
        val leftMode = readStripRadio(rgSideLeftMode, R.id.rbSideLeftRainbow, R.id.rbSideLeftPlain)
        val centerMode = readStripRadio(rgCenterMode, R.id.rbCenterRainbow, R.id.rbCenterPlain)
        val rightMode = readStripRadio(rgSideRightMode, R.id.rbSideRightRainbow, R.id.rbSideRightPlain)
        val btnMode = when (rgButtonLedMode.checkedRadioButtonId) {
            R.id.rbBtnLedPressed -> RainbowManagerProtocol.BTN_LED_WHEN_PRESSED
            R.id.rbBtnLedOn -> RainbowManagerProtocol.BTN_LED_ALWAYS_ON
            else -> RainbowManagerProtocol.BTN_LED_OFF
        }
        return base.copy(
            deviceMode = mode,
            sideLedLeftMode = leftMode,
            centerLedMode = centerMode,
            sideLedRightMode = rightMode,
            buttonLedMode = btnMode,
        )
    }

    private fun selectStripRadio(rg: RadioGroup, offId: Int, rainbowId: Int, plainId: Int, mode: Int) {
        when (mode) {
            RainbowManagerProtocol.STRIP_MODE_RAINBOW -> rg.check(rainbowId)
            RainbowManagerProtocol.STRIP_MODE_PLAIN -> rg.check(plainId)
            else -> rg.check(offId)
        }
    }

    private fun readStripRadio(rg: RadioGroup, rainbowId: Int, plainId: Int): Int =
        when (rg.checkedRadioButtonId) {
            rainbowId -> RainbowManagerProtocol.STRIP_MODE_RAINBOW
            plainId -> RainbowManagerProtocol.STRIP_MODE_PLAIN
            else -> RainbowManagerProtocol.STRIP_MODE_OFF
        }

    private fun buildColorZoneRows() {
        val density = resources.displayMetrics.density
        val swatchSize = (28f * density).roundToInt()
        val padV = (8f * density).roundToInt()

        for (idx in 0 until RainbowManagerProtocol.COLOR_ZONE_COUNT) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, padV, 0, padV)
                setOnClickListener { showColorPickerDialog(idx) }
            }

            val swatch = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(swatchSize, swatchSize)
            }
            val label = TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = (12f * density).roundToInt()
                }
                text = RainbowManagerProtocol.COLOR_ZONE_LABELS[idx]
                textSize = 13f
            }
            val hexView = TextView(this).apply {
                textSize = 13f
                typeface = android.graphics.Typeface.MONOSPACE
            }

            row.addView(swatch)
            row.addView(label)
            row.addView(hexView)
            colorListContainer.addView(row)
            colorSwatches.add(swatch)
            colorHexViews.add(hexView)
        }
    }

    private fun updateColorRow(index: Int, color: RgbColor) {
        val swatch = colorSwatches[index]
        val drawable = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color.toArgbInt())
            setStroke((1.5f * resources.displayMetrics.density).roundToInt(), Color.GRAY)
        }
        swatch.background = drawable
        colorHexViews[index].text = color.toHex().uppercase()
    }

    private fun showColorPickerDialog(index: Int) {
        val current = config.colors.getOrElse(index) { RgbColor(255, 255, 255) }
        val density = resources.displayMetrics.density
        val pad = (16f * density).roundToInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }

        val preview = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (44f * density).roundToInt())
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
        fun syncFromBars() {
            if (updating) return
            updating = true
            val c = RgbColor(barR.progress, barG.progress, barB.progress)
            preview.setBackgroundColor(c.toArgbInt())
            hexEdit.setText(c.toHex().uppercase())
            updating = false
        }

        val listener = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) syncFromBars()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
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

        AlertDialog.Builder(this)
            .setTitle(RainbowManagerProtocol.COLOR_ZONE_LABELS[index])
            .setView(root)
            .setPositiveButton("套用") { _, _ ->
                val parsed = RgbColor.fromHex(hexEdit.text.toString())
                    ?: RgbColor(barR.progress, barG.progress, barB.progress)
                config = config.withColor(index, parsed)
                updateColorRow(index, parsed)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    companion object {
        private const val ACTION_MANAGER_USB_PERMISSION = "app.SaGEKI.RainbowBridge.MANAGER_USB_PERMISSION"
    }
}
