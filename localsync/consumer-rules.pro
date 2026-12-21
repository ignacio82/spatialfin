# Preserve Kotlinx Serialization wire models and discriminators under R8 full mode.
-keepattributes *Annotation*, InnerClasses, Signature
-keep,includedescriptorclasses class dev.spatialfin.localsync.protocol.** { *; }
-keepclassmembers class dev.spatialfin.localsync.protocol.** {
    *** Companion;
    *** serializer(...);
}
-keepclassmembers class dev.spatialfin.localsync.protocol.**$Companion {
    *** serializer(...);
}

# Preserve BouncyCastle EC P-256 + X.509 certificate generation classes used by EphemeralTlsContext.
-keep class org.bouncycastle.asn1.x509.** { *; }
-keep class org.bouncycastle.asn1.x500.** { *; }
-keep class org.bouncycastle.cert.** { *; }
-keep class org.bouncycastle.operator.jcajce.** { *; }
-keep class org.bouncycastle.jce.provider.BouncyCastleProvider { *; }
