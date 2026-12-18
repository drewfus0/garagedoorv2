package com.garagedoor.v2.enroll

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdoptionProofTest {
    @Test
    fun `proof matches the firmware and web vector`() {
        // Same vector as firmware test_lan_adoption_proof_vector and web/tests/adoptionProof.test.ts.
        assertEquals(
            "044819a0229f6484d0b17c70a0378e65e71ea913e05313ce0cb9c79366f26190",
            AdoptionProof.compute("0123456789abcdef", "9cba9d", "TJ6AhpeuHIZFVGP9gm7bWhzxiB03")
        )
    }

    @Test
    fun `matches rejects another uid, password or device`() {
        val proof = AdoptionProof.compute("0123456789abcdef", "9cba9d", "uid-a")
        assertTrue(AdoptionProof.matches("0123456789abcdef", "9cba9d", "uid-a", proof))
        assertTrue(AdoptionProof.matches("0123456789abcdef", "9cba9d", "uid-a", proof.uppercase()))
        assertFalse(AdoptionProof.matches("0123456789abcdef", "9cba9d", "uid-b", proof))
        assertFalse(AdoptionProof.matches("fedcba9876543210", "9cba9d", "uid-a", proof))
        assertFalse(AdoptionProof.matches("0123456789abcdef", "aaaaaa", "uid-a", proof))
    }

    @Test
    fun `input validation`() {
        assertTrue(AdoptionProof.isValidDeviceId("9cba9d"))
        assertFalse(AdoptionProof.isValidDeviceId("9CBA9D"))
        assertTrue(AdoptionProof.isValidSetupPassword("0123456789abcdef"))
        assertFalse(AdoptionProof.isValidSetupPassword("0123456789abcde"))
    }
}
