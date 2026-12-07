package dev.jdtech.jellyfin.usb.store

import dev.jdtech.jellyfin.usb.crypto.UsbVolumeCrypto
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

/** Immutable write-once 1,856-byte superblock stored inside a 64 KiB-aligned slot. */
data class UsbSuperblock(
    val formatVersion: Int,
    val flags: Int,
    val slabSizeBytes: Int,
    val dataStartOffset: Long,
    val totalSlabs: Int,
    val metaRingStartOffset: Long,
    val metaSlotCount: Int,
    val metaSlotSizeBytes: Int,
    val volumeId: UUID,
    val deviceKeyFingerprint: ByteArray, // 32 B
    val headerSalt: ByteArray, // 32 B
    val headerNonce: ByteArray, // 12 B
    val mlkemCiphertext: ByteArray, // 1,568 B
    val ephemeralX25519PublicKey: ByteArray, // 32 B
    val wrappedVmkWithTag: ByteArray, // 48 B
    val headerHmac: ByteArray, // 64 B
)

/** 64-byte plaintext AAD header at the start of every 64 KiB physical data block. */
data class DataBlockHeader(
    val writeEpoch: Int,
    val seqInEpoch: Long,
    val objectId: UUID,
    val logicalChunkIndex: Long,
    val physicalBlockIndex: Long,
    val payloadLength: Int,
)

/** 64-byte plaintext AAD header at the start of every 256 KiB rotating metadata slot. */
data class MetadataSlotHeader(
    val formatVersion: Int,
    val metadataSeq: Long,
    val writeEpoch: Int,
    val ciphertextLength: Int,
    val slotSalt: ByteArray, // 16 B
    val slotNonce: ByteArray, // 12 B
)

enum class SlabObjectState(val wireCode: Byte) {
    IN_PROGRESS(1),
    COMMITTED(2);

    companion object {
        fun fromWireCode(code: Byte): SlabObjectState =
            entries.firstOrNull { it.wireCode == code }
                ?: throw IOException("Unknown SlabObjectState wireCode=$code")
    }
}

/** Run-length encoded contiguous 4 MiB slab allocation for an object. */
data class SlabRun(
    val startLogicalSlab: Int,
    val startPhysicalSlab: Int,
    val slabCount: Int,
)

data class SlabObjectEntry(
    val objectId: UUID,
    val logicalSizeBytes: Long,
    val state: SlabObjectState,
    val runs: List<SlabRun>,
) {
    fun totalAllocatedSlabs(): Int = runs.sumOf { it.slabCount }
}

/** Encrypted metadata snapshot persisted in one of the 16 rotating 256 KiB slots. */
data class VolumeMetadata(
    val volumeLabel: String,
    val metadataSeq: Long,
    val writeEpoch: Int,
    val totalSlabs: Int,
    val freeSlabBitmap: ByteArray, // bit = 1 means allocated, bit = 0 means FREE
    val objects: List<SlabObjectEntry>,
)

/**
 * Versioned big-endian binary codecs and exact disk-geometry constants for the
 * SpatialFin 4 MiB fixed-slab encrypted USB volume format (`SFUSBPQ1`).
 */
object SlabFormatModels {
    const val FORMAT_VERSION = 1

    val SUPERBLOCK_MAGIC = "SFUSBPQ1".toByteArray(Charsets.US_ASCII) // 8 B
    val DATA_BLOCK_MAGIC = "SFBK".toByteArray(Charsets.US_ASCII) // 4 B
    val META_SLOT_MAGIC = "SFMT".toByteArray(Charsets.US_ASCII) // 4 B

    const val PHYSICAL_BLOCK_SIZE = 65_536 // 64 KiB
    const val DATA_BLOCK_HEADER_SIZE = 64
    const val DATA_PAYLOAD_SIZE = PHYSICAL_BLOCK_SIZE - DATA_BLOCK_HEADER_SIZE - UsbVolumeCrypto.GCM_TAG_BYTES // 65,456 B

    const val SLAB_BLOCKS = 64
    const val SLAB_SIZE_BYTES = SLAB_BLOCKS * PHYSICAL_BLOCK_SIZE // 4 MiB (4,194,304 B)
    const val SLAB_PLAINTEXT_BYTES = SLAB_BLOCKS * DATA_PAYLOAD_SIZE // 4,189,184 B

    const val SUPERBLOCK_SLOT_SIZE = PHYSICAL_BLOCK_SIZE // 64 KiB
    const val SUPERBLOCK_PREFIX_SIZE = 1_744
    const val SUPERBLOCK_STRUCT_SIZE = 1_856 // 1,744 + 48 + 64

