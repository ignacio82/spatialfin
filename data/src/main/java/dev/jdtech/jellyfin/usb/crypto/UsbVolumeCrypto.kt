package dev.jdtech.jellyfin.usb.crypto

import dev.jdtech.jellyfin.usb.store.DataBlockHeader
import dev.jdtech.jellyfin.usb.store.MetadataSlotHeader
import dev.jdtech.jellyfin.usb.store.SlabFormatModels
import dev.jdtech.jellyfin.usb.store.UsbSuperblock
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.digests.SHA512Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.generators.X25519KeyPairGenerator
import org.bouncycastle.crypto.kems.MLKEMExtractor
import org.bouncycastle.crypto.kems.MLKEMGenerator
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.MLKEMParameters
import org.bouncycastle.crypto.params.MLKEMPrivateKeyParameters
import org.bouncycastle.crypto.params.MLKEMPublicKeyParameters
import org.bouncycastle.crypto.params.X25519KeyGenerationParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters

/**
 * Active in-memory symmetric subkeys derived from a volume's 256-bit Volume Master Key (`VMK`).
 * Call [wipe] on App Lock, USB detach, or safe eject.
 */
class UsbVolumeKeySet(
    val volumeId: UUID,
    private val vmk: ByteArray,
    private val dataKeyBytes: ByteArray,
    private val metaKeyBytes: ByteArray,
    private val macKeyBytes: ByteArray,
) {
    @Volatile
    private var wiped = false

    @Volatile
    private var dataKeySpec: SecretKeySpec? = SecretKeySpec(dataKeyBytes, "AES")

    internal fun requireDataKeySpec(): SecretKeySpec {
        check(!wiped) { "UsbVolumeKeySet has been wiped" }
        return dataKeySpec ?: throw IllegalStateException("UsbVolumeKeySet has been wiped")
    }

    internal fun requireMetaKeyBytes(): ByteArray {
        check(!wiped) { "UsbVolumeKeySet has been wiped" }
        return metaKeyBytes
    }

    internal fun requireMacKeyBytes(): ByteArray {
        check(!wiped) { "UsbVolumeKeySet has been wiped" }
        return macKeyBytes
    }

    fun isWiped(): Boolean = wiped

    /** Zeroes all caller-owned key byte arrays and drops SecretKeySpec references. */
    fun wipe() {
        wiped = true
        dataKeySpec = null
        vmk.fill(0)
        dataKeyBytes.fill(0)
        metaKeyBytes.fill(0)
        macKeyBytes.fill(0)
    }
}

/**
 * Volume-level Hybrid **ML-KEM-1024 (FIPS 203) + X25519** encapsulation, HKDF-SHA-512 subkey
 * derivation, 64 KiB physical block `AES-256-GCM` AEAD, and 256 KiB rotating metadata slot AEAD.
 *
 * Uses BouncyCastle 1.87's lightweight API directly for PQ/X25519/HKDF and Android's default
 * hardware-accelerated Conscrypt provider for `AES/GCM/NoPadding` and `HmacSHA512`.
 */
object UsbVolumeCrypto {
    private const val GCM_TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_TAG_BITS = 128
    const val GCM_TAG_BYTES = 16
    const val GCM_NONCE_BYTES = 12
    const val VMK_BYTES = 32
    const val HEADER_SALT_BYTES = 32
    const val META_SLOT_SALT_BYTES = 16
    const val HEADER_HMAC_BYTES = 64

    const val MLKEM_CT_BYTES = 1_568
    const val X25519_PK_BYTES = 32

    private const val DOMAIN_DATA_BLOCK: Byte = 0x01

