package com.sharedpool.dnstt.core

/**
 * Kotlin surface over the native badvpn udpgw codec bridge
 * (libbadvpn-udpgw-jni.so, built from app/src/main/cpp/udpgw_bridge.c).
 *
 * The real UDP data plane is Go (go-core/udpgw). This bridge is used by the
 * Settings "UDPGW codec self-test" to verify on-device that framing still
 * matches badvpn's reference wire format. It never handles credentials.
 */
object UdpgwNative {
    init {
        System.loadLibrary("badvpn-udpgw-jni")
    }

    private external fun nativeSelfTest(): String

    private external fun nativeEncode(
        flags: Int,
        conid: Int,
        addr: ByteArray,
        port: Int,
        payload: ByteArray,
    ): ByteArray?

    /** Encodes a frame with the native codec; returns null if inputs are invalid. */
    fun encode(flags: Int, conid: Int, addr: ByteArray, port: Int, payload: ByteArray): ByteArray? =
        nativeEncode(flags, conid, addr, port, payload)

    /** Runs the C self-test and cross-checks the encoder from Kotlin. */
    fun selfTest(): Result<String> = runCatching {
        val nativeMessage = nativeSelfTest()
        if (!nativeMessage.startsWith("ok:")) {
            error(nativeMessage)
        }
        // Independent Kotlin-side vector: IPv4 1.2.3.4:443, conid 0x1234, "abc".
        val encoded = encode(
            flags = 0,
            conid = 0x1234,
            addr = byteArrayOf(1, 2, 3, 4),
            port = 443,
            payload = "abc".toByteArray(Charsets.US_ASCII),
        ) ?: error("native encoder returned null for the IPv4 vector")
        val expected = byteArrayOf(
            0x0c, 0x00, 0x00, 0x34, 0x12,
            0x01, 0x02, 0x03, 0x04, 0x01, 0xbb.toByte(),
            'a'.code.toByte(), 'b'.code.toByte(), 'c'.code.toByte(),
        )
        if (!encoded.contentEquals(expected)) {
            error("native encoder produced unexpected IPv4 bytes")
        }
        // Keepalive vector: length=3, flags=1, conid=0.
        val keepalive = encode(
            flags = 1,
            conid = 0,
            addr = ByteArray(4),
            port = 0,
            payload = ByteArray(0),
        )
        // The native encoder only emits a keepalive when addr is absent, so a
        // non-null result with an endpoint must be rejected by design.
        if (keepalive != null) {
            error("native encoder accepted a keepalive with endpoint bytes")
        }
        "$nativeMessage; Kotlin vector ok"
    }
}