    /** Reserve offset 0..64 KiB for alignment and optional Phase-0 Protective GPT. */
    const val SUPERBLOCK_A_OFFSET = 65_536L // 64 KiB
    const val META_RING_START_OFFSET = 131_072L // 128 KiB
    const val META_SLOT_COUNT = 16
    const val META_SLOT_SIZE = 262_144 // 256 KiB
    const val META_SLOT_HEADER_SIZE = 64
    const val MAX_METADATA_PAYLOAD_BYTES = META_SLOT_SIZE - META_SLOT_HEADER_SIZE - UsbVolumeCrypto.GCM_TAG_BYTES // 262,064 B

    const val DATA_START_OFFSET = META_RING_START_OFFSET + META_SLOT_COUNT.toLong() * META_SLOT_SIZE.toLong() // 4,325,376 B

    const val MAX_LABEL_UTF8_BYTES = 64
    const val MAX_OBJECTS = 8_192
    const val MAX_TOTAL_RUNS = 16_384

    /**
     * Reserves the final 64 KiB of the drive for an optional backup Protective GPT, placing
     * Superblock B at the second-to-last 64 KiB-aligned boundary.
     */
    fun superblockBOffset(capacityBytes: Long): Long {
        val alignedBlocks = capacityBytes / PHYSICAL_BLOCK_SIZE.toLong()
        require(alignedBlocks >= 128L) { "Drive capacity too small for slab geometry: $capacityBytes B" }
        return (alignedBlocks - 2L) * PHYSICAL_BLOCK_SIZE.toLong()
    }

    fun computeTotalSlabs(capacityBytes: Long): Int {
        val sbB = superblockBOffset(capacityBytes)
        val usableBytes = sbB - DATA_START_OFFSET
        require(usableBytes >= SLAB_SIZE_BYTES.toLong()) {
            "Insufficient data region ($usableBytes B) for 4 MiB slabs"
        }
        return (usableBytes / SLAB_SIZE_BYTES.toLong()).toInt()
    }

    fun bitmapByteLength(totalSlabs: Int): Int = (totalSlabs + 7) / 8

    fun encodeSuperblockPrefix(sb: UsbSuperblock): ByteArray {
        val buf = ByteBuffer.allocate(SUPERBLOCK_PREFIX_SIZE).order(ByteOrder.BIG_ENDIAN)
        buf.put(SUPERBLOCK_MAGIC) // 8
        buf.putShort(sb.formatVersion.toShort()) // 10
        buf.putShort(sb.flags.toShort()) // 12
        buf.putInt(sb.slabSizeBytes) // 16
        buf.putLong(sb.dataStartOffset) // 24
        buf.putInt(sb.totalSlabs) // 28
        buf.putLong(sb.metaRingStartOffset) // 36
        buf.putInt(sb.metaSlotCount) // 40
        buf.putInt(sb.metaSlotSizeBytes) // 44
        buf.putLong(sb.volumeId.mostSignificantBits) // 52
        buf.putLong(sb.volumeId.leastSignificantBits) // 60
        require(sb.deviceKeyFingerprint.size == 32)
        buf.put(sb.deviceKeyFingerprint) // 92
        require(sb.headerSalt.size == UsbVolumeCrypto.HEADER_SALT_BYTES)
        buf.put(sb.headerSalt) // 124
        require(sb.headerNonce.size == UsbVolumeCrypto.GCM_NONCE_BYTES)
        buf.put(sb.headerNonce) // 136
        buf.putLong(0L) // reserved 8 B -> 144
        require(sb.mlkemCiphertext.size == UsbVolumeCrypto.MLKEM_CT_BYTES)
        buf.put(sb.mlkemCiphertext) // 1,712
        require(sb.ephemeralX25519PublicKey.size == UsbVolumeCrypto.X25519_PK_BYTES)
        buf.put(sb.ephemeralX25519PublicKey) // 1,744
        check(buf.position() == SUPERBLOCK_PREFIX_SIZE)
        return buf.array()
    }

    fun encodeSuperblockSlot(sb: UsbSuperblock): ByteArray {
        val prefix = encodeSuperblockPrefix(sb)
        require(sb.wrappedVmkWithTag.size == UsbVolumeCrypto.VMK_BYTES + UsbVolumeCrypto.GCM_TAG_BYTES)
        require(sb.headerHmac.size == UsbVolumeCrypto.HEADER_HMAC_BYTES)
        val slot = ByteArray(SUPERBLOCK_SLOT_SIZE)
        System.arraycopy(prefix, 0, slot, 0, SUPERBLOCK_PREFIX_SIZE)
        System.arraycopy(sb.wrappedVmkWithTag, 0, slot, SUPERBLOCK_PREFIX_SIZE, 48)
        System.arraycopy(sb.headerHmac, 0, slot, SUPERBLOCK_PREFIX_SIZE + 48, 64)
        return slot
    }

