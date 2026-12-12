import java.io.File
import java.io.StringReader
import java.util.Properties
import org.gradle.api.GradleException

plugins {
    alias(libs.plugins.android.application)
}

val keystoreProps = Properties().apply {
    val text = providers.fileContents(
        rootProject.layout.projectDirectory.file("keystore.properties")
    ).asText.orNull
    if (text != null) {
        load(StringReader(text))
    }
}

fun signingValue(envName: String, propName: String): String? {
    val fromEnv = providers.environmentVariable(envName).orNull?.trim()
    if (!fromEnv.isNullOrEmpty()) return fromEnv
    return keystoreProps.getProperty(propName)?.trim()?.takeIf { it.isNotEmpty() }
}

val releaseStorePath = signingValue("ANDROID_KEYSTORE_PATH", "storeFile")
val releaseStorePassword = signingValue("ANDROID_KEYSTORE_PASSWORD", "storePassword")
val releaseKeyAlias = signingValue("ANDROID_KEY_ALIAS", "keyAlias")
val releaseKeyPassword = signingValue("ANDROID_KEY_PASSWORD", "keyPassword")
val releaseStoreFile = releaseStorePath?.let { path ->
    val candidate = File(path)
    if (candidate.isAbsolute) candidate else rootProject.file(path)
}

val missingSigningFields = buildList {
    if (releaseStorePath == null) add("ANDROID_KEYSTORE_PATH / storeFile")
    if (releaseStorePassword == null) add("ANDROID_KEYSTORE_PASSWORD / storePassword")
    if (releaseKeyAlias == null) add("ANDROID_KEY_ALIAS / keyAlias")
    if (releaseKeyPassword == null) add("ANDROID_KEY_PASSWORD / keyPassword")
}
val hasReleaseSigning = missingSigningFields.isEmpty() && releaseStoreFile?.isFile == true

android {
    namespace = "id.nookwatch.camera"
    compileSdk = 35

    defaultConfig {
        applicationId = "id.nookwatch.camera"
        minSdk = 26
        targetSdk = 35
        versionCode = 3
        versionName = "0.1.2"
        ndk {
            // Old phones are 32- or 64-bit ARM; x86_64 is for the emulator.
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = releaseStoreFile
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        abortOnError = true
        lintConfig = file("lint.xml")
        checkReleaseBuilds = false
    }

    bundle {
        language {
            // Keep both EN and ID strings bundled for in-app language switching.
            enableSplit = false
        }
    }
}

gradle.taskGraph.whenReady {
    val needsReleaseSigning = allTasks.any { task ->
        val name = task.name
        name.endsWith("Release") && (
            name.startsWith("assemble") ||
            name.startsWith("bundle") ||
            name.startsWith("package") ||
            name.startsWith("sign")
        )
    }
    if (needsReleaseSigning && !hasReleaseSigning) {
        val reason = if (missingSigningFields.isNotEmpty()) {
            "Missing release signing values: ${missingSigningFields.joinToString(", ")}."
        } else {
            "Release keystore file not found at configured path: $releaseStorePath"
        }
        throw GradleException(
            "$reason Set ANDROID_KEYSTORE_PATH, ANDROID_KEYSTORE_PASSWORD, ANDROID_KEY_ALIAS, and ANDROID_KEY_PASSWORD or configure android/keystore.properties before building a release."
        )
    }
}

dependencies {
    implementation(libs.okhttp)
    implementation(libs.webrtc)
    implementation(libs.zxing.core)

    testImplementation(libs.junit)
    testImplementation(libs.json)
    testImplementation(libs.okhttp.mockwebserver)
}
