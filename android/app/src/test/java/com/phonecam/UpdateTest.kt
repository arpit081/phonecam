package com.phonecam

import org.junit.Assert.assertEquals
import org.junit.Test

class UpdateTest {
    @Test fun comparesNumbersNotText() = assertEquals(
        listOf(true, true, true, false, false, false),
        listOf("1.1" to "1.0", "v1.10" to "1.9", "2" to "1.9", "1.1" to "1.1", "1.1.0" to "1.1", "1.0" to "1.1")
            .map { (latest, current) -> isNewer(latest, current) })
}
