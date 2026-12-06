import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import java.io.File
import java.util.zip.ZipFile
import javax.inject.Inject

plugins {
    alias(libs.plugins.android.application)
}

abstract class GenerateXposedApiDexTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val inputArtifacts: ConfigurableFileCollection

    @get:Internal
    abstract val sdkDir: DirectoryProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @get:Inject
    abstract val execOps: ExecOperations

    @TaskAction
    fun generate() {
        val outDir = outputDir.get().asFile
        outDir.mkdirs()

        val apiFile = inputArtifacts.files.firstOrNull {
            it.extension.equals("aar", ignoreCase = true) ||
                it.extension.equals("jar", ignoreCase = true)
        } ?: error("Missing libxposed api artifact in ${inputArtifacts.files}")

        val workDir = temporaryDir
        workDir.deleteRecursively()
        workDir.mkdirs()

        val classesJar = if (apiFile.extension.equals("aar", ignoreCase = true)) {
            val extractedJar = File(workDir, "classes.jar")
            ZipFile(apiFile).use { zip ->
                val entry = zip.getEntry("classes.jar")
                    ?: error("classes.jar missing from ${apiFile.name}")
                zip.getInputStream(entry).use { input ->
                    extractedJar.outputStream().use { output -> input.copyTo(output) }
                }
            }
            extractedJar
        } else {
            apiFile
        }

        val buildToolsRoot = File(sdkDir.get().asFile, "build-tools")
        val d8Name = if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
            "d8.bat"
        } else {
            "d8"
        }
        val d8Exe = buildToolsRoot.listFiles()
            ?.filter { it.isDirectory && File(it, d8Name).exists() }
            ?.maxWithOrNull(
                compareBy(
                    { dir -> dir.name.split('.').getOrNull(0)?.toIntOrNull() ?: 0 },
                    { dir -> dir.name.split('.').getOrNull(1)?.toIntOrNull() ?: 0 },
                    { dir -> dir.name.split('.').getOrNull(2)?.toIntOrNull() ?: 0 },
                    { dir -> dir.name },
                ),
            )
            ?.let { File(it, d8Name) }
            ?: error("Android build-tools $d8Name not found in $buildToolsRoot")

        val d8OutDir = File(workDir, "d8-out").apply { mkdirs() }
        execOps.exec {
            commandLine(
                d8Exe.absolutePath,
                "--release",
                "--min-api",
                "27",
                "--output",
                d8OutDir.absolutePath,
                classesJar.absolutePath,
            )
        }

        val generatedDex = File(d8OutDir, "classes.dex")
        check(generatedDex.isFile) { "d8 did not produce ${generatedDex.absolutePath}" }
        generatedDex.copyTo(File(outDir, "xposed_api.dex"), overwrite = true)
    }
}

val zygiskXposedApi by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}

android {
    namespace = "io.github.ezta23x.impadultra"
    compileSdk = 36
    ndkVersion = "27.2.12479018"

    defaultConfig {
        applicationId = "io.github.ezta23x.impadultra"
        minSdk = 27
        targetSdk = 36
        // 7-digit SemVer+stage: MAJOR*1_000_000 + MINOR*10_000 + PATCH*100 + stage (01..98 pre, 99 stable)
        versionCode = 1060201
        versionName = "1.6.2-pre.1"

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
        }

        externalNativeBuild {
            cmake {
                arguments += listOf("-DANDROID_STL=none")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    val releaseStorePath = System.getenv("ANDROID_KEYSTORE_FILE")
        ?: (findProperty("releaseStoreFile") as String?)
    val releaseStorePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")
        ?: (findProperty("releaseStorePassword") as String?)
    val releaseKeyAlias = System.getenv("ANDROID_KEY_ALIAS")
        ?: (findProperty("releaseKeyAlias") as String?)
    val releaseKeyPassword = System.getenv("ANDROID_KEY_PASSWORD")
        ?: (findProperty("releaseKeyPassword") as String?)

    signingConfigs {
        if (!releaseStorePath.isNullOrBlank() &&
            !releaseStorePassword.isNullOrBlank() &&
            !releaseKeyAlias.isNullOrBlank() &&
            !releaseKeyPassword.isNullOrBlank()
        ) {
            create("release") {
                storeFile = file(releaseStorePath)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.findByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    buildFeatures {
        buildConfig = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation(libs.dexkit)
    implementation(libs.kavaref.core)
    implementation(libs.kavaref.extension)
    compileOnly(libs.libxposed.api)
    zygiskXposedApi(libs.libxposed.api)
    implementation(libs.dexmaker)
    implementation(libs.androidx.annotation)

    testImplementation(libs.junit)
    testImplementation(libs.libxposed.api)
}

val generateZygiskXposedApiDex = tasks.register<GenerateXposedApiDexTask>("generateZygiskXposedApiDex") {
    inputArtifacts.from(zygiskXposedApi)
    sdkDir.set(androidComponents.sdkComponents.sdkDirectory)
    outputDir.set(layout.buildDirectory.dir("generated/zygiskAssets"))
}

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(
            generateZygiskXposedApiDex,
            GenerateXposedApiDexTask::outputDir,
        )
    }
}
