import java.net.URI

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val hostedSignalUrl = providers.gradleProperty("rideSignalUrl")
    .orElse(providers.environmentVariable("RIDE_SIGNAL_URL"))
    .orElse("").get().trim()

if (hostedSignalUrl.isNotEmpty()) {
    val endpoint = URI(hostedSignalUrl)
    require(endpoint.scheme == "wss" && endpoint.host != null && endpoint.rawPath == "/signal" &&
        endpoint.userInfo == null && endpoint.rawQuery == null && endpoint.rawFragment == null &&
        (endpoint.port == -1 || endpoint.port in 1..65535)
    ) { "rideSignalUrl must be a credential-free wss://host/signal URL" }
}

val verifyHostedRelease = tasks.register("verifyHostedRelease") {
    doLast {
        check(hostedSignalUrl.isNotEmpty()) { "Set rideSignalUrl or RIDE_SIGNAL_URL before building a release" }
    }
}
tasks.matching { it.name == "generateReleaseBuildConfig" }.configureEach { dependsOn(verifyHostedRelease) }

android {
    namespace = "org.rideintercom"
    compileSdk = 35

    defaultConfig {
        applicationId = "org.rideintercom"
        minSdk = 31
        targetSdk = 35
        versionCode = 10
        versionName = "0.6.2"
        buildConfigField("String", "HOSTED_SIGNAL_URL", "\"$hostedSignalUrl\"")
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".preview"
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin { jvmToolchain(21) }

dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.04.01"))
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("io.github.webrtc-sdk:android:150.7871.09")
    implementation("io.github.jaredmdobson:concentus:1.0.2")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.java-websocket:Java-WebSocket:1.6.0")
    implementation("org.slf4j:slf4j-nop:2.0.17")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250107")
}

kotlin.compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