    private val INFO_HEADER_WRAP = "SpatialFin-USB-PQ-v1-HeaderWrap".toByteArray(Charsets.US_ASCII)
    private val INFO_DATA_KEY = "SpatialFin-USB-PQ-v1-Data".toByteArray(Charsets.US_ASCII)
    private val INFO_META_KEY = "SpatialFin-USB-PQ-v1-Meta".toByteArray(Charsets.US_ASCII)
    private val INFO_HEADER_MAC = "SpatialFin-USB-PQ-v1-HeaderMac".toByteArray(Charsets.US_ASCII)
    private val INFO_META_SLOT = "SpatialFin-USB-PQ-v1-MetaSlot".toByteArray(Charsets.US_ASCII)

    data class EncapsulatedVolume(
        val superblock: UsbSuperblock,
        val keys: UsbVolumeKeySet,
    )

    /**
     * Generates a fresh 256-bit `VMK`, encapsulates it to [publicKeys] using Hybrid
     * ML-KEM-1024 + ephemeral X25519, builds the immutable [UsbSuperblock] with `HMAC-SHA-512`,
     * and returns the active [UsbVolumeKeySet].
     */
    fun encapsulateNewVolume(
        publicKeys: UsbDevicePublicKeys,
        volumeId: UUID,
        totalSlabs: Int,
        secureRandom: SecureRandom = SecureRandom(),
    ): EncapsulatedVolume {
        val vmk = ByteArray(VMK_BYTES).also { secureRandom.nextBytes(it) }
        val headerSalt = ByteArray(HEADER_SALT_BYTES).also { secureRandom.nextBytes(it) }
        val headerNonce = ByteArray(GCM_NONCE_BYTES).also { secureRandom.nextBytes(it) }

        val mlkemPub = MLKEMPublicKeyParameters(MLKEMParameters.ml_kem_1024, publicKeys.mlkemPublicKey)
        val kemGen = MLKEMGenerator(secureRandom)
        val encapsulated = kemGen.generateEncapsulated(mlkemPub)

        val x25519Gen = X25519KeyPairGenerator()
        x25519Gen.init(X25519KeyGenerationParameters(secureRandom))
        val ephPair = x25519Gen.generateKeyPair()
        val ephPub = (ephPair.public as X25519PublicKeyParameters).encoded
        val ephPriv = ephPair.private as X25519PrivateKeyParameters

        val ssX25519 = ByteArray(32)
        val combinedIkm = ByteArray(64)
        val headerWrapKey = ByteArray(32)
        try {
            val ctMlkem = encapsulated.encapsulation
            val ssMlkem = encapsulated.secret
            require(ctMlkem.size == MLKEM_CT_BYTES)
            require(ssMlkem.size == 32)

            val agreement = X25519Agreement()
            agreement.init(ephPriv)
            agreement.calculateAgreement(X25519PublicKeyParameters(publicKeys.x25519PublicKey, 0), ssX25519, 0)

            System.arraycopy(ssMlkem, 0, combinedIkm, 0, 32)
            System.arraycopy(ssX25519, 0, combinedIkm, 32, 32)

            val saltWithVol = uuidBytes(volumeId) + headerSalt
            hkdfSha512(combinedIkm, saltWithVol, INFO_HEADER_WRAP, headerWrapKey)

            val draft = UsbSuperblock(
                formatVersion = SlabFormatModels.FORMAT_VERSION,
                flags = 0,
                slabSizeBytes = SlabFormatModels.SLAB_SIZE_BYTES,
                dataStartOffset = SlabFormatModels.DATA_START_OFFSET,
                totalSlabs = totalSlabs,
                metaRingStartOffset = SlabFormatModels.META_RING_START_OFFSET,
                metaSlotCount = SlabFormatModels.META_SLOT_COUNT,
                metaSlotSizeBytes = SlabFormatModels.META_SLOT_SIZE,
                volumeId = volumeId,
                deviceKeyFingerprint = publicKeys.fingerprint(),
                headerSalt = headerSalt,
                headerNonce = headerNonce,
                mlkemCiphertext = ctMlkem,
                ephemeralX25519PublicKey = ephPub,
                wrappedVmkWithTag = ByteArray(VMK_BYTES + GCM_TAG_BYTES),
                headerHmac = ByteArray(HEADER_HMAC_BYTES),
            )

            val aadPrefix = SlabFormatModels.encodeSuperblockPrefix(draft)
            val cipher = Cipher.getInstance(GCM_TRANSFORMATION)
            cipher.init(
                Cipher.ENCRYPT_MODE,
                SecretKeySpec(headerWrapKey, "AES"),
                GCMParameterSpec(GCM_TAG_BITS, headerNonce),
            )
            cipher.updateAAD(aadPrefix)
            val wrappedVmkWithTag = cipher.doFinal(vmk)

            val keys = deriveSubkeys(volumeId, vmk)
            val macInput = aadPrefix + wrappedVmkWithTag
            val hmac = computeHmacSha512(keys.requireMacKeyBytes(), macInput)

            val finalSuperblock = draft.copy(
                wrappedVmkWithTag = wrappedVmkWithTag,
                headerHmac = hmac,
            )
            return EncapsulatedVolume(superblock = finalSuperblock, keys = keys)
        } finally {
            runCatching { encapsulated.destroy() }
            ssX25519.fill(0)
            combinedIkm.fill(0)
            headerWrapKey.fill(0)
        }
    }