    fun decodeSuperblockOrNull(bytes: ByteArray): UsbSuperblock? {
        if (bytes.size < SUPERBLOCK_STRUCT_SIZE) return null
        val magic = bytes.copyOfRange(0, SUPERBLOCK_MAGIC.size)
        if (!magic.contentEquals(SUPERBLOCK_MAGIC)) return null
        val buf = ByteBuffer.wrap(bytes, 0, SUPERBLOCK_STRUCT_SIZE).order(ByteOrder.BIG_ENDIAN)
        buf.position(SUPERBLOCK_MAGIC.size)
        val formatVersion = buf.short.toInt() and 0xFFFF
        if (formatVersion != FORMAT_VERSION) return null
        val flags = buf.short.toInt() and 0xFFFF
        val slabSizeBytes = buf.int
        val dataStartOffset = buf.long
        val totalSlabs = buf.int
        val metaRingStartOffset = buf.long
        val metaSlotCount = buf.int
        val metaSlotSizeBytes = buf.int
        val volMsb = buf.long
        val volLsb = buf.long
        val fingerprint = ByteArray(32).also { buf.get(it) }
        val headerSalt = ByteArray(UsbVolumeCrypto.HEADER_SALT_BYTES).also { buf.get(it) }
        val headerNonce = ByteArray(UsbVolumeCrypto.GCM_NONCE_BYTES).also { buf.get(it) }
        buf.long // reserved
        val mlkemCt = ByteArray(UsbVolumeCrypto.MLKEM_CT_BYTES).also { buf.get(it) }
        val ephPk = ByteArray(UsbVolumeCrypto.X25519_PK_BYTES).also { buf.get(it) }
        val wrappedVmk = ByteArray(48).also { buf.get(it) }
        val headerHmac = ByteArray(64).also { buf.get(it) }

        if (slabSizeBytes != SLAB_SIZE_BYTES ||
            metaSlotCount != META_SLOT_COUNT ||
            metaSlotSizeBytes != META_SLOT_SIZE ||
            totalSlabs <= 0
        ) {
            return null
        }

        return UsbSuperblock(
            formatVersion = formatVersion,
            flags = flags,
            slabSizeBytes = slabSizeBytes,
            dataStartOffset = dataStartOffset,
            totalSlabs = totalSlabs,
            metaRingStartOffset = metaRingStartOffset,
            metaSlotCount = metaSlotCount,
            metaSlotSizeBytes = metaSlotSizeBytes,
            volumeId = UUID(volMsb, volLsb),
            deviceKeyFingerprint = fingerprint,
            headerSalt = headerSalt,
            headerNonce = headerNonce,
            mlkemCiphertext = mlkemCt,
            ephemeralX25519PublicKey = ephPk,
            wrappedVmkWithTag = wrappedVmk,
            headerHmac = headerHmac,
        )
    }

    fun encodeDataBlockHeader(header: DataBlockHeader): ByteArray {
        val buf = ByteBuffer.allocate(DATA_BLOCK_HEADER_SIZE).order(ByteOrder.BIG_ENDIAN)
        buf.put(DATA_BLOCK_MAGIC) // 4
        buf.putInt(header.writeEpoch) // 8
        buf.putLong(header.seqInEpoch) // 16
        buf.putLong(header.objectId.mostSignificantBits) // 24
        buf.putLong(header.objectId.leastSignificantBits) // 32
        buf.putLong(header.logicalChunkIndex) // 40
        buf.putLong(header.physicalBlockIndex) // 48
        buf.putInt(header.payloadLength) // 52
        buf.putLong(0L) // 60
        buf.putInt(0) // 64
        check(buf.position() == DATA_BLOCK_HEADER_SIZE)
        return buf.array()
    }

