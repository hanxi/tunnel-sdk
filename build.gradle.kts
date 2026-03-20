plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.jetbrains.kotlin.android)
    id("maven-publish")
}

// Download cloudflared binaries before build if not already present
val downloadCloudflared by tasks.registering(Exec::class) {
    val arm64 = file("src/main/jniLibs/arm64-v8a/libcloudflared.so")
    val armv7 = file("src/main/jniLibs/armeabi-v7a/libcloudflared.so")
    val x86 = file("src/main/jniLibs/x86/libcloudflared.so")
    val x86_64 = file("src/main/jniLibs/x86_64/libcloudflared.so")
    onlyIf { !arm64.exists() || !armv7.exists() || !x86.exists() || !x86_64.exists() }
    commandLine("bash", "download_cloudflared.sh")
}

tasks.configureEach {
    if (name == "preBuild") {
        dependsOn(downloadCloudflared)
    }
}

android {
    namespace = "com.droidrun.tunnel"
    compileSdk = 34

    defaultConfig {
        minSdk = 30
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        consumerProguardFiles("consumer-rules.pro")
    }

    // Force extraction of native libs for cloudflared binary to work
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
    kotlinOptions {
        jvmTarget = "1.8"
    }

    // Publishing configuration for JitPack
    publishing {
        singleVariant("release") {
            withSourcesJar()
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)
}

// JitPack publishing configuration
publishing {
    publications {
        create<MavenPublication>("release") {
            groupId = "com.github.hanxi"
            artifactId = "tunnel-sdk"
            version = project.findProperty("VERSION_NAME") as String? ?: "1.0.0"

            afterEvaluate {
                from(components["release"])
            }
        }
    }
}