    /**
     * Decapsulates [superblock] using the device's ML-KEM-1024 + X25519 private keys,
     * unwraps `VMK` (authenticating `canonicalHeaderPrefix`), derives subkeys, and verifies
     * the superblock's `HMAC-SHA-512`.
     */
    fun decapsulateVolume(
        superblock: UsbSuperblock,
        mlkemPrivateKey: MLKEMPrivateKeyParameters,
        x25519PrivateKey: X25519PrivateKeyParameters,
    ): UsbVolumeKeySet {
        val extractor = MLKEMExtractor(mlkemPrivateKey)
        val ssMlkem = extractor.extractSecret(superblock.mlkemCiphertext)
        val ssX25519 = ByteArray(32)
        val combinedIkm = ByteArray(64)
        val headerWrapKey = ByteArray(32)
        try {
            val agreement = X25519Agreement()
            agreement.init(x25519PrivateKey)
            agreement.calculateAgreement(
                X25519PublicKeyParameters(superblock.ephemeralX25519PublicKey, 0),
                ssX25519,
                0,
            )

            System.arraycopy(ssMlkem, 0, combinedIkm, 0, 32)
            System.arraycopy(ssX25519, 0, combinedIkm, 32, 32)

            val saltWithVol = uuidBytes(superblock.volumeId) + superblock.headerSalt
            hkdfSha512(combinedIkm, saltWithVol, INFO_HEADER_WRAP, headerWrapKey)

            val aadPrefix = SlabFormatModels.encodeSuperblockPrefix(superblock)
            val cipher = Cipher.getInstance(GCM_TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(headerWrapKey, "AES"),
                GCMParameterSpec(GCM_TAG_BITS, superblock.headerNonce),
            )
            cipher.updateAAD(aadPrefix)
            val vmk = try {
                cipher.doFinal(superblock.wrappedVmkWithTag)
            } catch (e: AEADBadTagException) {
                throw IOException("Superblock VMK authentication failed (wrong device key or tampered header)", e)
            }
            if (vmk.size != VMK_BYTES) {
                vmk.fill(0)
                throw IOException("Invalid unwrapped VMK length: ${vmk.size}")
            }

            val keys = deriveSubkeys(superblock.volumeId, vmk)
            val expectedHmac = computeHmacSha512(keys.requireMacKeyBytes(), aadPrefix + superblock.wrappedVmkWithTag)
            if (!MessageDigest.isEqual(expectedHmac, superblock.headerHmac)) {
                keys.wipe()
                throw IOException("Superblock HMAC-SHA-512 verification failed")
            }
            return keys
        } finally {
            ssMlkem.fill(0)
            ssX25519.fill(0)
            combinedIkm.fill(0)
            headerWrapKey.fill(0)
        }
    }

