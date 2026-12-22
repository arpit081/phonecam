package com.phonecam

import kotlin.math.abs

val RATES = listOf(24, 25, 30, 48, 50, 60, 90, 100, 120)

/** What an app on the PC asks for; fps 0 means that no app uses the webcam. */
data class Want(val width: Int, val height: Int, val fps: Int)

/** A size and rate that the camera can film; highSpeed: only through Android's slow-motion interface. */
data class Candidate(val width: Int, val height: Int, val fps: Int, val highSpeed: Boolean)

data class Mode(val width: Int, val height: Int, val fps: Int, val wholeSensor: Boolean, val highSpeed: Boolean) {
    val rateLabel get() = "$fps fps" + if (wholeSensor) ", whole sensor" else ", 16:9 (cuts top and bottom)"
    val sizeLabel get() = "$width x $height"
}

/** The useful video modes of one camera. Plain Kotlin, so that it can be tested with any phone's numbers. */
class ModeList(
    private val sensorWidth: Int,
    private val sensorHeight: Int,
    candidates: List<Candidate>,
    canEncode: (width: Int, height: Int, fps: Int) -> Boolean,
) {
    // Per rate and shape, largest first, and the normal interface before slow motion for the same size.
    @Volatile private var modes: List<Mode> = candidates.mapNotNull { c ->
        val whole = sameShape(c.width, c.height, sensorWidth, sensorHeight)
        val usable = when {
            c.height < 480 -> false
            whole -> c.width * c.height <= 22_000_000 // what the PC's virtual camera holds
            else -> c.width <= 3840 && sameShape(c.width, c.height, 16, 9)
        }
        if (usable && canEncode(c.width, c.height, c.fps)) Mode(c.width, c.height, c.fps, whole, c.highSpeed) else null
    }.sortedWith(compareByDescending<Mode> { it.width * it.height }.thenBy { it.highSpeed })
        .distinctBy { listOf(it.width, it.height, it.fps) }

    /** The largest whole-sensor mode of every rate, and the largest 16:9 one where that has more pixels. */
    val choices: List<Mode>
        get() = RATES.flatMap { fps ->
            val whole = modes.firstOrNull { it.fps == fps && it.wholeSensor }
            val wide = modes.firstOrNull { it.fps == fps && !it.wholeSensor }
            listOfNotNull(whole, wide?.takeIf { whole == null || it.width * it.height > whole.width * whole.height })
        }

    /** The sizes offered for a choice: the largest, then about 4K, 1440, 1080, 720 and 480 lines. */
    fun sizes(choice: Mode): List<Mode> {
        val all = modes.filter { it.fps == choice.fps && it.wholeSensor == choice.wholeSensor }
        return listOf(Int.MAX_VALUE, 2160, 1440, 1080, 720, 480)
            .mapNotNull { lines -> all.firstOrNull { it.height <= lines } }.distinct()
    }

    /** The cheapest mode that still gives the PC app every pixel and frame it asked for, within the limits. */
    fun pick(choice: Mode, want: Want, maxHeight: Int): Mode {
        val allowed = modes.filter {
            it.fps <= choice.fps && it.wholeSensor == choice.wholeSensor && it.width <= choice.width && it.height <= maxHeight
        }
        val fps = allowed.map { it.fps }.filter { it >= want.fps }.minOrNull() ?: choice.fps
        val options = allowed.filter { it.fps == fps }
        return options.lastOrNull { it.width >= want.width || it.height >= want.height }
            ?: options.firstOrNull() ?: sizes(choice).last()
    }

    /** Forgets a mode that the phone listed but could not start. */
    fun remove(mode: Mode) {
        modes = modes - mode
    }

    // 3%: phones round sizes for the encoder, e.g. a 4080x3072 sensor offers 4000x3000.
    private fun sameShape(width: Int, height: Int, otherWidth: Int, otherHeight: Int) =
        abs(width.toDouble() * otherHeight / (height.toDouble() * otherWidth) - 1) < 0.03
}