    fun decodeDataBlockHeader(bytes: ByteArray): DataBlockHeader {
        if (bytes.size < DATA_BLOCK_HEADER_SIZE) {
            throw IOException("Truncated data block header: ${bytes.size} B")
        }
        val magic = bytes.copyOfRange(0, DATA_BLOCK_MAGIC.size)
        if (!magic.contentEquals(DATA_BLOCK_MAGIC)) {
            throw IOException("Invalid data block magic")
        }
        val buf = ByteBuffer.wrap(bytes, 0, DATA_BLOCK_HEADER_SIZE).order(ByteOrder.BIG_ENDIAN)
        buf.position(DATA_BLOCK_MAGIC.size)
        val writeEpoch = buf.int
        val seqInEpoch = buf.long
        val objMsb = buf.long
        val objLsb = buf.long
        val logicalChunkIndex = buf.long
        val physicalBlockIndex = buf.long
        val payloadLength = buf.int
        if (payloadLength !in 0..DATA_PAYLOAD_SIZE) {
            throw IOException("Data block payloadLength out of bounds: $payloadLength")
        }
        return DataBlockHeader(
            writeEpoch = writeEpoch,
            seqInEpoch = seqInEpoch,
            objectId = UUID(objMsb, objLsb),
            logicalChunkIndex = logicalChunkIndex,
            physicalBlockIndex = physicalBlockIndex,
            payloadLength = payloadLength,
        )
    }

    fun encodeMetadataSlotHeader(header: MetadataSlotHeader): ByteArray {
        val buf = ByteBuffer.allocate(META_SLOT_HEADER_SIZE).order(ByteOrder.BIG_ENDIAN)
        buf.put(META_SLOT_MAGIC) // 4
        buf.putShort(header.formatVersion.toShort()) // 6
        buf.putShort(0) // 8
        buf.putLong(header.metadataSeq) // 16
        buf.putInt(header.writeEpoch) // 20
        buf.putInt(header.ciphertextLength) // 24
        require(header.slotSalt.size == UsbVolumeCrypto.META_SLOT_SALT_BYTES)
        buf.put(header.slotSalt) // 40
        require(header.slotNonce.size == UsbVolumeCrypto.GCM_NONCE_BYTES)
        buf.put(header.slotNonce) // 52
        buf.putLong(0L) // 60
        buf.putInt(0) // 64
        check(buf.position() == META_SLOT_HEADER_SIZE)
        return buf.array()
    }

    fun decodeMetadataSlotHeader(bytes: ByteArray): MetadataSlotHeader {
        if (bytes.size < META_SLOT_HEADER_SIZE) {
            throw IOException("Truncated metadata slot header: ${bytes.size} B")
        }
        val magic = bytes.copyOfRange(0, META_SLOT_MAGIC.size)
        if (!magic.contentEquals(META_SLOT_MAGIC)) {
            throw IOException("Invalid metadata slot magic")
        }
        val buf = ByteBuffer.wrap(bytes, 0, META_SLOT_HEADER_SIZE).order(ByteOrder.BIG_ENDIAN)
        buf.position(META_SLOT_MAGIC.size)
        val version = buf.short.toInt() and 0xFFFF
        if (version != FORMAT_VERSION) {
            throw IOException("Unsupported metadata slot version: $version")
        }
        buf.short // reserved
        val metadataSeq = buf.long
        val writeEpoch = buf.int
        val ctLen = buf.int
        if (ctLen !in 1..MAX_METADATA_PAYLOAD_BYTES) {
            throw IOException("Metadata ciphertextLength out of bounds: $ctLen")
        }
        val salt = ByteArray(UsbVolumeCrypto.META_SLOT_SALT_BYTES).also { buf.get(it) }
        val nonce = ByteArray(UsbVolumeCrypto.GCM_NONCE_BYTES).also { buf.get(it) }
        return MetadataSlotHeader(
            formatVersion = version,
            metadataSeq = metadataSeq,
            writeEpoch = writeEpoch,
            ciphertextLength = ctLen,
            slotSalt = salt,
            slotNonce = nonce,
        )
    }