    internal fun deriveSubkeys(volumeId: UUID, vmk: ByteArray): UsbVolumeKeySet {
        val salt = uuidBytes(volumeId)
        val dataKey = ByteArray(32).also { hkdfSha512(vmk, salt, INFO_DATA_KEY, it) }
        val metaKey = ByteArray(32).also { hkdfSha512(vmk, salt, INFO_META_KEY, it) }
        val macKey = ByteArray(32).also { hkdfSha512(vmk, salt, INFO_HEADER_MAC, it) }
        return UsbVolumeKeySet(
            volumeId = volumeId,
            vmk = vmk,
            dataKeyBytes = dataKey,
            metaKeyBytes = metaKey,
            macKeyBytes = macKey,
        )
    }

    /**
     * Encrypts [payloadLength] bytes (0..65,456) into an exact 65,536-byte physical data block:
     * `64 B plaintext header (AAD) | 65,456 B ciphertext | 16 B GCM tag`.
     */
    fun encryptDataBlock(
        keys: UsbVolumeKeySet,
        writeEpoch: Int,
        seqInEpoch: Long,
        objectId: UUID,
        logicalChunkIndex: Long,
        physicalBlockIndex: Long,
        plaintext: ByteArray,
        plaintextOffset: Int,
        payloadLength: Int,
        destBlock64KiB: ByteArray,
        destOffset: Int = 0,
    ) {
        require(payloadLength in 0..SlabFormatModels.DATA_PAYLOAD_SIZE) {
            "payloadLength out of range: $payloadLength"
        }
        require(seqInEpoch >= 0L && (seqInEpoch ushr 56) == 0L) {
            "seqInEpoch must fit in uint56: $seqInEpoch"
        }
        require(destOffset + SlabFormatModels.PHYSICAL_BLOCK_SIZE <= destBlock64KiB.size)

        val header = DataBlockHeader(
            writeEpoch = writeEpoch,
            seqInEpoch = seqInEpoch,
            objectId = objectId,
            logicalChunkIndex = logicalChunkIndex,
            physicalBlockIndex = physicalBlockIndex,
            payloadLength = payloadLength,
        )
        val headerBytes = SlabFormatModels.encodeDataBlockHeader(header)
        System.arraycopy(headerBytes, 0, destBlock64KiB, destOffset, SlabFormatModels.DATA_BLOCK_HEADER_SIZE)

        val paddedPlaintext = ByteArray(SlabFormatModels.DATA_PAYLOAD_SIZE)
        if (payloadLength > 0) {
            System.arraycopy(plaintext, plaintextOffset, paddedPlaintext, 0, payloadLength)
        }
        val nonce = buildDataBlockNonce(writeEpoch, seqInEpoch)
        try {
            val cipher = Cipher.getInstance(GCM_TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, keys.requireDataKeySpec(), GCMParameterSpec(GCM_TAG_BITS, nonce))
            cipher.updateAAD(headerBytes)
            val written = cipher.doFinal(
                paddedPlaintext,
                0,
                SlabFormatModels.DATA_PAYLOAD_SIZE,
                destBlock64KiB,
                destOffset + SlabFormatModels.DATA_BLOCK_HEADER_SIZE,
            )
            check(written == SlabFormatModels.DATA_PAYLOAD_SIZE + GCM_TAG_BYTES)
        } finally {
            paddedPlaintext.fill(0)
        }
    }

