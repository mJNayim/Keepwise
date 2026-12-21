import java.util.Properties

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.kotlin.compose)
  alias(libs.plugins.kotlin.serialization)
  alias(libs.plugins.google.devtools.ksp)
}

android {
  namespace = "com.example"
  compileSdk { version = release(36) { minorApiLevel = 1 } }

  defaultConfig {
    applicationId = "com.keepwise.app"
    minSdk = 29
    targetSdk = 36
    versionCode = 24
    versionName = "1.5.7"

    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
  }

  androidResources {
    localeFilters += listOf("en", "bn")
  }

  val requestedTasks = gradle.startParameter.taskNames.map { it.lowercase() }
  val isBundleReleaseRequested = requestedTasks.any { it.contains("bundlerelease") }
  val isAssembleReleaseRequested = requestedTasks.any { it.contains("assemblerelease") }

  splits {
    abi {
      // AGP forbids ABI splits when producing an Android App Bundle (.aab).
      isEnable = !isBundleReleaseRequested
      reset()
      include("arm64-v8a", "armeabi-v7a")
      isUniversalApk = true
    }
  }

  // Dual-channel release signing (Google Play + GitHub APKs share ONE app-signing identity):
  // - GitHub APKs (`assembleRelease` / -PkeepwiseSigningMode=github): use the APP-SIGNING key
  //   from ignored `keystore.app-signing.properties` or APP_SIGNING_* environment variables.
  // - Google Play bundles (`bundleRelease` / -PkeepwiseSigningMode=play): use the separate UPLOAD key
  //   from ignored `keystore.upload.properties` or UPLOAD_* environment variables.
  // No insecure debug.keystore fallback is ever used for release builds.
  fun loadProps(fileName: String): Properties {
    val f = rootProject.file(fileName)
    return Properties().apply {
      if (f.isFile) {
        f.inputStream().use { load(it) }
      }
    }
  }

  val explicitSigningMode = (project.findProperty("keepwiseSigningMode") as? String)?.lowercase()?.trim()

  if (explicitSigningMode == "play" && isAssembleReleaseRequested) {
    throw GradleException("Refusing to sign GitHub release APKs (assembleRelease) with the Google Play upload key.")
  }
  if (explicitSigningMode == "github" && isBundleReleaseRequested) {
    throw GradleException("Refusing to sign a Google Play bundle (bundleRelease) with the app-signing key.")
  }

  val effectiveSigningMode = explicitSigningMode
    ?: if (isBundleReleaseRequested && !isAssembleReleaseRequested) "play" else "github"

  // Google Play bundles omit REQUEST_INSTALL_PACKAGES while keeping identical applicationId and signing identity.
  if (effectiveSigningMode == "play") {
    sourceSets.getByName("release").manifest.srcFile("src/play/AndroidManifest.xml")
  }

  val appSigningProps = loadProps("keystore.app-signing.properties")
  val appSigningKeyPath = System.getenv("APP_SIGNING_KEYSTORE_PATH")?.takeIf { it.isNotBlank() }
    ?: appSigningProps.getProperty("storeFile")?.takeIf { it.isNotBlank() }
  val appSigningStorePass = System.getenv("APP_SIGNING_STORE_PASSWORD")?.takeIf { it.isNotBlank() }
    ?: appSigningProps.getProperty("storePassword")?.takeIf { it.isNotBlank() }
  val appSigningKeyAlias = System.getenv("APP_SIGNING_KEY_ALIAS")?.takeIf { it.isNotBlank() }
    ?: appSigningProps.getProperty("keyAlias")?.takeIf { it.isNotBlank() }
    ?: "keepwise-app"
  val appSigningKeyPass = System.getenv("APP_SIGNING_KEY_PASSWORD")?.takeIf { it.isNotBlank() }
    ?: appSigningProps.getProperty("keyPassword")?.takeIf { it.isNotBlank() }
  val appSigningKeyFile = appSigningKeyPath?.let { file(it) }
  val hasAppSigning = appSigningKeyFile != null &&
    appSigningKeyFile.isFile &&
    !appSigningStorePass.isNullOrBlank() &&
    !appSigningKeyPass.isNullOrBlank()

  val uploadProps = loadProps("keystore.upload.properties")
  val uploadKeyPath = System.getenv("UPLOAD_KEYSTORE_PATH")?.takeIf { it.isNotBlank() }
    ?: uploadProps.getProperty("storeFile")?.takeIf { it.isNotBlank() }
  val uploadStorePass = System.getenv("UPLOAD_STORE_PASSWORD")?.takeIf { it.isNotBlank() }
    ?: uploadProps.getProperty("storePassword")?.takeIf { it.isNotBlank() }
  val uploadKeyAlias = System.getenv("UPLOAD_KEY_ALIAS")?.takeIf { it.isNotBlank() }
    ?: uploadProps.getProperty("keyAlias")?.takeIf { it.isNotBlank() }
    ?: "keepwise-upload"
  val uploadKeyPass = System.getenv("UPLOAD_KEY_PASSWORD")?.takeIf { it.isNotBlank() }
    ?: uploadProps.getProperty("keyPassword")?.takeIf { it.isNotBlank() }
  val uploadKeyFile = uploadKeyPath?.let { file(it) }
  val hasUploadSigning = uploadKeyFile != null &&
    uploadKeyFile.isFile &&
    !uploadStorePass.isNullOrBlank() &&
    !uploadKeyPass.isNullOrBlank()

  val localDebugKeystore = file("${rootDir}/debug.keystore")
  val hasLocalDebugKeystore = localDebugKeystore.isFile

  signingConfigs {
    if (hasAppSigning) {
      create("appSigning") {
        storeFile = appSigningKeyFile
        storePassword = appSigningStorePass
        keyAlias = appSigningKeyAlias
        keyPassword = appSigningKeyPass
      }
    }
    if (hasUploadSigning) {
      create("playUpload") {
        storeFile = uploadKeyFile
        storePassword = uploadStorePass
        keyAlias = uploadKeyAlias
        keyPassword = uploadKeyPass
      }
    }
    if (hasLocalDebugKeystore) {
      create("debugConfig") {
        storeFile = localDebugKeystore
        storePassword = "android"
        keyAlias = "androiddebugkey"
        keyPassword = "android"
      }
    }
  }

  buildTypes {
    release {
      isCrunchPngs = false
      isMinifyEnabled = true
      isShrinkResources = true
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      signingConfig = when (effectiveSigningMode) {
        "play" -> if (hasUploadSigning) signingConfigs.getByName("playUpload") else null
        else -> if (hasAppSigning) signingConfigs.getByName("appSigning") else null
      }
    }
    debug {
      if (hasLocalDebugKeystore) {
        signingConfig = signingConfigs.getByName("debugConfig")
      }
    }
    create("migrationTest") {
      initWith(getByName("debug"))
      applicationIdSuffix = ".migrationtest"
      matchingFallbacks += listOf("debug")
      if (hasLocalDebugKeystore) {
        signingConfig = signingConfigs.getByName("debugConfig")
      }
    }
  }
  if (project.hasProperty("migrationTestVariant")) {
    testBuildType = "migrationTest"
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
  }
  buildFeatures {
    compose = true
    buildConfig = true
  }
  lint {
    checkReleaseBuilds = false
    abortOnError = false
  }
  testOptions {
    unitTests {
      isIncludeAndroidResources = true
      all { it.forkEvery = 1 }
    }
  }
  dependenciesInfo {
    includeInApk = false
    includeInBundle = true
  }
  packaging {
    resources {
      excludes += setOf(
        "META-INF/*.version",
        "META-INF/LICENSE.txt",
        "META-INF/NOTICE.txt",
        "META-INF/LICENSE",
        "META-INF/NOTICE",
        "META-INF/licenses/**",
        "META-INF/*.md",
        "META-INF/*.txt",
        "META-INF/androidx/**",
        "DebugProbesKt.bin"
      )
    }
  }
}

