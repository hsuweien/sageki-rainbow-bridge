package io.sageki.rainbow.xposed

import android.app.Activity
import android.util.Log
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

internal object LunaticFixNative {

    private const val TAG = "SagekiLunaticFix"
    private const val MODULE_PACKAGE = "io.sageki.rainbow.xposed"
    private val APK_PATH_REGEX = Regex("""(/[^"'\s,;:\[\]()]+?\.apk)""")
    private val started = AtomicBoolean(false)

    @JvmStatic
    private external fun nativeInstallAsync()

    fun installIfNeeded(activity: Activity) {
        if (!started.compareAndSet(false, true)) return
        try {
            loadNativeLibraries(activity)
            nativeInstallAsync()
            Log.i(TAG, "Scheduled Lunatic/Re:Master Collab Relay IL2CPP fix")
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to install Lunatic relay native fix (game bridge unaffected)", t)
        }
    }

    private fun loadNativeLibraries(activity: Activity) {
        try {
            System.loadLibrary("shadowhook")
            System.loadLibrary("sageki_lunatic_fix")
            return
        } catch (firstErr: UnsatisfiedLinkError) {
            Log.d(TAG, "System.loadLibrary failed (${firstErr.message}); trying module APK paths")
        }

        val candidates = collectModuleApkPaths(activity)
        var lastError: Throwable? = null
        for (apkPath in candidates) {
            try {
                System.load("$apkPath!/lib/arm64-v8a/libshadowhook.so")
                System.load("$apkPath!/lib/arm64-v8a/libsageki_lunatic_fix.so")
                Log.i(TAG, "Loaded native libraries directly from module APK: $apkPath")
                return
            } catch (t: Throwable) {
                lastError = t
            }
        }
        throw UnsatisfiedLinkError(
            "Unable to load libshadowhook.so / libsageki_lunatic_fix.so from system or $candidates: ${lastError?.message}"
        )
    }

    private fun collectModuleApkPaths(activity: Activity): List<String> {
        val paths = LinkedHashSet<String>()

        runCatching {
            val loc = LunaticFixNative::class.java.protectionDomain?.codeSource?.location
            val path = loc?.path
            if (!path.isNullOrBlank() && path.endsWith(".apk")) {
                paths.add(path)
            }
        }

        runCatching {
            val clText = LunaticFixNative::class.java.classLoader?.toString().orEmpty()
            for (match in APK_PATH_REGEX.findAll(clText)) {
                val p = match.groupValues[1]
                if (File(p).exists()) {
                    paths.add(p)
                }
            }
        }

        runCatching {
            @Suppress("DEPRECATION")
            val appInfo = activity.packageManager.getApplicationInfo(MODULE_PACKAGE, 0)
            if (!appInfo.sourceDir.isNullOrBlank()) {
                paths.add(appInfo.sourceDir)
            }
        }

        return paths.toList()
    }
}
