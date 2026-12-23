package com.trulysuite.homescreen

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.provider.Settings
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel
import java.io.File
import java.util.concurrent.Executors

/**
 * Truly Suite Home Screen (the user asked, 2026-10-19): the phone's apps,
 * and Truly Suite All In One's Truly Suite Widgets when it is installed.
 *
 * Channel `truly_home`:
 *   apps {generation} -> {generation, apps?: [{label, package, icon (a PNG
 *   file's path)}]}: apps only when an app came, went or changed since that
 *   generation (the user asked, 2026-10-28: Home was painfully slow while
 *   every icon was drawn and sent again on each return),
 *   launch {package}, appInfo {package},
 *   suiteInstalled, widgets -> {json, active} (All In One's provider),
 *   useWidget {id} / createWidget (asks All In One, then opens it).
 *   here -> Dart: `home` when Home is pressed while this is the home screen.
 */
class MainActivity : FlutterActivity() {
    private val io = Executors.newSingleThreadExecutor()

    /** Usage and All In One's widgets: slow, so never ahead of the apps. */
    private val slow = Executors.newFixedThreadPool(2)
    private var channel: MethodChannel? = null

    /**
     * The installed apps' version: a new process starts a new one, and an
     * app installed, removed, updated, enabled or disabled, or the language
     * changed, moves it on. The home screen asks for the list again only
     * when it moved (the user asked, 2026-10-28).
     */
    @Volatile private var generation = System.currentTimeMillis()
    private var locale = ""
    private val packagesChanged = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            generation++
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val packages = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        val others = IntentFilter().apply {
            addAction(Intent.ACTION_LOCALE_CHANGED)
            addAction(Intent.ACTION_EXTERNAL_APPLICATIONS_AVAILABLE)
            addAction(Intent.ACTION_EXTERNAL_APPLICATIONS_UNAVAILABLE)
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(packagesChanged, packages, Context.RECEIVER_EXPORTED)
                registerReceiver(packagesChanged, others, Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(packagesChanged, packages)
                registerReceiver(packagesChanged, others)
            }
        } catch (_: Exception) {}
    }

    override fun onDestroy() {
        try { unregisterReceiver(packagesChanged) } catch (_: Exception) {}
        super.onDestroy()
    }

    companion object {
        const val SUITE = "org.unifiedhub.android"
        val WIDGETS: Uri = Uri.parse("content://org.unifiedhub.android.widgets/widgets")
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        val ch = MethodChannel(flutterEngine.dartExecutor.binaryMessenger, "truly_home")
        channel = ch
        ch.setMethodCallHandler { call, result ->
            when (call.method) {
                // The app's own folder, for the home screen's cache.
                "filesDir" -> result.success(filesDir.absolutePath)
                "apps" -> {
                    val known = call.argument<Number>("generation")?.toLong()
                    io.execute {
                        val answer = try { appsSince(known) } catch (e: Exception) { mapOf("generation" to 0L) }
                        runOnUiThread { result.success(answer) }
                    }
                }
                "launch" -> result.success(launch(call.argument<String>("package") ?: ""))
                "appInfo" -> {
                    try {
                        startActivity(
                            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.parse("package:${call.argument<String>("package")}"))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    } catch (_: Exception) {}
                    result.success(null)
                }
                "suiteInstalled" -> io.execute {
                    val on = installed(SUITE)
                    runOnUiThread { result.success(on) }
                }
                "widgets" -> slow.execute {
                    val answer = try {
                        contentResolver.query(WIDGETS, null, null, null, null)?.use { c ->
                            if (c.moveToFirst()) mapOf("json" to c.getString(0), "active" to c.getString(1)) else null
                        }
                    } catch (e: Exception) {
                        null
                    }
                    runOnUiThread { result.success(answer) }
                }
                "useWidget" -> result.success(ask("use", call.argument<String>("id") ?: ""))
                "createWidget" -> result.success(ask("create", null))
                // How apps are used (the sorts and automatic Quick Launch Bars).
                // The Truly Suite Widgets among All Apps (2026-10-19).
                "states" -> io.execute {
                    val answer = try { states() } catch (e: Exception) { emptyMap<String, Boolean>() }
                    runOnUiThread { result.success(answer) }
                }
                "torch" -> result.success(torch(call.argument<Boolean>("on") == true))
                "openSettings" -> {
                    open(when (call.argument<String>("which")) {
                        "wifi" -> Settings.ACTION_WIFI_SETTINGS
                        "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
                        "airplane" -> Settings.ACTION_AIRPLANE_MODE_SETTINGS
                        else -> Settings.ACTION_SETTINGS
                    })
                    result.success(null)
                }
                // The phone's default apps, for the default Quick Launch Bars.
                "defaultApps" -> result.success(defaultApps())
                "usageAllowed" -> io.execute {
                    val on = usageAllowed()
                    runOnUiThread { result.success(on) }
                }
                "askUsage" -> {
                    try {
                        startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } catch (_: Exception) {}
                    result.success(null)
                }
                "usage" -> slow.execute {
                    val answer = try { usage() } catch (e: Exception) { null }
                    runOnUiThread { result.success(answer) }
                }
                "editWidget" -> result.success(ask("edit", call.argument<String>("id") ?: ""))
                // The search box's Search the web (the user asked,
                // 2026-11-01): the phone's own web search (the Google app
                // or the browser), else a Google search page.
                "webSearch" -> {
                    val q = call.argument<String>("query") ?: ""
                    val done = try {
                        startActivity(Intent(Intent.ACTION_WEB_SEARCH)
                            .putExtra(android.app.SearchManager.QUERY, q)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        true
                    } catch (_: Exception) {
                        try {
                            startActivity(Intent(Intent.ACTION_VIEW,
                                Uri.parse("https://www.google.com/search?q=" + Uri.encode(q)))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            true
                        } catch (_: Exception) {
                            false
                        }
                    }
                    result.success(done)
                }
                // Android's choice of home screen app.
                "homeSettings" -> {
                    try {
                        startActivity(Intent(Settings.ACTION_HOME_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } catch (_: Exception) {
                        startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                    result.success(null)
                }
                else -> result.notImplemented()
            }
        }
    }

    /** Home pressed while this is the home screen: back to the top. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.hasCategory(Intent.CATEGORY_HOME)) channel?.invokeMethod("home", null)
    }

    /** The flashlight as last set (the torch callback keeps it in step). */
    @Volatile private var torchOn = false
    @Volatile private var torchWatched = false

    private fun open(action: String) {
        try {
            startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    private fun cameraWithFlash(cm: android.hardware.camera2.CameraManager): String? =
        cm.cameraIdList.firstOrNull { id ->
            cm.getCameraCharacteristics(id).get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        }

    private fun states(): Map<String, Boolean> {
        val cm = getSystemService(CAMERA_SERVICE) as android.hardware.camera2.CameraManager
        if (!torchWatched) {
            torchWatched = true
            // Read off the main thread now: the callback still comes on it.
            cm.registerTorchCallback(object : android.hardware.camera2.CameraManager.TorchCallback() {
                override fun onTorchModeChanged(cameraId: String, enabled: Boolean) { torchOn = enabled }
            }, android.os.Handler(mainLooper))
        }
        val wifi = (applicationContext.getSystemService(WIFI_SERVICE) as android.net.wifi.WifiManager).isWifiEnabled
        val bt = (getSystemService(BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager).adapter?.isEnabled == true
        // Read with no permission at all.
        val airplane = Settings.Global.getInt(contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) != 0
        return mapOf("torch" to torchOn, "wifi" to wifi, "bluetooth" to bt, "airplane" to airplane)
    }

    private fun torch(on: Boolean): Boolean = try {
        val cm = getSystemService(CAMERA_SERVICE) as android.hardware.camera2.CameraManager
        val id = cameraWithFlash(cm)
        if (id != null) { cm.setTorchMode(id, on); torchOn = on; true } else false
    } catch (e: Exception) {
        false
    }

    /** The app that answers [intent] by default; null for none, or the chooser. */
    private fun defaultFor(intent: Intent): String? {
        val pkg = packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
            ?.activityInfo?.packageName
        // "android" is the chooser: no default set.
        return pkg?.takeIf { it != "android" }
    }

    /** Phone, SMS, camera and browser, read with no permission. */
    private fun defaultApps(): Map<String, String?> {
        val telecom = getSystemService(TELECOM_SERVICE) as android.telecom.TelecomManager
        val phone = try { telecom.defaultDialerPackage } catch (e: Exception) { null }
            ?: defaultFor(Intent(Intent.ACTION_DIAL))
        val sms = try { android.provider.Telephony.Sms.getDefaultSmsPackage(this) } catch (e: Exception) { null }
            ?: defaultFor(Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:")))
        val camera = defaultFor(Intent(android.provider.MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA))
            ?: defaultFor(Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE))
        val chrome = "com.android.chrome"
        val browser = if (installed(chrome)) chrome
            else defaultFor(Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com")))
        return mapOf("phone" to phone, "sms" to sms, "camera" to camera, "browser" to browser)
    }

    private fun usageAllowed(): Boolean {
        val ops = getSystemService(APP_OPS_SERVICE) as android.app.AppOpsManager
        @Suppress("DEPRECATION")
        val mode = ops.checkOpNoThrow(android.app.AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(), packageName)
        return mode == android.app.AppOpsManager.MODE_ALLOWED
    }

    /**
     * When each app came to the front in the last 7 days, kept between
     * returns: only the events since the last look are read (the user
     * asked, 2026-10-28: reading the whole week on each Home press was slow).
     */
    private val inFront = HashMap<String, ArrayDeque<Long>>()
    private var usageUpTo = 0L

    /** Each app's last use and how often it came to the front in 7 days. */
    @Synchronized
    private fun usage(): Map<String, List<Long>>? {
        if (!usageAllowed()) {
            inFront.clear()
            usageUpTo = 0L
            return null
        }
        val usm = getSystemService(USAGE_STATS_SERVICE) as android.app.usage.UsageStatsManager
        val now = System.currentTimeMillis()
        val week = now - 7L * 24 * 60 * 60 * 1000
        val from = maxOf(week, usageUpTo)
        val events = usm.queryEvents(from, now)
        val e = android.app.usage.UsageEvents.Event()
        while (events.hasNextEvent()) {
            events.getNextEvent(e)
            @Suppress("DEPRECATION")
            if (e.eventType != android.app.usage.UsageEvents.Event.MOVE_TO_FOREGROUND) continue
            // An event on the boundary was counted by the last look.
            if (usageUpTo > 0 && e.timeStamp < usageUpTo) continue
            inFront.getOrPut(e.packageName) { ArrayDeque() }.addLast(e.timeStamp)
        }
        usageUpTo = now
        val out = HashMap<String, List<Long>>()
        val entries = inFront.entries.iterator()
        while (entries.hasNext()) {
            val entry = entries.next()
            val times = entry.value
            while (times.isNotEmpty() && times.first() < week) times.removeFirst()
            if (times.isEmpty()) {
                entries.remove()
                continue
            }
            out[entry.key] = listOf(times.maxOrNull() ?: 0L, times.size.toLong())
        }
        return out
    }

    private fun installed(pkg: String): Boolean = try {
        packageManager.getPackageInfo(pkg, 0)
        true
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    /** Tells All In One what to do as it comes to the front, then opens it. */
    private fun ask(method: String, arg: String?): Boolean = try {
        contentResolver.call(WIDGETS, method, arg, null)
        launch(SUITE)
    } catch (e: Exception) {
        false
    }

    private fun launch(pkg: String): Boolean {
        val intent = packageManager.getLaunchIntentForPackage(pkg) ?: return false
        startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return true
    }

    /**
     * The apps, unless nothing changed since the home screen's [known]
     * generation. Each icon is drawn once per app version and kept as a PNG
     * file (icons/<package>@<version>@<activity>.png), which the home screen
     * reads itself: nothing heavy crosses the channel (the user asked,
     * 2026-10-28).
     */
    private fun appsSince(known: Long?): Map<String, Any?> {
        val now = java.util.Locale.getDefault().toLanguageTag()
        if (now != locale) {
            if (locale.isNotEmpty()) generation++
            locale = now
        }
        val at = generation
        if (known == at) return mapOf("generation" to at)
        return mapOf("generation" to at, "apps" to apps())
    }

    private val iconDir: File by lazy { File(filesDir, "icons").apply { mkdirs() } }

    private fun apps(): List<Map<String, Any?>> {
        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val seen = mutableSetOf<String>()
        val kept = mutableSetOf<String>()
        val out = mutableListOf<Map<String, Any?>>()
        for (info in packageManager.queryIntentActivities(main, 0)) {
            val pkg = info.activityInfo.packageName
            if (pkg == packageName || !seen.add(pkg)) continue
            val version = try { packageManager.getPackageInfo(pkg, 0).lastUpdateTime } catch (e: Exception) { 0L }
            val name = "$pkg@$version@${Integer.toHexString(info.activityInfo.name.hashCode())}.png"
            val file = File(iconDir, name)
            // One saved before this check (Screen Capture's, 2026-12-15) is
            // looked at once and thrown away if it is the stand-in.
            if (file.exists() && checked.add(name) && isStandIn(file)) file.delete()
            if (!file.exists()) {
                try {
                    // Asked while the app is still being installed, Android
                    // answers with its stand-in (the robot on a grid): never
                    // kept, or it would stay until the app's next update (the
                    // SMS app's and Screen Capture's, 2026-12-15). Drawn again
                    // on the next change.
                    val bmp = draw(info.loadIcon(packageManager))
                    if (!bmp.sameAs(standIn)) {
                        val part = File(iconDir, "$name.part")
                        part.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                        if (!part.renameTo(file)) part.delete()
                    }
                    checked += name
                } catch (_: Exception) {}
            }
            kept += name
            out += mapOf(
                "label" to info.loadLabel(packageManager).toString(),
                "package" to pkg,
                "icon" to if (file.exists()) file.absolutePath else null,
            )
        }
        // Icons of apps since removed or updated.
        iconDir.listFiles()?.forEach { if (it.name !in kept) it.delete() }
        return out
    }

    /**
     * Android's own stand-in icon, given for an app it cannot read yet, as
     * drawn here. Compared by its pixels: the drawable Android hands back
     * mid-install is not the same object as defaultActivityIcon, so comparing
     * the drawables (the first try, 2026-12-15) let Screen Capture's through.
     */
    private val standIn: Bitmap by lazy { draw(packageManager.defaultActivityIcon) }

    /** Icon files already looked at by [isStandIn] in this run. */
    private val checked = mutableSetOf<String>()

    private fun isStandIn(file: File): Boolean = try {
        val saved = android.graphics.BitmapFactory.decodeFile(file.absolutePath)
        saved != null && saved.copy(Bitmap.Config.ARGB_8888, false).sameAs(standIn)
    } catch (_: Exception) { false }

    private fun draw(d: android.graphics.drawable.Drawable): Bitmap {
        val size = 144
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        d.setBounds(0, 0, size, size)
        d.draw(canvas)
        return bmp
    }
}
