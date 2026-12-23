package com.phonecam

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.provider.MediaStore
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * Saves the video that goes to the PC, with sound, to Movies/PhoneCam on the phone. It films nothing itself: two pictures
 * at once are more than some phones can do, and one of them even lost its cameras for a moment.
 */
class Recorder(private val context: Context, video: MediaFormat, degrees: Int, withSound: Boolean) {
    private val file = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
        put(MediaStore.Video.Media.DISPLAY_NAME, "PhoneCam ${SimpleDateFormat("yyyy-MM-dd HH.mm.ss", Locale.US).format(Date())}.mp4")
        put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
        put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/PhoneCam")
        put(MediaStore.Video.Media.IS_PENDING, 1)
    }) ?: throw IllegalStateException("no room for a recording")
    private val target = context.contentResolver.openFileDescriptor(file, "rw")!!
    private val muxer = MediaMuxer(target.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    private val videoTrack: Int
    private var soundTrack = -1
    private var aac: MediaCodec? = null
    private var first = -1L // time of the first picture, in microseconds
    private var soundTime = 0L

    /** For example when the phone is full. */
    @Volatile var broken = false
        private set

    init {
        muxer.setOrientationHint(degrees)
        videoTrack = muxer.addTrack(video)
        if (withSound) {
            soundTrack = muxer.addTrack(MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 48_000, 1).apply {
                setByteBuffer("csd-0", ByteBuffer.wrap(byteArrayOf(0x11, 0x88.toByte()))) // AAC-LC, 48 kHz, mono
            })
            aac = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                configure(MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 48_000, 1).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                }, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                start()
            }
        }
        muxer.start()
    }

    @Synchronized fun addPicture(data: ByteBuffer, info: MediaCodec.BufferInfo) {
        if (first < 0) {
            if (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME == 0) return
            first = info.presentationTimeUs
        }
        write(videoTrack, data, info)
    }

    /** 48 kHz 16-bit mono, just heard. */
    @Synchronized fun addSound(sound: ByteArray) {
        val aac = aac ?: return
        val length = sound.size * 1_000_000L / 96_000
        val start = System.nanoTime() / 1000 - length
        if (abs(start - soundTime) > 100_000) soundTime = start // counting is smoother than the clock, until sound was lost
        try {
            val input = aac.dequeueInputBuffer(10_000)
            if (input >= 0) {
                aac.getInputBuffer(input)!!.put(sound)
                aac.queueInputBuffer(input, 0, sound.size, soundTime, 0)
            }
            soundTime += length
            val info = MediaCodec.BufferInfo()
            while (true) {
                val output = aac.dequeueOutputBuffer(info, 0)
                if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue
                if (output < 0) return
                val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                if (!config && first in 0..info.presentationTimeUs) write(soundTrack, aac.getOutputBuffer(output)!!, info)
                aac.releaseOutputBuffer(output, false)
            }
        } catch (e: IllegalStateException) {
            broken = true
        }
    }

    private fun write(track: Int, data: ByteBuffer, info: MediaCodec.BufferInfo) {
        if (broken) return
        try {
            muxer.writeSampleData(track, data, MediaCodec.BufferInfo().apply {
                set(info.offset, info.size, info.presentationTimeUs - first, info.flags)
            })
        } catch (e: IllegalStateException) {
            broken = true
        }
    }

    /** Returns whether a usable recording was saved. */
    @Synchronized fun finish(): Boolean {
        val saved = try {
            muxer.stop()
            first >= 0
        } catch (e: IllegalStateException) { // stopped before the first picture, or the phone is full
            false
        }
        muxer.release()
        aac?.release()
        aac = null
        target.close()
        if (saved) {
            context.contentResolver.update(file, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
        } else {
            context.contentResolver.delete(file, null, null)
        }
        return saved
    }
}
