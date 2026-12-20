plugins {
    alias(libs.plugins.android.library)
    id("spatialfin.android.library")
}

android {
    namespace = "dev.spatialfin.glasses"

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

dependencies {
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.timber)

    testImplementation(libs.junit4)
    testImplementation(libs.robolectric)
    testImplementation(libs.kotlinx.coroutines.test)
}
