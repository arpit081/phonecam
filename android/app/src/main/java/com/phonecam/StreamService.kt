package com.phonecam

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.display.DisplayManager
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.OrientationEventListener
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.sqrt

private const val PORT = 8474
private const val ACTION_STOP = "stop"
private const val MESSAGE_FORMAT = 'F'.code // "<codec> <width> <height> <fps>": the frames that follow
private const val MESSAGE_OFFER = 'O'.code // "<width> <height> <fps>": the most this camera will send
private const val MESSAGE_REPORT = 'R'.code // text about the camera for the user
private const val MESSAGE_ERROR = 'E'.code

/**
 * Streams the camera to the PC. A foreground service, so it keeps the camera while the phone is locked.
 *
 * Protocol: the PC sends "<code> <max height>\n", the phone answers "OK3\n" or "ERR <reason>\n".
 * From then on the PC sends "<width> <height> <fps>\n" whenever the needs of its apps change; "0 0 0" turns the camera
 * off. The phone sends messages: 4-byte big-endian length, 1 byte of type, data. Types 0-3 are frames, and the number is
 * the clockwise quarter turns that make the picture upright; the others are the MESSAGE_ constants.
 */
class StreamService : Service() {
    companion object {
        @Volatile var cameraIndex = 0
            private set
        @Volatile private var fps = 30
        @Volatile private var wholeSensor = true
        @Volatile var maxLines = Int.MAX_VALUE // the resolution the user allows
            private set
        @Volatile var status = "Starting"
            private set
        @Volatile var onStatus: (() -> Unit)? = null

        private val signal = Object() // guards and announces changes that need a restart of the camera
        private var version = 0

        private fun changed() = synchronized(signal) { version++; signal.notifyAll() }

        fun start(context: Context) {
            context.startForegroundService(Intent(context, StreamService::class.java))
        }

        private fun settings(context: Context) = context.getSharedPreferences("settings", MODE_PRIVATE)

        fun loadSettings(context: Context) = settings(context).run {
            cameraIndex = getInt("camera", 0)
            fps = getInt("fps", 30)
            wholeSensor = getBoolean("wholeSensor", true)
            maxLines = getInt("maxLines", Int.MAX_VALUE)
        }

        /** Applies the settings at once, also while streaming. */
        private fun apply(context: Context) {
            settings(context).edit().putInt("camera", cameraIndex).putInt("fps", fps)
                .putBoolean("wholeSensor", wholeSensor).putInt("maxLines", maxLines).apply()
            changed()
            onStatus?.invoke()
        }

        fun switchCamera(context: Context) {
            val count = context.getSystemService(CameraManager::class.java).cameraIdList.size
            cameraIndex = (cameraIndex + 1) % count.coerceAtLeast(1)
            apply(context)
        }

        fun chooseRate(context: Context, choice: Mode) {
            fps = choice.fps
            wholeSensor = choice.wholeSensor
            apply(context)
        }

        fun chooseLines(context: Context, lines: Int) {
            maxLines = lines
            apply(context)
        }

        /** The chosen rate and shape, or the nearest that this camera has. */
        fun choice(list: ModeList): Mode? = list.choices.run {
            firstOrNull { it.fps == fps && it.wholeSensor == wholeSensor } ?: lastOrNull { it.fps <= fps } ?: firstOrNull()
        }

        /** ANDROID_ID is random, private to this app, and stays the same when the app is reinstalled. */
        @SuppressLint("HardwareIds")
        fun code(context: Context): String {
            val id = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
            val hash = ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").digest(id.toByteArray())).long
            return hash.mod(100_000_000L).toString().padStart(8, '0')
        }
    }

    private val cameras by lazy { getSystemService(CameraManager::class.java) }
    private val code by lazy { code(this) }
    private val serverThread = Executors.newSingleThreadExecutor()
    private val streamThread = Executors.newSingleThreadExecutor()
    private val server = ServerSocket()
    @Volatile private var client: Socket? = null
    @Volatile private var phoneTurns = 0 // clockwise quarter turns from upright
    private lateinit var orientation: OrientationEventListener
    private lateinit var wakeLock: PowerManager.WakeLock
    private lateinit var wifiLock: WifiManager.WifiLock

