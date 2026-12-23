package com.phonecam

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Process
import kotlin.concurrent.thread

private const val RATE = 48_000
private const val CHUNK = RATE / 50 * 2 // 20 ms of 16-bit mono

/** Passes on the microphone's sound, 48 kHz 16-bit mono, until closed. */
@SuppressLint("MissingPermission") // the caller checks
class Microphone(onSound: (ByteArray) -> Unit) {
    private val record = AudioRecord(MediaRecorder.AudioSource.MIC, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
        maxOf(CHUNK * 4, AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)))
    @Volatile private var open = true
    private val worker: Thread

    init {
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            throw IllegalStateException("the microphone does not work right now")
        }
        record.startRecording()
        worker = thread {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val chunk = ByteArray(CHUNK)
            while (open && record.read(chunk, 0, CHUNK) == CHUNK) onSound(chunk)
        }
    }

    fun close() {
        open = false
        worker.join()
        record.release()
    }
}
