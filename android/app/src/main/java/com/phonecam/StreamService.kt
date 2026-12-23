package com.phonecam

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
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
import android.media.MediaCodecList
import android.media.MediaFormat
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.util.Log
import android.view.Display
import android.view.OrientationEventListener
import java.io.IOException
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.math.sqrt

private const val PORT = 8474
private const val ACTION_STOP = "stop"
private const val MESSAGE_FORMAT = 'F'.code // "<codec> <width> <height> <fps>": the frames that follow
private const val MESSAGE_OFFER = 'O'.code // "<width> <height> <fps>": the most this camera will send
private const val MESSAGE_REPORT = 'R'.code // text about the camera for the user
private const val MESSAGE_ERROR = 'E'.code
private const val MESSAGE_NOTICE = 'N'.code // text for the user
private const val MESSAGE_RECORDING = 'S'.code // "1" or "0": whether the phone records
private const val MESSAGE_AUDIO = 'A'.code // 48 kHz 16-bit mono sound

private fun bitrate(mode: Mode) = (mode.width * mode.height * 8 * sqrt(mode.fps / 30.0)).toInt().coerceAtLeast(4_000_000)

/**
 * Streams the camera to the PC. A foreground service, so it keeps the camera while the phone is locked.
 *
 * Protocol, inside TLS: the PC sends "PC4 <pairing id> <proof> <max height>\n", the phone answers "OK4 <proof> <name>\n" or
 * "ERR <reason>\n"; see Pairing.kt. Then the PC sends "<width> <height> <fps>\n" whenever the needs of its apps change;
 * "0 0 0" turns the camera off. "mic 1", "mic 0", "rec 1" and "rec 0" switch the microphone and the recording on the phone.
 * To find the phone, the PC sends "PHONECAM? <pairing id>" by UDP to the same port. The phone sends messages: 4-byte big-endian length, 1 byte of type, data. Types 0-3 are frames, and the number is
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
        @Volatile var status = "Starting" // a second line has details
            private set
        @Volatile var filming = false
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
    }

    private val cameras by lazy { getSystemService(CameraManager::class.java) }
    private val encryption by lazy { Encryption() }
    private val finder = DatagramSocket(null)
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
        thread { answerSearches() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val microphone = if (mayHear()) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
            startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or microphone)
        } else {
            startForeground(1, notification())
        }
        if (intent?.action == ACTION_STOP) stopSelf()
        return START_NOT_STICKY
    }

    private fun mayHear() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    override fun onTaskRemoved(rootIntent: Intent?) = stopSelf() // swiped away from recent apps

    override fun onDestroy() {
        super.onDestroy()
        server.close()
        finder.close()
        closeClient()
        serverThread.shutdown()
        streamThread.shutdown()
        setAwake(false)
        showStatus("Stopped\nClose and reopen the app to start again")
    }

    override fun onBind(intent: Intent?) = null

    private fun notification(): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("stream", "Streaming", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(
            this, 0, Intent(this, StreamService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, "stream")
            .setSmallIcon(R.drawable.ic_notification)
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

    private fun showStatus(text: String, on: Boolean = false) {
        status = text
        filming = on
        onStatus?.invoke()
    }

    private fun serve(server: ServerSocket) {
        try {
            server.reuseAddress = true
            server.bind(InetSocketAddress(PORT))
            showStatus("Waiting for the PC")
            while (true) {
                val socket = server.accept()
                val link = try {
                    welcome(socket)
                } catch (e: Exception) { // it left, sent nonsense, or Android's TLS failed
                    Log.w("PhoneCam", "Refused a connection", e)
                    null
                }
                if (link == null) {
                    socket.close()
                    continue
                }
                // The newest PC wins: after a Wi-Fi drop the old connection can look alive for minutes.
                client?.close()
                client = link.socket
                if (server.isClosed) {
                    link.socket.close()
                    return
                }
                streamThread.execute { link.socket.use { handle(link) } }
            }
        } catch (e: IOException) {
            if (!server.isClosed) showStatus("Network error\n${e.message}")
        } finally {
            server.close()
        }
    }

    /** Tells a paired PC that this phone is here, wherever the router has put it. */
    private fun answerSearches() {
        try {
            finder.reuseAddress = true
            finder.bind(InetSocketAddress(PORT))
            val packet = DatagramPacket(ByteArray(64), 64)
            while (true) {
                packet.length = 64
                finder.receive(packet)
                val question = String(packet.data, 0, packet.length)
                val id = question.removePrefix("PHONECAM? ")
                if (id == question || Pairing.secret(this, id) == null) continue
                val answer = "PHONECAM! $id".toByteArray()
                finder.send(DatagramPacket(answer, answer.size, packet.socketAddress))
            }
        } catch (e: IOException) {
            if (!finder.isClosed) Log.w("PhoneCam", "PCs cannot search for this phone", e)
        }
    }

    private class Link(val socket: Socket, val maxHeight: Int, val overWifi: Boolean)

    /** Encrypts the connection and returns it, or null if the PC is not paired. */
    private fun welcome(plain: Socket): Link? {
        plain.soTimeout = 5000
        plain.tcpNoDelay = true
        if (!startsEncrypted(plain)) {
            plain.getOutputStream().write("ERR this PC app is too old, get the new one from github.com/arpit081/phonecam\n".toByteArray())
            return null
        }
        val socket = encryption.wrap(plain)
        val request = readLine(socket.inputStream).split(" ")
        val secret = request.getOrNull(1)?.let { Pairing.secret(this, it) }
        val proof = request.getOrNull(2).orEmpty().toByteArray()
        if (request[0] != "PC4" || secret == null ||
            !MessageDigest.isEqual(proof, pairingProof(secret, "pc", encryption.certificate).toByteArray())) {
            socket.outputStream.write("ERR not paired\n".toByteArray())
            return null
        }
        socket.outputStream.write("OK4 ${pairingProof(secret, "phone", encryption.certificate)} ${Build.MODEL}\n".toByteArray())
        return Link(socket, request.getOrNull(3)?.toIntOrNull() ?: Int.MAX_VALUE, !plain.inetAddress.isLoopbackAddress)
    }

    private fun handle(link: Link) {
        val status = try {
            Session(link.socket, link.maxHeight, link.overWifi).run()
        } catch (e: IOException) {
            "Waiting for the PC\nThe last connection ended"
        } catch (e: Exception) {
            Log.e("PhoneCam", "Streaming failed", e)
            "The camera stopped\n${e.message}"
        }
        if (!server.isClosed) showStatus(status)
    }

    private fun readLine(input: InputStream): String {
        val line = StringBuilder()
        while (line.length < 200) {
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
    private inner class Session(private val socket: Socket, private val maxHeight: Int, private val overWifi: Boolean) {
        private val out = socket.getOutputStream()
        @Volatile private var want = Want(0, 0, 0)
        @Volatile private var wantSound = false
        @Volatile private var wantRecording = false
        private var microphone: Microphone? = null
        @Volatile private var recorder: Recorder? = null
        private var camera: Camera? = null
        private var encoder: MediaCodec? = null
        private var session: CameraCaptureSession? = null
        private var mode: Mode? = null
        private var message = ByteArray(1 shl 16)
        private var format: MediaFormat? = null // of the running encoder, once it is known
        private val sender = Executors.newSingleThreadExecutor() // only while recording
        private val unsent = AtomicInteger()
        private var skipping = false

        fun run(): Nothing {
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
                microphone?.close()
                recorder?.finish()
                stopEncoder()
                sender.shutdown()
                camera?.close()
                setAwake(false)
            }
        }

        private fun readWants() {
            try {
                while (true) {
                    val words = readLine(socket.getInputStream()).split(" ")
                    when (words[0]) {
                        "mic" -> wantSound = words[1] == "1"
                        "rec" -> wantRecording = words[1] == "1"
                        else -> want = Want(words[0].toInt(), words[1].toInt(), words[2].toInt())
                    }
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
                    val chosen = choice(modes.list) ?: throw IllegalStateException("camera $id has no usable video mode")
                    val lines = minOf(maxHeight, maxLines)
                    val most = modes.list.pick(chosen, Want(Int.MAX_VALUE, Int.MAX_VALUE, chosen.fps), lines)
                    if (recorder != null && (!wantRecording || recorder!!.broken || camera?.id != id || mode != most)) stopRecorder()
                    switchMicrophone()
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
                    if (wantRecording) show(id, modes, most)
                    else if (wanted.fps <= 0) turnOff()
                    else show(id, modes, modes.list.pick(chosen, wanted, lines))
                }
                if (camera != null) sendFrame()
            }
        }

        private fun turnOff() {
            stopEncoder()
            camera?.close()
            camera = null
            setAwake(false)
            if (microphone != null) setAwake(true, overWifi)
            showStatus("Connected\nThe camera is off until an app on the PC uses it")
        }

        /** The PC and the recording share it. */
        private fun switchMicrophone() {
            if (wantSound && !mayHear()) {
                wantSound = false
                send(MESSAGE_NOTICE, "Allow the microphone in the PhoneCam app on the phone first")
            }
            val needed = wantSound || wantRecording && mayHear()
            if (needed == (microphone != null)) return
            microphone?.close()
            microphone = null
            if (!needed) return
            setAwake(true, overWifi)
            microphone = try {
                Microphone { sound ->
                    recorder?.addSound(sound)
                    if (wantSound) write(ByteBuffer.allocate(5 + sound.size).putInt(sound.size).put(MESSAGE_AUDIO.toByte()).put(sound).array())
                }
            } catch (e: IllegalStateException) { // a phone call has it
                wantSound = false
                send(MESSAGE_NOTICE, "The microphone does not work right now")
                null
            }
        }

        /** For other threads than streamThread, which notices by itself that the PC left. */
        private fun write(data: ByteArray) {
            try {
                synchronized(out) { out.write(data) }
            } catch (e: IOException) {
                socket.close()
                changed()
            }
        }

        private fun startRecorder() {
            try {
                recorder = Recorder(this@StreamService, format!!, quarterTurns(chars) * 90, microphone != null)
                encoder!!.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
                send(MESSAGE_RECORDING, "1")
                send(MESSAGE_NOTICE, "Recording ${mode!!.sizeLabel} on the phone")
                showStatus("Camera on\n${mode!!.sizeLabel}, ${mode!!.fps} fps, recording", on = true)
            } catch (e: IOException) {
                throw e
            } catch (e: Exception) {
                Log.w("PhoneCam", "Cannot record", e)
                wantRecording = false
                send(MESSAGE_RECORDING, "0")
                send(MESSAGE_NOTICE, "The phone cannot record: ${e.message}")
                changed()
            }
        }

        private fun stopRecorder() {
            val saved = recorder!!.finish()
            recorder = null
            wantRecording = false
            sender.submit { }.get() // so that later messages do not overtake its pictures
            send(MESSAGE_NOTICE, if (saved) "Recording saved on the phone, in Movies/PhoneCam" else "Nothing was recorded")
            send(MESSAGE_RECORDING, "0")
        }

        private fun show(id: String, modes: CameraModes, next: Mode) {
            if (camera?.id == id && mode == next) return
            setAwake(true, overWifi)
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
            showStatus("Camera on\n${next.sizeLabel}, ${next.fps} fps", on = true)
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
            format = null
        }

        private fun bitrate(mode: Mode, encoder: Encoder): Int {
            val codec = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.first { it.name == encoder.name }
            return codec.getCapabilitiesForType(encoder.mime).videoCapabilities!!.bitrateRange.clamp(bitrate(mode))
        }

        private fun start(camera: Camera, modes: CameraModes, mode: Mode) {
            val chosen = modes.encoder(mode)!!
            val mime = chosen.mime
            val codec = MediaCodec.createByCodecName(chosen.name)
            encoder = codec
            codec.configure(MediaFormat.createVideoFormat(mime, mode.width, mode.height).apply {
                setInteger(MediaFormat.KEY_FRAME_RATE, mode.fps)
                setInteger(MediaFormat.KEY_OPERATING_RATE, mode.fps) // no faster, so no hotter, than needed
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate(mode, chosen))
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
            skipping = false
        }

        private lateinit var chars: CameraCharacteristics
        private val info = MediaCodec.BufferInfo()
        private var configSize = 0 // codec setup data waiting in message, sent together with the first frame

        private fun sendFrame() {
            camera!!.check()
            val codec = encoder!!
            if (wantRecording && recorder == null && format != null) startRecorder()
            val index = codec.dequeueOutputBuffer(info, 100_000)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) format = codec.outputFormat
            if (index < 0) return
            val start = 5 + configSize
            if (message.size < start + info.size) message = message.copyOf((start + info.size) * 2)
            val data = codec.getOutputBuffer(index)!! // already positioned at the data
            data.duplicate().get(message, start, info.size)
            val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
            if (!config) recorder?.addPicture(data, info)
            codec.releaseOutputBuffer(index, false)
            if (recorder?.broken == true) changed()
            if (config) {
                configSize += info.size
                return
            }
            val size = configSize + info.size
            configSize = 0
            if (recorder == null) return sendMessage(quarterTurns(chars), size)
            // A slow network must not hold up the recording. The PC then waits for the next picture that needs no earlier one.
            if (unsent.get() > 15) skipping = true
            if (skipping && (unsent.get() > 0 || info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME == 0)) return
            skipping = false
            ByteBuffer.wrap(message).putInt(size).put(quarterTurns(chars).toByte())
            val copy = message.copyOf(5 + size)
            unsent.incrementAndGet()
            sender.execute {
                write(copy)
                unsent.decrementAndGet()
            }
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
            synchronized(out) { out.write(message, 0, 5 + size) }
        }
    }

    private fun quarterTurns(chars: CameraCharacteristics): Int {
        val sensor = chars[CameraCharacteristics.SENSOR_ORIENTATION]!! / 90
        val front = chars[CameraCharacteristics.LENS_FACING] == CameraCharacteristics.LENS_FACING_FRONT
        return (if (front) sensor - phoneTurns + 4 else sensor + phoneTurns) % 4
    }
}
