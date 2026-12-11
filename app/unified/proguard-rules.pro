# XR system-extension callbacks cross a vendor bridge that still crashes in
# optimized alpha15 builds (see GEMINI.md "Build Quirks" / "R8 / ProGuard").
# Retain this platform type coverage for future minification retries, which
# must pass on-device Galaxy XR startup before release optimization is enabled.
-keep class com.android.extensions.xr.** { *; }

# Prevent Jetpack XR LifecycleOwners (e.g., StubProcessLifecycleOwner) from being
# prematurely garbage collected when R8 optimizes away fields that hold strong references.
-keep class androidx.xr.runtime.** { *; }
-keep class androidx.lifecycle.** { *; }

# Jetpack XR SceneCore / Impress JNI callbacks.
# scenecore-spatial-rendering's consumer rules only -keep the interfaces, so R8 full mode
# strips overriding methods on ImpressApiImpl's anonymous implementations, causing a JNI
# NoSuchMethodError / SIGABRT in libimpress_api_jni.so when loading/animating GLTF assets.
-keep class androidx.xr.scenecore.spatial.rendering.impress.AssetLoader { *; }
-keep class ** implements androidx.xr.scenecore.spatial.rendering.impress.AssetLoader { *; }
-keep class androidx.xr.scenecore.spatial.rendering.impress.AssetAnimator { *; }
-keep class ** implements androidx.xr.scenecore.spatial.rendering.impress.AssetAnimator { *; }

# ML Kit Barcode Scanning & Google Play Services Dynamite Loader
# Prevents R8 from stripping or mangling reflection / AIDL interfaces when
# communicating with unbundled Play Services barcode scanning models.
-keep class com.google.mlkit.** { *; }
-keep interface com.google.mlkit.** { *; }
-keep class com.google.android.gms.vision.** { *; }
-keep interface com.google.android.gms.vision.** { *; }
-keep class com.google.android.gms.internal.mlkit_vision_barcode.** { *; }
-keep interface com.google.android.gms.internal.mlkit_vision_barcode.** { *; }
-keep class com.google.android.gms.internal.mlkit_vision_barcode_bundled.** { *; }
-keep class com.google.android.gms.dynamic.** { *; }
-keep interface com.google.android.gms.dynamic.** { *; }
-keep class com.google.android.gms.dynamite.** { *; }
-keep interface com.google.android.gms.dynamite.** { *; }
-keep class com.google.android.gms.tasks.** { *; }
-keep interface com.google.android.gms.tasks.** { *; }
-keep class com.google.android.gms.common.** { *; }
-keep interface com.google.android.gms.common.** { *; }
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
-dontwarn com.google.mlkit.**
-dontwarn com.google.android.gms.**

# ZXing QR Code Core
-keep class com.google.zxing.** { *; }
-dontwarn com.google.zxing.**


# Media3 FFmpeg audio extension.
# DefaultRenderersFactory instantiates the extension renderers via
# Class.forName("androidx.media3.decoder.ffmpeg.FfmpegAudioRenderer") and swallows the
# ClassNotFoundException, so a renamed class fails *silently*: no crash, no log, just no
# AC-3 / E-AC-3 / TrueHD / DTS software decoding in release builds. Media3's own consumer
# rule is -keepclassmembers, which preserves the constructor but still lets R8 rename the
# class (verified: it became androidx.media3.decoder.ffmpeg.b), so the name has to be
# pinned here. Narrow on purpose — the class and its one reflective constructor, nothing
# else; the decoder implementation behind it stays fully optimizable.
-keep class androidx.media3.decoder.ffmpeg.FfmpegAudioRenderer {
    <init>(android.os.Handler, androidx.media3.exoplayer.audio.AudioRendererEventListener, androidx.media3.exoplayer.audio.AudioSink);
}

# Navigation Compose type-safe route classes & persisted Beam/TV backstack entries.
# Retain route classes and serializers so R8 optimization does not alter
# route identity, reflection descriptors, or destination route comparisons.
-keep class dev.spatialfin.**Route { *; }
-keepclassmembers class dev.spatialfin.**Route { *; }
-keep class dev.spatialfin.**NavEntry** { *; }
-keepclassmembers class dev.spatialfin.**NavEntry** { *; }

# Bouncy Castle provider and MD4 digest classes needed for SMB NTLM authentication (jcifs-ng).
# BouncyCastleProvider loads algorithm mappings dynamically by reflection using class name concatenation
# (e.g. "org.bouncycastle.jcajce.provider.digest.MD4$Mappings"), which R8 cannot detect statically.
-keep class org.bouncycastle.jce.provider.BouncyCastleProvider {
    public <init>();
    public <init>(...);
}
-keep class org.bouncycastle.jcajce.provider.digest.MD4** {
    public <init>();
    *;
}
-keep class org.bouncycastle.crypto.digests.MD4Digest {
    public <init>();
    public <init>(org.bouncycastle.crypto.digests.MD4Digest);
    *;
}
-keep class org.bouncycastle.jcajce.provider.digest.DigestAlgorithmProvider { *; }
-keep class org.bouncycastle.jcajce.provider.util.AlgorithmProvider { *; }

# Companion serialization DTOs (Kotlinx Serialization $$serializer + @SerialName preservation)
-keep class dev.jdtech.jellyfin.models.companion.** { *; }

# Local LAN setup server wire DTOs & SetupStage enum (@SerialName + $$serializer preservation)
-keep class dev.jdtech.jellyfin.setup.lan.** { *; }

# Spec 0 / Spec 1 Theater Audio (SendspinAvr) wire DTOs & serializers
-keep class dev.jdtech.jellyfin.cast.adapter.sendspinavr.** { *; }

# BouncyCastle 1.87 lightweight Post-Quantum ML-KEM-1024 (FIPS 203), X25519, and HKDF-SHA-512
# used by SpatialFin USB encrypted storage.
-keep class org.bouncycastle.crypto.generators.MLKEM** { *; }
-keep class org.bouncycastle.crypto.kems.MLKEM** { *; }
-keep class org.bouncycastle.crypto.params.MLKEM** { *; }
-keep class org.bouncycastle.pqc.crypto.mlkem.** { *; }
-keep class org.bouncycastle.crypto.generators.X25519** { *; }
-keep class org.bouncycastle.crypto.params.X25519** { *; }
-keep class org.bouncycastle.math.ec.rfc7748.** { *; }
-keep class org.bouncycastle.crypto.digests.SHA512Digest { *; }
-keep class org.bouncycastle.crypto.generators.HKDFBytesGenerator { *; }
-keep class org.bouncycastle.crypto.params.HKDFParameters { *; }

