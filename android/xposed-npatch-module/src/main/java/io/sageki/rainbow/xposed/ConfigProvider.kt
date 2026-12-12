package io.sageki.rainbow.xposed

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import io.sageki.rainbow.core.MagekiProtocol

/**
 * Exported configuration provider allowing the hooked SaGEKI process to query and update
 * module settings stored in `io.sageki.rainbow.xposed` without root or LSPosed remote prefs.
 */
class ConfigProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return null
        val prefs = ctx.getSharedPreferences(ModuleConfig.PREFS_NAME, Context.MODE_PRIVATE)
        return when (method) {
            ModuleConfig.METHOD_GET_CONFIG -> {
                ModuleConfig.loadFromPrefs(prefs).toBundle()
            }

            ModuleConfig.METHOD_SAVE_AIME_CODE -> {
                val rawCode = arg?.trim()?.takeIf { it.isNotEmpty() }
                    ?: extras?.getString(ModuleConfig.KEY_AIME_CODE)?.trim()
                if (!rawCode.isNullOrEmpty() && MagekiProtocol.parseAimeAccessCode(rawCode) != null) {
                    val normalized = rawCode.filter { it in '0'..'9' }
                    prefs.edit().putString(ModuleConfig.KEY_AIME_CODE, normalized).apply()
                }
                Bundle()
            }

            ModuleConfig.METHOD_SAVE_LUNATIC_STATUS -> {
                val status = arg?.trim().orEmpty()
                if (status.isNotEmpty()) {
                    prefs.edit().putString(ModuleConfig.KEY_LUNATIC_STATUS, status).apply()
                }
                Bundle()
            }

            else -> null
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0
}
