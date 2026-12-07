package dev.jdtech.jellyfin.usb.store

import dev.jdtech.jellyfin.usb.crypto.UsbDeviceKeyStore
import dev.jdtech.jellyfin.usb.crypto.UsbVolumeCrypto
import dev.jdtech.jellyfin.usb.crypto.UsbVolumeKeySet
import dev.jdtech.jellyfin.usb.scsi.RawBlockDevice
import dev.jdtech.jellyfin.usb.scsi.UsbVolumeFullException
import java.io.IOException
import java.security.SecureRandom
import java.util.UUID
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * SpatialFin 4 MiB fixed-slab encrypted USB volume (`SFUSBPQ1`).
 *
 * Crash & security invariants:
 * - **Copy-on-write slab safety**: New writes only allocate slabs marked FREE (`0`) in the
 *   last committed [VolumeMetadata.freeSlabBitmap]. Previously committed slabs are never
 *   overwritten in place.
 * - **Crash-safe AES-256-GCM nonces**: On the first write of any mount session
 *   ([ensureDirtyWriteEpoch]), increments `writeEpoch` and commits a rotating metadata slot
 *   + `sync()` *before* writing any data block, preventing `(dataKey, nonce)` reuse after
 *   an abrupt physical unplug.
 * - **Instant O(1) deletion**: Deleting objects clears their slab bits and commits the next
 *   rotating metadata slot—zero background compaction and zero write amplification.
 */
