import java.io.File
import java.io.StringReader
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
}

val defaultVersionCode = 6
val defaultVersionName = "1.0.5"
val semverRegex = Regex("""^(\d+)\.(\d+)\.(\d+)(?:-[0-9A-Za-z.-]+)?(?:\+[0-9A-Za-z.-]+)?$""")
val tagSemverRegex = Regex("""^[vV](\d+\.\d+\.\d+(?:-[0-9A-Za-z.-]+)?(?:\+[0-9A-Za-z.-]+)?)$""")

fun normalizeReleaseVersion(
    raw: String,
    source: String,
): String {
    val normalized = raw.trim().removePrefix("v").removePrefix("V")
    if (!semverRegex.matches(normalized)) {
        throw GradleException(
            "Invalid release version '$raw' from $source. Expected semantic version like '1.0.6', 'v1.0.6', or '1.0.6-rc1'.",
        )
    }
    return normalized
}

fun computeVersionCodeFromSemver(versionName: String): Int {
    val match =
        semverRegex.matchEntire(versionName)
            ?: throw GradleException(
                "Cannot compute versionCode from non-semantic version '$versionName'. Provide -PreleaseVersionCode=<positive-int>.",
            )
    val major =
        match.groupValues[1].toIntOrNull()
            ?: throw GradleException("Major version component out of Int range in '$versionName'.")
    val minor =
        match.groupValues[2].toIntOrNull()
            ?: throw GradleException("Minor version component out of Int range in '$versionName'.")
    val patch =
        match.groupValues[3].toIntOrNull()
            ?: throw GradleException("Patch version component out of Int range in '$versionName'.")
    if (minor !in 0..99 || patch !in 0..99) {
        throw GradleException(
            "Minor ($minor) and patch ($patch) in '$versionName' must be in 0..99 for automatic versionCode calculation. Provide -PreleaseVersionCode=<positive-int> explicitly.",
        )
    }
    val computed = major.toLong() * 10000L + minor.toLong() * 100L + patch.toLong()
    if (computed <= defaultVersionCode || computed > Int.MAX_VALUE) {
        throw GradleException(
            "Computed versionCode ($computed) for '$versionName' must be greater than $defaultVersionCode and fit in Int. Provide -PreleaseVersionCode=<positive-int> explicitly.",
        )
    }
    return computed.toInt()
}

fun parseExplicitVersionCode(
    raw: String,
    source: String,
): Int {
    val parsed = raw.trim().toIntOrNull()
    if (parsed == null || parsed <= 0) {
        throw GradleException("Invalid versionCode '$raw' from $source. Expected a positive integer.")
    }
    return parsed
}

val explicitReleaseVersion =
    providers
        .gradleProperty("releaseVersion")
        .orNull
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?.let { normalizeReleaseVersion(it, "Gradle property 'releaseVersion'") }
        ?: providers
            .gradleProperty("versionName")
            .orNull
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { normalizeReleaseVersion(it, "Gradle property 'versionName'") }
        ?: providers
            .environmentVariable("RELEASE_VERSION")
            .orNull
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { normalizeReleaseVersion(it, "environment variable 'RELEASE_VERSION'") }

val gitRefType = providers.environmentVariable("GITHUB_REF_TYPE").orNull?.trim()
val tagReleaseVersion =
    if (gitRefType.isNullOrEmpty() || gitRefType.equals("tag", ignoreCase = true)) {
        providers
            .environmentVariable("GITHUB_REF_NAME")
            .orNull
            ?.trim()
            ?.let { refName -> tagSemverRegex.matchEntire(refName)?.groupValues?.get(1) }
    } else {
        null
    }

val resolvedReleaseVersion = explicitReleaseVersion ?: tagReleaseVersion
val resolvedVersionName = resolvedReleaseVersion ?: defaultVersionName

val explicitVersionCode =
    providers
        .gradleProperty("releaseVersionCode")
        .orNull
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?.let { parseExplicitVersionCode(it, "Gradle property 'releaseVersionCode'") }
        ?: providers
            .gradleProperty("versionCode")
            .orNull
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { parseExplicitVersionCode(it, "Gradle property 'versionCode'") }
        ?: providers
            .environmentVariable("RELEASE_VERSION_CODE")
            .orNull
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { parseExplicitVersionCode(it, "environment variable 'RELEASE_VERSION_CODE'") }
        ?: providers
            .environmentVariable("VERSION_CODE")
            .orNull
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { parseExplicitVersionCode(it, "environment variable 'VERSION_CODE'") }

val resolvedVersionCode =
    explicitVersionCode
        ?: resolvedReleaseVersion?.let { computeVersionCodeFromSemver(it) }
        ?: defaultVersionCode

