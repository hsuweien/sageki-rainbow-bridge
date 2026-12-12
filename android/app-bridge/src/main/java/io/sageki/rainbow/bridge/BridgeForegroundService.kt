package io.sageki.rainbow.bridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.nfc.NfcAdapter
import android.os.Binder
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import io.sageki.rainbow.core.BridgeOptions
import io.sageki.rainbow.core.BridgeSnapshot
import io.sageki.rainbow.core.CardButtonMode
import io.sageki.rainbow.core.ControllerType
import io.sageki.rainbow.core.MagekiConfig
import io.sageki.rainbow.core.MagekiMode
import io.sageki.rainbow.core.MagekiProtocol
import io.sageki.rainbow.core.OntrollerOptionsClient
import io.sageki.rainbow.core.RainbowBridgeEngine
import io.sageki.rainbow.core.RainbowManagerProtocol
import java.util.concurrent.CopyOnWriteArraySet

class BridgeForegroundService : Service() {

    inner class LocalBinder : Binder() {
        fun service(): BridgeForegroundService = this@BridgeForegroundService
    }

    private val binder = LocalBinder()
    private val listeners = CopyOnWriteArraySet<(BridgeSnapshot) -> Unit>()

    private var engine: RainbowBridgeEngine? = null
    private var receiverRegistered = false
    private val notifLock = Any()
    private var lastNotifRunning: Boolean? = null
    private var lastNotifUsb: Boolean? = null
    private var lastNotifMageki: Boolean? = null

