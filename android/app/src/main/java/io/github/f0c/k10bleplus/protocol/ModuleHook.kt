package io.github.f0c.k10bleplus.protocol

import java.util.Base64

/**
 * Verbatim 240-byte BLE module RAM boost hook (stub.bin).
 * Loaded into the stock BLE module RAM at 0x29400 via radio UART ROM command (0x07E4),
 * requesting a 15 ms BLE connection interval for smooth ADPCM audio streaming.
 * Completely volatile — power-cycling the radio restores stock module behavior.
 */
object ModuleHook {
    const val ADDRESS: Long = 0x29400L
    const val CRC32: Long = 0x1FE6F42DL

    private const val IMAGE_BASE64 =
        "" +
        "" +
        "" +
        ""

    val image: ByteArray by lazy {
        Base64.getDecoder().decode(IMAGE_BASE64)
    }
}
