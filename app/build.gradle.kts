plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
}

android {
    namespace = "com.hinnka.mycamera"
    compileSdk = 36
    ndkVersion = "29.0.14206865"

    defaultConfig {
        applicationId = "com.hinnka.mycamera"
        minSdk = 30
        targetSdk = 36
        versionCode = 170
        versionName = "1.29.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        
        ndk {
            abiFilters += listOf("arm64-v8a")
        }

        externalNativeBuild {
            cmake {
                arguments += "-DCMAKE_SHARED_LINKER_FLAGS=-Wl,-z,max-page-size=16384"
                // Build the JNI library and its dependencies, excluding libjpeg tools/tests.
                targets += "my-native-lib"
            }
        }
    }

    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
        create("release") {
            val storeFileProp = project.findProperty("RELEASE_STORE_FILE") as? String
            if (storeFileProp != null) {
                storeFile = file(storeFileProp)
                storePassword = project.findProperty("RELEASE_STORE_PASSWORD") as? String
                keyAlias = project.findProperty("RELEASE_KEY_ALIAS") as? String
                keyPassword = project.findProperty("RELEASE_KEY_PASSWORD") as? String
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            signingConfig = signingConfigs.getByName("debug")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("release")
        }
    }

    lint {
        // Keep fatal lint analysis off the Release packaging path.
        checkReleaseBuilds = false
    }

    flavorDimensions += "channel"
    productFlavors {
        create("dev") {
            dimension = "channel"
            applicationId = "com.hinnka.mycamera.dev"
        }
        create("google") {
            dimension = "channel"
        }
        create("default") {
            dimension = "channel"
            applicationId = "com.hinnka.mycamera.nx733j"
        }
        create("samsung") {
            dimension = "channel"
            applicationId = "com.samsung.android.scan3d"
        }
        create("meitu") {
            dimension = "channel"
            applicationId = "com.meitu.meiyancamera"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }

    androidResources {
        noCompress += "tflite"
    }

    packaging {
        // Qualcomm NPU (JIT): libQnnHtpPrepare.so and every other Hexagon generation's
        // Skel/Stub pair stay out - the LiteRT compiler plugin embeds the QNN lowering, and
        // this build targets the SM8750 (8 Elite) HTP v79 only. Devices without a v79 HTP
        // fail the runtime capability probe and run the models on GPU/CPU instead.
        // useLegacyPackaging keeps the QAIRT .so files uncompressed on disk so the QNN
        // backend can dlopen them from nativeLibraryDir.
        jniLibs {
            useLegacyPackaging = true
            excludes += listOf(
                "**/libQnnDsp.so",
                "**/libQnnDspV65Skel.so",
                "**/libQnnDspV65Stub.so",
                "**/libQnnDspV66Skel.so",
                "**/libQnnDspV66Stub.so",
                "**/libQnnGpu.so",
                "**/libQnnHtpPrepare.so",
                "**/libQnnHtpV68Skel.so",
                "**/libQnnHtpV68Stub.so",
                "**/libQnnHtpV69Skel.so",
                "**/libQnnHtpV69Stub.so",
                "**/libQnnHtpV73Skel.so",
                "**/libQnnHtpV73Stub.so",
                "**/libQnnHtpV75Skel.so",
                "**/libQnnHtpV75Stub.so",
                "**/libQnnHtpV81Skel.so",
                "**/libQnnHtpV81Stub.so",
            )
        }
    }

    sourceSets {
        getByName("dev") {
            java {
                srcDir("src/default/java")
            }
            manifest.srcFile("src/default/AndroidManifest.xml")
        }
        getByName("samsung") {
            java {
                srcDir("src/default/java")
            }
            manifest.srcFile("src/default/AndroidManifest.xml")
        }
        getByName("meitu") {
            java {
                srcDir("src/default/java")
            }
            manifest.srcFile("src/default/AndroidManifest.xml")
        }
    }
    
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
}

dependencies {

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.appcompat)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.fragment.ktx)
    implementation(libs.androidx.recyclerview)
    
    // ViewModel Compose
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    
    // Material Icons Core
    implementation(libs.androidx.material.icons.core)
    
    // Coil for image loading
    implementation(libs.coil.compose)

    // Telephoto for large image viewing with zoom support
    implementation("me.saket.telephoto:zoomable-image-coil:0.18.0")
    
    // Navigation Compose
    implementation(libs.androidx.navigation.compose)
    
    // ExifInterface for writing EXIF metadata
    implementation(libs.androidx.exifinterface)

    // HEIC export through the platform image encoder
    implementation(libs.androidx.heifwriter)
    
    // DataStore for user preferences
    implementation("androidx.datastore:datastore-preferences:1.0.0")
    implementation(libs.androidx.animation.core)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    implementation(libs.okhttp)
    implementation(libs.gson)

    // Bugly for default flavor
    "defaultImplementation"(libs.bugly.crashreport)
    "samsungImplementation"(libs.bugly.crashreport)
    "meituImplementation"(libs.bugly.crashreport)
    "devImplementation"(libs.bugly.crashreport)

    // Billing for google flavor
    "googleImplementation"(libs.google.billing)
    "googleImplementation"(libs.google.billing.ktx)

    // Reorderable for drag-and-drop list reordering
    implementation("sh.calvin.reorderable:reorderable:2.4.3")

    // Media3 for video playback and export
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.ui)
    implementation(libs.media3.effect)
    implementation(libs.media3.transformer)

    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.ui.test.junit4)
    debugImplementation(libs.androidx.ui.tooling)
    debugImplementation(libs.androidx.ui.test.manifest)

    // LiteRT: Interpreter for CPU models, CompiledModel for GPU-accelerated models
    implementation("com.google.ai.edge.litert:litert:2.3.2")
    implementation("com.google.ai.edge.litert:litert-gpu:2.3.2")
    implementation("com.google.ai.edge.litert:litert-support:2.3.2")

    // Qualcomm NPU lane for the same CompiledModel API: the LiteRT compiler plugin and
    // dispatch library (Accelerator.NPU) plus the QAIRT runtime libraries it drives.
    // The QAIRT version matches the one the litert-npu-runtime-qualcomm 2.3.2 samples pin
    // (2.50.0.260828); packaging keeps only the SM8750 HTP v79 Skel/Stub pair.
    implementation("com.google.ai.edge.litert:litert-npu-runtime-qualcomm:2.3.2")
    implementation("com.qualcomm.qti:qnn-runtime:2.50.0")
}
