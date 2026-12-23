package com.phonecam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PairingTest {
    private val code = "phonecam:1:" + "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"

    // test_phonecam.py checks the same values: both sides must agree.
    @Test fun matchesThePc() {
        val secret = pairingSecret(code)!!
        assertEquals("630dcd2966c43366", pairingId(secret))
        assertEquals("204cf0018f7c38db58b5f6cc30c8e94c88df4cc05af2ded28d06a2288fc66e18", pairingProof(secret, "pc", "certificate".toByteArray()))
    }

    @Test fun rejectsOtherCodes() = listOf("", "https://example.com", "phonecam:1:", "phonecam:1:AAEC", "phonecam:1:???", "phonecam:2:" + code.drop(11))
        .forEach { assertNull(it, pairingSecret(it)) }
}
