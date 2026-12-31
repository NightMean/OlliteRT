import java.util.Properties

/*
 * Copyright 2025 Google LLC
 * Modifications Copyright 2025-2026 @NightMean (https://github.com/NightMean)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.kotlin.compose)
  alias(libs.plugins.kotlin.serialization)
  alias(libs.plugins.protobuf)
  alias(libs.plugins.hilt.application)
  alias(libs.plugins.oss.licenses)
  alias(libs.plugins.ksp)
}

// Short git hash for bug reports and the Settings footer. Falls back to "unknown" when building
// outside a git repo (e.g. downloaded source archive).
// Keep this and the version code lazy, and out of BuildConfig: a value that changes with each commit
// must not reach the compiler, or each commit repeats the whole build, all tests, and lint.
val gitHash: Provider<String> = providers.gradleProperty("GIT_HASH").orElse(
  providers.exec {
    commandLine("git", "rev-parse", "--short", "HEAD")
    isIgnoreExitValue = true
  }.standardOutput.asText.map { it.trim().ifEmpty { "unknown" } }
)

// When CI passes a version that already contains a channel suffix (e.g. "0.9.0-dev.1"),
// skip the flavor's versionNameSuffix to avoid double-suffixing ("0.9.0-dev.1-dev").
val versionFromProperty = findProperty("APP_VERSION_NAME") as String
val ciVersionHasChannel = versionFromProperty.contains("-dev") || versionFromProperty.contains("-beta")

// "auto" derives the versionCode of release builds from the git commit count. Debug builds then use a
// fixed number above any commit count, so a commit does not change their manifest and one debug build
// always installs over another. CI can pass a number via -PAPP_VERSION_CODE=N for all builds.
val explicitVersionCode: Int? = (findProperty("APP_VERSION_CODE") as String).takeIf { it != "auto" }?.toInt()
val debugVersionCode = 1_000_000

android {
  namespace = "com.ollitert.llm.server"
  compileSdk = 36

  defaultConfig {
    applicationId = "com.ollitert.llm.server"
    minSdk = 29
    targetSdk = 35
    versionCode = explicitVersionCode ?: debugVersionCode
    versionName = findProperty("APP_VERSION_NAME") as String

    manifestPlaceholders["applicationName"] = "com.ollitert.llm.server.OlliteRTApplication"

    buildConfigField("String", "LITERT_LM_VERSION", "\"${libs.versions.litertlm.get()}\"")

    testInstrumentationRunner = "com.ollitert.llm.server.HiltTestRunner"
  }

  // Release signing config: reads from keystore.properties (local dev) or
  // environment variables (CI). Release builds stay unsigned if neither is configured.
  signingConfigs {
    create("release") {
      val keystorePropsFile = rootProject.file("keystore.properties")
      if (keystorePropsFile.exists()) {
        val props = Properties()
        keystorePropsFile.inputStream().use { props.load(it) }
        val ksFile = props.getProperty("storeFile")
        val missing = listOfNotNull(
          if (ksFile.isNullOrBlank()) "storeFile" else null,
          if (props.getProperty("storePassword").isNullOrBlank()) "storePassword" else null,
          if (props.getProperty("keyAlias").isNullOrBlank()) "keyAlias" else null,
          if (props.getProperty("keyPassword").isNullOrBlank()) "keyPassword" else null,
        )
        if (missing.isNotEmpty()) {
          logger.warn("WARNING: keystore.properties is missing values: ${missing.joinToString()}. Release builds will stay unsigned.")
        } else if (!file(ksFile).exists()) {
          logger.warn("WARNING: Keystore file not found at $ksFile. Release builds will stay unsigned.")
        } else {
          storeFile = file(ksFile)
          storePassword = props.getProperty("storePassword")
          keyAlias = props.getProperty("keyAlias")
          keyPassword = props.getProperty("keyPassword")
        }
      } else if (!System.getenv("KEYSTORE_FILE").isNullOrBlank()) {
        val ksPath = System.getenv("KEYSTORE_FILE")
        val envStorePassword = System.getenv("STORE_PASSWORD")
        val envKeyAlias = System.getenv("KEY_ALIAS")
        val envKeyPassword = System.getenv("KEY_PASSWORD")
        val missing = listOfNotNull(
          if (envStorePassword.isNullOrBlank()) "STORE_PASSWORD" else null,
          if (envKeyAlias.isNullOrBlank()) "KEY_ALIAS" else null,
          if (envKeyPassword.isNullOrBlank()) "KEY_PASSWORD" else null,
        )
        if (missing.isNotEmpty()) {
          logger.warn("WARNING: Release signing environment variables missing: ${missing.joinToString()}. Release builds will stay unsigned.")
        } else if (!file(ksPath).exists()) {
          logger.warn("WARNING: Keystore file not found at $ksPath. Release builds will stay unsigned.")
        } else {
          storeFile = file(ksPath)
          storePassword = envStorePassword
          keyAlias = envKeyAlias
          keyPassword = envKeyPassword
        }
      }
    }
  }

  // Product flavors: dev, beta, stable — all three can be installed side-by-side.
  // Each flavor gets its own app icon (with badge for dev/beta), splash screen,
  // and applicationIdSuffix so they coexist on the same device.
  flavorDimensions += "channel"

  productFlavors {
    create("dev") {
      dimension = "channel"
      applicationIdSuffix = ".dev"
      if (!ciVersionHasChannel) versionNameSuffix = "-dev"
      // BuildConfig field to identify flavor at runtime
      buildConfigField("String", "CHANNEL", "\"dev\"")
      // Update channel: dev sees all releases (stable, beta, dev)
      buildConfigField("String", "UPDATE_CHANNEL", "\"dev\"")
    }
    create("beta") {
      dimension = "channel"
      applicationIdSuffix = ".beta"
      if (!ciVersionHasChannel) versionNameSuffix = "-beta"
      buildConfigField("String", "CHANNEL", "\"beta\"")
      // Update channel: beta sees beta and stable releases
      buildConfigField("String", "UPDATE_CHANNEL", "\"beta\"")
    }
    create("stable") {
      dimension = "channel"
      // No suffix — this is the production release
      buildConfigField("String", "CHANNEL", "\"stable\"")
      // Update channel: stable only (GitHub's /releases/latest auto-skips pre-releases)
      buildConfigField("String", "UPDATE_CHANNEL", "\"stable\"")
      // Default applicationId, no override needed
    }
  }

  // Only arm64-v8a is supported — LiteRT LM's x86_64 native library crashes
  // with SIGILL on Android emulators, and 32-bit architectures have no native
  // libraries at all.
  // Local emulator tests can disable splits via -PDISABLE_ABI_SPLITS=true so the
  // universal APK installs on x86_64 emulators (tests don't load native libs).
  splits {
    abi {
      isEnable = !project.hasProperty("DISABLE_ABI_SPLITS")
      reset()
      include("arm64-v8a")
      isUniversalApk = false
    }
  }

  packaging {
    jniLibs {
      // LiteRT finds the NPU dispatch library by listing nativeLibraryDir, which stays empty
      // unless Android extracts native libraries from the APK at install time.
      useLegacyPackaging = true
      // Only needed to compile models on the device. The app runs NPU models compiled in advance.
      excludes += "**/libLiteRtCompilerPlugin_*.so"
      // Only for MediaPipe tasks that the app does not use. Speech has its own library.
      excludes += "**/libmediapipe_tasks_jni.so"
    }
  }

  buildTypes {
    release {
      isMinifyEnabled = true
      isShrinkResources = true
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      val releaseKeystore = signingConfigs.findByName("release")?.takeIf { it.storeFile != null }
      if (releaseKeystore != null) {
        signingConfig = releaseKeystore
      } else {
        logger.warn("WARNING: Release keystore not configured — release builds will stay unsigned. Create keystore.properties or set signing env vars to sign.")
      }
    }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
  }
  lint {
    // Test builds in CI pass -PSKIP_RELEASE_LINT=true. Each push that changes the app already gets the
    // full lint of stableDebug, and real releases keep the release lint.
    checkReleaseBuilds = findProperty("SKIP_RELEASE_LINT") != "true"
    // This check follows calls through the whole app and takes about half of the lint time, so only CI runs it.
    // WrongThread is the quick version, which checks direct calls. Run all checks with -PFULL_LINT=true.
    if (findProperty("FULL_LINT") != "true") {
      disable += "ThreadConstraint"
      enable += "WrongThread"
    }
  }
  buildFeatures {
    compose = true
    buildConfig = true
  }
  testOptions {
    unitTests.isReturnDefaultValues = true
    // Each process has its own memory, so tests that replace static methods cannot affect each other.
    unitTests.all {
      it.maxParallelForks = Runtime.getRuntime().availableProcessors().coerceIn(1, 10)
      // The processes live for seconds, so full JIT optimization and parallel garbage collection cost
      // more time than they save.
      it.jvmArgs("-XX:TieredStopAtLevel=1", "-XX:+UseSerialGC")
      // Tests read these files directly. As inputs, a change to them makes Gradle run the tests again
      // instead of reusing an earlier result.
      it.inputs.dir(rootProject.file("fastlane/metadata")).withPathSensitivity(PathSensitivity.RELATIVE)
      it.inputs.file(rootProject.file("gradle/libs.versions.toml")).withPathSensitivity(PathSensitivity.RELATIVE)
      it.inputs.file(file("src/main/assets/qualcomm_npu_license.pdf")).withPathSensitivity(PathSensitivity.RELATIVE)
      it.inputs.dir(file("schemas")).withPathSensitivity(PathSensitivity.RELATIVE)
      it.inputs.file(rootProject.file("../../model_allowlists/v1/model_allowlist.json")).withPathSensitivity(PathSensitivity.RELATIVE)
    }
  }
}

