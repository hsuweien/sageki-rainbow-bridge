package io.sageki.rainbow.bridge

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.os.Build
import android.os.Bundle
import io.sageki.rainbow.core.PhoneNfcCardReader
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Invisible, dynamically-enabled Activity that receives system NFC `ACTION_TECH_DISCOVERED`
 * intents while [BridgeForegroundService] is active and Phone NFC scanning is enabled.
 * Reads the card briefly on a worker thread, forwards the scan to the service, and exits
 * without bringing the main UI to the foreground.
 */
class NfcBackgroundScanActivity : Activity() {

    private val handling = AtomicBoolean(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        val tag: Tag? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(NfcAdapter.EXTRA_TAG, Tag::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(NfcAdapter.EXTRA_TAG)
        }
        if (tag == null) {
            finishQuietly()
            return
        }
        if (!handling.compareAndSet(false, true)) return

        Thread({
            try {
                when (val result = PhoneNfcCardReader.readTag(tag)) {
                    is PhoneNfcCardReader.ScanResult.AimeMifare -> {
                        getSharedPreferences("rainbow_bridge_prefs", MODE_PRIVATE)
                            .edit()
                            .putString("aime_code", result.accessCode20)
                            .apply()
                        startService(
                            Intent(this, BridgeForegroundService::class.java).apply {
                                action = BridgeForegroundService.ACTION_NFC_SCAN_AIME
                                putExtra(BridgeForegroundService.EXTRA_AIME_CODE, result.accessCode20)
                                putExtra(BridgeForegroundService.EXTRA_AIME_BCD, result.bcd10)
                            },
                        )
                    }

                    is PhoneNfcCardReader.ScanResult.FeliCa -> {
                        startService(
                            Intent(this, BridgeForegroundService::class.java).apply {
                                action = BridgeForegroundService.ACTION_NFC_SCAN_FELICA
                                putExtra(BridgeForegroundService.EXTRA_FELICA_IDM, result.idm)
                                putExtra(BridgeForegroundService.EXTRA_FELICA_PMM, result.pmm)
                                putExtra(BridgeForegroundService.EXTRA_FELICA_SYSCODE, result.systemCode)
                            },
                        )
                    }

                    is PhoneNfcCardReader.ScanResult.UnsupportedMifareChip,
                    is PhoneNfcCardReader.ScanResult.UnreadableCard,
                    -> Unit
                }
            } finally {
                handling.set(false)
                runOnUiThread {
                    finishQuietly()
                }
            }
        }, "Rainbow-BgNfcScan").apply { isDaemon = true }.start()
    }

    private fun finishQuietly() {
        finish()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    companion object {
        fun setEnabled(context: Context, enabled: Boolean) {
            val appCtx = context.applicationContext
            val pm = appCtx.packageManager
            val component = ComponentName(appCtx, NfcBackgroundScanActivity::class.java)
            val desired = if (enabled) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            }
            if (pm.getComponentEnabledSetting(component) != desired) {
                pm.setComponentEnabledSetting(component, desired, PackageManager.DONT_KILL_APP)
            }
        }
    }
}
