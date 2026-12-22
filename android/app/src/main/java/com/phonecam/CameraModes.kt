package com.phonecam

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.util.Range
import java.util.concurrent.ConcurrentHashMap

data class Encoder(val name: String, val mime: String)

/** Reads what this phone's camera and encoders support. */
class CameraModes private constructor(val chars: CameraCharacteristics) {
    companion object {
        private val cache = ConcurrentHashMap<String, CameraModes>()
        fun of(context: Context, cameraId: String) = cache.getOrPut(cameraId) {
            CameraModes(context.getSystemService(CameraManager::class.java).getCameraCharacteristics(cameraId))
        }
    }

    private val map = chars[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]!!
    private val aeRanges = chars[CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES]!!
    private val codecs = MediaCodecList(MediaCodecList.REGULAR_CODECS)

    val list: ModeList

    /** What Android reports for this camera, to tell a missing feature from a bug. */
    val report: String

    init {
        val normal = map.getOutputSizes(MediaCodec::class.java).flatMap { size ->
            val duration = map.getOutputMinFrameDuration(MediaCodec::class.java, size)
            RATES.filter { fps -> duration <= 1_000_000_000L / (fps - 1) && aeRanges.any { it.upper == fps } }
                .map { Candidate(size.width, size.height, it, false) }
        }
        val slowMotion = map.highSpeedVideoSizes.flatMap { size ->
            RATES.filter { Range(it, it) in map.getHighSpeedVideoFpsRangesFor(size) }
                .map { Candidate(size.width, size.height, it, true) }
        }
        val sensor = chars[CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE]!!
        list = ModeList(sensor.width(), sensor.height(), normal + slowMotion) { width, height, fps ->
            encoder(width, height, fps) != null
        }
        report = "sensor ${sensor.width()}x${sensor.height()}; fps ranges ${aeRanges.joinToString(" ") { "${it.lower}-${it.upper}" }}" +
            "; slow motion " + map.highSpeedVideoSizes.joinToString(" ") { size ->
                "${size.width}x${size.height}@" + map.getHighSpeedVideoFpsRangesFor(size).map { it.upper }.distinct().joinToString("/")
            }.ifEmpty { "none" }
    }

    /** Exposure range for a steady rate. */
    fun aeRange(mode: Mode): Range<Int>? =
        if (mode.highSpeed) Range(mode.fps, mode.fps) else aeRanges.filter { it.upper == mode.fps }.maxByOrNull { it.lower }

    fun encoder(mode: Mode): Encoder? = encoder(mode.width, mode.height, mode.fps)

    private fun encoder(width: Int, height: Int, fps: Int): Encoder? {
        val mimes = listOf(MediaFormat.MIMETYPE_VIDEO_HEVC, MediaFormat.MIMETYPE_VIDEO_AVC)
        fun find(mime: String, rate: Int?): Encoder? {
            val format = MediaFormat.createVideoFormat(mime, width, height)
            rate?.let { format.setInteger(MediaFormat.KEY_FRAME_RATE, it) }
            return codecs.findEncoderForFormat(format)?.let { Encoder(it, mime) }
        }
        // Encoders often understate their speed, so trust the camera for the fast modes.
        return mimes.firstNotNullOfOrNull { find(it, fps) }
            ?: if (fps > 30) mimes.firstNotNullOfOrNull { find(it, null) } else null
    }
}
