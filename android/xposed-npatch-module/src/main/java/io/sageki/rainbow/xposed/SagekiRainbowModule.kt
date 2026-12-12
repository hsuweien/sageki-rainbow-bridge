package io.sageki.rainbow.xposed

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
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
import io.sageki.rainbow.core.BridgeOptions
import io.sageki.rainbow.core.CardButtonMode
import io.sageki.rainbow.core.MagekiConfig
import io.sageki.rainbow.core.MagekiMode
import io.sageki.rainbow.core.MagekiProtocol
import io.sageki.rainbow.core.RainbowBridgeEngine
import io.sageki.rainbow.core.RainbowIo4Protocol
import io.sageki.rainbow.core.UsbIo4Transport

/**
 * Pure-Kotlin LSPosed API 102 / NPatch module for SaGEKI (jp.anontokyo.SaGEKI).
 *
 * Runs inside the SaGEKI process, reads Rainbow-ONGEKI-2 IO4 HID via Android UsbManager,
 * forwards state diffs to SaGEKI's built-in MagekiControllerService over 127.0.0.1,
 * and suppresses composite keyboard/gamepad InputEvents emitted by the same VID/PID.
 */
class SagekiRainbowModule : XposedModule() {

    private var targetProcess = false
    private var installed = false

    private var hostActivity: Activity? = null
    private var engine: RainbowBridgeEngine? = null
    private var usbReceiver: BroadcastReceiver? = null

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        targetProcess = !param.isSystemServer && param.processName == TARGET_PACKAGE
    }

    override fun onPackageReady(param: PackageReadyParam) {
        if (!targetProcess || installed || param.packageName != TARGET_PACKAGE) return
        try {
            val activityClass = param.classLoader.loadClass("com.unity3d.player.UnityPlayerActivity")

            hook(activityClass.getDeclaredMethod("onCreate", Bundle::class.java)).intercept { chain ->
                val result = chain.proceed()
                val activity = chain.thisObject as? Activity
                if (activity != null) {
                    startForActivity(activity)
                    LunaticFixNative.installIfNeeded(activity)
                }
                result
            }

            hook(activityClass.getDeclaredMethod("onResume")).intercept { chain ->
                val result = chain.proceed()
                val activity = chain.thisObject as? Activity
                if (activity != null && activity === hostActivity) {
                    requestRainbowPermissionIfNeeded(activity)
                    engine?.onDeviceAttachedOrPermitted(null)
                }
                result
            }

            hook(activityClass.getDeclaredMethod("onDestroy")).intercept { chain ->
                if (chain.thisObject === hostActivity) {
                    stopForActivity()
                }
                chain.proceed()
            }

            hook(activityClass.getDeclaredMethod("dispatchKeyEvent", KeyEvent::class.java)).intercept { chain ->
                val event = chain.getArg(0) as? KeyEvent
                if (chain.thisObject === hostActivity && isRainbowCompositeDevice(event?.device)) {
                    return@intercept true
                }
                chain.proceed()
            }

            hook(Activity::class.java.getDeclaredMethod("dispatchGenericMotionEvent", MotionEvent::class.java)).intercept { chain ->
                val event = chain.getArg(0) as? MotionEvent
                if (chain.thisObject === hostActivity && isRainbowCompositeDevice(event?.device)) {
                    return@intercept true
                }
                chain.proceed()
            }

            installed = true
            log(Log.INFO, TAG, "API 102 Rainbow IO4 module ready for $TARGET_PACKAGE")
        } catch (t: Throwable) {
            log(Log.ERROR, TAG, "Failed to install SaGEKI activity hooks", t)
        }
    }

    private fun startForActivity(activity: Activity) {
        stopForActivity()
        hostActivity = activity

        val prefs = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val mode = if (prefs.getString("mode", "TCP") == "UDP") MagekiMode.UDP else MagekiMode.TCP
        val host = prefs.getString("host", "127.0.0.1")?.takeIf { it.isNotBlank() } ?: "127.0.0.1"
        val port = prefs.getInt("port", MagekiProtocol.DEFAULT_PORT).coerceIn(1, 65535)
        val led = prefs.getBoolean("led_enabled", true)
        val invert = prefs.getBoolean("invert_lever", false)
        val aimeCode = prefs.getString("aime_code", "") ?: ""
        val cardButton = runCatching {
            CardButtonMode.valueOf(prefs.getString("card_button", CardButtonMode.COIN_OR_SERVICE.name)!!)
        }.getOrDefault(CardButtonMode.COIN_OR_SERVICE)

        val usbManager = activity.getSystemService(UsbManager::class.java)
        val bridge = RainbowBridgeEngine(
            usbManager,
            BridgeOptions(
                mageki = MagekiConfig(mode, host, port),
                ledEnabled = led,
                invertLever = invert,
                aimeAccessCode = aimeCode,
                cardButtonMode = cardButton,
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

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val device: UsbDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                }
                when (intent.action) {
                    ACTION_USB_PERMISSION -> {
                        if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                            engine?.onDeviceAttachedOrPermitted(device)
                        }
                    }

                    UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                        if (device != null &&
                            device.vendorId == RainbowIo4Protocol.VID &&
                            device.productId == RainbowIo4Protocol.PID
                        ) {
                            requestRainbowPermissionIfNeeded(activity)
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

        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            activity.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            activity.registerReceiver(receiver, filter)
        }
        usbReceiver = receiver

        bridge.start()
        requestRainbowPermissionIfNeeded(activity)
    }

    private fun stopForActivity() {
        val activity = hostActivity
        val receiver = usbReceiver
        if (activity != null && receiver != null) {
            try {
                activity.unregisterReceiver(receiver)
            } catch (_: IllegalArgumentException) {
            }
        }
        usbReceiver = null
        engine?.close()
        engine = null
        hostActivity = null
    }

    private fun requestRainbowPermissionIfNeeded(activity: Activity) {
        val usbManager = activity.getSystemService(UsbManager::class.java)
        val dev = UsbIo4Transport.findRainbowDevices(usbManager).firstOrNull() ?: return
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

    private fun isRainbowCompositeDevice(device: InputDevice?): Boolean {
        if (device == null) return false
        return device.vendorId == RainbowIo4Protocol.VID &&
            device.productId == RainbowIo4Protocol.PID
    }

    override fun onHotReloading(param: HotReloadingParam): Boolean = false

    companion object {
        private const val TAG = "SagekiRainbowIO4"
        private const val TARGET_PACKAGE = "jp.anontokyo.SaGEKI"
        private const val PREFS_NAME = "sageki_rainbow_io4"
        private const val ACTION_USB_PERMISSION = "io.sageki.rainbow.xposed.USB_PERMISSION"
    }
}
