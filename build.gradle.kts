plugins {
    id("com.android.application") version "8.7.3"
    id("org.jetbrains.kotlin.android") version "2.0.21"
}

val crateDir = (findProperty("crate.dir") as String?) ?: "../crate"
val imageUrl =
    (findProperty("image.url") as String?)
        ?: "https://dl.google.com/android/ferrochrome/{sdk}/{arch}/images.tar.gz"

android {
    namespace = "com.android.virtualization.terminal"
    compileSdk = 35
    ndkVersion = "27.2.12479018"

    defaultConfig {
        applicationId = "com.android.virtualization.terminal"
        minSdk = 34
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"

        ndk { abiFilters += listOf("arm64-v8a") }

        buildConfigField("String", "IMAGE_URL", "\"$imageUrl\"")

        externalNativeBuild {
            cmake {
                arguments += listOf("-DCRATE_INCLUDE_DIR=${file("$crateDir/include").absolutePath}")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("native/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    sourceSets {
        getByName("main") {
            manifest.srcFile("AndroidManifest.xml")
            java.srcDirs("java")
            res.srcDirs("res")
            assets.srcDirs("assets")
            aidl.srcDirs("aidl")
            jniLibs.srcDirs("jniLibs")
        }
    }

    buildFeatures {
        buildConfig = true
        aidl = true
    }

    androidResources {
        noCompress += listOf("gz")
    }

    packaging {
        jniLibs { useLegacyPackaging = true }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions { jvmTarget = "17" }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.fragment:fragment-ktx:1.8.5")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7")
    implementation("androidx.constraintlayout:constraintlayout:2.2.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.viewpager2:viewpager2:1.1.0")
    implementation("androidx.window:window:1.3.0")
    implementation("androidx.startup:startup-runtime:1.2.0")
    implementation("androidx.annotation:annotation:1.9.1")
    implementation("com.google.android.material:material:1.12.0")
    implementation("com.google.code.gson:gson:2.11.0")
    implementation("org.apache.commons:commons-compress:1.27.1")
}

val checkCrateLibs by tasks.registering {
    doLast {
        val lib = file("jniLibs/arm64-v8a/libcrate.so")
        val header = file("$crateDir/include/crate.h")
        if (!lib.exists()) {
            throw GradleException("jniLibs/arm64-v8a/libcrate.so is missing")
        }
        if (!header.exists()) {
            throw GradleException("$header is missing; pass -Pcrate.dir=<path to crate checkout>")
        }
    }
}

tasks.matching { it.name == "preBuild" }.configureEach { dependsOn(checkCrateLibs) }
