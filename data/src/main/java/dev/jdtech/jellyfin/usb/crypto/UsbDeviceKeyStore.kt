package dev.jdtech.jellyfin.usb.crypto

import android.content.Context
import dev.jdtech.jellyfin.security.ContentKeyManager
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.bouncycastle.crypto.digests.SHA512Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.generators.MLKEMKeyPairGenerator
import org.bouncycastle.crypto.generators.X25519KeyPairGenerator
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.MLKEMKeyGenerationParameters
import org.bouncycastle.crypto.params.MLKEMParameters
import org.bouncycastle.crypto.params.MLKEMPrivateKeyParameters
import org.bouncycastle.crypto.params.MLKEMPublicKeyParameters
import org.bouncycastle.crypto.params.X25519KeyGenerationParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters

/** Public half of the device's Hybrid ML-KEM-1024 + X25519 identity keypair. */
data class UsbDevicePublicKeys(
    val mlkemPublicKey: ByteArray, // 1,568 bytes
    val x25519PublicKey: ByteArray, // 32 bytes
) {
    /** 32-byte SHA-256 fingerprint over `mlkemPublicKey || x25519PublicKey`. */
    fun fingerprint(): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(mlkemPublicKey)
        md.update(x25519PublicKey)
        return md.digest()
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is UsbDevicePublicKeys) return false
        return mlkemPublicKey.contentEquals(other.mlkemPublicKey) &&
            x25519PublicKey.contentEquals(other.x25519PublicKey)
    }

    override fun hashCode(): Int =
        31 * mlkemPublicKey.contentHashCode() + x25519PublicKey.contentHashCode()
}

/**
 * Manages the device-local Hybrid **ML-KEM-1024 (FIPS 203) + X25519** identity keypair
 * used to encapsulate and decapsulate SpatialFin encrypted USB volumes.
 *
 * Private key material (`sk_mlkem [3,168 B] || sk_x25519 [32 B] = 3,200 B`) is sealed in
 * software Conscrypt `AES/GCM/NoPadding` under a 32-byte key derived via `HKDF-SHA-512` from
 * [ContentKeyManager]'s 32-byte `DEK`. This:
 * 1. Avoids StrongBox <= 2 KiB HSM payload limits for the 3,200-byte PQ private key blob.
 * 2. Inherits [ContentKeyManager]'s cryptographic `Off / PIN / Biometric` App Lock wrapping
 *    and two-phase rekey lifecycle.
 * 3. Stores public keys in plaintext (AAD-authenticated) so initializing new USB drives
 *    never unseals private keys.
 *
 * Uses BouncyCastle 1.87's lightweight API directly (never JCA `"BC"`), keeping Android's
 * hardware-accelerated Conscrypt provider for `AES/GCM/NoPadding`.
 */
