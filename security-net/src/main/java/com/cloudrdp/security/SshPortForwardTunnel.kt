package com.cloudrdp.security

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.schmizz.sshj.DefaultConfig
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.SecurityUtils
import net.schmizz.sshj.connection.channel.direct.LocalPortForwarder
import net.schmizz.sshj.connection.channel.direct.Parameters
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import net.schmizz.sshj.userauth.password.PasswordUtils
import java.io.Closeable
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.security.PublicKey
import java.security.Security
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight built-in SSH local port-forwarding tunnel (`127.0.0.1:<ephemeral_port> -> remoteHost:remotePort`).
 *
 * Authenticates via in-memory PEM private key or password without ever writing key material to disk.
 */
class SshPortForwardTunnel private constructor(
    val localHost: String,
    val localPort: Int,
    private val serverSocket: ServerSocket,
    private val forwarder: LocalPortForwarder,
    private val sshClient: SSHClient,
    private val tunnelScope: CoroutineScope,
) : Closeable {

    private val closed = AtomicBoolean(false)

    val isConnected: Boolean
        get() = !closed.get() && sshClient.isConnected && sshClient.isAuthenticated

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { forwarder.close() }
        runCatching { serverSocket.close() }
        runCatching { sshClient.disconnect() }
        runCatching { sshClient.close() }
        tunnelScope.cancel()
    }

    companion object {
        private val providerInitialized = AtomicBoolean(false)

        private fun ensureBouncyCastleProvider() {
            if (!providerInitialized.compareAndSet(false, true)) return
            runCatching {
                Security.removeProvider("BC")
                SecurityUtils.setRegisterBouncyCastle(true)
                SecurityUtils.isBouncyCastleRegistered()
            }
        }

        suspend fun open(
            tunnelConfig: SshTunnelConfig,
            remoteTargetHost: String,
            remoteTargetPort: Int,
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        ): SshPortForwardTunnel = withContext(ioDispatcher) {
            require(tunnelConfig.sshHost.isNotBlank()) { "SSH bastion host is required." }
            require(tunnelConfig.sshUsername.isNotBlank()) { "SSH username is required." }

            ensureBouncyCastleProvider()

            val sshClient = SSHClient(DefaultConfig())
            sshClient.connectTimeout = 12_000
            sshClient.timeout = 0

            val expectedPin = tunnelConfig.pinnedHostKeySha256.trim()
            sshClient.addHostKeyVerifier(object : HostKeyVerifier {
                override fun verify(hostname: String?, port: Int, key: PublicKey?): Boolean {
                    if (key == null) return false
                    if (expectedPin.isEmpty()) return true
                    val actualFp = runCatching { SecurityUtils.getFingerprint(key) }.getOrNull()
                        ?: return false
                    return actualFp.equals(expectedPin, ignoreCase = true)
                }

                override fun findExistingAlgorithms(
                    hostname: String?,
                    port: Int,
                ): MutableList<String> = mutableListOf()
            })

            var serverSocket: ServerSocket? = null
            try {
                sshClient.connect(tunnelConfig.sshHost.trim(), tunnelConfig.sshPort)

                when (tunnelConfig.authMode) {
                    SshAuthMode.PASSWORD -> {
                        val pwChars = tunnelConfig.sshPassword.toCharArray()
                        try {
                            sshClient.authPassword(tunnelConfig.sshUsername.trim(), pwChars)
                        } finally {
                            pwChars.fill('\u0000')
                        }
                    }

                    SshAuthMode.PRIVATE_KEY -> {
                        require(tunnelConfig.sshPrivateKeyPem.isNotBlank()) {
                            "SSH private key PEM is empty."
                        }
                        val passChars = tunnelConfig.sshKeyPassphrase.toCharArray()
                        try {
                            val keyProvider = if (passChars.isEmpty()) {
                                sshClient.loadKeys(tunnelConfig.sshPrivateKeyPem, null, null)
                            } else {
                                sshClient.loadKeys(
                                    tunnelConfig.sshPrivateKeyPem,
                                    null,
                                    PasswordUtils.createOneOff(passChars),
                                )
                            }
                            sshClient.authPublickey(tunnelConfig.sshUsername.trim(), keyProvider)
                        } finally {
                            passChars.fill('\u0000')
                        }
                    }
                }

                val loopback = InetAddress.getByName("127.0.0.1")
                serverSocket = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(loopback, 0), 16)
                }
                val boundPort = serverSocket.localPort

                val params = Parameters(
                    "127.0.0.1",
                    boundPort,
                    remoteTargetHost.trim(),
                    remoteTargetPort,
                )
                val forwarder = sshClient.newLocalPortForwarder(params, serverSocket)
                val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
                scope.launch {
                    runCatching { forwarder.listen() }
                }

                SshPortForwardTunnel(
                    localHost = "127.0.0.1",
                    localPort = boundPort,
                    serverSocket = serverSocket,
                    forwarder = forwarder,
                    sshClient = sshClient,
                    tunnelScope = scope,
                )
            } catch (t: Throwable) {
                runCatching { serverSocket?.close() }
                runCatching { sshClient.disconnect() }
                runCatching { sshClient.close() }
                throw t
            }
        }
    }
}
