import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.google.devtools.ksp")
}

val keystoreProperties = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.isFile) file.inputStream().use { load(it) }
}

fun signingSetting(key: String, envName: String): String? =
    (keystoreProperties.getProperty(key) ?: System.getenv(envName))?.takeIf { it.isNotBlank() }

val releaseStoreFile = signingSetting("storeFile", "RECKLESS_KEYSTORE_FILE")
    ?.let { rootProject.file(it) }
    ?.takeIf { it.isFile }

android {
    namespace = "com.reckless.chessmodule"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.reckless.chessmodule"
        minSdk = 28
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.0"
        multiDexEnabled = false
    }

    signingConfigs {
        if (releaseStoreFile != null) {
            create("release") {
                storeFile = releaseStoreFile
                storePassword = signingSetting("storePassword", "RECKLESS_KEYSTORE_PASSWORD")
                keyAlias = signingSetting("keyAlias", "RECKLESS_KEY_ALIAS")
                keyPassword = signingSetting("keyPassword", "RECKLESS_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            // Without a release keystore (public clones) the APK is signed with the debug key
            // so it still installs for testing. Never publish debug-signed builds.
            signingConfig = if (releaseStoreFile != null) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
        debug {
            isMinifyEnabled = false
        }
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += setOf(
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/*.kotlin_module"
            )
        }
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}

dependencies {
    compileOnly("io.github.libxposed:api:102.0.0")

    implementation(platform("com.highcapable.yukihookapi:yukihook-bom:1.5.2"))
    implementation("com.highcapable.yukihookapi:yukihook-core")
    implementation("com.highcapable.yukihookapi:yukihook-runtime-libxposed")
    implementation("com.highcapable.yukihookapi:yukihook-extension-kavaref")
    ksp(platform("com.highcapable.yukihookapi:yukihook-bom:1.5.2"))
    ksp("com.highcapable.yukihookapi:yukihook-compiler")
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}
