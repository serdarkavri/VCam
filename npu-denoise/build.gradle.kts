import java.io.File
import java.net.URI
import java.security.MessageDigest

plugins {
    alias(libs.plugins.android.library)
}

// NPU denoiser: NAFNet (SIDD) on the Hexagon NPU through LiteRT + Qualcomm's QNN delegate, for
// every photo mode. The model (MIT) is downloaded at build time by downloadDenoiser below.
android {
    compileSdk = 37
    buildToolsVersion = "37.0.0"
    namespace = "com.vcam.npu"

    defaultConfig {
        minSdk = 29
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(libs.litert)
    implementation(libs.litert.gpu)
    implementation(libs.qnn.litert.delegate)
    implementation(libs.qnn.runtime)
}

// NAFNet (Chen et al. 2022, MIT, megvii-research/NAFNet) trained on SIDD, converted by
// litert-community; pinned to a commit and checked against its SHA-256
abstract class DownloadDenoiser : DefaultTask() {
    @get:Input
    abstract val url: Property<String>

    @get:Input
    abstract val sha256: Property<String>

    @get:OutputFile
    abstract val model: RegularFileProperty

    @TaskAction
    fun download() {
        val target = model.get().asFile
        if (target.isFile && digest(target) == sha256.get()) return
        val partial = File(target.path + ".part")
        target.parentFile.mkdirs()
        URI(url.get()).toURL().openStream().use { input ->
            partial.outputStream().use { input.copyTo(it) }
        }
        val actual = digest(partial)
        if (actual != sha256.get()) {
            partial.delete()
            throw GradleException("Denoiser model checksum $actual, expected ${sha256.get()}")
        }
        if (!partial.renameTo(target)) throw GradleException("Unable to write $target")
    }

    private fun digest(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                md.update(buffer, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}

val downloadDenoiser = tasks.register<DownloadDenoiser>("downloadDenoiser") {
    url.set(
        "https://huggingface.co/litert-community/NAFNet-SIDD-width32-LiteRT/resolve/" +
            "59984b5234b24ccf2f324ce0ac49cd640b9d5b2c/nafnet_sidd_width32_fp16.tflite"
    )
    sha256.set("f8fbaa422411683c53e802cf7cc7cf9be0a0de00886ad4af057232e26b172a0c")
    model.set(layout.buildDirectory.file("denoiser/nafnet_sidd_width32_fp16.tflite"))
}

// Each variant's assets get the model from a task of their own (AGP sets that task's output
// folder); the download itself runs once
abstract class DenoiserAsset : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val model: RegularFileProperty

    @get:OutputDirectory
    abstract val output: DirectoryProperty

    @TaskAction
    fun copy() {
        val out = output.get().asFile
        out.deleteRecursively()
        out.mkdirs()
        val source = model.get().asFile
        source.copyTo(File(out, source.name))
    }
}

androidComponents {
    onVariants { variant ->
        val asset = tasks.register<DenoiserAsset>("${variant.name}DenoiserAsset") {
            model.set(downloadDenoiser.flatMap { it.model })
        }
        variant.sources.assets?.addGeneratedSourceDirectory(asset, DenoiserAsset::output)
    }
}
