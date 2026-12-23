
# Keep `Companion` object fields of serializable classes.
# This avoids serializer lookup through `getDeclaredClasses` as done for named companion objects.
-if @kotlinx.serialization.Serializable class **
-keepclassmembers class <1> {
    static <1>$Companion Companion;
}

# Keep `serializer()` on companion objects (both default and named) of serializable classes.
-if @kotlinx.serialization.Serializable class ** {
    static **$* *;
}
-keepclassmembers class <2>$<3> {
    kotlinx.serialization.KSerializer serializer(...);
}

# Keep `INSTANCE.serializer()` of serializable objects.
-if @kotlinx.serialization.Serializable class ** {
    public static ** INSTANCE;
}
-keepclassmembers class <1> {
    public static <1> INSTANCE;
    kotlinx.serialization.KSerializer serializer(...);
}

# @Serializable and @Polymorphic are used at runtime for polymorphic serialization.
-keepattributes RuntimeVisibleAnnotations,AnnotationDefault

# Serializer for classes with named companion objects are retrieved using `getDeclaredClasses`.
# If you have any, uncomment and replace classes with those containing named companion objects.
#-keepattributes InnerClasses # Needed for `getDeclaredClasses`.
#-if @kotlinx.serialization.Serializable class
#com.example.myapplication.HasNamedCompanion, # <-- List serializable classes with named companions.
#com.example.myapplication.HasNamedCompanion2
#{
#    static **$* *;
#}
#-keepnames class <1>$$serializer { # -keepnames suffices; class is kept when serializer() is kept.
#    static <1>$$serializer INSTANCE;
#}

-keepnames class dev.jdtech.jellyfin.models.CollectionType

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

# Preserve BouncyCastle EC P-256 + X.509 certificate generation classes used by EphemeralTlsIdentity.
-keep class org.bouncycastle.asn1.x509.** { *; }
-keep class org.bouncycastle.asn1.x500.** { *; }
-keep class org.bouncycastle.cert.** { *; }
-keep class org.bouncycastle.operator.jcajce.** { *; }