class UsbSlabVolume private constructor(
    private val blockDevice: RawBlockDevice,
    val superblock: UsbSuperblock,
    private val keys: UsbVolumeKeySet,
    initialMetadata: VolumeMetadata,
    private val secureRandom: SecureRandom = SecureRandom(),
) {
    private val stateMutex = Mutex()

    private var metadata: VolumeMetadata = initialMetadata
    private val committedFreeBitmap: ByteArray = initialMetadata.freeSlabBitmap.copyOf()
    private val workingBitmap: ByteArray = initialMetadata.freeSlabBitmap.copyOf()
    private val objectsById: MutableMap<UUID, MutableObjectState> =
        initialMetadata.objects.associateByTo(LinkedHashMap(), { it.objectId }) { entry ->
            MutableObjectState(
                objectId = entry.objectId,
                logicalSizeBytes = entry.logicalSizeBytes,
                state = entry.state,
                runs = entry.runs.toMutableList(),
            )
        }

    private var dirtyWriteEpochCommitted = false
    private var seqInEpoch: Long = 0L
    private var closed = false

    val volumeId: UUID get() = superblock.volumeId
    val totalSlabs: Int get() = superblock.totalSlabs
    val volumeLabel: String get() = metadata.volumeLabel
    val metadataSeq: Long get() = metadata.metadataSeq
    val writeEpoch: Int get() = metadata.writeEpoch

    private data class MutableObjectState(
        val objectId: UUID,
        var logicalSizeBytes: Long,
        var state: SlabObjectState,
        val runs: MutableList<SlabRun>,
    ) {
        fun totalAllocatedSlabs(): Int = runs.sumOf { it.slabCount }

        fun toImmutable(): SlabObjectEntry = SlabObjectEntry(
            objectId = objectId,
            logicalSizeBytes = logicalSizeBytes,
            state = state,
            runs = runs.toList(),
        )
    }

    /** Returns total usable plaintext capacity of the volume (`totalSlabs * SLAB_PLAINTEXT_BYTES`). */
    fun totalUsableBytes(): Long = totalSlabs.toLong() * SlabFormatModels.SLAB_PLAINTEXT_BYTES.toLong()

    /** Returns currently free plaintext bytes based on free 4 MiB slabs. */
    suspend fun usableFreeBytes(): Long = stateMutex.withLock {
        ensureOpen()
        countFreeSlabsLocked(workingBitmap, totalSlabs).toLong() * SlabFormatModels.SLAB_PLAINTEXT_BYTES.toLong()
    }

    /** Returns snapshot of all objects currently recorded in the volume's metadata. */
    suspend fun listObjects(): List<SlabObjectEntry> = stateMutex.withLock {
        ensureOpen()
        objectsById.values.map { it.toImmutable() }
    }

    /** Returns the metadata entry for [objectId], or null if absent. */
    suspend fun getObject(objectId: UUID): SlabObjectEntry? = stateMutex.withLock {
        ensureOpen()
        objectsById[objectId]?.toImmutable()
    }

    /**
     * Pre-commits `writeEpoch + 1` on the first write intent of a mount session so that
     * `AES-256-GCM` nonces (`domain || writeEpoch || seqInEpoch`) never repeat even if a
     * previous mount crashed before committing data blocks.
     */
    suspend fun ensureDirtyWriteEpoch() = stateMutex.withLock {
        ensureOpen()
        ensureDirtyWriteEpochLocked()
    }

    /** Allocates or opens an [SlabObjectState.IN_PROGRESS] object for sequential chunk writes. */
    suspend fun openObjectForWrite(objectId: UUID): SlabObjectEntry = stateMutex.withLock {
        ensureOpen()
        ensureDirtyWriteEpochLocked()
        val existing = objectsById[objectId]
        if (existing != null) {
            if (existing.state == SlabObjectState.COMMITTED) {
                throw IOException("Object $objectId is already COMMITTED")
            }
            return@withLock existing.toImmutable()
        }
        val created = MutableObjectState(
            objectId = objectId,
            logicalSizeBytes = 0L,
            state = SlabObjectState.IN_PROGRESS,
            runs = mutableListOf(),
        )
        objectsById[objectId] = created
        commitMetadataLocked()
        created.toImmutable()
    }

    /**
     * Resets an [SlabObjectState.IN_PROGRESS] object back to 0 bytes (used when resuming
     * non-range-capable transcoded downloads or after an HTTP 200 / ETag mismatch).
     */
    suspend fun truncateInProgressObject(objectId: UUID) = stateMutex.withLock {
        ensureOpen()
        ensureDirtyWriteEpochLocked()
        val obj = objectsById[objectId] ?: return@withLock
        if (obj.state == SlabObjectState.COMMITTED) {
            throw IOException("Cannot truncate COMMITTED object $objectId")
        }
        freeRunsInBitmap(workingBitmap, obj.runs)
        obj.runs.clear()
        obj.logicalSizeBytes = 0L
        commitMetadataLocked()
    }

    /**
     * Appends one plaintext chunk (1..65,456 bytes) at [logicalChunkIndex] for [objectId],
     * allocating a new 4 MiB slab if needed. Does NOT commit metadata automatically so callers
     * can batch metadata commits every 4 slabs (`16,756,736` bytes).
     */
    suspend fun appendBlock(
        objectId: UUID,
        logicalChunkIndex: Long,
        plaintext: ByteArray,
        plaintextOffset: Int = 0,
        payloadLength: Int = plaintext.size - plaintextOffset,
    ) = stateMutex.withLock {
        ensureOpen()
        ensureDirtyWriteEpochLocked()
        val obj = objectsById[objectId]
            ?: throw IOException("Object $objectId not opened for write")
        if (obj.state != SlabObjectState.IN_PROGRESS) {
            throw IOException("Object $objectId is not IN_PROGRESS")
        }
        require(payloadLength in 1..SlabFormatModels.DATA_PAYLOAD_SIZE) {
            "Invalid chunk payloadLength=$payloadLength"
        }

        val logicalSlab = (logicalChunkIndex / SlabFormatModels.SLAB_BLOCKS.toLong()).toInt()
        val blockInSlab = (logicalChunkIndex % SlabFormatModels.SLAB_BLOCKS.toLong()).toInt()

        var physicalSlab = resolvePhysicalSlab(obj.runs, logicalSlab)
        if (physicalSlab < 0) {
            physicalSlab = allocateFreeSlabLocked()
            appendSlabRun(obj.runs, logicalSlab, physicalSlab)
        }
        val physicalBlockIndex = physicalSlab.toLong() * SlabFormatModels.SLAB_BLOCKS.toLong() + blockInSlab.toLong()

        val encryptedBlock = ByteArray(SlabFormatModels.PHYSICAL_BLOCK_SIZE)
        val seq = seqInEpoch++
        UsbVolumeCrypto.encryptDataBlock(
            keys = keys,
            writeEpoch = metadata.writeEpoch,
            seqInEpoch = seq,
            objectId = objectId,
            logicalChunkIndex = logicalChunkIndex,
            physicalBlockIndex = physicalBlockIndex,
            plaintext = plaintext,
            plaintextOffset = plaintextOffset,
            payloadLength = payloadLength,
            destBlock64KiB = encryptedBlock,
        )

        val byteOffset = superblock.dataStartOffset + physicalBlockIndex * SlabFormatModels.PHYSICAL_BLOCK_SIZE.toLong()
        writeBytesAtOffset(blockDevice, byteOffset, encryptedBlock)

        val newLogicalEnd = logicalChunkIndex * SlabFormatModels.DATA_PAYLOAD_SIZE.toLong() + payloadLength.toLong()
        if (newLogicalEnd > obj.logicalSizeBytes) {
            obj.logicalSizeBytes = newLogicalEnd
        }
    }

    /** Commits current object allocations and free-slab bitmap into the next rotating metadata slot + `sync()`. */
    suspend fun commitMetadata(): Long = stateMutex.withLock {
        ensureOpen()
        commitMetadataLocked()
    }

    /** Marks [objectId] as [SlabObjectState.COMMITTED] with [finalLogicalSizeBytes] and commits metadata + `sync()`. */
    suspend fun finalizeObject(objectId: UUID, finalLogicalSizeBytes: Long): Long = stateMutex.withLock {
        ensureOpen()
        val obj = objectsById[objectId] ?: throw IOException("Unknown object $objectId")
        obj.logicalSizeBytes = finalLogicalSizeBytes
        obj.state = SlabObjectState.COMMITTED
        commitMetadataLocked()
    }

    /**
     * Deletes all objects in [objectIds] in O(1), clearing their 4 MiB slab bits and committing
     * a single rotating metadata snapshot + `sync()`. Returns number of objects deleted.
     */
    suspend fun deleteObjects(objectIds: Collection<UUID>): Int = stateMutex.withLock {
        ensureOpen()
        var removed = 0
        for (id in objectIds) {
            val obj = objectsById.remove(id) ?: continue
            freeRunsInBitmap(workingBitmap, obj.runs)
            removed++
        }
        if (removed > 0) {
            commitMetadataLocked()
        }
        removed
    }

    /** Updates the mutable volume label inside encrypted metadata (superblocks remain write-once). */
    suspend fun renameVolume(newLabel: String): Long = stateMutex.withLock {
        ensureOpen()
        metadata = metadata.copy(volumeLabel = newLabel.trim().ifBlank { "SpatialFin USB" })
        commitMetadataLocked()
    }

    /**
     * Reads up to [length] decrypted bytes from [objectId] starting at [offset] into [dest] at [destOffset].
     * Returns bytes read, or `-1` on EOF.
     */
    suspend fun readObjectRange(
        objectId: UUID,
        offset: Long,
        dest: ByteArray,
        destOffset: Int = 0,
        length: Int = dest.size - destOffset,
    ): Int {
        require(offset >= 0L && length >= 0 && destOffset >= 0 && destOffset + length <= dest.size)
        if (length == 0) return 0

        val objSnapshot = stateMutex.withLock {
            ensureOpen()
            objectsById[objectId]?.toImmutable()
        } ?: throw IOException("USB object $objectId not found on volume $volumeId")

        if (offset >= objSnapshot.logicalSizeBytes) return -1

        val bytesToRead = minOf(length.toLong(), objSnapshot.logicalSizeBytes - offset).toInt()
        var remaining = bytesToRead
        var currentPos = offset
        var outOffset = destOffset
        val rawBlockBuf = ByteArray(SlabFormatModels.PHYSICAL_BLOCK_SIZE)

        while (remaining > 0) {
            val logicalChunk = currentPos / SlabFormatModels.DATA_PAYLOAD_SIZE.toLong()
            val offsetInChunk = (currentPos % SlabFormatModels.DATA_PAYLOAD_SIZE.toLong()).toInt()
            val logicalSlab = (logicalChunk / SlabFormatModels.SLAB_BLOCKS.toLong()).toInt()
            val blockInSlab = (logicalChunk % SlabFormatModels.SLAB_BLOCKS.toLong()).toInt()

            val physicalSlab = resolvePhysicalSlab(objSnapshot.runs, logicalSlab)
            if (physicalSlab < 0) {
                throw IOException("Missing slab mapping for object=$objectId logicalSlab=$logicalSlab")
            }
            val physicalBlockIndex = physicalSlab.toLong() * SlabFormatModels.SLAB_BLOCKS.toLong() + blockInSlab.toLong()
            val byteOffset = superblock.dataStartOffset + physicalBlockIndex * SlabFormatModels.PHYSICAL_BLOCK_SIZE.toLong()

            readBytesAtOffset(blockDevice, byteOffset, rawBlockBuf)
            val decrypted = UsbVolumeCrypto.decryptDataBlock(
                keys = keys,
                block64KiB = rawBlockBuf,
                expectedObjectId = objectId,
                expectedLogicalChunkIndex = logicalChunk,
                expectedPhysicalBlockIndex = physicalBlockIndex,
            )
            try {
                val availableInChunk = decrypted.size - offsetInChunk
                if (availableInChunk <= 0) break
                val copyLen = minOf(remaining, availableInChunk)
                System.arraycopy(decrypted, offsetInChunk, dest, outOffset, copyLen)
                remaining -= copyLen
                currentPos += copyLen
                outOffset += copyLen
            } finally {
                decrypted.fill(0)
            }
        }

        val totalRead = bytesToRead - remaining
        return if (totalRead == 0) -1 else totalRead
    }

    /** Flushes pending device cache (best-effort), zeroes active keys, and closes the block device. */
    suspend fun closeAndWipe(syncBeforeClose: Boolean = false) = stateMutex.withLock {
        if (closed) return@withLock
        if (syncBeforeClose) {
            runCatching { blockDevice.sync() }
        }
        closed = true
        keys.wipe()
        runCatching { blockDevice.close() }
    }

    /** Synchronous emergency key wipe + close for App Lock / fatal detach paths. */
    fun emergencyWipeAndClose() {
        closed = true
        keys.wipe()
        runCatching { blockDevice.close() }
    }

    private suspend fun ensureDirtyWriteEpochLocked() {
        if (dirtyWriteEpochCommitted) return
        val nextEpoch = metadata.writeEpoch + 1
        require(nextEpoch > 0) { "writeEpoch overflow" }
        metadata = metadata.copy(writeEpoch = nextEpoch)
        seqInEpoch = 0L
        commitMetadataLocked()
        dirtyWriteEpochCommitted = true
    }

    private suspend fun commitMetadataLocked(): Long {
        val nextSeq = metadata.metadataSeq + 1L
        val updated = VolumeMetadata(
            volumeLabel = metadata.volumeLabel,
            metadataSeq = nextSeq,
            writeEpoch = metadata.writeEpoch,
            totalSlabs = totalSlabs,
            freeSlabBitmap = workingBitmap.copyOf(),
            objects = objectsById.values.map { it.toImmutable() },
        )
        val encoded = SlabFormatModels.encodeVolumeMetadata(updated)
        val encryptedSlot = UsbVolumeCrypto.encryptMetadataSlot(
            keys = keys,
            metadataSeq = nextSeq,
            writeEpoch = updated.writeEpoch,
            plaintextMetadata = encoded,
            secureRandom = secureRandom,
        )
        val slotIndex = (nextSeq % SlabFormatModels.META_SLOT_COUNT.toLong()).toInt()
        val slotOffset = superblock.metaRingStartOffset + slotIndex.toLong() * SlabFormatModels.META_SLOT_SIZE.toLong()
        writeBytesAtOffset(blockDevice, slotOffset, encryptedSlot)
        blockDevice.sync()
        metadata = updated
        System.arraycopy(workingBitmap, 0, committedFreeBitmap, 0, workingBitmap.size)
        return nextSeq
    }

    private fun allocateFreeSlabLocked(): Int {
        // Never allocate a slab that is still marked allocated in EITHER workingBitmap OR committedFreeBitmap
        // so an interrupted write can never overwrite a slab still referenced by the last committed snapshot.
        for (slab in 0 until totalSlabs) {
            if (!isBitSet(workingBitmap, slab) && !isBitSet(committedFreeBitmap, slab)) {
                setBit(workingBitmap, slab, true)
                return slab
            }
        }
        throw UsbVolumeFullException(
            requiredBytes = SlabFormatModels.SLAB_PLAINTEXT_BYTES.toLong(),
            availableBytes = 0L,
        )
    }

    private fun ensureOpen() {
        if (closed || keys.isWiped()) {
            throw IOException("UsbSlabVolume $volumeId is closed or locked")
        }
    }

    companion object {
        private const val QUICK_WIPE_BOUNDARY_BYTES = 1 * 1024 * 1024 // 1 MiB head & tail

        /**
         * Reads Superblock A (falling back to Superblock B) without decrypting `VMK`, returning
         * the parsed [UsbSuperblock] if this drive is a SpatialFin PQ volume, or `null` if uninitialized.
         */
        suspend fun probeSuperblock(blockDevice: RawBlockDevice): UsbSuperblock? {
            if (blockDevice.capacityBytes < SlabFormatModels.DATA_START_OFFSET + SlabFormatModels.SLAB_SIZE_BYTES + 2L * SlabFormatModels.PHYSICAL_BLOCK_SIZE) {
                return null
            }
            val sbBuf = ByteArray(SlabFormatModels.SUPERBLOCK_SLOT_SIZE)
            runCatching { readBytesAtOffset(blockDevice, SlabFormatModels.SUPERBLOCK_A_OFFSET, sbBuf) }
                .onSuccess {
                    SlabFormatModels.decodeSuperblockOrNull(sbBuf)?.let { return it }
                }
            val sbBOffset = SlabFormatModels.superblockBOffset(blockDevice.capacityBytes)
            runCatching { readBytesAtOffset(blockDevice, sbBOffset, sbBuf) }
                .onSuccess {
                    SlabFormatModels.decodeSuperblockOrNull(sbBuf)?.let { return it }
                }
            return null
        }

        /**
         * Destructively initializes [blockDevice] as a SpatialFin 4 MiB fixed-slab PQ volume:
         * 1. Zeroes the first 1 MiB and final 1 MiB (removing existing MBR/GPT/FAT/exFAT headers).
         * 2. Writes immutable Superblock A (at 64 KiB) and Superblock B (at second-to-last 64 KiB boundary).
         * 3. Writes initial empty authenticated metadata snapshot in slot 0 and calls `sync()`.
         */
        suspend fun format(
            blockDevice: RawBlockDevice,
            label: String,
            keyStore: UsbDeviceKeyStore,
            volumeId: UUID = UUID.randomUUID(),
            secureRandom: SecureRandom = SecureRandom(),
        ): UsbSlabVolume {
            val totalSlabs = SlabFormatModels.computeTotalSlabs(blockDevice.capacityBytes)
            val publicKeys = keyStore.getOrCreatePublicKeys()
            val encapsulated = UsbVolumeCrypto.encapsulateNewVolume(
                publicKeys = publicKeys,
                volumeId = volumeId,
                totalSlabs = totalSlabs,
                secureRandom = secureRandom,
            )
            try {
                // 1. Wipe head 1 MiB and tail 1 MiB (plus entire 4 MiB metadata ring to erase stale slots).
                val zero64KiB = ByteArray(SlabFormatModels.PHYSICAL_BLOCK_SIZE)
                val headClearEnd = maxOf(
                    QUICK_WIPE_BOUNDARY_BYTES.toLong(),
                    SlabFormatModels.DATA_START_OFFSET,
                )
                var pos = 0L
                while (pos < headClearEnd) {
                    writeBytesAtOffset(blockDevice, pos, zero64KiB)
                    pos += SlabFormatModels.PHYSICAL_BLOCK_SIZE
                }
                val alignedCapacity = (blockDevice.capacityBytes / SlabFormatModels.PHYSICAL_BLOCK_SIZE) * SlabFormatModels.PHYSICAL_BLOCK_SIZE
                val tailStart = (alignedCapacity - QUICK_WIPE_BOUNDARY_BYTES).coerceAtLeast(SlabFormatModels.DATA_START_OFFSET)
                pos = tailStart
                while (pos < alignedCapacity) {
                    writeBytesAtOffset(blockDevice, pos, zero64KiB)
                    pos += SlabFormatModels.PHYSICAL_BLOCK_SIZE
                }

                // 2. Write immutable Superblock A & backup Superblock B
                val sbSlot = SlabFormatModels.encodeSuperblockSlot(encapsulated.superblock)
                writeBytesAtOffset(blockDevice, SlabFormatModels.SUPERBLOCK_A_OFFSET, sbSlot)
                val sbBOffset = SlabFormatModels.superblockBOffset(blockDevice.capacityBytes)
                writeBytesAtOffset(blockDevice, sbBOffset, sbSlot)

                // 3. Write initial empty metadata snapshot into slot 0
                val initialMeta = VolumeMetadata(
                    volumeLabel = label.trim().ifBlank { "SpatialFin USB" },
                    metadataSeq = 0L,
                    writeEpoch = 1,
                    totalSlabs = totalSlabs,
                    freeSlabBitmap = ByteArray(SlabFormatModels.bitmapByteLength(totalSlabs)),
                    objects = emptyList(),
                )
                val encodedMeta = SlabFormatModels.encodeVolumeMetadata(initialMeta)
                val encryptedSlot = UsbVolumeCrypto.encryptMetadataSlot(
                    keys = encapsulated.keys,
                    metadataSeq = 0L,
                    writeEpoch = 1,
                    plaintextMetadata = encodedMeta,
                    secureRandom = secureRandom,
                )
                writeBytesAtOffset(blockDevice, SlabFormatModels.META_RING_START_OFFSET, encryptedSlot)
                blockDevice.sync()

                return UsbSlabVolume(
                    blockDevice = blockDevice,
                    superblock = encapsulated.superblock,
                    keys = encapsulated.keys,
                    initialMetadata = initialMeta,
                    secureRandom = secureRandom,
                )
            } catch (t: Throwable) {
                encapsulated.keys.wipe()
                throw t
            }
        }

        /**
         * Mounts an existing SpatialFin PQ volume: reads Superblock A (failover B), decapsulates
         * `VMK` via [keyStore], verifies `HMAC-SHA-512`, and scans all 16 metadata slots to load
         * the highest valid authenticated `metadataSeq`.
         *
         * Returns `null` if App Lock is currently locked (`keyStore` cannot unwrap DEK).
         */
        suspend fun mount(
            blockDevice: RawBlockDevice,
            keyStore: UsbDeviceKeyStore,
            secureRandom: SecureRandom = SecureRandom(),
        ): UsbSlabVolume? {
            val superblock = probeSuperblock(blockDevice)
                ?: throw IOException("No valid SpatialFin USB superblock found")

            val keys = keyStore.withDecapsulationKeys { mlkemPriv, x25519Priv ->
                UsbVolumeCrypto.decapsulateVolume(superblock, mlkemPriv, x25519Priv)
            } ?: return null // App Lock is locked or keypair missing

            try {
                val bestMeta = loadLatestValidMetadata(blockDevice, superblock, keys)
                    ?: throw IOException("No valid authenticated metadata snapshot found on volume ${superblock.volumeId}")
                return UsbSlabVolume(
                    blockDevice = blockDevice,
                    superblock = superblock,
                    keys = keys,
                    initialMetadata = bestMeta,
                    secureRandom = secureRandom,
                )
            } catch (t: Throwable) {
                keys.wipe()
                throw t
            }
        }

        private suspend fun loadLatestValidMetadata(
            blockDevice: RawBlockDevice,
            superblock: UsbSuperblock,
            keys: UsbVolumeKeySet,
        ): VolumeMetadata? {
            // Scan all 16 rotating slot headers first (4 KiB per slot) and sort candidates descending by metadataSeq.
            val headerProbeBuf = ByteArray(maxOf(blockDevice.logicalBlockSize, 4096))
            data class SlotCandidate(val slotIndex: Int, val header: MetadataSlotHeader)
            val candidates = mutableListOf<SlotCandidate>()
            for (slotIdx in 0 until superblock.metaSlotCount) {
                val slotOffset = superblock.metaRingStartOffset + slotIdx.toLong() * superblock.metaSlotSizeBytes.toLong()
                runCatching {
                    readBytesAtOffset(blockDevice, slotOffset, headerProbeBuf)
                    val hdr = SlabFormatModels.decodeMetadataSlotHeader(headerProbeBuf)
                    candidates.add(SlotCandidate(slotIdx, hdr))
                }
            }
            candidates.sortByDescending { it.header.metadataSeq }

            for (cand in candidates) {
                val slotOffset = superblock.metaRingStartOffset + cand.slotIndex.toLong() * superblock.metaSlotSizeBytes.toLong()
                val totalNeeded = SlabFormatModels.META_SLOT_HEADER_SIZE + cand.header.ciphertextLength + UsbVolumeCrypto.GCM_TAG_BYTES
                val readSize = roundUpToBlock(totalNeeded, blockDevice.logicalBlockSize)
                val slotBuf = ByteArray(readSize)
                val decoded = runCatching {
                    readBytesAtOffset(blockDevice, slotOffset, slotBuf)
                    val (hdr, plaintext) = UsbVolumeCrypto.decryptMetadataSlot(keys, slotBuf)
                    val meta = SlabFormatModels.decodeVolumeMetadata(plaintext, superblock.totalSlabs)
                    if (meta.metadataSeq != hdr.metadataSeq || meta.writeEpoch != hdr.writeEpoch) {
                        throw IOException("Metadata inner header mismatch")
                    }
                    meta
                }.getOrNull()
                if (decoded != null) return decoded
            }
            return null
        }

        private fun roundUpToBlock(size: Int, blockSize: Int): Int {
            val rem = size % blockSize
            return if (rem == 0) size else size + (blockSize - rem)
        }

        private suspend fun readBytesAtOffset(blockDevice: RawBlockDevice, byteOffset: Long, dest: ByteArray) {
            val bs = blockDevice.logicalBlockSize
            require(byteOffset % bs == 0L && dest.size % bs == 0) {
                "Unaligned block read: offset=$byteOffset len=${dest.size} bs=$bs"
            }
            blockDevice.readBlocks(byteOffset / bs, dest.size / bs, dest, 0)
        }

        private suspend fun writeBytesAtOffset(blockDevice: RawBlockDevice, byteOffset: Long, src: ByteArray) {
            val bs = blockDevice.logicalBlockSize
            require(byteOffset % bs == 0L && src.size % bs == 0) {
                "Unaligned block write: offset=$byteOffset len=${src.size} bs=$bs"
            }
            blockDevice.writeBlocks(byteOffset / bs, src.size / bs, src, 0)
        }

        internal fun resolvePhysicalSlab(runs: List<SlabRun>, logicalSlab: Int): Int {
            var low = 0
            var high = runs.lastIndex
            while (low <= high) {
                val mid = (low + high) ushr 1
                val run = runs[mid]
                when {
                    logicalSlab < run.startLogicalSlab -> high = mid - 1
                    logicalSlab >= run.startLogicalSlab + run.slabCount -> low = mid + 1
                    else -> return run.startPhysicalSlab + (logicalSlab - run.startLogicalSlab)
                }
            }
            return -1
        }

        private fun appendSlabRun(runs: MutableList<SlabRun>, logicalSlab: Int, physicalSlab: Int) {
            val last = runs.lastOrNull()
            if (last != null &&
                last.startLogicalSlab + last.slabCount == logicalSlab &&
                last.startPhysicalSlab + last.slabCount == physicalSlab
            ) {
                runs[runs.lastIndex] = last.copy(slabCount = last.slabCount + 1)
            } else {
                runs.add(SlabRun(logicalSlab, physicalSlab, 1))
            }
        }

        private fun isBitSet(bitmap: ByteArray, index: Int): Boolean =
            ((bitmap[index ushr 3].toInt() ushr (index and 7)) and 1) != 0

        private fun setBit(bitmap: ByteArray, index: Int, allocated: Boolean) {
            val byteIdx = index ushr 3
            val mask = 1 shl (index and 7)
            bitmap[byteIdx] = if (allocated) {
                (bitmap[byteIdx].toInt() or mask).toByte()
            } else {
                (bitmap[byteIdx].toInt() and mask.inv()).toByte()
            }
        }

        private fun freeRunsInBitmap(bitmap: ByteArray, runs: List<SlabRun>) {
            for (run in runs) {
                for (i in 0 until run.slabCount) {
                    setBit(bitmap, run.startPhysicalSlab + i, false)
                }
            }
        }

        private fun countFreeSlabsLocked(bitmap: ByteArray, totalSlabs: Int): Int {
            var free = 0
            for (i in 0 until totalSlabs) {
                if (!isBitSet(bitmap, i)) free++
            }
            return free
        }
    }
}
