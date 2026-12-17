import java.io.File
import java.util.Properties

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.compose.compiler)
  alias(libs.plugins.kotlin.serialization)
}

// SemVer + pre-release versioning convention (ADR-025)
val appVersionMajor = 0
val appVersionMinor = 2
val appVersionPatch = 0
val appPreReleaseTag = "" // Empty string for stable releases
val appVersionCode = 4           // Strictly monotonic integer per published build
val appVersionName =
  if (appPreReleaseTag.isBlank()) {
    "$appVersionMajor.$appVersionMinor.$appVersionPatch"
  } else {
    "$appVersionMajor.$appVersionMinor.$appVersionPatch-$appPreReleaseTag"
  }

android {
    namespace = "com.droidamp.player"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.droidamp.player"
        minSdk = 24
        targetSdk = 36
        versionCode = appVersionCode
        versionName = appVersionName
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    val releaseSigningProps = Properties().apply {
      val extPropsFile = File(System.getProperty("user.home"), ".config/droidamp-signing/signing.properties")
      if (extPropsFile.isFile) {
        extPropsFile.inputStream().use { load(it) }
      }
    }
    val envKeystorePath = providers.environmentVariable("DROIDAMP_KEYSTORE_PATH").orNull
    val envKeystorePassword = providers.environmentVariable("DROIDAMP_KEYSTORE_PASSWORD").orNull
    val envKeyAlias = providers.environmentVariable("DROIDAMP_KEY_ALIAS").orNull
    val envKeyPassword = providers.environmentVariable("DROIDAMP_KEY_PASSWORD").orNull

    val resolvedStoreFilePath = envKeystorePath ?: releaseSigningProps.getProperty("storeFile")
    val resolvedStorePassword = envKeystorePassword ?: releaseSigningProps.getProperty("storePassword")
    val resolvedKeyAlias = envKeyAlias ?: releaseSigningProps.getProperty("keyAlias")
    val resolvedKeyPassword = envKeyPassword ?: releaseSigningProps.getProperty("keyPassword")
    val hasReleaseSigning =
      !resolvedStoreFilePath.isNullOrBlank() &&
        File(resolvedStoreFilePath).isFile &&
        !resolvedStorePassword.isNullOrBlank() &&
        !resolvedKeyAlias.isNullOrBlank() &&
        !resolvedKeyPassword.isNullOrBlank()

    signingConfigs {
      if (hasReleaseSigning) {
        create("release") {
          storeFile = File(resolvedStoreFilePath!!)
          storePassword = resolvedStorePassword
          keyAlias = resolvedKeyAlias
          keyPassword = resolvedKeyPassword
        }
      }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // F-Droid reproducible builds: avoid embedding local git commit/dirty metadata in APK
            vcsInfo {
              include = false
            }
            if (hasReleaseSigning) {
              signingConfig = signingConfigs.getByName("release")
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
      compose = true
      aidl = false
      buildConfig = false
      shaders = false
    }

    packaging {
      resources {
        excludes += "/META-INF/{AL2.0,LGPL2.1}"
      }
    }

    // F-Droid compliance: exclude Google Play signing-block dependency metadata
    dependenciesInfo {
      includeInApk = false
      includeInBundle = false
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
  val composeBom = platform(libs.androidx.compose.bom)
  implementation(composeBom)
  androidTestImplementation(composeBom)

  // Core Android dependencies
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.activity.compose)
  implementation(libs.kotlinx.coroutines.android)

  // Audio (Media3) & Local Storage (SAF / DataStore) — strictly offline
  implementation(libs.androidx.media3.exoplayer)
  implementation(libs.androidx.media3.session)
  implementation(libs.androidx.media3.common)
  implementation(libs.androidx.datastore.preferences)
  implementation(libs.androidx.documentfile)

  // Arch Components
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.lifecycle.viewmodel.compose)

  // Compose
  implementation(libs.androidx.compose.foundation)
  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.ui.tooling.preview)
  implementation(libs.androidx.compose.material3)
  // Tooling
  debugImplementation(libs.androidx.compose.ui.tooling)
  // Instrumented tests
  androidTestImplementation(libs.androidx.compose.ui.test.junit4)
  debugImplementation(libs.androidx.compose.ui.test.manifest)

  // Local tests: jUnit, coroutines, Android runner
  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)

  // Instrumented tests: jUnit rules and runners
  androidTestImplementation(libs.androidx.test.core)
  androidTestImplementation(libs.androidx.test.ext.junit)
  androidTestImplementation(libs.androidx.test.runner)
  androidTestImplementation(libs.androidx.test.espresso.core)

  // Navigation
  implementation(libs.androidx.navigation3.ui)
  implementation(libs.androidx.navigation3.runtime)
  implementation(libs.androidx.lifecycle.viewmodel.navigation3)
}

tasks.withType<Test>().configureEach {
  providers.systemProperty("droidamp.benchmark").orNull?.let {
    systemProperty("droidamp.benchmark", it)
  }
  providers.systemProperty("droidamp.benchmark.out").orNull?.let {
    systemProperty("droidamp.benchmark.out", it)
  }
}
