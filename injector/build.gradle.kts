import java.util.Properties

// Runs on the TV via `app_process`, not inside the phone app. Built into a dex and shipped as an asset.
plugins {
    `java-library`
}

java {
    sourceCompatibility = JavaVersion.VERSION_1_8
    targetCompatibility = JavaVersion.VERSION_1_8
}

val sdkDir: String = run {
    val props = Properties()
    rootProject.file("local.properties").takeIf { it.exists() }?.reader()?.use(props::load)
    props.getProperty("sdk.dir") ?: System.getenv("ANDROID_HOME") ?: error("Android SDK not found: set sdk.dir in local.properties")
}

dependencies {
    compileOnly(files("$sdkDir/platforms/android-36/android.jar"))
}

tasks.withType<JavaCompile>().configureEach {
    options.compilerArgs.add("-Xlint:-options")
}
