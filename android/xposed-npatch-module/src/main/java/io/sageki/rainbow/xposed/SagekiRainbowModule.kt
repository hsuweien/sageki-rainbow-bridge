package io.sageki.rainbow.xposed

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.HotReloadingParam
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import io.sageki.rainbow.core.AimeCardParser
import io.sageki.rainbow.core.ControllerType
import io.sageki.rainbow.core.OntrollerProtocol
import io.sageki.rainbow.core.PhoneNfcCardReader
import io.sageki.rainbow.core.RainbowBridgeEngine
import io.sageki.rainbow.core.RainbowIo4Protocol
import io.sageki.rainbow.core.UsbIo4Transport
import io.sageki.rainbow.core.UsbOntrollerTransport
import java.lang.reflect.Method

/**
 * LSPosed API 102 / NPatch module for SaGEKI (jp.anontokyo.SaGEKI).
 *
 * Feature parity with Rainbow Bridge v0.7.5:
 * - Rainbow IO4 (0CA3:0021) & ONTROLLER WinUSB (0E8F:1216) USB HID bridge to Mageki (TCP/UDP)
 * - Suppresses composite keyboard/gamepad InputEvents from active controllers
 * - In-game Phone NFC card scanning (MIFARE Classic Aime/Bana + FeliCa NFC-F)
 * - Cross-process config sync from ModuleSettingsActivity (ConfigProvider + Broadcast + Launch Extra)
 * - Native Lunatic / Re:Master Collab Relay fix via LunaticFixNative
 */
class SagekiRainbowModule : XposedModule() {

    private var targetProcess = false
    private var installed = false

    private var hostActivity: Activity? = null
    private var activityResumed = false
    private var activeConfig = ModuleConfig()
    private var engine: RainbowBridgeEngine? = null
    private var usbReceiver: BroadcastReceiver? = null
    private var syncReceiver: BroadcastReceiver? = null

