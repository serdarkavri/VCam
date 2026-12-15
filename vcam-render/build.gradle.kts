import java.io.File

plugins {
    alias(libs.plugins.android.library)
}

val rustDir = layout.projectDirectory.dir("rust").asFile
val rustLib = File(rustDir, "target/aarch64-linux-android/release/libvcam_render.a")

android {
    compileSdk = 37
    buildToolsVersion = "37.0.0"
    ndkVersion = "27.0.12077973"
    namespace = "com.vcam.render"

    defaultConfig {
        minSdk = 29
        consumerProguardFiles("consumer-rules.pro")
        ndk {
            abiFilters += "arm64-v8a"
        }
        externalNativeBuild {
            cmake {
                arguments += listOf(
                    "-DVCAM_RENDER_RUST_LIB=${rustLib.absolutePath}",
                )
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
}

val cargoBuild = tasks.register<Exec>("cargoBuild") {
    workingDir = rustDir
    commandLine(
        "cargo", "build", "--release",
        "--target", "aarch64-linux-android",
    )
    inputs.file(File(rustDir, "Cargo.toml"))
    inputs.dir(File(rustDir, "src"))
    outputs.file(rustLib)
}

tasks.configureEach {
    if (name.startsWith("configureCMake") || name.startsWith("buildCMake")) {
        dependsOn(cargoBuild)
    }
}
