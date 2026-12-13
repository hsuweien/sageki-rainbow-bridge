package io.sageki.rainbow.xposed

import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import io.sageki.rainbow.core.BridgeOptions
import io.sageki.rainbow.core.CardButtonMode
import io.sageki.rainbow.core.ControllerType
import io.sageki.rainbow.core.MagekiConfig
import io.sageki.rainbow.core.MagekiMode
import io.sageki.rainbow.core.MagekiProtocol

/**
 * Shared module configuration & IPC contract between the NPatch/LSPosed settings UI
 * (`io.sageki.rainbow.xposed`) and the hooked target process (`jp.anontokyo.SaGEKI`).
 *
 * Intentionally avoids `androidx.*` imports so the hooked process classloader never depends on them.
 */
data class ModuleConfig(
    val bridgeEnabled: Boolean = true,
    val controllerType: ControllerType = ControllerType.RAINBOW,
    val mode: MagekiMode = MagekiMode.TCP,
    val host: String = "127.0.0.1",
    val port: Int = MagekiProtocol.DEFAULT_PORT,
    val ledEnabled: Boolean = true,
    val invertLever: Boolean = false,
    val cardButtonMode: CardButtonMode = CardButtonMode.COIN,
    val phoneNfcEnabled: Boolean = true,
    val lunaticFixEnabled: Boolean = true,
    val aimeCode: String = "",
) {

    fun toBundle(): Bundle = Bundle().apply {
        putBoolean(KEY_BRIDGE_ENABLED, bridgeEnabled)
        putString(KEY_CONTROLLER_TYPE, controllerType.name)
        putString(KEY_MODE, mode.name)
        putString(KEY_HOST, host.ifBlank { "127.0.0.1" })
        putInt(KEY_PORT, port.coerceIn(1, 65535))
        putBoolean(KEY_LED_ENABLED, ledEnabled)
        putBoolean(KEY_INVERT_LEVER, invertLever)
        putString(KEY_CARD_BUTTON_MODE, cardButtonMode.name)
        putBoolean(KEY_PHONE_NFC, phoneNfcEnabled)
        putBoolean(KEY_LUNATIC_FIX, lunaticFixEnabled)
        putString(KEY_AIME_CODE, aimeCode.trim())
    }

    fun saveToPrefs(prefs: SharedPreferences) {
        prefs.edit()
            .putBoolean(KEY_BRIDGE_ENABLED, bridgeEnabled)
            .putString(KEY_CONTROLLER_TYPE, controllerType.name)
            .putString(KEY_MODE, mode.name)
            .putString(KEY_HOST, host.trim().ifEmpty { "127.0.0.1" })
            .putInt(KEY_PORT, port.coerceIn(1, 65535))
            .putBoolean(KEY_LED_ENABLED, ledEnabled)
            .putBoolean(KEY_INVERT_LEVER, invertLever)
            .putString(KEY_CARD_BUTTON_MODE, cardButtonMode.name)
            .putBoolean(KEY_PHONE_NFC, phoneNfcEnabled)
            .putBoolean(KEY_LUNATIC_FIX, lunaticFixEnabled)
            .putString(KEY_AIME_CODE, aimeCode.trim())
            .apply()
    }

    fun hasSameBridgeSettings(other: ModuleConfig): Boolean =
        bridgeEnabled == other.bridgeEnabled &&
            controllerType == other.controllerType &&
            mode == other.mode &&
            host == other.host &&
            port == other.port &&
            ledEnabled == other.ledEnabled &&
            invertLever == other.invertLever &&
            cardButtonMode == other.cardButtonMode &&
            aimeCode == other.aimeCode

    fun toBridgeOptions(
        onCardButtonFallback: ((Boolean) -> Unit)? = null,
    ): BridgeOptions = BridgeOptions(
        controllerType = controllerType,
        mageki = MagekiConfig(
            mode = mode,
            host = host.trim().ifEmpty { "127.0.0.1" },
            port = port.coerceIn(1, 65535),
        ),
        ledEnabled = ledEnabled,
        invertLever = invertLever,
        aimeAccessCode = aimeCode.trim(),
        cardButtonMode = cardButtonMode,
        onCardButtonFallback = onCardButtonFallback,
    )

    companion object {
        const val MODULE_PACKAGE = "io.sageki.rainbow.xposed"
        const val TARGET_PACKAGE = "jp.anontokyo.SaGEKI"
        const val PREFS_NAME = "sageki_rainbow_io4"
        const val CONFIG_AUTHORITY = "io.sageki.rainbow.xposed.config"
        val CONFIG_URI: Uri = Uri.parse("content://$CONFIG_AUTHORITY")
        const val METHOD_GET_CONFIG = "getConfig"
        const val METHOD_SAVE_AIME_CODE = "saveAimeCode"
        const val METHOD_SAVE_LUNATIC_STATUS = "saveLunaticStatus"
        const val ACTION_SYNC_CONFIG = "io.sageki.rainbow.xposed.SYNC_CONFIG"
        const val EXTRA_CONFIG_BUNDLE = "sageki_rainbow_config"

        const val KEY_BRIDGE_ENABLED = "bridge_enabled"
        const val KEY_CONTROLLER_TYPE = "controller_type"
        const val KEY_MODE = "mode"
        const val KEY_HOST = "host"
        const val KEY_PORT = "port"
        const val KEY_LED_ENABLED = "led_enabled"
        const val KEY_INVERT_LEVER = "invert_lever"
        const val KEY_CARD_BUTTON_MODE = "card_button"
        const val KEY_PHONE_NFC = "phone_nfc"
        const val KEY_LUNATIC_FIX = "lunatic_fix"
        const val KEY_LUNATIC_STATUS = "lunatic_status"
        const val KEY_AIME_CODE = "aime_code"

        fun fromBundle(bundle: Bundle): ModuleConfig {
            val defaults = ModuleConfig()
            val bridgeEnabled = bundle.getBoolean(KEY_BRIDGE_ENABLED, defaults.bridgeEnabled)
            val ctrl = parseEnum(bundle.getString(KEY_CONTROLLER_TYPE), defaults.controllerType)
            val mode = parseEnum(bundle.getString(KEY_MODE), defaults.mode)
            val host = bundle.getString(KEY_HOST)?.trim()?.ifEmpty { null } ?: defaults.host
            val port = bundle.getInt(KEY_PORT, defaults.port).coerceIn(1, 65535)
            val led = bundle.getBoolean(KEY_LED_ENABLED, defaults.ledEnabled)
            val invert = bundle.getBoolean(KEY_INVERT_LEVER, defaults.invertLever)
            val cardBtn = parseEnum(bundle.getString(KEY_CARD_BUTTON_MODE), defaults.cardButtonMode)
            val phoneNfc = bundle.getBoolean(KEY_PHONE_NFC, defaults.phoneNfcEnabled)
            val lunaticFix = bundle.getBoolean(KEY_LUNATIC_FIX, defaults.lunaticFixEnabled)
            val aimeCode = bundle.getString(KEY_AIME_CODE)?.trim().orEmpty()
            return ModuleConfig(
                bridgeEnabled = bridgeEnabled,
                controllerType = ctrl,
                mode = mode,
                host = host,
                port = port,
                ledEnabled = led,
                invertLever = invert,
                cardButtonMode = cardBtn,
                phoneNfcEnabled = phoneNfc,
                lunaticFixEnabled = lunaticFix,
                aimeCode = aimeCode,
            )
        }

        fun loadFromPrefs(prefs: SharedPreferences): ModuleConfig {
            val defaults = ModuleConfig()
            val bridgeEnabled = prefs.getBoolean(KEY_BRIDGE_ENABLED, defaults.bridgeEnabled)
            val ctrl = parseEnum(prefs.getString(KEY_CONTROLLER_TYPE, null), defaults.controllerType)
            val mode = parseEnum(prefs.getString(KEY_MODE, null), defaults.mode)
            val host = prefs.getString(KEY_HOST, null)?.trim()?.ifEmpty { null } ?: defaults.host
            val port = prefs.getInt(KEY_PORT, defaults.port).coerceIn(1, 65535)
            val led = prefs.getBoolean(KEY_LED_ENABLED, defaults.ledEnabled)
            val invert = prefs.getBoolean(KEY_INVERT_LEVER, defaults.invertLever)
            val cardBtn = parseEnum(prefs.getString(KEY_CARD_BUTTON_MODE, null), defaults.cardButtonMode)
            val phoneNfc = prefs.getBoolean(KEY_PHONE_NFC, defaults.phoneNfcEnabled)
            val lunaticFix = prefs.getBoolean(KEY_LUNATIC_FIX, defaults.lunaticFixEnabled)
            val aimeCode = prefs.getString(KEY_AIME_CODE, null)?.trim().orEmpty()
            return ModuleConfig(
                bridgeEnabled = bridgeEnabled,
                controllerType = ctrl,
                mode = mode,
                host = host,
                port = port,
                ledEnabled = led,
                invertLever = invert,
                cardButtonMode = cardBtn,
                phoneNfcEnabled = phoneNfc,
                lunaticFixEnabled = lunaticFix,
                aimeCode = aimeCode,
            )
        }

        private inline fun <reified T : Enum<T>> parseEnum(raw: String?, fallback: T): T {
            if (raw.isNullOrBlank()) return fallback
            return runCatching { enumValueOf<T>(raw) }.getOrDefault(fallback)
        }
    }
}
