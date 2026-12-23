plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.kotlin.parcelize)
    alias(libs.plugins.ksp)
}

android {
    namespace = "dev.jdtech.jellyfin.data"
    compileSdk = Versions.COMPILE_SDK
    compileSdkMinor = Versions.COMPILE_SDK_MINOR
    buildToolsVersion = Versions.BUILD_TOOLS

    defaultConfig {
        minSdk = Versions.MIN_SDK
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        consumerProguardFile("proguard-rules.pro")

        ksp {
            arg("room.schemaLocation", "$projectDir/schemas")
            arg("room.generateKotlin", "true")
        }
    }

    androidComponents {
        onVariants { variant ->
            variant.buildConfigFields?.put(
                "VERSION_CODE",
                com.android.build.api.variant.BuildConfigField(
                    "int",
                    Versions.APP_CODE.toString(),
                    "Monotonically increasing version code",
                ),
            )
            variant.buildConfigFields?.put(
                "VERSION_NAME",
                com.android.build.api.variant.BuildConfigField(
                    "String",
                    "\"${Versions.APP_NAME}\"",
                    "Semantic version name",
                ),
            )
        }
    }

    buildTypes {
        named("release") { isMinifyEnabled = false }
        register("staging") { initWith(getByName("release")) }
    }

    compileOptions {
        sourceCompatibility = Versions.JAVA
        targetCompatibility = Versions.JAVA
    }

    buildFeatures { buildConfig = true }

    testOptions {
        // Robolectric shadows read real Android resources; include them so robolectric.properties
        // / AndroidManifest stubs resolve during off-device JVM tests.
        unitTests.isIncludeAndroidResources = true
    }
}

dependencies {
    implementation(projects.settings)
    implementation(libs.androidx.paging)
    implementation(libs.androidx.room.runtime)
    ksp(libs.androidx.room.compiler)
    implementation(libs.jellyfin.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.jcifs.ng) { exclude(group = "org.bouncycastle", module = "bcprov-jdk15on") }
    implementation(libs.bcprov.jdk18on)
    implementation(libs.bcpkix.jdk18on)
    implementation(libs.nfs4j) {
        // The read-only client does not use nfs4j's embedded server database.
        exclude(group = "com.sleepycat", module = "je")
    }
    implementation(libs.jmdns)
    implementation(libs.timber)
    testImplementation(libs.junit4)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.mockk)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.okhttp.mockwebserver.junit4)
    testImplementation(libs.robolectric)
    testImplementation(libs.turbine)
    androidTestImplementation(libs.junit4)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
}