val disableAbiSplits = project.hasProperty("DISABLE_ABI_SPLITS")

/** Writes the commit hash to an asset, which the app reads through BuildInfo. */
abstract class WriteGitHash : DefaultTask() {
  @get:Input abstract val hash: Property<String>
  @get:OutputDirectory abstract val outputDir: DirectoryProperty

  @TaskAction fun write() {
    outputDir.file("git_hash.txt").get().asFile.writeText(hash.get())
  }
}

/** Gives Room its schema directory as a relative input, so that worktrees can share cached results. */
class RoomSchemaLocation(
  @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE) val schemaDir: File,
) : CommandLineArgumentProvider {
  override fun asArguments() = listOf("room.schemaLocation=${schemaDir.path}")
}

androidComponents {
  onVariants { variant ->
    val flavor = variant.flavorName ?: "stable"
    val buildTypeName = variant.buildType ?: "debug"
    val abiLabel = if (disableAbiSplits) "universal" else "arm64-v8a"
    variant.outputs.forEach { output ->
      if (buildTypeName == "release") {
        output.outputFileName.set(gitHash.map { "OlliteRT-${flavor}-${it}-${abiLabel}-release.apk" })
        if (explicitVersionCode == null) {
          output.versionCode.set(
            providers.exec { commandLine("git", "rev-list", "--count", "HEAD") }
              .standardOutput.asText.map { it.trim().toInt() }
          )
        }
      } else {
        // The file name is an input of the manifest and resource tasks, so it must not contain the hash.
        output.outputFileName.set("OlliteRT-${flavor}-${abiLabel}-${buildTypeName}.apk")
      }
    }
    val writeGitHash = tasks.register<WriteGitHash>("write${variant.name.replaceFirstChar { it.uppercase() }}GitHash") {
      hash.set(gitHash)
    }
    variant.sources.assets?.addGeneratedSourceDirectory(writeGitHash, WriteGitHash::outputDir)
  }
}

