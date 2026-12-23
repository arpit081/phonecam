package com.phonecam

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Color
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.google.zxing.BinaryBitmap
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader

/** Scans the QR code that the PC app shows. */
class ScanActivity : Activity(), SurfaceHolder.Callback {
    private lateinit var message: TextView
    private val worker = HandlerThread("scan").apply { start() }
    private var camera: CameraDevice? = null
    private lateinit var reader: ImageReader

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        message = label(15f, Look.SECOND).apply {
            text = "On the PC, open PhoneCam and click Pair over Wi-Fi"
            gravity = Gravity.CENTER
        }
        val title = label(26f, Look.TEXT).apply {
            text = "Point at the code on your PC"
            typeface = Look.MEDIUM
            gravity = Gravity.CENTER
        }
        val width = resources.displayMetrics.widthPixels
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            fitsSystemWindows = true
            setBackgroundColor(Color.BLACK)
            addView(FrameLayout(context).apply {
                addView(SurfaceView(context).apply { holder.addCallback(this@ScanActivity) })
                addView(FrameMarks(context))
            }, LinearLayout.LayoutParams(width * 9 / 10, width * 6 / 5)) // the 4:3 camera picture, upright
            addView(title, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(32) })
            addView(message, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(24), dp(4), dp(24), dp(24)) })
        })
    }

    @SuppressLint("MissingPermission") // MainActivity opens this only with the permission
    override fun surfaceCreated(holder: SurfaceHolder) {
        val cameras = getSystemService(CameraManager::class.java)
        val id = cameras.cameraIdList.firstOrNull {
            cameras.getCameraCharacteristics(it)[CameraCharacteristics.LENS_FACING] == CameraCharacteristics.LENS_FACING_BACK
        } ?: cameras.cameraIdList.firstOrNull() ?: return failed()
        val size = cameras.getCameraCharacteristics(id)[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]!!
            .getOutputSizes(ImageFormat.YUV_420_888).filter { it.width * 3 == it.height * 4 && it.width <= 1440 }
            .maxByOrNull { it.width } ?: Size(640, 480)
        holder.setFixedSize(size.width, size.height)
        reader = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 2)
        val handler = Handler(worker.looper)
        reader.setOnImageAvailableListener(::scan, handler)
        cameras.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(device: CameraDevice) {
                camera = device
                val request = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                    addTarget(holder.surface)
                    addTarget(reader.surface)
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                }.build()
                @Suppress("DEPRECATION") // the replacement needs an executor and does the same
                device.createCaptureSession(listOf(holder.surface, reader.surface), object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        session.setRepeatingRequest(request, null, handler)
                    }
                    override fun onConfigureFailed(session: CameraCaptureSession) = failed()
                }, handler)
            }
            override fun onDisconnected(device: CameraDevice) = device.close()
            override fun onError(device: CameraDevice, error: Int) {
                device.close()
                failed()
            }
        }, handler)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        camera?.close()
        camera = null
    }

    override fun onStop() {
        super.onStop()
        finish()
    }

    override fun onDestroy() {
        super.onDestroy()
        worker.quitSafely()
    }

    private fun failed() = runOnUiThread { message.text = "The camera does not work right now. Connect by USB to pair without it" }

    private fun scan(reader: ImageReader) {
        val image = reader.acquireLatestImage() ?: return
        val source = image.use {
            val plane = it.planes[0]
            val data = ByteArray(plane.rowStride * it.height)
            plane.buffer.get(data, 0, minOf(data.size, plane.buffer.remaining()))
            PlanarYUVLuminanceSource(data, plane.rowStride, it.height, 0, 0, it.width, it.height, false)
        }
        val text = try {
            QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source))).text
        } catch (e: ReaderException) { // no code in this picture
            return
        }
        runOnUiThread {
            if (isFinishing) return@runOnUiThread
            if (Pairing.add(this, text)) {
                Toast.makeText(this, "Paired. The PC connects by itself.", Toast.LENGTH_LONG).show()
                finish()
            } else {
                message.text = "This is not a PhoneCam code"
            }
        }
    }
}
