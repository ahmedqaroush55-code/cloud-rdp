package com.cloudrdp.security

/**
 * Zero-trust connection security policy enforced per server profile.
 *
 * Defaults strictly require CredSSP / NLA and disallow insecure legacy TLS downgrades.
 */
data class RdpSecurityPolicy(
    val requireNla: Boolean = true,
    val allowLegacyTls: Boolean = false,
    val enforceTofuPinning: Boolean = true,
    val requireBiometricUnlock: Boolean = false,
) {
    init {
        require(requireNla || allowLegacyTls) {
            "Disabling NLA requires explicit opt-in via allowLegacyTls = true."
        }
    }
}
