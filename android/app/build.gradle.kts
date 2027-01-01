import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// The server and the app share one version number
val appVersion = Regex("__version__ = \"(\\d+)\\.(\\d+)\\.(\\d+)\"")
    .find(rootDir.resolve("../server/phone_backup/__init__.py").readText())!!.groupValues.drop(1).map(String::toInt)

android {
    namespace = "io.github.elwinmage.phonebackup"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.elwinmage.phonebackup"
        minSdk = 34
        targetSdk = 36
        versionCode = appVersion[0] * 10000 + appVersion[1] * 100 + appVersion[2]
        versionName = appVersion.joinToString(".")
    }

    val keystore = System.getenv("KEYSTORE_FILE")
    if (!keystore.isNullOrEmpty()) {
        signingConfigs.create("release") {
            storeFile = file(keystore)
            storePassword = System.getenv("KEYSTORE_PASSWORD")
            keyAlias = "phone-backup"
            keyPassword = System.getenv("KEYSTORE_PASSWORD")
        }
    }
    buildTypes.release {
        // Without a key, a debug signature: enough for a test, but such an
        // application cannot be updated by one signed with another key
        signingConfig = signingConfigs.getByName(if (keystore.isNullOrEmpty()) "debug" else "release")
        isMinifyEnabled = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin.compilerOptions.jvmTarget.set(JvmTarget.JVM_17)

dependencies {
    testImplementation("junit:junit:4.13.2")
}