// Unused plugins and dependencies omitted to keep APK size small and builds fast.
dependencies {
  implementation(platform(libs.androidx.compose.bom))
  implementation(libs.androidx.activity.compose)
  implementation(libs.androidx.compose.material.icons.core)
  implementation(libs.androidx.compose.material3)
  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.ui.graphics)
  implementation(libs.androidx.compose.ui.tooling.preview)
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.datastore.preferences)
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.lifecycle.viewmodel.compose)
  implementation(libs.androidx.navigation.compose)
  implementation(libs.androidx.room.ktx)
  implementation(libs.androidx.room.runtime)
  implementation(libs.androidx.sqlite.ktx)
  implementation(libs.androidx.work.runtime.ktx)
  implementation(libs.coil.compose)
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.kotlinx.coroutines.core)
  implementation(libs.kotlinx.serialization.json)
  implementation(libs.sqlcipher.android)
  implementation(libs.tink.android)
  implementation(libs.okhttp)
  implementation(libs.play.services.auth)
  implementation(libs.play.app.update.ktx)
  testImplementation(libs.androidx.compose.ui.test.junit4)
  testImplementation(libs.androidx.core)
  testImplementation(libs.androidx.junit)
  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)
  testImplementation(libs.robolectric)
  androidTestImplementation(platform(libs.androidx.compose.bom))
  androidTestImplementation(libs.androidx.compose.ui.test.junit4)
  androidTestImplementation(libs.androidx.espresso.core)
  androidTestImplementation(libs.androidx.junit)
  androidTestImplementation(libs.androidx.runner)
  debugImplementation(libs.androidx.compose.ui.test.manifest)
  debugImplementation(libs.androidx.compose.ui.tooling)
  "ksp"(libs.androidx.room.compiler)
}
