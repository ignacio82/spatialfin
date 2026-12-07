package dev.jdtech.jellyfin.usb.crypto

import dev.jdtech.jellyfin.usb.store.SlabFormatModels
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import java.util.UUID
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UsbVolumeCryptoTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun createKeyStore(dek: ByteArray, unlocked: () -> Boolean = { true }): UsbDeviceKeyStore {
        val keyFile = File(tempFolder.root, UsbDeviceKeyStore.KEY_FILENAME)
        return UsbDeviceKeyStore(
            keyFile = keyFile,
            getDekOrNull = { if (unlocked()) dek.copyOf() else null },
            getOrCreateDek = { dek.copyOf() },
        )
    }

    @Test
    fun `Hybrid ML-KEM-1024 + X25519 keypair seals under DEK and round-trips volume encapsulation`() {
        val dek = ByteArray(32) { (it + 7).toByte() }
        var isUnlocked = true
        val keyStore = createKeyStore(dek) { isUnlocked }

        val pubKeys = keyStore.getOrCreatePublicKeys()
        assertEquals(UsbDeviceKeyStore.MLKEM_PK_BYTES, pubKeys.mlkemPublicKey.size)
        assertEquals(UsbDeviceKeyStore.X25519_PK_BYTES, pubKeys.x25519PublicKey.size)
        assertTrue(keyStore.hasDeviceKeys())

        // Persisted public keys match without regenerating
        assertEquals(pubKeys, keyStore.getExistingPublicKeysOrNull())

        val volumeId = UUID.randomUUID()
        val encap = UsbVolumeCrypto.encapsulateNewVolume(
            publicKeys = pubKeys,
            volumeId = volumeId,
            totalSlabs = 1024,
        )

        // When App Lock is locked (DEK unavailable), decapsulation returns null
        isUnlocked = false
        val lockedResult = keyStore.withDecapsulationKeys { mlkemPriv, x25519Priv ->
            UsbVolumeCrypto.decapsulateVolume(encap.superblock, mlkemPriv, x25519Priv)
        }
        assertNull(lockedResult)

        // When unlocked, decapsulation recovers identical working keys and verifies HMAC-SHA-512
        isUnlocked = true
        val decappedKeys = keyStore.withDecapsulationKeys { mlkemPriv, x25519Priv ->
            UsbVolumeCrypto.decapsulateVolume(encap.superblock, mlkemPriv, x25519Priv)
        }!!

        // Encrypt a 64 KiB data block with encapsulated keys and decrypt with decapsulated keys
        val objId = UUID.randomUUID()
        val payload = ByteArray(12_345) { (it * 17).toByte() }
        val block = ByteArray(SlabFormatModels.PHYSICAL_BLOCK_SIZE)
        UsbVolumeCrypto.encryptDataBlock(
            keys = encap.keys,
            writeEpoch = 1,
            seqInEpoch = 0L,
            objectId = objId,
            logicalChunkIndex = 3L,
            physicalBlockIndex = 99L,
            plaintext = payload,
            plaintextOffset = 0,
            payloadLength = payload.size,
            destBlock64KiB = block,
        )

        val decrypted = UsbVolumeCrypto.decryptDataBlock(
            keys = decappedKeys,
            block64KiB = block,
            expectedObjectId = objId,
            expectedLogicalChunkIndex = 3L,
            expectedPhysicalBlockIndex = 99L,
        )
        assertArrayEquals(payload, decrypted)

        // Key wipe invalidates further cryptographic operations
        encap.keys.wipe()
        decappedKeys.wipe()
        assertTrue(encap.keys.isWiped())
        assertTrue(decappedKeys.isWiped())
    }

    @Test
    fun `tampered superblock ciphertext, AAD, or wrong device key is rejected`() {
        val dek1 = ByteArray(32) { 0x11 }
        val dek2 = ByteArray(32) { 0x22 }
        val ks1 = UsbDeviceKeyStore(File(tempFolder.root, "k1.bin"), { dek1.copyOf() }, { dek1.copyOf() })
        val ks2 = UsbDeviceKeyStore(File(tempFolder.root, "k2.bin"), { dek2.copyOf() }, { dek2.copyOf() })

        val pub1 = ks1.getOrCreatePublicKeys()
        ks2.getOrCreatePublicKeys()

        val encap = UsbVolumeCrypto.encapsulateNewVolume(pub1, UUID.randomUUID(), totalSlabs = 256)

        // Wrong device key must fail GCM tag check
        try {
            ks2.withDecapsulationKeys { mlkemPriv, x25519Priv ->
                UsbVolumeCrypto.decapsulateVolume(encap.superblock, mlkemPriv, x25519Priv)
            }
            fail("Expected decapsulation with wrong device key to fail")
        } catch (_: IOException) {
            // Expected
        }

        // Tampered ML-KEM ciphertext must fail
        val badCt = encap.superblock.mlkemCiphertext.copyOf().also { it[10] = (it[10].toInt() xor 0xFF).toByte() }
        try {
            ks1.withDecapsulationKeys { mlkemPriv, x25519Priv ->
                UsbVolumeCrypto.decapsulateVolume(encap.superblock.copy(mlkemCiphertext = badCt), mlkemPriv, x25519Priv)
            }
            fail("Expected tampered ML-KEM ciphertext to fail")
        } catch (_: IOException) {
            // Expected
        }

        // Tampered superblock HMAC must fail
        val badHmac = encap.superblock.headerHmac.copyOf().also { it[0] = (it[0].toInt() xor 0x01).toByte() }
        try {
            ks1.withDecapsulationKeys { mlkemPriv, x25519Priv ->
                UsbVolumeCrypto.decapsulateVolume(encap.superblock.copy(headerHmac = badHmac), mlkemPriv, x25519Priv)
            }
            fail("Expected tampered superblock HMAC to fail")
        } catch (_: IOException) {
            // Expected
        }
        encap.keys.wipe()
    }

    @Test
    fun `data block AAD rejects physical block-swap, object-swap, chunk-swap, and ciphertext flips`() {
        val dek = ByteArray(32) { 0x33 }
        val ks = createKeyStore(dek)
        val encap = UsbVolumeCrypto.encapsulateNewVolume(ks.getOrCreatePublicKeys(), UUID.randomUUID(), totalSlabs = 64)

        val objId = UUID.randomUUID()
        val payload = ByteArray(SlabFormatModels.DATA_PAYLOAD_SIZE) { it.toByte() }
        val block = ByteArray(SlabFormatModels.PHYSICAL_BLOCK_SIZE)
        UsbVolumeCrypto.encryptDataBlock(
            keys = encap.keys,
            writeEpoch = 2,
            seqInEpoch = 5L,
            objectId = objId,
            logicalChunkIndex = 1L,
            physicalBlockIndex = 12L,
            plaintext = payload,
            plaintextOffset = 0,
            payloadLength = payload.size,
            destBlock64KiB = block,
        )

        // Swapped physicalBlockIndex
        try {
            UsbVolumeCrypto.decryptDataBlock(encap.keys, block, 0, objId, 1L, expectedPhysicalBlockIndex = 13L)
            fail("Expected physicalBlockIndex mismatch failure")
        } catch (_: IOException) {
            // Expected
        }

        // Swapped logicalChunkIndex
        try {
            UsbVolumeCrypto.decryptDataBlock(encap.keys, block, 0, objId, expectedLogicalChunkIndex = 2L, 12L)
            fail("Expected logicalChunkIndex mismatch failure")
        } catch (_: IOException) {
            // Expected
        }

        // Swapped objectId
        try {
            UsbVolumeCrypto.decryptDataBlock(encap.keys, block, 0, UUID.randomUUID(), 1L, 12L)
            fail("Expected objectId mismatch failure")
        } catch (_: IOException) {
            // Expected
        }

        // Flipped ciphertext bit
        val tampered = block.copyOf().also { it[1000] = (it[1000].toInt() xor 0x01).toByte() }
        try {
            UsbVolumeCrypto.decryptDataBlock(encap.keys, tampered, 0, objId, 1L, 12L)
            fail("Expected GCM tag failure on flipped ciphertext")
        } catch (_: IOException) {
            // Expected
        }

        // Nonce uniqueness across writeEpoch advance (crash recovery)
        val n1 = UsbVolumeCrypto.buildDataBlockNonce(writeEpoch = 1, seqInEpoch = 0L)
        val n2 = UsbVolumeCrypto.buildDataBlockNonce(writeEpoch = 2, seqInEpoch = 0L)
        assertFalse(n1.contentEquals(n2))

        // Key destruction wipes file cleanly
        ks.destroyDeviceKeys()
        assertFalse(ks.hasDeviceKeys())
        encap.keys.wipe()
    }
}