    /**
     * Decrypts and authenticates an exact 65,536-byte physical data block, verifying its
     * GCM tag AND that its AAD header matches [expectedObjectId], [expectedLogicalChunkIndex],
     * and [expectedPhysicalBlockIndex] (preventing block-swap / relocation attacks).
     *
     * Returns the decrypted payload byte array of length `header.payloadLength`.
     */
    fun decryptDataBlock(
        keys: UsbVolumeKeySet,
        block64KiB: ByteArray,
        blockOffset: Int = 0,
        expectedObjectId: UUID,
        expectedLogicalChunkIndex: Long,
        expectedPhysicalBlockIndex: Long,
    ): ByteArray {
        require(blockOffset + SlabFormatModels.PHYSICAL_BLOCK_SIZE <= block64KiB.size)
        val headerBytes = block64KiB.copyOfRange(blockOffset, blockOffset + SlabFormatModels.DATA_BLOCK_HEADER_SIZE)
        val header = SlabFormatModels.decodeDataBlockHeader(headerBytes)

        if (header.objectId != expectedObjectId ||
            header.logicalChunkIndex != expectedLogicalChunkIndex ||
            header.physicalBlockIndex != expectedPhysicalBlockIndex
        ) {
            throw IOException(
                "Data block AAD binding mismatch: expected ($expectedObjectId, chunk=$expectedLogicalChunkIndex, phys=$expectedPhysicalBlockIndex) " +
                    "got (${header.objectId}, chunk=${header.logicalChunkIndex}, phys=${header.physicalBlockIndex})",
            )
        }

        val nonce = buildDataBlockNonce(header.writeEpoch, header.seqInEpoch)
        val cipher = Cipher.getInstance(GCM_TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, keys.requireDataKeySpec(), GCMParameterSpec(GCM_TAG_BITS, nonce))
        cipher.updateAAD(headerBytes)
        val decryptedPadded = try {
            cipher.doFinal(
                block64KiB,
                blockOffset + SlabFormatModels.DATA_BLOCK_HEADER_SIZE,
                SlabFormatModels.DATA_PAYLOAD_SIZE + GCM_TAG_BYTES,
            )
        } catch (e: AEADBadTagException) {
            throw IOException("Data block GCM authentication failed at physicalBlock=$expectedPhysicalBlockIndex", e)
        }
        return if (header.payloadLength == decryptedPadded.size) {
            decryptedPadded
        } else {
            val exact = decryptedPadded.copyOf(header.payloadLength)
            decryptedPadded.fill(0)
            exact
        }
    }

    /**
     * Encrypts a serialized `VolumeMetadata` blob into a 256 KiB rotating metadata slot
     * with a 64-byte plaintext AAD header and fresh per-slot CSPRNG salt + nonce.
     */
    fun encryptMetadataSlot(
        keys: UsbVolumeKeySet,
        metadataSeq: Long,
        writeEpoch: Int,
        plaintextMetadata: ByteArray,
        secureRandom: SecureRandom = SecureRandom(),
    ): ByteArray {
        require(plaintextMetadata.size <= SlabFormatModels.MAX_METADATA_PAYLOAD_BYTES) {
            "Serialized metadata (${plaintextMetadata.size} B) exceeds max slot payload (${SlabFormatModels.MAX_METADATA_PAYLOAD_BYTES} B)"
        }
        val slotSalt = ByteArray(META_SLOT_SALT_BYTES).also { secureRandom.nextBytes(it) }
        val slotNonce = ByteArray(GCM_NONCE_BYTES).also { secureRandom.nextBytes(it) }
        val slotKey = ByteArray(32)
        try {
            hkdfSha512(keys.requireMetaKeyBytes(), slotSalt, INFO_META_SLOT, slotKey)
            val header = MetadataSlotHeader(
                formatVersion = SlabFormatModels.FORMAT_VERSION,
                metadataSeq = metadataSeq,
                writeEpoch = writeEpoch,
                ciphertextLength = plaintextMetadata.size,
                slotSalt = slotSalt,
                slotNonce = slotNonce,
            )
            val headerBytes = SlabFormatModels.encodeMetadataSlotHeader(header)

            val cipher = Cipher.getInstance(GCM_TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(slotKey, "AES"), GCMParameterSpec(GCM_TAG_BITS, slotNonce))
            cipher.updateAAD(headerBytes)
            val ctWithTag = cipher.doFinal(plaintextMetadata)

            val slot = ByteArray(SlabFormatModels.META_SLOT_SIZE)
            System.arraycopy(headerBytes, 0, slot, 0, SlabFormatModels.META_SLOT_HEADER_SIZE)
            System.arraycopy(ctWithTag, 0, slot, SlabFormatModels.META_SLOT_HEADER_SIZE, ctWithTag.size)
            return slot
        } finally {
            slotKey.fill(0)
        }
    }

