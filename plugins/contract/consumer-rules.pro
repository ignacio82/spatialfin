# Keep kotlinx.serialization serializers for @Serializable plugin contract DTOs under R8.
-if @kotlinx.serialization.Serializable class dev.jdtech.jellyfin.plugins.contract.**
-keepclassmembers class <1> {
    static <1>$Companion Companion;
}

-if @kotlinx.serialization.Serializable class dev.jdtech.jellyfin.plugins.contract.** {
    static **$* *;
}
-keepclassmembers class <2>$<3> {
    kotlinx.serialization.KSerializer serializer(...);
}
