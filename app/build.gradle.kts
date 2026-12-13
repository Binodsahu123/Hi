plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.kotlin.compose)
  alias(libs.plugins.google.devtools.ksp)
  alias(libs.plugins.roborazzi)
  alias(libs.plugins.secrets)
}

android {
  namespace = "com.swift.browser"
  compileSdk = 36
  ndkVersion = "28.2.13676358"

  defaultConfig {
    applicationId = "com.swift.browser"
    minSdk = 24
    targetSdk = 35
    versionCode = 1
    versionName = "1.0"
    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
  }

  sourceSets {
    getByName("main") {
      jniLibs.srcDirs("src/main/jniLibs")
    }
  }

  signingConfigs {
    create("release") {
      val releaseKeystore = file("${rootDir}/release.keystore")
      val keystorePath = System.getenv("KEYSTORE_PATH") ?: "${rootDir}/my-upload-key.jks"
      val hasEnvKeystore = file(keystorePath).exists() && System.getenv("STORE_PASSWORD") != null
      if (releaseKeystore.exists()) {
        storeFile = releaseKeystore
        storePassword = "B5binod@123"
        keyAlias = "swiftbrowser"
        keyPassword = "B5binod@123"
      } else if (hasEnvKeystore) {
        storeFile = file(keystorePath)
        storePassword = System.getenv("STORE_PASSWORD")
        keyAlias = "upload"
        keyPassword = System.getenv("KEY_PASSWORD")
      } else {
        storeFile = file("${rootDir}/debug.keystore")
        storePassword = "android"
        keyAlias = "androiddebugkey"
        keyPassword = "android"
      }
      enableV1Signing = true
      enableV2Signing = true
    }
    create("debugConfig") {
      storeFile = file("${rootDir}/debug.keystore")
      storePassword = "android"
      keyAlias = "androiddebugkey"
      keyPassword = "android"
      enableV1Signing = true
      enableV2Signing = true
    }
  }

  buildTypes {
    release {
      isCrunchPngs = false
      isMinifyEnabled = false
      isShrinkResources = false
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      signingConfig = signingConfigs.getByName("release")
    }
    debug {
      signingConfig = signingConfigs.getByName("debugConfig")
    }
  }

  splits {
    abi {
      isEnable = false
      reset()
      include("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
      isUniversalApk = true
    }
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
  }

  packaging {
    jniLibs {
      useLegacyPackaging = true
    }
    dex {
      useLegacyPackaging = true
    }
    resources {
      excludes += listOf(
        "/META-INF/{AL2.0,LGPL2.1}",
        "/META-INF/LICENSE*",
        "/META-INF/NOTICE*",
        "/META-INF/DEPENDENCIES",
        "/META-INF/INDEX.LIST",
        "/META-INF/*.version",
        "/META-INF/com.android.tools/**",
        "DebugProbesKt.bin"
      )
    }
  }

  buildFeatures {
    compose = true
    buildConfig = true
  }

  testOptions { unitTests { isIncludeAndroidResources = true } }
}

secrets {
  propertiesFileName = if (rootProject.file(".env").exists()) ".env" else ".env.example"
  if (rootProject.file(".env.example").exists()) {
    defaultPropertiesFileName = ".env.example"
  }
}

dependencies {
    implementation(project(":adblock-rust-engine"))
    implementation(project(":reader-engine"))
    implementation(project(":ai-engine"))
    implementation(project(":database-core"))
  implementation(project(":web-studio"))
  implementation("androidx.media:media:1.7.0")
  implementation(platform(libs.androidx.compose.bom))
  implementation(platform(libs.firebase.bom))
  implementation(libs.accompanist.permissions)
  implementation(libs.androidx.activity.compose)
  implementation(libs.androidx.camera.camera2)
  implementation(libs.androidx.camera.core)
  implementation(libs.androidx.camera.lifecycle)
  implementation(libs.androidx.camera.view)
  implementation(libs.androidx.compose.material.icons.core)
  implementation(libs.androidx.compose.material.icons.extended)
  implementation(libs.androidx.compose.material3)
  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.ui.graphics)
  implementation(libs.androidx.compose.ui.tooling.preview)
  implementation(libs.androidx.core.ktx)
  implementation("androidx.core:core-splashscreen:1.0.1")
  implementation(libs.androidx.datastore.preferences)
  implementation(libs.androidx.biometric)
  implementation(libs.androidx.fragment.ktx)
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.lifecycle.viewmodel.compose)
  implementation(libs.androidx.navigation.compose)
  implementation(libs.androidx.room.ktx)
  implementation(libs.androidx.room.runtime)
  implementation(libs.androidx.webkit)
  implementation(libs.coil.compose)
  implementation(libs.coil.video)
  implementation(libs.converter.moshi)
  implementation(libs.firebase.ai)
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.kotlinx.coroutines.core)
  implementation(libs.logging.interceptor)
  implementation(libs.moshi.kotlin)
  implementation(libs.okhttp)
  implementation(libs.play.services.location)
  implementation(libs.retrofit)
  testImplementation(libs.androidx.compose.ui.test.junit4)
  testImplementation(libs.androidx.core)
  testImplementation(libs.androidx.junit)
  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)
  testImplementation(libs.robolectric)
  testImplementation(libs.roborazzi)
  testImplementation(libs.roborazzi.compose)
  testImplementation(libs.roborazzi.junit.rule)
  androidTestImplementation(platform(libs.androidx.compose.bom))
  androidTestImplementation(libs.androidx.compose.ui.test.junit4)
  androidTestImplementation(libs.androidx.espresso.core)
  androidTestImplementation(libs.androidx.junit)
  androidTestImplementation(libs.androidx.runner)
  debugImplementation(libs.androidx.compose.ui.test.manifest)
  debugImplementation(libs.androidx.compose.ui.tooling)
  "ksp"(libs.androidx.room.compiler)
  "ksp"(libs.moshi.kotlin.codegen)
  
  implementation(project(":ui-core"))
  implementation(project(":desktop-engine"))
  implementation(project(":analytics-core"))
  implementation(project(":browser-engine"))
  implementation(project(":security-engine"))
  implementation(project(":settings-engine"))
  implementation(project(":news-engine"))
  implementation(project(":reader-engine"))
  implementation(project(":bookmark-engine"))
  implementation(project(":history-engine"))
  implementation(project(":cookie-engine"))
  implementation(project(":tab-engine"))
  implementation(project(":search-engine"))
  implementation(project(":extension-engine"))
  implementation(project(":permission-engine"))
  implementation(project(":translate-engine"))
  implementation(project(":notification-engine"))
  implementation(project(":image-engine"))
  implementation(project(":video-engine"))
  implementation(project(":audio-engine"))
  implementation(project(":download-engine"))
  implementation(project(":download-ui-engine"))
  implementation(project(":web-studio"))
  implementation(project(":weather-engine"))
  implementation(project(":antivirus-engine"))
  implementation(project(":data-saver-engine"))
  implementation(project(":privacy-shield-engine"))
  implementation(project(":network-stats-engine"))
  implementation(project(":battery-saver-engine"))
  implementation(project(":network-core"))
  implementation(project(":vpn-engine"))
  implementation(project(":password-engine"))
  implementation(project(":private-mode-engine"))
}