    /** Decrypts and authenticates a 256 KiB metadata slot buffer, returning the plaintext metadata bytes. */
    fun decryptMetadataSlot(keys: UsbVolumeKeySet, slotBytes: ByteArray): Pair<MetadataSlotHeader, ByteArray> {
        require(slotBytes.size >= SlabFormatModels.META_SLOT_HEADER_SIZE + GCM_TAG_BYTES)
        val headerBytes = slotBytes.copyOfRange(0, SlabFormatModels.META_SLOT_HEADER_SIZE)
        val header = SlabFormatModels.decodeMetadataSlotHeader(headerBytes)
        val totalNeeded = SlabFormatModels.META_SLOT_HEADER_SIZE + header.ciphertextLength + GCM_TAG_BYTES
        if (totalNeeded > slotBytes.size) {
            throw IOException("Metadata slot truncated: need $totalNeeded B, have ${slotBytes.size} B")
        }
        val slotKey = ByteArray(32)
        try {
            hkdfSha512(keys.requireMetaKeyBytes(), header.slotSalt, INFO_META_SLOT, slotKey)
            val cipher = Cipher.getInstance(GCM_TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(slotKey, "AES"),
                GCMParameterSpec(GCM_TAG_BITS, header.slotNonce),
            )
            cipher.updateAAD(headerBytes)
            val plaintext = try {
                cipher.doFinal(
                    slotBytes,
                    SlabFormatModels.META_SLOT_HEADER_SIZE,
                    header.ciphertextLength + GCM_TAG_BYTES,
                )
            } catch (e: AEADBadTagException) {
                throw IOException("Metadata slot GCM authentication failed (seq=${header.metadataSeq})", e)
            }
            return header to plaintext
        } finally {
            slotKey.fill(0)
        }
    }

    internal fun buildDataBlockNonce(writeEpoch: Int, seqInEpoch: Long): ByteArray {
        val out = ByteArray(GCM_NONCE_BYTES)
        out[0] = DOMAIN_DATA_BLOCK
        out[1] = (writeEpoch ushr 24).toByte()
        out[2] = (writeEpoch ushr 16).toByte()
        out[3] = (writeEpoch ushr 8).toByte()
        out[4] = writeEpoch.toByte()
        // 7-byte big-endian uint56 seqInEpoch
        out[5] = (seqInEpoch ushr 48).toByte()
        out[6] = (seqInEpoch ushr 40).toByte()
        out[7] = (seqInEpoch ushr 32).toByte()
        out[8] = (seqInEpoch ushr 24).toByte()
        out[9] = (seqInEpoch ushr 16).toByte()
        out[10] = (seqInEpoch ushr 8).toByte()
        out[11] = seqInEpoch.toByte()
        return out
    }

    internal fun hkdfSha512(ikm: ByteArray, salt: ByteArray, info: ByteArray, out: ByteArray) {
        val hkdf = HKDFBytesGenerator(SHA512Digest())
        hkdf.init(HKDFParameters(ikm, salt, info))
        hkdf.generateBytes(out, 0, out.size)
    }

    internal fun computeHmacSha512(macKey: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA512")
        mac.init(SecretKeySpec(macKey, "HmacSHA512"))
        return mac.doFinal(data)
    }

    internal fun uuidBytes(uuid: UUID): ByteArray =
        ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
            .putLong(uuid.mostSignificantBits)
            .putLong(uuid.leastSignificantBits)
            .array()
}