    @Suppress("DEPRECATION") // the replacement Wi-Fi mode only works with the screen on
    override fun onCreate() {
        super.onCreate()
        loadSettings(this)
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PhoneCam:stream").apply { setReferenceCounted(false) }
        wifiLock = applicationContext.getSystemService(WifiManager::class.java)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "PhoneCam:stream").apply { setReferenceCounted(false) }

        phoneTurns = (4 - getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).rotation) % 4
        // The motion sensor, not the screen's rotation: a locked screen goes back to portrait.
        orientation = object : OrientationEventListener(this) {
            override fun onOrientationChanged(degrees: Int) {
                // Near a diagonal, or lying flat, keep the last rotation.
                if (degrees != ORIENTATION_UNKNOWN && (degrees + 30) % 90 <= 60) phoneTurns = (degrees + 30) / 90 % 4
            }
        }

        serverThread.execute { serve(server) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
        } else {
            startForeground(1, notification())
        }
        if (intent?.action == ACTION_STOP) stopSelf()
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) = stopSelf() // swiped away from recent apps

    override fun onDestroy() {
        super.onDestroy()
        server.close()
        closeClient()
        serverThread.shutdown()
        streamThread.shutdown()
        setAwake(false)
        showStatus("Stopped. Close and reopen the app to start again.")
    }

    override fun onBind(intent: Intent?) = null

    private fun notification(): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("stream", "Streaming", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(
            this, 0, Intent(this, StreamService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, "stream")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("PhoneCam is on")
            .setContentText("Your PC can use the camera, also while the phone is locked")
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .setOngoing(true)
            .build()
    }

    /** Everything that costs power besides the camera itself is only on while an app on the PC shows the picture. */
    @SuppressLint("WakelockTimeout") // the PC decides how long
    private fun setAwake(awake: Boolean, overWifi: Boolean = false) {
        if (awake) {
            wakeLock.acquire()
            if (overWifi) wifiLock.acquire()
            orientation.enable()
        } else {
            orientation.disable()
            wifiLock.release()
            wakeLock.release()
        }
    }

    // Socket.close() may touch the network, which Android forbids on the main thread.
    private fun closeClient() {
        val socket = client ?: return
        Thread { socket.close() }.start()
    }

    private fun showStatus(text: String) {
        status = text
        onStatus?.invoke()
    }

    private fun serve(server: ServerSocket) {
        try {
            server.reuseAddress = true
            server.bind(InetSocketAddress(PORT))
            showStatus("Waiting for the PC")
            while (true) {
                val socket = server.accept()
                val maxHeight = try {
                    checkCode(socket)
                } catch (e: IOException) {
                    null
                }
                if (maxHeight == null) {
                    socket.close()
                    continue
                }
                // The newest PC wins: after a Wi-Fi drop the old connection can look alive for minutes.
                client?.close()
                client = socket
                if (server.isClosed) {
                    socket.close()
                    return
                }
                streamThread.execute { socket.use { handle(it, maxHeight) } }
            }
        } catch (e: IOException) {
            if (!server.isClosed) showStatus("Network error: ${e.message}")
        } finally {
            server.close()
        }
    }

    /** Returns the requested maximum height, or null if the code is wrong. */
    private fun checkCode(socket: Socket): Int? {
        socket.soTimeout = 5000
        socket.tcpNoDelay = true
        val request = readLine(socket.getInputStream()).split(" ")
        if (request[0] != code) {
            Thread.sleep(1000) // one check at a time, so this makes guessing the code impractical
            socket.getOutputStream().write("ERR wrong code\n".toByteArray())
            return null
        }
        return request.getOrNull(1)?.toIntOrNull() ?: Int.MAX_VALUE
    }

    private fun handle(socket: Socket, maxHeight: Int) {
        val status = try {
            Session(socket, maxHeight).run()
        } catch (e: IOException) {
            "PC disconnected. Waiting for the PC"
        } catch (e: Exception) {
            Log.e("PhoneCam", "Streaming failed", e)
            "Camera error: ${e.message}"
        }
        if (!server.isClosed) showStatus(status)
    }

    private fun readLine(input: InputStream): String {
        val line = StringBuilder()
        while (line.length < 32) {
            val c = input.read()
            if (c < 0 || c == '\n'.code) break
            line.append(c.toChar())
        }
        return line.toString()
    }

    /** An open camera; opens in the background so the encoder can be prepared meanwhile. */
    @SuppressLint("MissingPermission") // MainActivity starts this service only with the permission
    private inner class Camera(val id: String) {
        private val opened = CompletableFuture<CameraDevice>()
        private val failure = CompletableFuture<String>()

        init {
            cameras.openCamera(id, mainExecutor, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (!opened.complete(camera)) camera.close()
                }
                override fun onDisconnected(camera: CameraDevice) = fail(camera, "another app took the camera")
                override fun onError(camera: CameraDevice, error: Int) = fail(camera, "camera error $error")
                private fun fail(camera: CameraDevice, reason: String) {
                    failure.complete(reason)
                    if (opened.completeExceptionally(IllegalStateException(reason))) camera.close()
                }
            })
        }

        fun device(): CameraDevice = opened.get(5, TimeUnit.SECONDS)

        fun check() {
            if (failure.isDone) throw IllegalStateException(failure.join())
        }

        fun close() {
            opened.cancel(true) // no effect once opened; otherwise a late onOpened closes the camera
            if (!opened.isCompletedExceptionally) opened.join().close()
        }
    }

    /** One PC connection. Runs on streamThread; a second thread reads what the PC wants. */
    private inner class Session(private val socket: Socket, private val maxHeight: Int) {
        private val out = socket.getOutputStream()
        @Volatile private var want = Want(0, 0, 0)
        private var camera: Camera? = null
        private var encoder: MediaCodec? = null
        private var session: CameraCaptureSession? = null
        private var mode: Mode? = null
        private var message = ByteArray(1 shl 16)

        fun run(): Nothing {
            out.write("OK3\n".toByteArray())
            socket.soTimeout = 0 // the PC is silent while nothing changes
            thread { readWants() }
            try {
                stream()
            } catch (e: IOException) {
                throw e
            } catch (e: Exception) {
                send(MESSAGE_ERROR, e.message ?: e.javaClass.simpleName)
                throw e
            } finally {
                stopEncoder()
                camera?.close()
                setAwake(false)
            }
        }

        private fun readWants() {
            try {
                while (true) {
                    val (width, height, fps) = readLine(socket.getInputStream()).split(" ").map { it.toInt() }
                    want = Want(width, height, fps)
                    changed()
                }
            } catch (e: Exception) { // disconnected, or not our protocol
                socket.close()
                changed()
            }
        }

        private fun stream(): Nothing {
            var seen = -1
            var offered: Mode? = null
            var reported = ""
            while (true) {
                val current = synchronized(signal) {
                    while (camera == null && version == seen && !socket.isClosed) signal.wait()
                    version
                }
                if (socket.isClosed) throw IOException("disconnected")
                if (current != seen) {
                    seen = current
                    val id = cameras.cameraIdList.getOrNull(cameraIndex) ?: throw IllegalStateException("no camera")
                    val modes = CameraModes.of(this@StreamService, id)
                    val choice = choice(modes.list) ?: throw IllegalStateException("camera $id has no usable video mode")
                    val lines = minOf(maxHeight, maxLines)
                    val most = modes.list.pick(choice, Want(Int.MAX_VALUE, Int.MAX_VALUE, choice.fps), lines)
                    if (id != reported) {
                        reported = id
                        send(MESSAGE_REPORT, "Camera $id: " +
                            modes.list.choices.joinToString { "${it.width}x${it.height} at ${it.fps}" } + " (${modes.report})")
                    }
                    if (most != offered) {
                        offered = most
                        send(MESSAGE_OFFER, "${most.width} ${most.height} ${most.fps}")
                    }
                    val wanted = want
                    if (wanted.fps <= 0) turnOff() else show(id, modes, modes.list.pick(choice, wanted, lines))
                }
                if (camera != null) sendFrame()
            }
        }

        private fun turnOff() {
            stopEncoder()
            camera?.close()
            camera = null
            setAwake(false)
            showStatus("Connected. The camera is off until an app on the PC uses it.")
        }

        private fun show(id: String, modes: CameraModes, next: Mode) {
            if (camera?.id == id && mode == next) return
            setAwake(true, overWifi = !socket.inetAddress.isLoopbackAddress) // USB arrives from the phone itself
            stopEncoder()
            if (camera?.id != id) {
                camera?.close()
                camera = Camera(id)
            }
            try {
                start(camera!!, modes, next)
            } catch (e: Exception) {
                camera!!.check() // another app took the camera: not the mode's fault
                if (e is IOException || next.fps == 30) throw e
                Log.w("PhoneCam", "${next.sizeLabel}, ${next.rateLabel} does not work on this phone", e)
                modes.list.remove(next)
                stopEncoder()
                camera?.close()
                camera = null
                changed() // choose again without it
                return
            }
            mode = next
            showStatus("Streaming ${next.width}x${next.height}, ${next.fps} fps")
        }

        private fun stopEncoder() {
            try {
                session?.stopRepeating() // before its target disappears
            } catch (e: Exception) { // the camera is already gone
                Log.w("PhoneCam", "Could not stop the camera cleanly", e)
            }
            session = null
            encoder?.release()
            encoder = null
            mode = null
        }

        private fun start(camera: Camera, modes: CameraModes, mode: Mode) {
            val (name, mime) = modes.encoder(mode)!!
            val codec = MediaCodec.createByCodecName(name)
            encoder = codec
            val pixels = mode.width * mode.height
            val bitrate = (pixels * 8 * sqrt(mode.fps / 30.0)).toInt().coerceAtLeast(4_000_000)
            codec.configure(MediaFormat.createVideoFormat(mime, mode.width, mode.height).apply {
                setInteger(MediaFormat.KEY_FRAME_RATE, mode.fps)
                setInteger(MediaFormat.KEY_OPERATING_RATE, mode.fps) // no faster, so no hotter, than needed
                setInteger(MediaFormat.KEY_BIT_RATE,
                    codec.codecInfo.getCapabilitiesForType(mime).videoCapabilities!!.bitrateRange.clamp(bitrate))
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            }, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = codec.createInputSurface()
            codec.start()

            val device = camera.device()
            val request = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(surface)
                // Electronic stabilization crops the sensor.
                set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
                modes.aeRange(mode)?.let { set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
            }.build()
            val configured = CompletableFuture<CameraCaptureSession>()
            device.createCaptureSession(SessionConfiguration(
                if (mode.highSpeed) SessionConfiguration.SESSION_HIGH_SPEED else SessionConfiguration.SESSION_REGULAR,
                listOf(OutputConfiguration(surface)), mainExecutor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) { configured.complete(session) }
                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        configured.completeExceptionally(IllegalStateException("camera rejected ${mode.sizeLabel}, ${mode.rateLabel}"))
                    }
                }).apply { sessionParameters = request })
            val session = configured.get(5, TimeUnit.SECONDS)
            this.session = session
            if (session is CameraConstrainedHighSpeedCaptureSession) {
                session.setRepeatingBurst(session.createHighSpeedRequestList(request), null, null)
            } else {
                session.setRepeatingRequest(request, null, null)
            }
            val codecName = if (mime == MediaFormat.MIMETYPE_VIDEO_HEVC) "hevc" else "h264"
            send(MESSAGE_FORMAT, "$codecName ${mode.width} ${mode.height} ${mode.fps}")
            chars = modes.chars
            configSize = 0
        }

        private lateinit var chars: CameraCharacteristics
        private val info = MediaCodec.BufferInfo()
        private var configSize = 0 // codec setup data waiting in message, sent together with the first frame

        private fun sendFrame() {
            camera!!.check()
            val codec = encoder!!
            val index = codec.dequeueOutputBuffer(info, 100_000)
            if (index < 0) return
            val start = 5 + configSize
            if (message.size < start + info.size) message = message.copyOf((start + info.size) * 2)
            codec.getOutputBuffer(index)!!.get(message, start, info.size) // already positioned at the data
            codec.releaseOutputBuffer(index, false)
            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                configSize += info.size
                return
            }
            sendMessage(quarterTurns(chars), configSize + info.size)
            configSize = 0
        }

        private fun send(type: Int, text: String) {
            val data = text.toByteArray()
            if (message.size < 5 + data.size) message = ByteArray(5 + data.size)
            data.copyInto(message, 5)
            sendMessage(type, data.size)
        }

        // One write per message, so the radio sends full packets.
        private fun sendMessage(type: Int, size: Int) {
            ByteBuffer.wrap(message).putInt(size).put(type.toByte())
            out.write(message, 0, 5 + size)
        }
    }

    private fun quarterTurns(chars: CameraCharacteristics): Int {
        val sensor = chars[CameraCharacteristics.SENSOR_ORIENTATION]!! / 90
        val front = chars[CameraCharacteristics.LENS_FACING] == CameraCharacteristics.LENS_FACING_FRONT
        return (if (front) sensor - phoneTurns + 4 else sensor + phoneTurns) % 4
    }
}
