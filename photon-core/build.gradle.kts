plugins {
    alias(libs.plugins.android.library)
}

android {
    compileSdk = 37
    buildToolsVersion = "37.0.0"
    // Photon's prebuilt libncnn.a / Halide archives were built against this NDK.
    ndkVersion = "27.0.12077973"
    namespace = "com.particlesdevs.photoncamera"

    defaultConfig {
        minSdk = 29
        ndk {
            abiFilters += "arm64-v8a"
        }
        externalNativeBuild {
            cmake {
                arguments += listOf(
                    "-DPHOTON_OPTIMIZE_POST_SPIRV=OFF",
                    "-DPHOTON_BUILD_MCRAW=ON",
                )
            }
        }
        // Photon reads these two from its own BuildConfig.
        buildConfigField("String", "VERSION_NAME", "\"photon-core\"")
        buildConfigField("int", "VERSION_CODE", "1")
    }

    buildFeatures {
        buildConfig = true
        dataBinding = true
        viewBinding = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // Photon's source tree is the git submodule at ../photon. Its own manifest
    // declares the Photon app, so this library uses a minimal manifest instead.
    sourceSets["main"].apply {
        manifest.srcFile("src/main/AndroidManifest.xml")
        java.srcDir("../photon/app/src/main/java")
        java.srcDir("../photon/app/src/full/java")
        res.srcDir("../photon/app/src/main/res")
        assets.srcDir("../photon/app/src/main/assets")
        assets.srcDir("../photon/app/src/main/cpp/shaders/shared")
    }

    externalNativeBuild {
        cmake {
            path = file("../photon/app/src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    lint {
        abortOnError = false
    }
}

dependencies {
    implementation(project(":photon-circularbar"))
    implementation("de.hdodenhof:circleimageview:3.1.0")
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.constraintlayout)
    implementation("androidx.preference:preference-ktx:1.2.1")
    implementation("org.jetbrains:annotations:26.1.0")
    implementation("androidx.exifinterface:exifinterface:1.4.2")
    implementation("androidx.recyclerview:recyclerview:1.4.0")
    implementation("com.github.bumptech.glide:glide:5.0.5")
    annotationProcessor("com.github.bumptech.glide:compiler:5.0.5")
    implementation("commons-io:commons-io:20030203.000550")
    implementation("com.google.code.gson:gson:2.13.2")
    implementation("androidx.navigation:navigation-fragment-ktx:2.9.7")
    implementation("androidx.navigation:navigation-ui-ktx:2.9.7")
    implementation("com.davemorrissey.labs:subsampling-scale-image-view-androidx:3.10.0")
    implementation("androidx.viewpager2:viewpager2:1.1.0")
    implementation(libs.material)
    implementation("androidx.graphics:graphics-shapes:1.0.1")
    implementation("androidx.dynamicanimation:dynamicanimation:1.1.0")
    implementation(libs.androidx.core.ktx)
    implementation("com.anggrayudi:storage:2.2.0")
    implementation("me.zhanghai.android.libarchive:library:1.1.6")
}