kotlin {
  compilerOptions {
    jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
  }
}

ksp {
  arg(RoomSchemaLocation(file("schemas")))
}

dependencies {
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  // collectAsStateWithLifecycle — stops StateFlow collection when the lifecycle is STOPPED
  // (app backgrounded), preventing unnecessary recomposition and battery drain.
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.activity.compose)
  implementation(libs.androidx.appcompat)
  implementation(libs.androidx.browser)
  implementation(platform(libs.androidx.compose.bom))
  implementation(libs.androidx.ui)
  implementation(libs.androidx.ui.graphics)
  implementation(libs.androidx.ui.tooling.preview)
  implementation(libs.androidx.material3)
  implementation(libs.androidx.compose.navigation)
  implementation(libs.kotlinx.serialization.json)
  implementation(libs.material.icon.extended)
  implementation(libs.androidx.work.runtime)
  implementation(libs.androidx.datastore)
  implementation(libs.ktor.server.core)
  implementation(libs.ktor.server.cio)
  implementation(libs.ktor.server.body.limit)
  implementation(libs.ktor.server.content.negotiation)
  implementation(libs.ktor.serialization.kotlinx.json)
  implementation(libs.ktor.server.cors)
  implementation(libs.ktor.server.status.pages)
  implementation(libs.litertlm)
  implementation(libs.litert.npu.runtime.google.tensor)
  implementation(libs.litert.npu.runtime.mediatek)
  implementation(libs.mediapipe.tasks.audio) {
    // Sends usage data to Google. The classes for speech do not use it.
    exclude(group = "com.google.android.datatransport")
  }
  implementation(libs.markdown.renderer.m3)
  implementation(libs.androidx.splashscreen)
  implementation(libs.protobuf.javalite)
  implementation(libs.hilt.android)
  implementation(libs.hilt.navigation.compose)
  implementation(libs.play.services.oss.licenses)
  implementation(libs.androidx.room.runtime)
  implementation(libs.androidx.room.ktx)
  implementation(libs.coil.compose)
  implementation(libs.coil.network.okhttp)
  implementation(libs.hilt.work)
  ksp(libs.hilt.android.compiler)
  ksp(libs.hilt.compiler)
  ksp(libs.androidx.room.compiler)
  testImplementation(libs.junit)
  testImplementation(libs.mockk)
  testImplementation(libs.kotlinx.coroutines.test)
  androidTestImplementation(libs.androidx.junit)
  androidTestImplementation(libs.androidx.test.runner)
  androidTestImplementation(libs.kotlinx.coroutines.test)
  androidTestImplementation(libs.androidx.test.core)
  androidTestImplementation(libs.androidx.room.testing)
  androidTestImplementation(libs.hilt.android.testing)
  kspAndroidTest(libs.hilt.android.compiler)
  debugImplementation(libs.androidx.ui.tooling)
}

// Sync master allowlist → bundled asset so the app always ships with the latest models.
// The master file lives at /model_allowlists/v1/model_allowlist.json (repo root);
// this task copies it into the assets directory before the APK is assembled.
val syncAllowlist by tasks.registering(Copy::class) {
  from(rootProject.file("../../model_allowlists/v1/model_allowlist.json"))
  into(layout.projectDirectory.dir("src/main/assets"))
}
tasks.named("preBuild") { dependsOn(syncAllowlist) }

protobuf {
  protoc { artifact = "com.google.protobuf:protoc:4.34.1" }
  generateProtoTasks {
    all().forEach { task ->
      task.builtins {
        create("java") { option("lite") }
      }
    }
  }
}
