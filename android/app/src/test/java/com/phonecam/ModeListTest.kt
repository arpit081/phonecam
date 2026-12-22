package com.phonecam

import org.junit.Assert.assertEquals
import org.junit.Test

class ModeListTest {
    private fun at(fps: Int, highSpeed: Boolean, vararg sizes: Pair<Int, Int>) =
        sizes.map { (width, height) -> Candidate(width, height, fps, highSpeed) }

    private val fourToThree = arrayOf(4096 to 3072, 3264 to 2448, 1920 to 1440, 1440 to 1080, 1280 to 960, 640 to 480)
    private val wide = arrayOf(3840 to 2160, 2560 to 1440, 1920 to 1080, 1280 to 720)

    // 4K 60 only as 16:9, 4K 120 only through slow motion
    private val flagship = ModeList(4096, 3072,
        at(30, false, *fourToThree, *wide) + at(60, false, 1440 to 1080, *wide) +
            at(120, true, 3840 to 2160, 1920 to 1080)) { _, _, _ -> true }

    private fun ModeList.describe() = choices.map { "${it.sizeLabel} ${it.fps} ${it.wholeSensor} ${it.highSpeed}" }

    @Test fun flagshipOffersEveryRate() = assertEquals(
        listOf("4096 x 3072 30 true false", "1440 x 1080 60 true false", "3840 x 2160 60 false false", "3840 x 2160 120 false true"),
        flagship.describe())

    @Test fun simplePhoneOffersOnlyWhatItHas() = assertEquals(
        listOf("4000 x 3000 30 true false"),
        ModeList(4080, 3072, at(30, false, 4000 to 3000, 1920 to 1080)) { _, _, _ -> true }.describe())

    @Test fun modesWithoutEncoderAreLeftOut() = assertEquals(
        listOf("1920 x 1440 30 true false", "2560 x 1440 30 false false"),
        ModeList(4096, 3072, at(30, false, *fourToThree, *wide)) { _, height, _ -> height <= 1440 }.describe())

    @Test fun normalInterfaceWinsOverSlowMotion() = assertEquals(
        listOf("3840 x 2160 60 false false"),
        ModeList(4096, 3072, at(60, true, 3840 to 2160) + at(60, false, 3840 to 2160)) { _, _, _ -> true }.describe())

    @Test fun resolutionSteps() {
        assertEquals(listOf("4096 x 3072", "1920 x 1440", "1440 x 1080", "640 x 480"),
            flagship.sizes(flagship.choices[0]).map { it.sizeLabel })
        assertEquals(listOf("3840 x 2160", "1920 x 1080"), flagship.sizes(flagship.choices[3]).map { it.sizeLabel })
    }

    @Test fun picksTheCheapestModeThatIsEnough() {
        val whole = flagship.choices[0]
        val fast = flagship.choices[3]
        val any = Int.MAX_VALUE
        assertEquals("1280 x 960", flagship.pick(whole, Want(1280, 720, 30), any).sizeLabel)
        assertEquals("4096 x 3072", flagship.pick(whole, Want(any, any, 60), any).sizeLabel)
        assertEquals("1440 x 1080", flagship.pick(whole, Want(4096, 3072, 30), 1080).sizeLabel)
        assertEquals(listOf(1920, 120), flagship.pick(fast, Want(1280, 720, 120), any).run { listOf(width, fps) })
        assertEquals(listOf(1280, 30), flagship.pick(fast, Want(1280, 720, 30), any).run { listOf(width, fps) })
        assertEquals("640 x 480", flagship.pick(whole, Want(1280, 720, 30), 100).sizeLabel) // below every size
    }

    @Test fun everyRateFrom24To120() {
        val rates = listOf(24, 25, 30, 48, 50, 60, 90, 100, 120)
        val list = ModeList(4096, 3072, rates.flatMap { at(it, false, 1920 to 1440, 1280 to 960) }) { _, _, _ -> true }
        assertEquals(rates, list.choices.map { it.fps })
        fun rate(chosen: Int, wanted: Int) =
            list.pick(list.choices.first { it.fps == chosen }, Want(1280, 720, wanted), Int.MAX_VALUE).fps
        assertEquals(24, rate(24, 30)) // the choice is a limit
        assertEquals(30, rate(120, 30)) // no faster than the app asks
        assertEquals(60, rate(90, 55))
        assertEquals(90, rate(90, 120))
        // The app wants 30, but this camera only has 24 and 60: rather too fast than too slow.
        val gap = ModeList(4096, 3072, at(24, false, 1920 to 1440) + at(60, false, 1920 to 1440)) { _, _, _ -> true }
        assertEquals(60, gap.pick(gap.choices[1], Want(1920, 1080, 30), Int.MAX_VALUE).fps)
    }

    @Test fun aModeThatFailsIsReplaced() {
        val list = ModeList(4096, 3072, at(120, true, 3840 to 2160, 1920 to 1080)) { _, _, _ -> true }
        list.remove(list.choices[0])
        assertEquals(listOf("1920 x 1080 120 false true"), list.describe())
    }
}
