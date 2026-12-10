import java.io.File
import javax.inject.Inject
import org.gradle.process.ExecOperations

plugins {
    alias(libs.plugins.android.library)
}

// Android ABI to Rust target. 32-bit x86 is left out: no phone ships it.
val rustTargets = mapOf(
    "arm64-v8a" to "aarch64-linux-android",
    "armeabi-v7a" to "armv7-linux-androideabi",
    "x86_64" to "x86_64-linux-android",
)
val rustLibs = layout.buildDirectory.dir("rust-libs")

android {
    compileSdk = 37
    buildToolsVersion = "37.0.0"
    ndkVersion = "30.0.16248370"
    namespace = "com.vcam.engine"

    defaultConfig {
        minSdk = 29
        consumerProguardFiles("consumer-rules.pro")
        ndk {
            abiFilters += rustTargets.keys
        }
        externalNativeBuild {
            cmake {
                arguments += "-DVCAM_RUST_LIB_DIR=${rustLibs.get().asFile.absolutePath}"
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

// Builds the Rust core (rust/) as a static library for each ABI, for CMake to link into the
// JNI library. Needs cargo and the Rust targets above: `rustup target add <target>`.
abstract class CargoBuild @Inject constructor(private val exec: ExecOperations) : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    @get:Internal
    abstract val manifest: RegularFileProperty

    @get:Input
    abstract val targets: MapProperty<String, String>

    @get:Internal
    abstract val cargoTarget: DirectoryProperty

    @get:OutputDirectory
    abstract val output: DirectoryProperty

    @TaskAction
    fun build() {
        val installed = File(System.getProperty("user.home"), ".cargo/bin/cargo")
        val cargo = if (installed.canExecute()) installed.path else "cargo"
        val targetDir = cargoTarget.get().asFile
        exec.exec {
            commandLine(
                listOf(
                    cargo, "build", "--release", "--locked",
                    "--manifest-path", manifest.get().asFile.path,
                    "--target-dir", targetDir.path,
                ) + targets.get().values.flatMap { listOf("--target", it) }
            )
        }
        val out = output.get().asFile
        out.deleteRecursively()
        targets.get().forEach { (abi, triple) ->
            File(targetDir, "$triple/release/libvcam_core.a")
                .copyTo(File(out, "$abi/libvcam_core.a"))
        }
    }
}

val cargoBuild = tasks.register<CargoBuild>("cargoBuild") {
    sources.from(fileTree("rust") { include("src/**", "Cargo.toml", "Cargo.lock") })
    manifest.set(layout.projectDirectory.file("rust/Cargo.toml"))
    targets.set(rustTargets)
    cargoTarget.set(layout.buildDirectory.dir("cargo"))
    output.set(rustLibs)
}

tasks.configureEach {
    if (name.startsWith("configureCMake") || name.startsWith("buildCMake")) {
        dependsOn(cargoBuild)
    }
}