    fun encodeVolumeMetadata(meta: VolumeMetadata): ByteArray {
        val labelBytes = meta.volumeLabel.toByteArray(Charsets.UTF_8)
        val trimmedLabel = if (labelBytes.size > MAX_LABEL_UTF8_BYTES) {
            labelBytes.copyOf(MAX_LABEL_UTF8_BYTES)
        } else {
            labelBytes
        }
        val expectedBitmapLen = bitmapByteLength(meta.totalSlabs)
        require(meta.freeSlabBitmap.size == expectedBitmapLen) {
            "Bitmap length mismatch: expected $expectedBitmapLen, got ${meta.freeSlabBitmap.size}"
        }
        val totalRuns = meta.objects.sumOf { it.runs.size }
        require(meta.objects.size <= MAX_OBJECTS) { "Too many objects: ${meta.objects.size}" }
        require(totalRuns <= MAX_TOTAL_RUNS) { "Too many slab runs: $totalRuns (max $MAX_TOTAL_RUNS)" }

        val baos = ByteArrayOutputStream(meta.freeSlabBitmap.size + meta.objects.size * 64 + 64)
        DataOutputStream(baos).use { out ->
            out.writeShort(FORMAT_VERSION)
            out.writeShort(trimmedLabel.size)
            out.write(trimmedLabel)
            out.writeLong(meta.metadataSeq)
            out.writeInt(meta.writeEpoch)
            out.writeInt(meta.totalSlabs)
            out.writeInt(meta.freeSlabBitmap.size)
            out.write(meta.freeSlabBitmap)
            out.writeInt(meta.objects.size)
            for (obj in meta.objects) {
                out.writeLong(obj.objectId.mostSignificantBits)
                out.writeLong(obj.objectId.leastSignificantBits)
                out.writeLong(obj.logicalSizeBytes)
                out.writeByte(obj.state.wireCode.toInt())
                out.writeInt(obj.runs.size)
                for (run in obj.runs) {
                    out.writeInt(run.startLogicalSlab)
                    out.writeInt(run.startPhysicalSlab)
                    out.writeInt(run.slabCount)
                }
            }
        }
        val encoded = baos.toByteArray()
        if (encoded.size > MAX_METADATA_PAYLOAD_BYTES) {
            throw IOException("Encoded VolumeMetadata (${encoded.size} B) exceeds slot capacity ($MAX_METADATA_PAYLOAD_BYTES B)")
        }
        return encoded
    }

    fun decodeVolumeMetadata(bytes: ByteArray, expectedTotalSlabs: Int): VolumeMetadata {
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        fun ensureRemaining(n: Int) {
            if (buf.remaining() < n) throw IOException("Truncated VolumeMetadata (need $n B, rem=${buf.remaining()})")
        }
        ensureRemaining(4)
        val version = buf.short.toInt() and 0xFFFF
        if (version != FORMAT_VERSION) throw IOException("Unsupported VolumeMetadata version: $version")
        val labelLen = buf.short.toInt() and 0xFFFF
        if (labelLen > MAX_LABEL_UTF8_BYTES) throw IOException("Label length out of bounds: $labelLen")
        ensureRemaining(labelLen + 20)
        val labelBytes = ByteArray(labelLen).also { buf.get(it) }
        val label = String(labelBytes, Charsets.UTF_8)
        val metadataSeq = buf.long
        val writeEpoch = buf.int
        val totalSlabs = buf.int
        if (totalSlabs != expectedTotalSlabs) {
            throw IOException("Metadata totalSlabs ($totalSlabs) != superblock ($expectedTotalSlabs)")
        }
        val bitmapLen = buf.int
        val expectedBitmapLen = bitmapByteLength(totalSlabs)
        if (bitmapLen != expectedBitmapLen) {
            throw IOException("Metadata bitmap length ($bitmapLen) != expected ($expectedBitmapLen)")
        }
        ensureRemaining(bitmapLen + 4)
        val bitmap = ByteArray(bitmapLen).also { buf.get(it) }
        val objectCount = buf.int
        if (objectCount !in 0..MAX_OBJECTS) throw IOException("Object count out of bounds: $objectCount")

        var totalRuns = 0
        val objects = ArrayList<SlabObjectEntry>(objectCount)
        for (i in 0 until objectCount) {
            ensureRemaining(29)
            val msb = buf.long
            val lsb = buf.long
            val logicalSize = buf.long
            if (logicalSize < 0L) throw IOException("Negative logicalSizeBytes: $logicalSize")
            val state = SlabObjectState.fromWireCode(buf.get())
            val runCount = buf.int
            if (runCount < 0 || totalRuns + runCount > MAX_TOTAL_RUNS) {
                throw IOException("SlabRun count exceeds bound ($MAX_TOTAL_RUNS)")
            }
            totalRuns += runCount
            ensureRemaining(runCount * 12)
            val runs = ArrayList<SlabRun>(runCount)
            for (r in 0 until runCount) {
                val startLogical = buf.int
                val startPhysical = buf.int
                val slabCount = buf.int
                if (startLogical < 0 || startPhysical < 0 || slabCount <= 0 || startPhysical + slabCount > totalSlabs) {
                    throw IOException(
                        "Invalid SlabRun(logical=$startLogical, phys=$startPhysical, count=$slabCount, totalSlabs=$totalSlabs)",
                    )
                }
                runs.add(SlabRun(startLogical, startPhysical, slabCount))
            }
            objects.add(SlabObjectEntry(UUID(msb, lsb), logicalSize, state, runs))
        }
        return VolumeMetadata(
            volumeLabel = label,
            metadataSeq = metadataSeq,
            writeEpoch = writeEpoch,
            totalSlabs = totalSlabs,
            freeSlabBitmap = bitmap,
            objects = objects,
        )
    }
}