tasks.register("copyApkToOutputs") {
    val targetRootDir = rootDir
    val targetBuildDir = layout.buildDirectory.get().asFile

    doLast {
        // Keep APKs/AABs strictly inside app/build/outputs/ (do not duplicate into workspace root
        // build-outputs/ or .build-outputs/, so workspace sync never drops large project assets).
        listOf(File(targetRootDir, "build-outputs"), File(targetRootDir, ".build-outputs")).forEach { dir ->
            if (dir.exists()) {
                dir.deleteRecursively()
            }
        }

        listOf("debug", "release").forEach { variant ->
            val apkDir = File(targetBuildDir, "outputs/apk/$variant")
            if (apkDir.exists()) {
                val standardApk = File(apkDir, "app-$variant.apk")
                val splitApk = File(apkDir, "app-universal-$variant.apk").takeIf { it.exists() }
                    ?: File(apkDir, "app-arm64-v8a-$variant.apk").takeIf { it.exists() }
                if (splitApk != null && (!standardApk.exists() || splitApk.lastModified() >= standardApk.lastModified())) {
                    splitApk.copyTo(standardApk, overwrite = true)
                }
            }
        }
    }
}

tasks.matching { it.name == "assembleDebug" }.configureEach {
    finalizedBy("copyApkToOutputs")
}

tasks.matching { it.name == "assembleRelease" }.configureEach {
    finalizedBy("copyApkToOutputs")
}

tasks.matching { it.name == "bundleRelease" }.configureEach {
    finalizedBy("copyApkToOutputs")
}
