import java.net.URI
import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// CI builds number themselves so each APK installs as an update over the previous one.
val buildNumber = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1

// PDFium, prebuilt by https://github.com/bblanchon/pdfium-binaries, downloaded on the first build.
val pdfiumVersion = "8111"
val pdfiumBuilds = mapOf(
    "arm64-v8a" to ("android-arm64" to "727cb2645ece75d28d0b72f2ec05b82858ca3bfb6712cd333ffc248807016e2c"),
    "x86_64" to ("android-x64" to "e2c31cffe42ee3a34e2b9d6c6c254ddf5da1541ce2d82216171e9354c86f0a7c"),
)
val pdfiumDir = layout.buildDirectory.dir("pdfium/$pdfiumVersion").get().asFile

android {
    namespace = "com.sejin.pdfviewer"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.sejin.pdfviewer"
        minSdk = 26
        targetSdk = 35
        versionCode = buildNumber
        versionName = "0.2.$buildNumber"

        ndk {
            abiFilters += pdfiumBuilds.keys
        }
        externalNativeBuild {
            cmake {
                arguments += "-DPDFIUM_ROOT=${pdfiumDir.absolutePath}"
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    signingConfigs {
        // CI provides the release key; local release builds stay unsigned.
        System.getenv("RELEASE_KEYSTORE")?.let { keystore ->
            create("release") {
                storeFile = file(keystore)
                storeType = "pkcs12"
                storePassword = System.getenv("RELEASE_KEYSTORE_PASSWORD")
                keyAlias = "sejinpdf"
                keyPassword = System.getenv("RELEASE_KEYSTORE_PASSWORD")
            }
        }
    }

    buildTypes {
        // The published APK: not debuggable, so its private files can't be pulled over USB.
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    lint {
        // CI publishes the release build; lint findings shouldn't block it.
        checkReleaseBuilds = false
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("com.google.android.material:material:1.12.0")
}

val downloadPdfium by tasks.registering {
    outputs.dir(pdfiumDir)
    doLast {
        for ((abi, build) in pdfiumBuilds) {
            val (name, sha256) = build
            val target = File(pdfiumDir, abi)
            if (File(target, "lib/libpdfium.so").isFile) continue
            val archive = File(pdfiumDir, "pdfium-$name.tgz")
            archive.parentFile.mkdirs()
            URI("https://github.com/bblanchon/pdfium-binaries/releases/download/chromium/$pdfiumVersion/pdfium-$name.tgz")
                .toURL().openStream().use { input -> archive.outputStream().use { input.copyTo(it) } }
            val digest = MessageDigest.getInstance("SHA-256").digest(archive.readBytes())
                .joinToString("") { "%02x".format(it) }
            check(digest == sha256) { "PDFium $name checksum mismatch: $digest" }
            copy {
                from(tarTree(resources.gzip(archive)))
                into(target)
            }
            archive.delete()
        }
    }
}

tasks.configureEach {
    if (name.startsWith("configureCMake") || name.startsWith("buildCMake")) dependsOn(downloadPdfium)
}

/** Copies the license texts of PDFium and the libraries built into it into the app's assets. */
abstract class CopyLicensesTask : DefaultTask() {
    @get:InputDirectory
    abstract val pdfium: DirectoryProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun copy() {
        val target = outputDir.get().dir("licenses").asFile
        target.deleteRecursively()
        target.mkdirs()
        val root = pdfium.get().asFile
        File(root, "LICENSE").copyTo(File(target, "pdfium-binaries.txt"), overwrite = true)
        File(root, "licenses").listFiles()?.forEach { it.copyTo(File(target, "pdfium-" + it.name), overwrite = true) }
    }
}

val copyLicenses = tasks.register<CopyLicensesTask>("copyLicenses") {
    dependsOn(downloadPdfium)
    pdfium.set(File(pdfiumDir, "arm64-v8a"))
    outputDir.set(layout.buildDirectory.dir("generated/licenses"))
}

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(copyLicenses, CopyLicensesTask::outputDir)
    }
}
