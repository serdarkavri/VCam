plugins {
    alias(libs.plugins.android.library)
}

android {
    compileSdk = 37
    buildToolsVersion = "37.0.0"
    namespace = "com.particlesdevs.photoncamera.circularbarlib"

    defaultConfig {
        minSdk = 29
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // Sources, resources and manifest come from the PhotonCamera submodule.
    sourceSets["main"].apply {
        manifest.srcFile("../photon/circularbarlib/src/main/AndroidManifest.xml")
        java.srcDir("../photon/circularbarlib/src/main/java")
        res.srcDir("../photon/circularbarlib/src/main/res")
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.material)
}

android {
    lint {
        abortOnError = false
    }
}

// The library references a few resources that only the consuming module provides
// (as in Photon's own build), so it cannot be verified on its own.
afterEvaluate {
    tasks.matching { it.name == "verifyReleaseResources" }.configureEach { enabled = false }
}