android {
    namespace = "com.clashflux.android"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.clashflux.android"
        minSdk = 26
        targetSdk = 36
        versionCode = resolvedVersionCode
        versionName = resolvedVersionName
        base.archivesName.set("ClashFlux-Android-v$resolvedVersionName")

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    val requireReleaseSigning =
        providers
            .environmentVariable("RELEASE_REQUIRE_SIGNING")
            .orNull
            ?.equals("true", ignoreCase = true) == true
    val keystoreProps =
        Properties().apply {
            val propsContent =
                providers
                    .fileContents(
                        rootProject.layout.projectDirectory.file("keystore.properties"),
                    ).asText.orNull
            if (propsContent != null) {
                StringReader(propsContent).use { load(it) }
            }
        }
    val releaseStorePath =
        keystoreProps.getProperty("storeFile")
            ?: providers.environmentVariable("RELEASE_STORE_FILE").orNull
    val releaseStorePassword =
        keystoreProps.getProperty("storePassword")
            ?: providers.environmentVariable("RELEASE_STORE_PASSWORD").orNull
    val releaseKeyAlias =
        keystoreProps.getProperty("keyAlias")
            ?: providers.environmentVariable("RELEASE_KEY_ALIAS").orNull
    val releaseKeyPassword =
        keystoreProps.getProperty("keyPassword")
            ?: providers.environmentVariable("RELEASE_KEY_PASSWORD").orNull
    val resolvedReleaseStore =
        releaseStorePath
            ?.takeIf { it.isNotBlank() }
            ?.let { path ->
                val candidate = File(path)
                if (candidate.isAbsolute) candidate else rootProject.file(path)
            }
    val hasCompleteReleaseSigning =
        resolvedReleaseStore?.isFile == true &&
            !releaseStorePassword.isNullOrBlank() &&
            !releaseKeyAlias.isNullOrBlank() &&
            !releaseKeyPassword.isNullOrBlank()

    if (requireReleaseSigning && !hasCompleteReleaseSigning) {
        throw GradleException(
            "RELEASE_REQUIRE_SIGNING=true but release signing configuration is incomplete or keystore file is missing.",
        )
    }

    signingConfigs {
        create("release") {
            if (hasCompleteReleaseSigning) {
                storeFile = resolvedReleaseStore
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig =
                if (hasCompleteReleaseSigning) {
                    signingConfigs.getByName("release")
                } else {
                    signingConfigs.getByName("debug")
                }
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    buildFeatures {
        compose = true
        aidl = false
        buildConfig = true
        shaders = false
    }

    androidResources {
        localeFilters += listOf("zh", "en")
    }

    packaging {
        resources {
            excludes +=
                setOf(
                    "/META-INF/{AL2.0,LGPL2.1}",
                    "/META-INF/*.version",
                    "/META-INF/versions/**",
                    "/DebugProbesKt.bin",
                    "/kotlin-tooling-metadata.json",
                )
        }
        jniLibs {
            useLegacyPackaging = true
        }
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all {
                it.maxHeapSize = "2048m"
            }
        }
    }

    sourceSets {
        getByName("test") {
            kotlin.directories.add("src/sharedTest/java")
        }
        getByName("androidTest") {
            kotlin.directories.add("src/sharedTest/java")
        }
    }

    lint {
        ignoreTestSources = true
        checkTestSources = false
        checkGeneratedSources = false
        checkDependencies = false
        abortOnError = true
        warningsAsErrors = true
        checkReleaseBuilds = true
        htmlReport = true
        xmlReport = false
        textReport = false
        sarifReport = false
        disable +=
            setOf(
                "GradleDependency",
                "NewerVersionAvailable",
                "AndroidGradlePluginVersion",
                "OldTargetApi",
                "ChromeOsAbiSupport",
            )
    }
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        allWarningsAsErrors.set(true)
    }
}

dependencies {
    val composeBom = platform(libs.androidx.compose.bom)
    implementation(composeBom)
    testImplementation(composeBom)
    androidTestImplementation(composeBom)

    // Core Android dependencies
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)

    // Arch Components
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)

    // Compose
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)

    // Networking, Data, Serialization & Utilities
    implementation(libs.okhttp)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.snakeyaml)
    implementation(libs.kotlinx.serialization.json)
    // Tooling
    debugImplementation(libs.androidx.compose.ui.tooling)
    // Instrumented tests
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.test.manifest)

    // Local tests: jUnit, coroutines, Compose UI & Robolectric
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.androidx.compose.ui.test.junit4)
    testImplementation(libs.androidx.test.ext.junit)
    testImplementation(libs.robolectric)

    // Instrumented tests: jUnit rules and runners
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.espresso.core)
}
