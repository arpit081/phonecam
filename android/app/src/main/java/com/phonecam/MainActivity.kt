package com.phonecam

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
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
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.net.Inet4Address
import java.net.NetworkInterface
import kotlin.concurrent.thread

private const val REQUEST_FIRST_START = 0
private const val REQUEST_AGAIN = 1
private const val REQUEST_MAY_BE_BLOCKED = 2

/** Shows how to connect and controls StreamService, which does the work. */
class MainActivity : Activity() {
    private lateinit var info: TextView
    private lateinit var switchButton: Button
    private lateinit var rateButton: Button
    private lateinit var sizeButton: Button
    private lateinit var allowButtons: Map<String, Button> // by permission

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        StreamService.loadSettings(this)
        info = TextView(this).apply { textSize = 20f; gravity = Gravity.CENTER }
        switchButton = Button(this).apply { setOnClickListener { StreamService.switchCamera(context) } }
        rateButton = Button(this).apply { setOnClickListener { chooseRate() } }
        sizeButton = Button(this).apply { setOnClickListener { chooseSize() } }
        allowButtons = mapOf(
            Manifest.permission.CAMERA to "Allow camera",
            Manifest.permission.POST_NOTIFICATIONS to "Allow notifications",
            Manifest.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS to "Allow Wi-Fi while locked",
        ).mapValues { (permission, label) ->
            Button(this).apply {
                text = label
                setOnClickListener { allow(permission) }
            }
        }
        val updateButton = Button(this).apply {
            text = "Check for updates"
            setOnClickListener { update(this) }
        }
        val stopButton = Button(this).apply {
            text = "Stop"
            setOnClickListener {
                stopService(Intent(context, StreamService::class.java))
                finish()
            }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            addView(info)
            setBackgroundColor(Color.BLACK) // unlit OLED pixels use no power
            addView(switchButton, LinearLayout.LayoutParams(-2, -2))
            addView(rateButton, LinearLayout.LayoutParams(-2, -2))
            addView(sizeButton, LinearLayout.LayoutParams(-2, -2))
            allowButtons.values.forEach { addView(it, LinearLayout.LayoutParams(-2, -2)) }
            addView(updateButton, LinearLayout.LayoutParams(-2, -2))
            addView(stopButton, LinearLayout.LayoutParams(-2, -2))
        })
        val settings = getSharedPreferences("settings", MODE_PRIVATE)
        if (!settings.getBoolean("asked", false)) { // later only when the user taps the button
            settings.edit().putBoolean("asked", true).apply()
            val missing = listOf(Manifest.permission.CAMERA, Manifest.permission.POST_NOTIFICATIONS).filterNot { isAllowed(it) }
            if (missing.isEmpty()) askRunLocked() else requestPermissions(missing.toTypedArray(), REQUEST_FIRST_START)
        }
    }

    /** Opens the download of a newer version; Android itself asks before it installs. */
    private fun update(button: Button) {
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
        allowButtons.forEach { (permission, button) -> button.visibility = if (isAllowed(permission)) View.GONE else View.VISIBLE }
        val hasCamera = isAllowed(Manifest.permission.CAMERA)
        listOf(switchButton, rateButton, sizeButton).forEach { it.visibility = if (hasCamera) View.VISIBLE else View.GONE }
        if (!hasCamera) {
            info.text = "PhoneCam cannot work without the camera.\nTap the button below to allow it."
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

    private fun modes(): ModeList? =
        getSystemService(CameraManager::class.java).cameraIdList.getOrNull(StreamService.cameraIndex)
            ?.let { CameraModes.of(this, it).list }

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
        val addresses = NetworkInterface.getNetworkInterfaces().toList()
            .flatMap { it.inetAddresses.toList() }
            .filter { it is Inet4Address && it.isSiteLocalAddress }
            .joinToString(" or ") { it.hostAddress!! }
        info.text = "Wi-Fi address: ${addresses.ifEmpty { "not connected" }}\nCode: ${StreamService.code(this)}\n\n" +
            "${StreamService.status}\n\nYou can lock the phone, streaming continues."

        val cameras = getSystemService(CameraManager::class.java)
        val id = cameras.cameraIdList.getOrNull(StreamService.cameraIndex)
        val name = when (id?.let { cameras.getCameraCharacteristics(it)[CameraCharacteristics.LENS_FACING] }) {
            CameraCharacteristics.LENS_FACING_FRONT -> "front"
            CameraCharacteristics.LENS_FACING_BACK -> "back"
            else -> "other"
        }
        switchButton.text = "Camera $id ($name) - tap to switch"
        val list = modes()
        val choice = list?.let { StreamService.choice(it) }
        rateButton.text = choice?.let { "Frame rate: ${it.rateLabel}" } ?: "No video mode"
        sizeButton.text = if (list == null || choice == null) "No resolution" else "Resolution: ${size(list, choice).sizeLabel}"
    }
}
