import org.gradle.api.GradleException
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

val expectedKeyAlias = "aetherdns-release"

val appVersionName = providers.gradleProperty("aetherdns.versionName").orElse("0.0.1").get()
val appVersionCode = providers.gradleProperty("aetherdns.versionCode").map { it.toInt() }.orElse(1).get()

// Release signing is read only from the environment and never from files in
// the repository. Missing, empty, mismatched, or wrong-alias credentials fail
// closed; there is no debug-signing fallback for release builds.
val releaseSigningProblem: String? = run {
    val storePath = System.getenv("AETHERDNS_KEYSTORE_PATH").orEmpty()
    val storePassword = System.getenv("KEYSTORE_PASSWORD").orEmpty()
    val alias = System.getenv("KEY_ALIAS").orEmpty()
    val keyPassword = System.getenv("KEY_PASSWORD").orEmpty()
    val missing = buildList {
        if (storePath.isBlank()) add("AETHERDNS_KEYSTORE_PATH")
        if (storePassword.isBlank()) add("KEYSTORE_PASSWORD")
        if (alias.isBlank()) add("KEY_ALIAS")
        if (keyPassword.isBlank()) add("KEY_PASSWORD")
    }
    when {
        missing.isNotEmpty() -> "missing or empty environment credentials: ${missing.joinToString(", ")}"
        alias != expectedKeyAlias -> "KEY_ALIAS must be $expectedKeyAlias"
        storePassword != keyPassword -> "KEYSTORE_PASSWORD and KEY_PASSWORD must match"
        !file(storePath).isFile -> "AETHERDNS_KEYSTORE_PATH does not point to a readable file"
        else -> null
    }
}

val releaseSigningRequested = gradle.startParameter.taskNames.any { taskName ->
    taskName.contains("Release", ignoreCase = true) ||
        taskName in setOf("assemble", "build", "bundle")
}

if (releaseSigningRequested && releaseSigningProblem != null) {
    throw GradleException("Release signing refused: $releaseSigningProblem")
}

android {
    namespace = "app.aetherdns"
    compileSdk = 36

    defaultConfig {
        applicationId = "app.aetherdns"
        minSdk = 33
        targetSdk = 36
        versionCode = appVersionCode
        versionName = appVersionName
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    signingConfigs {
        if (releaseSigningProblem == null) {
            create("release") {
                storeFile = file(System.getenv("AETHERDNS_KEYSTORE_PATH"))
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        getByName("debug") {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (releaseSigningProblem == null) {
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
        checkReleaseBuilds = true
        warningsAsErrors = true
        // O-7 fixes targetSdk at 36 and the A22 is arm64-only. Dependency
        // versions are pinned by T-1 and validated by CI, not bumped by lint.
        disable += setOf(
            "GradleDependency",
            "AndroidGradlePluginVersion",
            "OldTargetApi",
            "ChromeOsAbiSupport",
        )
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        allWarningsAsErrors.set(true)
    }
}

val verifyNativeLibrary = tasks.register("verifyNativeLibrary") {
    doLast {
        val nativeLib = file("src/main/jniLibs/arm64-v8a/libaetherdns_core.so")
        if (!nativeLib.isFile) {
            throw GradleException(
                "Missing native library: ${nativeLib.path}. Run scripts/build-native.sh before Gradle packaging.",
            )
        }
    }
}

tasks.named("preBuild") {
    dependsOn(verifyNativeLibrary)
}

tasks.configureEach {
    if ((name.startsWith("assemble") || name.startsWith("bundle") || name.startsWith("package")) &&
        name.contains("Release")
    ) {
        doFirst {
            if (releaseSigningProblem != null) {
                throw GradleException("Release signing refused: $releaseSigningProblem")
            }
        }
    }
}

dependencies {
    implementation(project(":core"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.datastore.preferences)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.core)
    debugImplementation(libs.androidx.compose.ui.tooling)
    testImplementation(kotlin("test-junit"))
    testImplementation(libs.kotlinx.serialization.json)
}
