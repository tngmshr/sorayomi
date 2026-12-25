import java.util.Properties

plugins {
    id("com.android.application")
}

val keyFile = rootProject.file("key.properties")
val keyProperties = Properties().apply {
    if (keyFile.isFile) keyFile.inputStream().use { load(it) }
}
fun signingProperty(name: String): String = keyProperties.getProperty(name)
    ?.takeIf { it.isNotBlank() }
    ?: error("android/key.properties に ${name} を設定してください。")

val webAssets = layout.buildDirectory.dir("generated/webassets")
val copyWebAssets by tasks.registering(Copy::class) {
    from(rootProject.layout.projectDirectory.dir("..")) {
        include("index.html", "style.css", "cat.js", "radar-forecast.js", "app.js", "sw.js", "manifest.webmanifest", "icons/**")
        include("cats/*.webp", "vendor/**")
    }
    into(webAssets.map { it.dir("www") })
}

android {
    namespace = "jp.tngm.sorayomi"
    compileSdk = 36

    defaultConfig {
        applicationId = "jp.tngm.sorayomi"
        minSdk = 29
        targetSdk = 36
        versionCode = 11400
        versionName = "1.14.0"
    }

    val releaseSigning = if (keyFile.isFile) {
        signingConfigs.create("release") {
            storeFile = rootProject.file(signingProperty("storeFile"))
            storePassword = signingProperty("storePassword")
            keyAlias = signingProperty("keyAlias")
            keyPassword = signingProperty("keyPassword")
        }
    } else signingConfigs.getByName("debug")

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = releaseSigning
        }
    }

    sourceSets.named("main") {
        assets.srcDir(webAssets.get().asFile)
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = true
    }
}

tasks.named("preBuild") {
    dependsOn(copyWebAssets)
}

dependencies {
    implementation("androidx.activity:activity:1.10.1")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("androidx.work:work-runtime:2.11.2")
}
