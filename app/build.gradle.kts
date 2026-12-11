import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Version is read from version.properties (written by the maintainer's
// release tooling) so release bumps don't dirty the tracked
// build.gradle.kts.
val versionProps = Properties().apply {
    val f = rootProject.file("version.properties")
    if (f.isFile) f.inputStream().use { load(it) }
}

// Machine-local build configuration (never tracked; template:
// local.properties.example at the repo root). It lives at
// ~/.config/audio-preamp/local.properties so every checkout and
// worktree on the machine shares one file. The build fails without
// it rather than silently running on placeholder values.
val machineConfig = Properties().apply {
    val f = File(System.getProperty("user.home"), ".config/audio-preamp/local.properties")
    if (!f.isFile) {
        throw GradleException(
            "Missing machine-local build config: ${f.path}\n" +
                "Copy local.properties.example to that path and fill in real values."
        )
    }
    f.inputStream().use { load(it) }
}
fun machineConfigPath(key: String): File {
    val raw = machineConfig.getProperty(key)
        ?: throw GradleException(
            "Machine-local build config is missing required key: $key\n" +
                "See local.properties.example at the repo root."
        )
    val expanded = if (raw.startsWith("~")) {
        File(System.getProperty("user.home"), raw.drop(1).trimStart('/'))
    } else {
        File(raw)
    }
    if (!expanded.isFile) {
        throw GradleException(
            "Machine-local build config key $key points at a file that " +
                "does not exist: ${expanded.path}"
        )
    }
    return expanded
}
val debugKeystore = machineConfigPath("preamp.debugKeystore")



android {
    namespace = "com.connor.audiopreamp"
    compileSdk = 35
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "com.connor.audiopreamp"
        minSdk = 26
        targetSdk = 35
        versionCode = (versionProps.getProperty("versionCode") ?: "1").toInt()
        versionName = versionProps.getProperty("versionName") ?: "1.0"
        vectorDrawables { useSupportLibrary = true }
        // Content hash of the app source, passed by the release script
        // as -Papp.sourceHash. Baked into the APK so the release script can
        // verify the built APK matches the source it was invoked against
        // (see read_apk_source_hash). Defaults to "dev" for local builds.
        buildConfigField(
            "String",
            "SOURCE_HASH",
            "\"SRCHASH:" + providers.gradleProperty("app.sourceHash").getOrElse("dev") + "\""
        )
    }

    signingConfigs {
        // Explicit debug signing from the machine-local config, so the
        // keystore (the install identity) is never a silent default.
        getByName("debug") {
            storeFile = debugKeystore
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
        }
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    buildFeatures { compose = true; buildConfig = true; aidl = true }
    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
    testOptions {
        unitTests { isIncludeAndroidResources = true }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    // Shizuku: PreampUserService runs in a Shizuku-spawned process (shell or
    // root uid), which is allowed to attach an AudioEffect to the global
    // output mix — the one thing a normal app uid can't do on Android 10+.
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")

    testImplementation("junit:junit:4.13.2")
    testImplementation("androidx.test:core:1.6.1")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation(platform("androidx.compose:compose-bom:2024.12.01"))
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
