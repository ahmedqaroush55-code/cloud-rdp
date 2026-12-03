package com.cloudrdp.security

import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RdpSecurityPolicyTest {

    @Test
    fun `default policy enforces NLA and TOFU pinning`() {
        val policy = RdpSecurityPolicy()
        assertTrue(policy.requireNla)
        assertFalse(policy.allowLegacyTls)
        assertTrue(policy.enforceTofuPinning)
    }

    @Test
    fun `disabling NLA without explicit allowLegacyTls throws`() {
        assertThrows(IllegalArgumentException::class.java) {
            RdpSecurityPolicy(requireNla = false, allowLegacyTls = false)
        }
    }
}
