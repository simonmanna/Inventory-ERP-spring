// AXEN Item Check, the test app of ADR-S114 step 0: does a scanned barcode belong to the item in front of the camera?
// It works without a connection, knows no server and shares no code with the till. It ends with the trial.
import java.net.URI
import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

/**
 * The image models come from their publisher at a fixed version and are checked by SHA-256; the repository does not hold them.
 *
 * A model that sorts pictures into classes hides the numbers this app compares in front of its last step. Their name is added
 * to what the file gives out: a protobuf reader joins two parts of the same message, so writing the addition behind the file is enough.
 */
abstract class FetchModels : DefaultTask() {
    /** For each model: file name, address, SHA-256, name of the inner value to give out (or nothing). */
    @get:Input abstract val models: ListProperty<List<String>>
    @get:OutputDirectory abstract val into: DirectoryProperty

    @TaskAction
    fun fetch() {
        val dir = into.get().asFile.apply { deleteRecursively(); mkdirs() }
        for ((file, address, sha256, inner) in models.get()) {
            val bytes = URI(address).toURL().openStream().use { it.readBytes() }
            val got = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            check(got == sha256) { "$file: the download has SHA-256 $got, expected $sha256" }
            dir.resolve(file).writeBytes(if (inner.isEmpty()) bytes else bytes + part(GRAPH, part(OUTPUT, part(NAME, inner.toByteArray()))))
        }
    }

    private fun part(field: Int, content: ByteArray): ByteArray = varint(field shl 3 or 2) + varint(content.size) + content

    private fun varint(n: Int): ByteArray {
        var rest = n
        var bytes = byteArrayOf()
        while (rest > 127) { bytes += (rest and 127 or 128).toByte(); rest = rest ushr 7 }
        return bytes + rest.toByte()
    }

    private companion object {
        // Field numbers in onnx.proto: ModelProto.graph, GraphProto.output, ValueInfoProto.name
        const val GRAPH = 7
        const val OUTPUT = 12
        const val NAME = 1
    }
}

val fetchModels = tasks.register<FetchModels>("fetchModels") {
    val hub = "https://huggingface.co/onnx-community"
    models.set(
        listOf(
            listOf(
                "dinov2-small.onnx", "$hub/dinov2-small/resolve/8b1f705a3a7f6f062f6bdd21986c1583d3ef105d/onnx/model_quantized.onnx",
                "c179f8f7f592449c4c1bca4cd124a7538021428c5ffb89afde9503935b197efb", "",
            ),
            listOf(
                "mobilenetv3-large.onnx", "$hub/mobilenetv3_large_100.ra_in1k/resolve/ded3e24c1c5a7972b79cf589903e00353a253217/onnx/model.onnx",
                "a88a7545cb3fbafffeb6f09140d56c88f73cebf6a892cd80cf8c5ce4f2a0293d", "/flatten/Flatten_output_0",
            ),
        ),
    )
    into.set(layout.buildDirectory.dir("generated/models"))
}

val itemCheckVersionCode = (findProperty("itemcheck.versionCode") as String?)?.toInt()
    ?: providers.exec { commandLine("git", "rev-list", "--count", "HEAD") }.standardOutput.asText.get().trim().toInt()

android {
    namespace = "com.inventoryerp.itemcheck"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "com.inventoryerp.itemcheck"
        minSdk = 26
        targetSdk = 36
        versionCode = itemCheckVersionCode
        versionName = (findProperty("itemcheck.versionName") as String?) ?: "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // Phones have ARM chips; the emulator of the checks asks for its own: -Pitemcheck.abis=x86_64
        ndk { abiFilters += ((findProperty("itemcheck.abis") as String?) ?: "arm64-v8a,armeabi-v7a").split(",") }
    }

    buildTypes {
        release {
            // Not made smaller, so that it runs the very code the checks ran. Signed again by hand before it goes on a phone.
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true }
    androidResources { noCompress += "onnx" }
    packaging { resources.excludes += "/META-INF/{AL2.0,LGPL2.1}" }
    lint {
        abortOnError = true
        checkReleaseBuilds = true
        // This detector crashes on Kotlin 2 sources ("Unexpected owner function: null"); the compiler checks opt-ins itself
        disable += setOf("UnsafeOptInUsageError", "UnsafeOptInUsageWarning")
    }
    testOptions { unitTests.isIncludeAndroidResources = true }
}

androidComponents {
    onVariants { it.sources.assets?.addGeneratedSourceDirectory(fetchModels, FetchModels::into) }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.6")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.6")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")

    implementation("androidx.camera:camera-core:1.5.3")
    implementation("androidx.camera:camera-camera2:1.5.3")
    implementation("androidx.camera:camera-lifecycle:1.5.3")
    implementation("androidx.camera:camera-view:1.5.3")

    // Both readers are the bundled kind: they work from the first start, without a connection
    implementation("com.google.mlkit:barcode-scanning:17.3.0")
    implementation("com.google.mlkit:text-recognition:16.0.1")
    // Runs the image models (ADR-S114)
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.32.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation("androidx.test:core:1.6.1")
    testImplementation(platform("androidx.compose:compose-bom:2026.12.00"))
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:core:1.6.1")
}