class UsbDeviceKeyStore constructor(
    private val keyFile: File,
    private val getDekOrNull: () -> ByteArray?,
    private val getOrCreateDek: () -> ByteArray,
    private val secureRandom: SecureRandom = SecureRandom(),
) {
    constructor(
        context: Context,
        contentKeyManager: ContentKeyManager,
    ) : this(
        keyFile = File(context.applicationContext.filesDir, KEY_FILENAME),
        getDekOrNull = { contentKeyManager.getDekOrNull() },
        getOrCreateDek = { contentKeyManager.getOrCreateDek() },
    )

    private val lock = Any()

    /** True if the sealed PQ identity file exists on disk. */
    fun hasDeviceKeys(): Boolean = synchronized(lock) { keyFile.exists() }

    /**
     * Returns the device's public PQ key bundle, lazily generating and sealing a new
     * ML-KEM-1024 + X25519 keypair on first use (requiring an unlocked DEK).
     */
    fun getOrCreatePublicKeys(): UsbDevicePublicKeys = synchronized(lock) {
        readKeyFileOrNull()?.let { parsed ->
            return UsbDevicePublicKeys(
                mlkemPublicKey = parsed.mlkemPublicKey,
                x25519PublicKey = parsed.x25519PublicKey,
            )
        }
        generateAndSealNewKeypair()
    }

    /** Returns the existing public keys without generating new material, or null if absent. */
    fun getExistingPublicKeysOrNull(): UsbDevicePublicKeys? = synchronized(lock) {
        readKeyFileOrNull()?.let { parsed ->
            UsbDevicePublicKeys(
                mlkemPublicKey = parsed.mlkemPublicKey,
                x25519PublicKey = parsed.x25519PublicKey,
            )
        }
    }

    /**
     * Unseals the private ML-KEM-1024 + X25519 keys using [ContentKeyManager]'s DEK, runs
     * [block] to decapsulate a volume master key, and immediately zeroes all sensitive buffers
     * in a `finally` block.
     *
     * Returns `null` if App Lock is currently locked (`getDekOrNull() == null`) or no key exists.
     */
    fun <T> withDecapsulationKeys(
        block: (mlkemPrivateKey: MLKEMPrivateKeyParameters, x25519PrivateKey: X25519PrivateKeyParameters) -> T,
    ): T? = synchronized(lock) {
        val parsed = readKeyFileOrNull() ?: return null
        val dek = getDekOrNull() ?: return null
        val wrapKey = ByteArray(32)
        var plaintextSk: ByteArray? = null
        var mlkemPriv: MLKEMPrivateKeyParameters? = null
        var x25519SkBytes: ByteArray? = null
        try {
            deriveKeyFileWrapKey(dek, parsed.salt, wrapKey)
            val cipher = Cipher.getInstance(GCM_TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(wrapKey, "AES"),
                GCMParameterSpec(GCM_TAG_BITS, parsed.nonce),
            )
            cipher.updateAAD(parsed.aadBytes)
            plaintextSk = try {
                cipher.doFinal(parsed.sealedSkWithTag)
            } catch (e: AEADBadTagException) {
                throw IOException(
                    "USB device PQ keypair cannot be decrypted (ContentKeyManager DEK rotated or key file corrupted)",
                    e,
                )
            }
            if (plaintextSk.size != COMBINED_SK_BYTES) {
                throw IOException("Corrupted USB PQ private key length: ${plaintextSk.size}")
            }
            val mlkemSkBytes = plaintextSk.copyOfRange(0, MLKEM_SK_BYTES)
            x25519SkBytes = plaintextSk.copyOfRange(MLKEM_SK_BYTES, COMBINED_SK_BYTES)
            try {
                mlkemPriv = MLKEMPrivateKeyParameters(MLKEMParameters.ml_kem_1024, mlkemSkBytes)
            } finally {
                mlkemSkBytes.fill(0)
            }
            val x25519Priv = X25519PrivateKeyParameters(x25519SkBytes, 0)
            block(mlkemPriv, x25519Priv)
        } finally {
            dek.fill(0)
            wrapKey.fill(0)
            plaintextSk?.fill(0)
            x25519SkBytes?.fill(0)
            runCatching { mlkemPriv?.destroy() }
        }
    }

    /** Permanently deletes `usb_device_pq_key.bin` (called during App Lock wipe / DEK rotation). */
    fun destroyDeviceKeys() = synchronized(lock) {
        if (keyFile.exists()) {
            // Overwrite with zeroes before unlink as defense-in-depth on FBE filesystems.
            runCatching {
                val zeros = ByteArray(keyFile.length().coerceAtMost(16_384L).toInt())
                FileOutputStream(keyFile).use { out ->
                    out.write(zeros)
                    out.flush()
                    out.fd.sync()
                }
            }
            keyFile.delete()
        }
        val tmp = File(keyFile.parentFile, "$KEY_FILENAME.tmp")
        if (tmp.exists()) tmp.delete()
    }

    private fun generateAndSealNewKeypair(): UsbDevicePublicKeys {
        val dek = getOrCreateDek()
        val wrapKey = ByteArray(32)
        val combinedSk = ByteArray(COMBINED_SK_BYTES)
        var mlkemPriv: MLKEMPrivateKeyParameters? = null
        var mlkemSkBytes: ByteArray? = null
        var x25519SkBytes: ByteArray? = null
        try {
            // 1. Generate ML-KEM-1024 keypair
            val mlkemGen = MLKEMKeyPairGenerator()
            mlkemGen.init(MLKEMKeyGenerationParameters(secureRandom, MLKEMParameters.ml_kem_1024))
            val mlkemPair = mlkemGen.generateKeyPair()
            val mlkemPub = mlkemPair.public as MLKEMPublicKeyParameters
            mlkemPriv = (mlkemPair.private as MLKEMPrivateKeyParameters)
                .withPreferredFormat(MLKEMPrivateKeyParameters.EXPANDED_KEY)
            val pkMlkem = mlkemPub.encoded
            mlkemSkBytes = mlkemPriv.encoded
            require(pkMlkem.size == MLKEM_PK_BYTES) { "Unexpected ML-KEM-1024 pk size: ${pkMlkem.size}" }
            require(mlkemSkBytes.size == MLKEM_SK_BYTES) { "Unexpected ML-KEM-1024 sk size: ${mlkemSkBytes.size}" }

            // 2. Generate X25519 keypair
            val x25519Gen = X25519KeyPairGenerator()
            x25519Gen.init(X25519KeyGenerationParameters(secureRandom))
            val x25519Pair = x25519Gen.generateKeyPair()
            val pkX25519 = (x25519Pair.public as X25519PublicKeyParameters).encoded
            x25519SkBytes = (x25519Pair.private as X25519PrivateKeyParameters).encoded
            require(pkX25519.size == X25519_PK_BYTES) { "Unexpected X25519 pk size: ${pkX25519.size}" }
            require(x25519SkBytes.size == X25519_SK_BYTES) { "Unexpected X25519 sk size: ${x25519SkBytes.size}" }

            System.arraycopy(mlkemSkBytes, 0, combinedSk, 0, MLKEM_SK_BYTES)
            System.arraycopy(x25519SkBytes, 0, combinedSk, MLKEM_SK_BYTES, X25519_SK_BYTES)

            // 3. Seal private keys with HKDF(DEK) + Conscrypt AES-256-GCM
            val salt = ByteArray(SALT_BYTES).also { secureRandom.nextBytes(it) }
            val nonce = ByteArray(GCM_NONCE_BYTES).also { secureRandom.nextBytes(it) }
            deriveKeyFileWrapKey(dek, salt, wrapKey)

            val aad = ByteBuffer.allocate(AAD_BYTES).order(ByteOrder.BIG_ENDIAN).apply {
                put(MAGIC)
                putShort(FORMAT_VERSION.toShort())
                put(pkMlkem)
                put(pkX25519)
            }.array()

            val cipher = Cipher.getInstance(GCM_TRANSFORMATION)
            cipher.init(
                Cipher.ENCRYPT_MODE,
                SecretKeySpec(wrapKey, "AES"),
                GCMParameterSpec(GCM_TAG_BITS, nonce),
            )
            cipher.updateAAD(aad)
            val sealedSkWithTag = cipher.doFinal(combinedSk)
            require(sealedSkWithTag.size == COMBINED_SK_BYTES + GCM_TAG_BYTES)

            val fileBytes = ByteBuffer.allocate(TOTAL_FILE_BYTES).order(ByteOrder.BIG_ENDIAN).apply {
                put(aad)
                put(salt)
                put(nonce)
                put(sealedSkWithTag)
            }.array()

            writeAtomically(fileBytes)

            return UsbDevicePublicKeys(mlkemPublicKey = pkMlkem, x25519PublicKey = pkX25519)
        } finally {
            dek.fill(0)
            wrapKey.fill(0)
            combinedSk.fill(0)
            mlkemSkBytes?.fill(0)
            x25519SkBytes?.fill(0)
            runCatching { mlkemPriv?.destroy() }
        }
    }

    private data class ParsedKeyFile(
        val aadBytes: ByteArray,
        val mlkemPublicKey: ByteArray,
        val x25519PublicKey: ByteArray,
        val salt: ByteArray,
        val nonce: ByteArray,
        val sealedSkWithTag: ByteArray,
    )

    private fun readKeyFileOrNull(): ParsedKeyFile? {
        if (!keyFile.exists()) return null
        val bytes = keyFile.readBytes()
        if (bytes.size != TOTAL_FILE_BYTES) {
            throw IOException("Invalid USB PQ key file size: expected $TOTAL_FILE_BYTES, got ${bytes.size}")
        }
        val magic = bytes.copyOfRange(0, MAGIC.size)
        if (!magic.contentEquals(MAGIC)) {
            throw IOException("Invalid USB PQ key file magic")
        }
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        buf.position(MAGIC.size)
        val version = buf.short.toInt() and 0xFFFF
        if (version != FORMAT_VERSION) {
            throw IOException("Unsupported USB PQ key file version: $version")
        }
        val aadBytes = bytes.copyOfRange(0, AAD_BYTES)
        val pkMlkem = bytes.copyOfRange(8, 8 + MLKEM_PK_BYTES)
        val pkX25519 = bytes.copyOfRange(8 + MLKEM_PK_BYTES, AAD_BYTES)
        val saltStart = AAD_BYTES
        val nonceStart = saltStart + SALT_BYTES
        val sealedStart = nonceStart + GCM_NONCE_BYTES
        return ParsedKeyFile(
            aadBytes = aadBytes,
            mlkemPublicKey = pkMlkem,
            x25519PublicKey = pkX25519,
            salt = bytes.copyOfRange(saltStart, nonceStart),
            nonce = bytes.copyOfRange(nonceStart, sealedStart),
            sealedSkWithTag = bytes.copyOfRange(sealedStart, TOTAL_FILE_BYTES),
        )
    }

    private fun writeAtomically(bytes: ByteArray) {
        keyFile.parentFile?.mkdirs()
        val tmp = File(keyFile.parentFile, "$KEY_FILENAME.tmp")
        FileOutputStream(tmp).use { out ->
            out.write(bytes)
            out.flush()
            out.fd.sync()
        }
        try {
            Files.move(
                tmp.toPath(),
                keyFile.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(tmp.toPath(), keyFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    companion object {
        const val KEY_FILENAME = "usb_device_pq_key.bin"
        private val MAGIC = "SFPQK1".toByteArray(Charsets.US_ASCII) // 6 B
        private const val FORMAT_VERSION = 1
        const val MLKEM_PK_BYTES = 1_568
        const val MLKEM_SK_BYTES = 3_168
        const val X25519_PK_BYTES = 32
        const val X25519_SK_BYTES = 32
        const val COMBINED_SK_BYTES = MLKEM_SK_BYTES + X25519_SK_BYTES // 3,200 B

        private const val SALT_BYTES = 32
        private const val GCM_NONCE_BYTES = 12
        private const val GCM_TAG_BYTES = 16
        private const val GCM_TAG_BITS = 128
        private const val GCM_TRANSFORMATION = "AES/GCM/NoPadding"

        private const val AAD_BYTES = 6 + 2 + MLKEM_PK_BYTES + X25519_PK_BYTES // 1,608 B
        const val TOTAL_FILE_BYTES = AAD_BYTES + SALT_BYTES + GCM_NONCE_BYTES + COMBINED_SK_BYTES + GCM_TAG_BYTES // 4,868 B

        private val HKDF_KEY_WRAP_INFO = "SpatialFin-USB-PQ-KeyWrap-v1".toByteArray(Charsets.US_ASCII)

        internal fun deriveKeyFileWrapKey(dek: ByteArray, salt: ByteArray, out32: ByteArray) {
            val hkdf = HKDFBytesGenerator(SHA512Digest())
            hkdf.init(HKDFParameters(dek, salt, HKDF_KEY_WRAP_INFO))
            hkdf.generateBytes(out32, 0, 32)
        }
    }
}
