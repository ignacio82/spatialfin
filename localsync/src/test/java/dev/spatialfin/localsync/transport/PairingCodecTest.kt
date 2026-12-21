package dev.spatialfin.localsync.transport

import dev.spatialfin.localsync.protocol.HotspotSecurityType
import dev.spatialfin.localsync.protocol.LocalSyncProtocol
import dev.spatialfin.localsync.protocol.LocalSyncUnderlay
import dev.spatialfin.localsync.protocol.QrPairingPayload
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingCodecTest {

    @Test
    fun `compact LAN QR round-trips and is much shorter than JSON`() {
        val payload = QrPairingPayload(
            mode = LocalSyncUnderlay.LAN,
            sid = "AbCdEf1234567890",
            ip = "192.168.1.171",
            port = 36123,
            spki = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
            sec = "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB",
        )
        val encoded = PairingCodec.encodeQrPayload(payload)
        assertTrue(encoded.startsWith("sfwt:"))
        assertTrue("Expected compact QR under 140 chars, got ${encoded.length}", encoded.length < 140)

        val decoded = PairingCodec.decodeQrPayload(encoded)
        assertTrue(decoded is QrDecodeResult.Valid)
        assertEquals(payload, (decoded as QrDecodeResult.Valid).payload)
    }

    @Test
    fun `compact Hotspot QR preserves SSID and passphrase with special characters`() {
        val payload = QrPairingPayload(
            mode = LocalSyncUnderlay.HOTSPOT,
            sid = "sess12345678",
            ssid = "AndroidShare|50%off",
            psk = "pass|word%99",
            secType = HotspotSecurityType.WPA2,
            bssid = "aa:bb:cc:dd:ee:ff",
            ip = "192.168.49.1",
            port = 41234,
            spki = "CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC",
            sec = "DDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDD",
        )
        val encoded = PairingCodec.encodeQrPayload(payload)
        val decoded = PairingCodec.decodeQrPayload(encoded)
        assertTrue(decoded is QrDecodeResult.Valid)
        assertEquals(payload, (decoded as QrDecodeResult.Valid).payload)
    }

    @Test
    fun `legacy JSON QR payload remains decodable`() {
        val payload = QrPairingPayload(
            mode = LocalSyncUnderlay.LAN,
            sid = "legacy123456",
            ip = "192.168.1.50",
            port = 40000,
            spki = "EEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEE",
            sec = "FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFF",
        )
        val json = LocalSyncProtocol.json.encodeToString(payload)
        val decoded = PairingCodec.decodeQrPayload(json)
        assertTrue(decoded is QrDecodeResult.Valid)
        assertEquals(payload, (decoded as QrDecodeResult.Valid).payload)
    }
}
