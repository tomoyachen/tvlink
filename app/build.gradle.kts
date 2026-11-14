import javax.inject.Inject

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

evaluationDependsOn(":injector")
evaluationDependsOn(":ime")

android {
    namespace = "dev.tvlink"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.tvlink"
        minSdk = 26
        targetSdk = 36
        versionCode = 26
        versionName = "0.5.1"

        buildConfigField("boolean", "DIAGNOSTICS", "false")
    }

    buildTypes {
        // Diagnostic log, "导出诊断日志" and "读取电视信息" exist only in this build type
        // (assembleDiag). A build type rather than a -P switch, so that one Gradle run can never
        // carry diagnostics into a release build.
        create("diag") {
            initWith(getByName("debug"))
            versionNameSuffix = "-diag"
            buildConfigField("boolean", "DIAGNOSTICS", "true")
            matchingFallbacks += listOf("debug")
        }
        release {
            isMinifyEnabled = false
            // Signed with the debug key so the release APK is installable without extra setup.
            signingConfig = signingConfigs.getByName("debug")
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
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
}

/** Converts the injector jar into `injector.dex`, which the app pushes to the TV and runs with app_process. */
abstract class DexInjectorTask @Inject constructor(private val execOps: ExecOperations) : DefaultTask() {
    @get:InputFile
    abstract val injectorJar: RegularFileProperty

    @get:Input
    abstract val d8: Property<String>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun run() {
        val work = temporaryDir.apply { deleteRecursively(); mkdirs() }
        execOps.exec {
            commandLine(d8.get(), "--release", "--min-api", "19", "--output", work.absolutePath, injectorJar.get().asFile.absolutePath)
        }
        val out = outputDir.get().asFile.apply { deleteRecursively(); mkdirs() }
        File(work, "classes.dex").copyTo(File(out, "injector.dex"), overwrite = true)
    }
}

val dexInjector = tasks.register<DexInjectorTask>("dexInjector") {
    injectorJar.set(project(":injector").tasks.named<Jar>("jar").flatMap { it.archiveFile })
    d8.set(androidComponents.sdkComponents.sdkDirectory.map { "${it.asFile}/build-tools/${android.buildToolsVersion}/d8" })
}

/** Ships the :ime APK ("TVLink 远程输入") inside the app; TVLink installs it on the TV for text input. */
abstract class BundleImeTask : DefaultTask() {
    @get:InputFile
    abstract val imeApk: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun run() {
        val out = outputDir.get().asFile.apply { deleteRecursively(); mkdirs() }
        imeApk.get().asFile.copyTo(File(out, "tvlink-ime.apk"), overwrite = true)
    }
}

val bundleIme = tasks.register<BundleImeTask>("bundleIme") {
    dependsOn(":ime:assembleRelease")
    imeApk.set(project(":ime").layout.buildDirectory.file("outputs/apk/release/ime-release.apk"))
}

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(dexInjector, DexInjectorTask::outputDir)
        variant.sources.assets?.addGeneratedSourceDirectory(bundleIme, BundleImeTask::outputDir)
    }
}

dependencies {
    // dadb 2.0.0 is vendored in src/main/java/dadb (Apache 2.0) with a fix for pre-Android-7 adbd.
    implementation("com.squareup.okio:okio:3.9.0")
    testImplementation("junit:junit:4.13.2")

    implementation(platform("androidx.compose:compose-bom:2026.03.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.1")
}
