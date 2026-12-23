package com.phonecam

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlin.concurrent.thread

private const val REQUEST_FIRST_START = 0
private const val REQUEST_AGAIN = 1
private const val REQUEST_MAY_BE_BLOCKED = 2

/** Shows how to connect and controls StreamService, which does the work. */
class MainActivity : Activity() {
    private lateinit var lens: LensView
    private lateinit var title: TextView
    private lateinit var detail: TextView
    private lateinit var firstPairButton: View
    private lateinit var allowRows: Map<String, Row> // by permission
    private lateinit var allowCard: Card
    private lateinit var cameraRow: Row
    private lateinit var rateRow: Row
    private lateinit var sizeRow: Row
    private lateinit var cameraCard: Card
    private lateinit var pairRow: Row
    private lateinit var forgetRow: Row
    private lateinit var updateRow: Row

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        StreamService.loadSettings(this)
        lens = LensView(this)
        title = label(26f, Look.TEXT).apply {
            typeface = Look.MEDIUM
            gravity = Gravity.CENTER
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        detail = label(15f, Look.SECOND).apply { gravity = Gravity.CENTER; setPadding(0, 0, 0, dp(12)) }
        firstPairButton = button("Pair with a PC over Wi-Fi", Look.TEXT, Look.INK) { pair() }
        allowRows = mapOf(
            Manifest.permission.CAMERA to "Allow camera",
            Manifest.permission.RECORD_AUDIO to "Allow microphone",
            Manifest.permission.POST_NOTIFICATIONS to "Allow notifications",
            Manifest.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS to "Allow Wi-Fi while locked",
        ).mapValues { (permission, label) -> Row(this, label) { allow(permission) }.apply { title.setTextColor(Look.SIGNAL) } }
        allowCard = Card(this, *allowRows.values.toTypedArray())
        cameraRow = Row(this, "Camera", R.drawable.ic_switch) { StreamService.switchCamera(this) }
        rateRow = Row(this, "Frame rate", R.drawable.ic_choose) { chooseRate() }
        sizeRow = Row(this, "Resolution", R.drawable.ic_choose) { chooseSize() }
        cameraCard = Card(this, cameraRow, rateRow, sizeRow)
        pairRow = Row(this, "Pair another PC") { pair() }
        forgetRow = Row(this, "") { forget() }
        updateRow = Row(this, "Check for updates") { update(updateRow) }
        updateRow.value.text = packageManager.getPackageInfo(packageName, 0).versionName
        val stopButton = button("Stop PhoneCam", null, Look.SECOND) {
            stopService(Intent(this, StreamService::class.java))
            finish()
        }
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(32), dp(20), dp(16))
            fun add(view: View, above: Int) = addView(view, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(above) })
            addView(lens, LinearLayout.LayoutParams(dp(224), dp(224)))
            add(title, 24)
            add(detail, 4)
            add(firstPairButton, 12)
            add(allowCard, 12)
            add(cameraCard, 12)
            add(Card(context, pairRow, forgetRow, updateRow), 12)
            add(stopButton, 12)
        }
        // On tablets and in landscape the rows would become too long to read across.
        val column = FrameLayout(this).apply {
            addView(list, FrameLayout.LayoutParams(minOf(resources.displayMetrics.widthPixels, dp(480)), -2, Gravity.CENTER))
        }
        setContentView(ScrollView(this).apply {
            isFillViewport = true
            fitsSystemWindows = true
            isVerticalScrollBarEnabled = false
            setBackgroundColor(Color.BLACK) // unlit OLED pixels use no power
            addView(column)
        })
        val settings = getSharedPreferences("settings", MODE_PRIVATE)
        if (!settings.getBoolean("asked", false)) { // later only when the user taps the button
            settings.edit().putBoolean("asked", true).apply()
            val missing = listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
                .filterNot { isAllowed(it) }
            if (missing.isEmpty()) askRunLocked() else requestPermissions(missing.toTypedArray(), REQUEST_FIRST_START)
        }
    }

    private fun pair() = startActivity(Intent(this, ScanActivity::class.java))

    private fun forget() {
        AlertDialog.Builder(this)
            .setTitle("Forget all PCs?")
            .setMessage("They can no longer use this phone until you pair them again.")
            .setPositiveButton("Forget") { _, _ ->
                Pairing.clear(this)
                stopService(Intent(this, StreamService::class.java)) // also ends a running connection
                finish()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Opens the download of a newer version; Android itself asks before it installs. */
    private fun update(button: View) {
        button.isEnabled = false
        thread {
            val current = packageManager.getPackageInfo(packageName, 0).versionName!!
            val message = try {
                val latest = findUpdate(current)
                if (latest != null) startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(DOWNLOAD)))
                if (latest != null) "Downloading version $latest. Open the file to install it." else "Version $current is the newest."
            } catch (e: Exception) { // offline, GitHub's limit, or no browser
                Log.w("PhoneCam", "Update check failed", e)
                "Could not check for updates. Is the phone online?"
            }
            runOnUiThread {
                button.isEnabled = true
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun isAllowed(permission: String) = when (permission) {
        Manifest.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS ->
            getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        Manifest.permission.POST_NOTIFICATIONS -> // older versions do not ask
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
        else -> checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    }

    private fun allow(permission: String) {
        if (permission == Manifest.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS) return askRunLocked()
        val mayBeBlocked = !shouldShowRequestPermissionRationale(permission)
        requestPermissions(arrayOf(permission), if (mayBeBlocked) REQUEST_MAY_BE_BLOCKED else REQUEST_AGAIN)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, results: IntArray) {
        if (requestCode == REQUEST_FIRST_START) askRunLocked()
        // Denied twice: Android answers no by itself, and only its settings can still allow it.
        if (requestCode == REQUEST_MAY_BE_BLOCKED && permissions.any { !isAllowed(it) && !shouldShowRequestPermissionRationale(it) }) {
            open(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
        }
    }

    @SuppressLint("BatteryLife") // without it, some phones pause the locked app and Wi-Fi cannot wake it
    private fun askRunLocked() {
        if (!isAllowed(Manifest.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)) open(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
    }

    private fun open(action: String) {
        try {
            startActivity(Intent(action, Uri.parse("package:$packageName")))
        } catch (e: ActivityNotFoundException) { // some phones leave out the battery question
            Log.w("PhoneCam", "This phone has no $action", e)
        }
    }

    override fun onResume() {
        super.onResume()
        allowRows.forEach { (permission, row) -> row.visibility = if (isAllowed(permission)) View.GONE else View.VISIBLE }
        allowCard.hideIfEmpty()
        val hasCamera = isAllowed(Manifest.permission.CAMERA)
        listOf(firstPairButton, cameraCard, pairRow, forgetRow).forEach { it.visibility = if (hasCamera) View.VISIBLE else View.GONE }
        if (!hasCamera) {
            title.text = "The camera is not allowed"
            detail.text = "PhoneCam cannot work without it"
            return
        }
        StreamService.onStatus = { runOnUiThread { show() } }
        show()
        StreamService.start(this)
    }

    override fun onPause() {
        super.onPause()
        StreamService.onStatus = null
    }

    private fun cameraId() = getSystemService(CameraManager::class.java).cameraIdList.getOrNull(StreamService.cameraIndex)

    /** The cameras can be gone for a moment, when Android restarts them after a fault. */
    private fun <T> ifPresent(ask: () -> T?): T? = try {
        ask()
    } catch (e: CameraAccessException) {
        null
    } catch (e: IllegalArgumentException) {
        null
    }

    private fun modes(): ModeList? = ifPresent { cameraId()?.let { CameraModes.of(this, it).list } }

    private fun size(list: ModeList, choice: Mode) =
        list.sizes(choice).run { firstOrNull { it.height <= StreamService.maxLines } ?: last() }

    private fun chooseRate() {
        val list = modes() ?: return
        val choices = list.choices
        choose("Frame rate", choices.map { "${it.rateLabel}, up to ${it.sizeLabel}" }, choices.indexOf(StreamService.choice(list))) {
            StreamService.chooseRate(this, choices[it])
        }
    }

    private fun chooseSize() {
        val list = modes() ?: return
        val choice = StreamService.choice(list) ?: return
        val sizes = list.sizes(choice)
        val labels = sizes.mapIndexed { index, mode ->
            mode.sizeLabel + if (index == 0) " (sharpest)" else if (index == sizes.lastIndex) " (least battery)" else ""
        }
        choose("Resolution", labels, sizes.indexOf(size(list, choice))) {
            // The first one means no limit, so that another camera or rate can use its own largest size.
            StreamService.chooseLines(this, if (it == 0) Int.MAX_VALUE else sizes[it].height)
        }
    }

    private fun choose(title: String, labels: List<String>, current: Int, onChoice: (Int) -> Unit) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setSingleChoiceItems(labels.toTypedArray(), current) { dialog, index ->
                onChoice(index)
                dialog.dismiss()
            }
            .show()
    }

    private fun show() {
        val pcs = Pairing.count(this)
        val status = StreamService.status.split("\n", limit = 2)
        title.text = if (pcs == 0) "Connect your PC" else status[0]
        detail.text = if (pcs == 0) "Open PhoneCam on the PC, then plug in the USB cable or pair over Wi-Fi" else
            status.getOrNull(1) ?: "You can lock the phone, the PC still reaches it"
        lens.open = StreamService.filming
        firstPairButton.visibility = if (pcs == 0) View.VISIBLE else View.GONE
        pairRow.visibility = if (pcs == 0) View.GONE else View.VISIBLE
        forgetRow.visibility = pairRow.visibility
        forgetRow.title.text = if (pcs == 1) "Forget the paired PC" else "Forget $pcs paired PCs"

        val id = ifPresent { cameraId() } ?: return
        val chars = ifPresent { getSystemService(CameraManager::class.java).getCameraCharacteristics(id) } ?: return
        cameraRow.value.text = when (chars.get(CameraCharacteristics.LENS_FACING)) {
            CameraCharacteristics.LENS_FACING_FRONT -> "Front"
            CameraCharacteristics.LENS_FACING_BACK -> "Back"
            else -> "Other"
        } + " ($id)"
        val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
        val aperture = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull()
        lens.engraving = listOfNotNull(focal?.let { "%.1f mm".format(it) }, aperture?.let { "1:%.1f".format(it) }).joinToString("   ")
        val list = modes()
        val choice = list?.let { StreamService.choice(it) }
        rateRow.value.text = choice?.rateLabel ?: "None"
        sizeRow.value.text = if (list == null || choice == null) "None" else size(list, choice).sizeLabel
    }
}
