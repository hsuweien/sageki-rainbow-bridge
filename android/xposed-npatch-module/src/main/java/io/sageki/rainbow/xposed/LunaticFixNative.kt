package io.sageki.rainbow.xposed

import android.app.Activity
import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

internal object LunaticFixNative {

    private const val TAG = "SagekiLunaticFix"
    private const val LIB_DIR_IN_APK = "lib/arm64-v8a/"
    private const val LIB_SHADOWHOOK = "libshadowhook.so"
    private const val LIB_FIX = "libsageki_lunatic_fix.so"
    private const val CACHE_DIR_NAME = "sageki_lunatic_native"
    private val APK_PATH_REGEX = Regex("""(/[^"'\s,;:\[\]()]+?\.apk)""")

    private val started = AtomicBoolean(false)

    @Volatile
    private var nativeLoaded = false

    @Volatile
    private var kotlinState = "not_started"

    @JvmStatic
    private external fun nativeInstallAsync(shadowhookPath: String?)

    @JvmStatic
    private external fun nativeGetStatus(): String

    fun installIfNeeded(activity: Activity) {
        if (!started.compareAndSet(false, true)) return
        val appCtx = activity.applicationContext ?: activity
        kotlinState = "loading"
        try {
            val shadowhookPath = loadNativeLibraries(activity)
            nativeLoaded = true
            kotlinState = "loaded"
            nativeInstallAsync(shadowhookPath)
            Log.i(TAG, "Scheduled Lunatic/Re:Master Collab Relay IL2CPP fix (shadowhook=$shadowhookPath)")
            reportStatusToProvider(appCtx)
            scheduleStatusSync(appCtx)
        } catch (t: Throwable) {
            nativeLoaded = false
            kotlinState = "load_err:${t.javaClass.simpleName}:${t.message}"
            Log.e(TAG, "Failed to install Lunatic relay native fix (game bridge unaffected)", t)
            reportStatusToProvider(appCtx)
        }
    }

    fun getStatus(): String {
        if (!nativeLoaded) {
            return kotlinState
        }
        return runCatching { nativeGetStatus() }
            .getOrElse { "jni_err:${it.javaClass.simpleName}:${it.message}" }
    }

    fun reportStatusToProvider(context: Context) {
        val status = getStatus()
        runCatching {
            context.contentResolver.call(
                ModuleConfig.CONFIG_URI,
                ModuleConfig.METHOD_SAVE_LUNATIC_STATUS,
                status,
                null,
            )
        }
    }

    private fun scheduleStatusSync(appCtx: Context) {
        Thread({
            runCatching {
                Thread.sleep(4000L)
                reportStatusToProvider(appCtx)
                Thread.sleep(8000L)
                reportStatusToProvider(appCtx)
            }
        }, "SagekiLunaticStatusSync").apply {
            isDaemon = true
            start()
        }
    }

    private fun loadNativeLibraries(activity: Activity): String {
        val errors = mutableListOf<String>()

        // Tier 1: Standard system library lookup (LSPosed / system lib dir)
        try {
            runCatching { System.loadLibrary("shadowhook") }
            System.loadLibrary("sageki_lunatic_fix")
            return LIB_SHADOWHOOK
        } catch (t: Throwable) {
            errors.add("sys:${t.message}")
        }

        val extractDir = File(activity.codeCacheDir, CACHE_DIR_NAME)

        // Tier 2: Module APK on disk (NPatch Manager mode / split path)
        val moduleApks = collectModuleApkPaths(activity)
        for (apkPath in moduleApks) {
            // 2a: Direct zip-aligned load inside module APK
            try {
                System.load("$apkPath!/$LIB_DIR_IN_APK$LIB_FIX")
                Log.i(TAG, "Loaded $LIB_FIX directly from APK: $apkPath")
                return "$apkPath!/$LIB_DIR_IN_APK$LIB_SHADOWHOOK"
            } catch (t: Throwable) {
                errors.add("apk_direct($apkPath):${t.message}")
            }

            // 2b: Extract from module APK into app codeCacheDir
            try {
                val pair = extractFromApkFile(apkPath, extractDir)
                if (pair != null) {
                    System.load(pair.second.absolutePath)
                    Log.i(TAG, "Loaded extracted $LIB_FIX from APK: $apkPath")
                    return pair.first.absolutePath
                }
            } catch (t: Throwable) {
                errors.add("apk_extract($apkPath):${t.message}")
            }
        }

        // Tier 3: NPatch --embed mode (module APK embedded inside host APK assets/lspatch/*.apk)
        val hostApk = activity.applicationInfo?.sourceDir
        if (!hostApk.isNullOrBlank()) {
            try {
                val pair = extractFromEmbeddedHostApk(hostApk, extractDir)
                if (pair != null) {
                    System.load(pair.second.absolutePath)
                    Log.i(TAG, "Loaded $LIB_FIX from NPatch embedded APK inside $hostApk")
                    return pair.first.absolutePath
                }
                errors.add("embed:no_matching_apk_entry")
            } catch (t: Throwable) {
                errors.add("embed(${hostApk}):${t.message}")
            }
        }

        throw UnsatisfiedLinkError("Unable to load $LIB_FIX -> ${errors.joinToString(" | ")}")
    }