    @Volatile
    private var latestSnapshot = BridgeSnapshot()

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val device: UsbDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
            }
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> engine?.onDeviceAttachedOrPermitted(device)
                UsbManager.ACTION_USB_DEVICE_DETACHED -> if (device != null) engine?.onDeviceDetached(device)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(this, usbReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        receiverRegistered = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                NfcBackgroundScanActivity.setEnabled(this, false)
                stopEngine()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_NOTIFY_USB_READY -> {
                engine?.onDeviceAttachedOrPermitted(null)
                return START_STICKY
            }

            ACTION_MANUAL_SCAN -> {
                val code = intent.getStringExtra(EXTRA_AIME_CODE)
                engine?.triggerManualAimeScan(1000L, code)
                return START_STICKY
            }

            ACTION_NFC_SCAN_AIME -> {
                val code = intent.getStringExtra(EXTRA_AIME_CODE) ?: ""
                val bcd = intent.getByteArrayExtra(EXTRA_AIME_BCD) ?: MagekiProtocol.parseAimeAccessCode(code)
                if (code.isNotBlank() && bcd != null && bcd.size == 10) {
                    engine?.triggerNfcAimeScan(code, bcd, 1500L)
                }
                return START_STICKY
            }

            ACTION_NFC_SCAN_FELICA -> {
                val idm = intent.getByteArrayExtra(EXTRA_FELICA_IDM)
                val pmm = intent.getByteArrayExtra(EXTRA_FELICA_PMM)
                val sys = intent.getByteArrayExtra(EXTRA_FELICA_SYSCODE) ?: byteArrayOf(0x00, 0x03)
                if (idm != null && pmm != null && idm.size == 8 && pmm.size == 8 && sys.size == 2) {
                    engine?.triggerNfcFeliCaScan(idm, pmm, sys, 1500L)
                }
                return START_STICKY
            }

            ACTION_SET_BG_NFC -> {
                val enabled = intent.getBooleanExtra(EXTRA_PHONE_NFC_ENABLED, false)
                if (engine != null) {
                    NfcBackgroundScanActivity.setEnabled(
                        this,
                        enabled && NfcAdapter.getDefaultAdapter(this) != null,
                    )
                }
                return START_STICKY
            }

            else -> {
                val controllerName = intent?.getStringExtra(EXTRA_CONTROLLER_TYPE) ?: ControllerType.RAINBOW.name
                val controllerType = runCatching { ControllerType.valueOf(controllerName) }.getOrDefault(ControllerType.RAINBOW)
                val modeName = intent?.getStringExtra(EXTRA_MODE) ?: MagekiMode.TCP.name
                val mode = runCatching { MagekiMode.valueOf(modeName) }.getOrDefault(MagekiMode.TCP)
                val host = intent?.getStringExtra(EXTRA_HOST)?.takeIf { it.isNotBlank() } ?: "127.0.0.1"
                val port = intent?.getIntExtra(EXTRA_PORT, MagekiProtocol.DEFAULT_PORT)
                    ?: MagekiProtocol.DEFAULT_PORT
                val led = intent?.getBooleanExtra(EXTRA_LED_ENABLED, true) ?: true
                val invert = intent?.getBooleanExtra(EXTRA_INVERT_LEVER, false) ?: false
                val aimeCode = intent?.getStringExtra(EXTRA_AIME_CODE) ?: ""
                val cardModeName = intent?.getStringExtra(EXTRA_CARD_BUTTON_MODE) ?: CardButtonMode.COIN.name
                val cardMode = runCatching { CardButtonMode.valueOf(cardModeName) }.getOrDefault(CardButtonMode.COIN)
                val phoneNfcEnabled = intent?.getBooleanExtra(EXTRA_PHONE_NFC_ENABLED, true) ?: true

                NfcBackgroundScanActivity.setEnabled(
                    this,
                    phoneNfcEnabled && NfcAdapter.getDefaultAdapter(this) != null,
                )

                val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                } else {
                    0
                }
                try {
                    ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(latestSnapshot), fgsType)
                } catch (t: Throwable) {
                    latestSnapshot = latestSnapshot.copy(lastError = "前景通知受限：${t.message ?: t.javaClass.simpleName}")
                }
                synchronized(notifLock) {
                    lastNotifRunning = latestSnapshot.running
                    lastNotifUsb = latestSnapshot.usbConnected
                    lastNotifMageki = latestSnapshot.magekiConnected
                }
                restartEngine(
                    BridgeOptions(
                        controllerType = controllerType,
                        mageki = MagekiConfig(mode, host, port),
                        ledEnabled = led,
                        invertLever = invert,
                        aimeAccessCode = aimeCode,
                        cardButtonMode = cardMode,
                    ),
                )
                return START_STICKY
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        NfcBackgroundScanActivity.setEnabled(this, false)
        stopEngine()
        if (receiverRegistered) {
            unregisterReceiver(usbReceiver)
            receiverRegistered = false
        }
        super.onDestroy()
    }

    fun currentSnapshot(): BridgeSnapshot = latestSnapshot

    fun readRainbowConfigIfActive(): RainbowManagerProtocol.RainbowManagerConfig? =
        engine?.readRainbowConfig()

    fun writeRainbowConfigIfActive(config: RainbowManagerProtocol.RainbowManagerConfig): Boolean =
        engine?.writeRainbowConfig(config) == true

    fun <T> withOntrollerOptionsIfActive(block: (OntrollerOptionsClient) -> T): T? =
        engine?.withOntrollerOptionsClient(block)

    fun triggerNfcAimeScan(accessCode20: String, bcd10: ByteArray, durationMs: Long = 1500L): Boolean =
        engine?.triggerNfcAimeScan(accessCode20, bcd10, durationMs) == true

    fun triggerNfcFeliCaScan(
        idm: ByteArray,
        pmm: ByteArray,
        systemCode: ByteArray = byteArrayOf(0x00, 0x03),
        durationMs: Long = 1500L,
    ): Boolean = engine?.triggerNfcFeliCaScan(idm, pmm, systemCode, durationMs) == true

    fun addSnapshotListener(listener: (BridgeSnapshot) -> Unit) {
        listeners.add(listener)
        listener(latestSnapshot)
    }

    fun removeSnapshotListener(listener: (BridgeSnapshot) -> Unit) {
        listeners.remove(listener)
    }

    private fun restartEngine(options: BridgeOptions) {
        stopEngine()
        val usbManager = getSystemService(UsbManager::class.java)
        val created = RainbowBridgeEngine(usbManager, options) { snap ->
            latestSnapshot = snap
            updateNotificationIfChanged(snap)
            for (listener in listeners) {
                listener(snap)
            }
        }
        engine = created
        created.start()
    }

    private fun stopEngine() {
        engine?.close()
        engine = null
        latestSnapshot = latestSnapshot.copy(running = false, usbConnected = false, magekiConnected = false)
        for (listener in listeners) {
            listener(latestSnapshot)
        }
    }

    private fun updateNotificationIfChanged(snap: BridgeSnapshot) {
        val changed = synchronized(notifLock) {
            val prevDifferent = lastNotifRunning != snap.running ||
                lastNotifUsb != snap.usbConnected ||
                lastNotifMageki != snap.magekiConnected
            if (prevDifferent) {
                lastNotifRunning = snap.running
                lastNotifUsb = snap.usbConnected
                lastNotifMageki = snap.magekiConnected
            }
            prevDifferent
        }
        if (changed) {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(snap))
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Rainbow IO4 Bridge",
            NotificationManager.IMPORTANCE_LOW,
        )
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(snap: BridgeSnapshot): Notification {
        val usbText = if (snap.usbConnected) "USB: 已連線" else "USB: 等待手台"
        val magekiText = if (snap.magekiConnected) "Mageki: 已連線" else "Mageki: 等待遊戲"
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_bridge)
            .setContentTitle("SaGEKI 控制器橋接中")
            .setContentText("$usbText | $magekiText")
            .setOngoing(true)
            .setContentIntent(openIntent)
            .build()
    }

    companion object {
        const val ACTION_START = "io.sageki.rainbow.bridge.START"
        const val ACTION_STOP = "io.sageki.rainbow.bridge.STOP"
        const val ACTION_NOTIFY_USB_READY = "io.sageki.rainbow.bridge.USB_READY"
        const val ACTION_MANUAL_SCAN = "io.sageki.rainbow.bridge.MANUAL_SCAN"
        const val ACTION_NFC_SCAN_AIME = "io.sageki.rainbow.bridge.NFC_SCAN_AIME"
        const val ACTION_NFC_SCAN_FELICA = "io.sageki.rainbow.bridge.NFC_SCAN_FELICA"
        const val ACTION_SET_BG_NFC = "io.sageki.rainbow.bridge.SET_BG_NFC"
        const val EXTRA_CONTROLLER_TYPE = "controller_type"
        const val EXTRA_MODE = "mode"
        const val EXTRA_HOST = "host"
        const val EXTRA_PORT = "port"
        const val EXTRA_LED_ENABLED = "led_enabled"
        const val EXTRA_INVERT_LEVER = "invert_lever"
        const val EXTRA_AIME_CODE = "aime_code"
        const val EXTRA_AIME_BCD = "aime_bcd"
        const val EXTRA_CARD_BUTTON_MODE = "card_button_mode"
        const val EXTRA_PHONE_NFC_ENABLED = "phone_nfc_enabled"
        const val EXTRA_FELICA_IDM = "felica_idm"
        const val EXTRA_FELICA_PMM = "felica_pmm"
        const val EXTRA_FELICA_SYSCODE = "felica_syscode"

        private const val CHANNEL_ID = "rainbow_bridge_channel"
        private const val NOTIFICATION_ID = 1001
    }
}