    private var nfcAdapter: NfcAdapter? = null
    private var nfcReaderEnabled = false
    private var lastNfcTagKey = ""
    private var lastNfcTagAtMs = 0L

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
        handlePhoneNfcResult(result)
    }

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        targetProcess = !param.isSystemServer && param.processName == ModuleConfig.TARGET_PACKAGE
    }

    override fun onPackageReady(param: PackageReadyParam) {
        if (!targetProcess || installed || param.packageName != ModuleConfig.TARGET_PACKAGE) return
        try {
            val activityClass = param.classLoader.loadClass("com.unity3d.player.UnityPlayerActivity")

            findMethod(activityClass, "onCreate", Bundle::class.java)?.let { m ->
                hook(m).intercept { chain ->
                    val result = chain.proceed()
                    val activity = chain.thisObject as? Activity
                    if (activity != null) {
                        startForActivity(activity)
                        if (activeConfig.lunaticFixEnabled) {
                            LunaticFixNative.installIfNeeded(activity)
                        }
                    }
                    result
                }
            }

            findMethod(activityClass, "onNewIntent", Intent::class.java)?.let { m ->
                hook(m).intercept { chain ->
                    val newIntent = chain.getArg(0) as? Intent
                    val result = chain.proceed()
                    val activity = chain.thisObject as? Activity
                    if (activity != null && activity === hostActivity && newIntent != null) {
                        ingestIntentConfig(activity, newIntent)?.let { updated ->
                            applyConfigUpdate(activity, updated)
                        }
                    }
                    result
                }
            }

            findMethod(activityClass, "onResume")?.let { m ->
                hook(m).intercept { chain ->
                    val result = chain.proceed()
                    val activity = chain.thisObject as? Activity
                    if (activity != null && activity === hostActivity) {
                        activityResumed = true
                        refreshConfigFromProvider(activity)?.let { updated ->
                            applyConfigUpdate(activity, updated)
                        }
                        applyPhoneNfcState(activity)
                        if (activeConfig.lunaticFixEnabled) {
                            LunaticFixNative.reportStatusToProvider(activity)
                        }
                        if (activeConfig.bridgeEnabled) {
                            requestControllerPermissionIfNeeded(activity, activeConfig.controllerType)
                            engine?.onDeviceAttachedOrPermitted(null)
                        }
                    }
                    result
                }
            }

            findMethod(activityClass, "onPause")?.let { m ->
                hook(m).intercept { chain ->
                    if (chain.thisObject === hostActivity) {
                        activityResumed = false
                        val act = chain.thisObject as Activity
                        disablePhoneNfc(act)
                        if (activeConfig.lunaticFixEnabled) {
                            LunaticFixNative.reportStatusToProvider(act)
                        }
                    }
                    chain.proceed()
                }
            }

            findMethod(activityClass, "onDestroy")?.let { m ->
                hook(m).intercept { chain ->
                    if (chain.thisObject === hostActivity) {
                        stopForActivity()
                    }
                    chain.proceed()
                }
            }

            findMethod(activityClass, "dispatchKeyEvent", KeyEvent::class.java)?.let { m ->
                hook(m).intercept { chain ->
                    val event = chain.getArg(0) as? KeyEvent
                    if (chain.thisObject === hostActivity &&
                        activeConfig.bridgeEnabled &&
                        isBridgeCompositeDevice(event?.device)
                    ) {
                        return@intercept true
                    }
                    chain.proceed()
                }
            }

            findMethod(Activity::class.java, "dispatchGenericMotionEvent", MotionEvent::class.java)?.let { m ->
                hook(m).intercept { chain ->
                    val event = chain.getArg(0) as? MotionEvent
                    if (chain.thisObject === hostActivity &&
                        activeConfig.bridgeEnabled &&
                        isBridgeCompositeDevice(event?.device)
                    ) {
                        return@intercept true
                    }
                    chain.proceed()
                }
            }

            installed = true
            log(Log.INFO, TAG, "API 102 NPatch module v0.8.1 ready for ${ModuleConfig.TARGET_PACKAGE}")
        } catch (t: Throwable) {
            log(Log.ERROR, TAG, "Failed to install SaGEKI activity hooks", t)
        }
    }

    private fun startForActivity(activity: Activity) {
        stopForActivity()
        hostActivity = activity
        activityResumed = false
        nfcAdapter = runCatching { NfcAdapter.getDefaultAdapter(activity) }.getOrNull()

        activeConfig = loadInitialConfig(activity)
        if (activeConfig.bridgeEnabled) {
            startBridgeEngine(activity, activeConfig)
        }
        registerReceivers(activity)
        if (activeConfig.bridgeEnabled) {
            requestControllerPermissionIfNeeded(activity, activeConfig.controllerType)
        }
    }

    private fun startBridgeEngine(activity: Activity, cfg: ModuleConfig) {
        engine?.close()
        engine = null

        val usbManager = activity.getSystemService(UsbManager::class.java)
        val bridge = RainbowBridgeEngine(
            usbManager,
            cfg.toBridgeOptions(
                onCardButtonFallback = { pressed ->
                    val action = if (pressed) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP
                    activity.runOnUiThread {
                        activity.dispatchKeyEvent(KeyEvent(action, KeyEvent.KEYCODE_ENTER))
                    }
                },
            ),
        ) { snap ->
            if (snap.lastError != null && !snap.usbConnected) {
                log(Log.DEBUG, TAG, "Bridge status: ${snap.lastError}")
            }
        }
        engine = bridge
        bridge.start()
    }

    private fun registerReceivers(activity: Activity) {
        val usbRec = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val device: UsbDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                }
                when (intent.action) {
                    ACTION_USB_PERMISSION -> {
                        if (activeConfig.bridgeEnabled &&
                            intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                        ) {
                            engine?.onDeviceAttachedOrPermitted(device)
                        }
                    }

                    UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                        if (activeConfig.bridgeEnabled &&
                            device != null &&
                            matchesControllerDevice(device, activeConfig.controllerType)
                        ) {
                            requestControllerPermissionIfNeeded(activity, activeConfig.controllerType)
                            engine?.onDeviceAttachedOrPermitted(device)
                        }
                    }

                    UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                        if (device != null) {
                            engine?.onDeviceDetached(device)
                        }
                    }
                }
            }
        }
        val usbFilter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            activity.registerReceiver(usbRec, usbFilter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            activity.registerReceiver(usbRec, usbFilter)
        }
        usbReceiver = usbRec

        val syncRec = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != ModuleConfig.ACTION_SYNC_CONFIG) return
                val act = hostActivity ?: return
                val bundle = intent.getBundleExtra(ModuleConfig.EXTRA_CONFIG_BUNDLE) ?: return
                val updated = ModuleConfig.fromBundle(bundle)
                updated.saveToPrefs(act.getSharedPreferences(ModuleConfig.PREFS_NAME, Context.MODE_PRIVATE))
                applyConfigUpdate(act, updated)
            }
        }
        val syncFilter = IntentFilter(ModuleConfig.ACTION_SYNC_CONFIG)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            activity.registerReceiver(syncRec, syncFilter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            activity.registerReceiver(syncRec, syncFilter)
        }
        syncReceiver = syncRec
    }

    private fun stopForActivity() {
        val activity = hostActivity
        activityResumed = false
        if (activity != null) {
            disablePhoneNfc(activity)
            usbReceiver?.let { rec ->
                try {
                    activity.unregisterReceiver(rec)
                } catch (_: IllegalArgumentException) {
                }
            }
            syncReceiver?.let { rec ->
                try {
                    activity.unregisterReceiver(rec)
                } catch (_: IllegalArgumentException) {
                }
            }
        }
        usbReceiver = null
        syncReceiver = null
        engine?.close()
        engine = null
        hostActivity = null
    }

    private fun loadInitialConfig(activity: Activity): ModuleConfig {
        val localPrefs = activity.getSharedPreferences(ModuleConfig.PREFS_NAME, Context.MODE_PRIVATE)
        val fromLaunch = activity.intent?.let { ingestIntentConfig(activity, it) }
        if (fromLaunch != null) {
            return fromLaunch
        }
        val fromProvider = refreshConfigFromProvider(activity)
        if (fromProvider != null) {
            return fromProvider
        }
        val fromRemote = runCatching {
            val remote = getRemotePreferences(ModuleConfig.PREFS_NAME)
            if (remote != null && remote.all.isNotEmpty()) {
                ModuleConfig.loadFromPrefs(remote).also { it.saveToPrefs(localPrefs) }
            } else {
                null
            }
        }.getOrNull()
        if (fromRemote != null) {
            return fromRemote
        }
        return ModuleConfig.loadFromPrefs(localPrefs)
    }

    private fun ingestIntentConfig(activity: Activity, intent: Intent): ModuleConfig? {
        val bundle = runCatching { intent.getBundleExtra(ModuleConfig.EXTRA_CONFIG_BUNDLE) }.getOrNull()
            ?: return null
        val parsed = ModuleConfig.fromBundle(bundle)
        parsed.saveToPrefs(activity.getSharedPreferences(ModuleConfig.PREFS_NAME, Context.MODE_PRIVATE))
        return parsed
    }

    private fun refreshConfigFromProvider(activity: Activity): ModuleConfig? {
        val bundle = runCatching {
            activity.contentResolver.call(
                ModuleConfig.CONFIG_URI,
                ModuleConfig.METHOD_GET_CONFIG,
                null,
                null,
            )
        }.getOrNull() ?: return null
        val parsed = ModuleConfig.fromBundle(bundle)
        parsed.saveToPrefs(activity.getSharedPreferences(ModuleConfig.PREFS_NAME, Context.MODE_PRIVATE))
        return parsed
    }

    private fun applyConfigUpdate(activity: Activity, updated: ModuleConfig) {
        val previous = activeConfig
        activeConfig = updated
        if (updated.lunaticFixEnabled && !previous.lunaticFixEnabled) {
            LunaticFixNative.installIfNeeded(activity)
        }
        if (!updated.bridgeEnabled) {
            if (engine != null) {
                log(Log.INFO, TAG, "Built-in bridge server disabled by module settings; closing engine.")
                engine?.close()
                engine = null
            }
        } else if (!previous.bridgeEnabled || !previous.hasSameBridgeSettings(updated)) {
            log(
                Log.INFO,
                TAG,
                "Reloading bridge config: ctrl=${updated.controllerType}, mode=${updated.mode}, host=${updated.host}:${updated.port}",
            )
            startBridgeEngine(activity, updated)
            requestControllerPermissionIfNeeded(activity, updated.controllerType)
        }
        if (activityResumed) {
            applyPhoneNfcState(activity)
        }
    }

    private fun applyPhoneNfcState(activity: Activity) {
        val adapter = nfcAdapter
        val shouldEnable = activityResumed &&
            activeConfig.bridgeEnabled &&
            activeConfig.phoneNfcEnabled &&
            adapter != null &&
            adapter.isEnabled
        if (shouldEnable) {
            if (!nfcReaderEnabled) {
                nfcReaderEnabled = runCatching {
                    adapter!!.enableReaderMode(
                        activity,
                        nfcReaderCallback,
                        PhoneNfcCardReader.READER_FLAGS,
                        null,
                    )
                    true
                }.getOrDefault(false)
            }
        } else {
            disablePhoneNfc(activity)
        }
    }

    private fun disablePhoneNfc(activity: Activity) {
        if (!nfcReaderEnabled) return
        runCatching { nfcAdapter?.disableReaderMode(activity) }
        nfcReaderEnabled = false
    }

    private fun handlePhoneNfcResult(result: PhoneNfcCardReader.ScanResult) {
        when (result) {
            is PhoneNfcCardReader.ScanResult.AimeMifare -> {
                val sent = engine?.triggerNfcAimeScan(result.accessCode20, result.bcd10) == true
                log(Log.INFO, TAG, "In-game NFC Aime scan (${result.accessCode20}) sent=$sent")
                val activity = hostActivity
                if (activity != null) {
                    activeConfig = activeConfig.copy(aimeCode = result.accessCode20)
                    activeConfig.saveToPrefs(
                        activity.getSharedPreferences(ModuleConfig.PREFS_NAME, Context.MODE_PRIVATE),
                    )
                    runCatching {
                        activity.contentResolver.call(
                            ModuleConfig.CONFIG_URI,
                            ModuleConfig.METHOD_SAVE_AIME_CODE,
                            result.accessCode20,
                            null,
                        )
                    }
                }
            }

            is PhoneNfcCardReader.ScanResult.FeliCa -> {
                val sent = engine?.triggerNfcFeliCaScan(result.idm, result.pmm, result.systemCode) == true
                log(Log.INFO, TAG, "In-game NFC FeliCa scan (${AimeCardParser.formatHex(result.idm)}) sent=$sent")
            }

            is PhoneNfcCardReader.ScanResult.UnsupportedMifareChip -> {
                log(Log.WARN, TAG, "NFC MIFARE Classic unsupported on device (UID=${result.uidHex})")
            }

            is PhoneNfcCardReader.ScanResult.UnreadableCard -> {
                log(Log.DEBUG, TAG, "NFC unreadable card: ${result.message}")
            }
        }
    }

    private fun requestControllerPermissionIfNeeded(activity: Activity, controllerType: ControllerType) {
        val usbManager = activity.getSystemService(UsbManager::class.java)
        val dev = when (controllerType) {
            ControllerType.RAINBOW -> UsbIo4Transport.findRainbowDevices(usbManager).firstOrNull()
            ControllerType.ONTROLLER -> UsbOntrollerTransport.findOntrollerWinUsbDevices(usbManager).firstOrNull()
        } ?: return
        if (usbManager.hasPermission(dev)) return

        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_MUTABLE
        } else {
            0
        }
        val intent = Intent(ACTION_USB_PERMISSION).setPackage(activity.packageName)
        val pi = PendingIntent.getBroadcast(activity, 0, intent, flags)
        usbManager.requestPermission(dev, pi)
    }

    private fun matchesControllerDevice(device: UsbDevice, controllerType: ControllerType): Boolean =
        when (controllerType) {
            ControllerType.RAINBOW ->
                device.vendorId == RainbowIo4Protocol.VID && device.productId == RainbowIo4Protocol.PID

            ControllerType.ONTROLLER ->
                device.vendorId == OntrollerProtocol.VID && device.productId == OntrollerProtocol.PID_WINUSB
        }

    private fun isBridgeCompositeDevice(device: InputDevice?): Boolean {
        if (device == null) return false
        val isRainbow = device.vendorId == RainbowIo4Protocol.VID && device.productId == RainbowIo4Protocol.PID
        val isOntroller = device.vendorId == OntrollerProtocol.VID && device.productId == OntrollerProtocol.PID_WINUSB
        return isRainbow || isOntroller
    }

    private fun findMethod(clazz: Class<*>, name: String, vararg paramTypes: Class<*>): Method? {
        var cur: Class<*>? = clazz
        while (cur != null) {
            val found = runCatching { cur.getDeclaredMethod(name, *paramTypes) }.getOrNull()
            if (found != null) return found
            cur = cur.superclass
        }
        return null
    }

    override fun onHotReloading(param: HotReloadingParam): Boolean = false

    companion object {
        private const val TAG = "SagekiRainbowIO4"
        private const val ACTION_USB_PERMISSION = "io.sageki.rainbow.xposed.USB_PERMISSION"
    }
}