    private fun collectModuleApkPaths(activity: Activity): List<String> {
        val paths = LinkedHashSet<String>()

        runCatching {
            val loc = LunaticFixNative::class.java.protectionDomain?.codeSource?.location
            val path = loc?.path
            if (!path.isNullOrBlank() && path.endsWith(".apk") && File(path).exists()) {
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
            val appInfo = activity.packageManager.getApplicationInfo(ModuleConfig.MODULE_PACKAGE, 0)
            if (!appInfo.sourceDir.isNullOrBlank() && File(appInfo.sourceDir).exists()) {
                paths.add(appInfo.sourceDir)
            }
        }

        runCatching {
            val lspatchCache = File(activity.cacheDir, "lspatch")
            if (lspatchCache.isDirectory) {
                lspatchCache.walkTopDown().maxDepth(4).forEach { file ->
                    if (file.isFile && file.name.endsWith(".apk")) {
                        paths.add(file.absolutePath)
                    }
                }
            }
        }

        return paths.toList()
    }

    private fun extractFromApkFile(apkPath: String, destDir: File): Pair<File, File>? {
        ZipFile(apkPath).use { zip ->
            val shEntry = zip.getEntry("$LIB_DIR_IN_APK$LIB_SHADOWHOOK") ?: return null
            val fixEntry = zip.getEntry("$LIB_DIR_IN_APK$LIB_FIX") ?: return null
            destDir.mkdirs()
            val shOut = File(destDir, LIB_SHADOWHOOK)
            val fixOut = File(destDir, LIB_FIX)
            zip.getInputStream(shEntry).use { copyToExecutableFile(it, shOut) }
            zip.getInputStream(fixEntry).use { copyToExecutableFile(it, fixOut) }
            return Pair(shOut, fixOut)
        }
    }

    private fun extractFromEmbeddedHostApk(hostApkPath: String, destDir: File): Pair<File, File>? {
        ZipFile(hostApkPath).use { hostZip ->
            val entries = hostZip.entries()
            while (entries.hasMoreElements()) {
                val entry: ZipEntry = entries.nextElement()
                if (!entry.name.startsWith("assets/lspatch/") || !entry.name.endsWith(".apk")) continue

                var wroteShadowHook = false
                var wroteFix = false
                destDir.mkdirs()
                val shOut = File(destDir, LIB_SHADOWHOOK)
                val fixOut = File(destDir, LIB_FIX)

                hostZip.getInputStream(entry).use { embeddedStream ->
                    ZipInputStream(embeddedStream).use { zis ->
                        while (true) {
                            val inner = zis.nextEntry ?: break
                            when (inner.name) {
                                "$LIB_DIR_IN_APK$LIB_SHADOWHOOK" -> {
                                    copyToExecutableFile(zis, shOut)
                                    wroteShadowHook = true
                                }

                                "$LIB_DIR_IN_APK$LIB_FIX" -> {
                                    copyToExecutableFile(zis, fixOut)
                                    wroteFix = true
                                }
                            }
                            zis.closeEntry()
                            if (wroteShadowHook && wroteFix) {
                                return Pair(shOut, fixOut)
                            }
                        }
                    }
                }
            }
        }
        return null
    }

    private fun copyToExecutableFile(input: InputStream, dest: File) {
        val tmp = File(dest.parentFile, "${dest.name}.tmp")
        FileOutputStream(tmp).use { out ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
            }
        }
        tmp.setReadable(true, true)
        tmp.setExecutable(true, true)
        if (dest.exists()) {
            dest.delete()
        }
        if (!tmp.renameTo(dest)) {
            tmp.copyTo(dest, overwrite = true)
            tmp.delete()
            dest.setReadable(true, true)
            dest.setExecutable(true, true)
        }
    }
}
