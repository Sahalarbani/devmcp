plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.arbdevai.devmcp"
    compileSdk = 36
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "com.arbdevai.devmcp"
        minSdk = 29
        targetSdk = 34
        versionCode = 23
        versionName = "0.7.1"

        // Hanya arm64-v8a: binary cloudflared yang dibundel arm64,
        // HP target (Redmi 9C) arm64.
        ndk {
            abiFilters += "arm64-v8a"
        }
        vectorDrawables {
            useSupportLibrary = true
        }
    }

    signingConfigs {
        create("release") {
            // Di CI, keystore didekode dari secret KEYSTORE_BASE64 ke file
            // sementara dan path-nya diteruskan lewat env RELEASE_KEYSTORE.
            // Keystore asli tidak pernah masuk repo.
            val keystorePath = System.getenv("RELEASE_KEYSTORE")
            if (keystorePath != null && file(keystorePath).exists()) {
                storeFile = file(keystorePath)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            // Minify mati di Bagian 1: ukuran APK didominasi cloudflared
            // (~38 MB), R8 hanya menambah risiko tanpa manfaat berarti.
            isMinifyEnabled = false
            isShrinkResources = false
            signingConfig = signingConfigs.getByName("release")
        }
        debug {
            applicationIdSuffix = ".debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        jniLibs {
            // Wajib: libcloudflared.so harus diekstrak ke nativeLibraryDir
            // supaya bisa dieksekusi sebagai proses cloudflared.
            useLegacyPackaging = true
        }
    }

    applicationVariants.all {
        val variant = this
        outputs.all {
            val output = this as? com.android.build.gradle.internal.api.BaseVariantOutputImpl
            if (output != null) {
                val vName = variant.versionName ?: "0.0.0"
                output.outputFileName = if (variant.buildType.name == "release") {
                    "DevMCP-v$vName.apk"
                } else {
                    "DevMCP-v$vName-${variant.buildType.name}.apk"
                }
            }
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.core)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.kotlinx.coroutines.android)
    // Chart library Vico dari Maven Central (v0.7.1, permintaan user).
    implementation(libs.vico.compose.m3)

    // ADB wireless ke HP lain (v0.4.0), pendekatan terbukti DrxTool:
    // libadb-android 3.1.1 (TLS + SPAKE2) dari JitPack. Conscrypt
    // bundel WAJIB: libadb memanggil refleksi
    // org.conscrypt.Conscrypt.exportKeyingMaterial untuk SPAKE2, dan
    // Conscrypt platform Android 14 tidak punya method itu.
    // SpongyCastle (org.spongycastle) menggantikan BouncyCastle untuk
    // sertifikat pairing: kelas org.bouncycastle di bootclasspath
    // Android versi lama yang dipangkas bisa memicu
    // NoClassDefFoundError. AAR/JAR di-vendor di app/libs persis
    // DrxTool (resolusi Maven artefak ini pernah tidak andal).
    implementation(libs.libadb.android)
    implementation(files("libs/conscrypt-android-2.5.3.aar"))
    implementation(files("libs/spongycastle-core-1.58.0.0.jar"))
    implementation(files("libs/spongycastle-prov-1.58.0.0.jar"))
    implementation(files("libs/spongycastle-bcpkix-jdk15on-1.58.0.0.jar"))

    // Unit test logika murni alur ADB (pemilihan port anti-basi).
    testImplementation(libs.junit)
}
