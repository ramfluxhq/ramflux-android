// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

import com.android.build.api.dsl.ApplicationExtension
import groovy.json.JsonSlurper
import org.gradle.api.JavaVersion
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.api.tasks.testing.Test
import org.gradle.kotlin.dsl.getByType
import org.jetbrains.kotlin.gradle.dsl.KotlinAndroidProjectExtension
import java.io.File
import java.util.Properties

class AndroidAppPlugin : Plugin<Project> {
    override fun apply(target: Project) = with(target) {
        listOf("com.android.application", "org.jetbrains.kotlin.android", "org.jetbrains.kotlin.plugin.compose", "com.google.devtools.ksp", "com.google.dagger.hilt.android", "org.jlleitschuh.gradle.ktlint", "io.github.takahirom.roborazzi").forEach { pluginManager.apply(it) }
        val release = ReleaseVersion.of(target)
        val libs = extensions.getByType<VersionCatalogsExtension>().named("libs")
        extensions.getByType<ApplicationExtension>().apply {
            namespace = "org.ramflux.android"
            compileSdk = 36
            defaultConfig { applicationId = "org.ramflux.android"; minSdk = 28; targetSdk = 36; versionCode = release.code; versionName = release.name; ndk.abiFilters.add("arm64-v8a") }
            defaultConfig.testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
            buildFeatures.compose = true
            buildFeatures.buildConfig = true
            val descriptor = JsonSlurper().parse(rootProject.file("sdk-contract/descriptor.json")) as Map<*, *>
            defaultConfig.buildConfigField("String", "MESSAGE_DESCRIPTOR", "\"${descriptor["blake3"]}\"")
            // The username directory trust pin is provisioned by the build, never learned at run time (c-abi-v2.md,
            // "Phone provisioning"). Defaults to the public vd2 directory pin; all four Gradle properties together override it.
            val defaultPin = listOf(
                "https://central-rf.sylvode.org:59484",
                "central-rf.sylvode.org",
                "pYz74XngVfs3Tnq1NWz1czykQrY_W5xikG10vPawcBw",
                "1"
            )
            val overrides = listOf("url", "id", "publicKey", "generation").map { providers.gradleProperty("ramflux.usernameDirectory.$it").orNull.orEmpty() }
            check(overrides.all { it.isEmpty() } || overrides.none { it.isEmpty() }) { "set all of ramflux.usernameDirectory.url, .id, .publicKey and .generation, or none" }
            val pin = if (overrides.all { it.isEmpty() }) defaultPin else overrides
            check(pin[3].toLongOrNull()?.let { it > 0 } == true) { "ramflux.usernameDirectory.generation must be a positive integer" }
            listOf("URL", "ID", "KEY").forEachIndexed { i, name -> defaultConfig.buildConfigField("String", "USERNAME_DIRECTORY_$name", "\"${pin[i]}\"") }
            defaultConfig.buildConfigField("long", "USERNAME_DIRECTORY_GENERATION", "${pin[3]}L")
            defaultConfig.buildConfigField("boolean", "REALRUN", "false")
            compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
            // Optional external release signing properties (`-Pramflux.signing.propertiesFile=/abs/path`).
            // When unset or missing, release signingConfig stays unchanged so CI and open-source builds remain unaffected.
            val releaseSigning = providers.gradleProperty("ramflux.signing.propertiesFile")
                .orNull
                ?.takeIf { it.isNotBlank() }
                ?.let { rootProject.file(it) }
                ?.takeIf { it.isFile }
                ?.let { propsFile ->
                    val props = Properties().apply { propsFile.inputStream().use(::load) }
                    fun required(key: String): String =
                        requireNotNull(props.getProperty(key)?.takeIf { it.isNotBlank() }) {
                            "ramflux.signing.propertiesFile is missing required property: $key"
                        }
                    val storePath = required("storeFile")
                    val keystoreFile = File(storePath).let { if (it.isAbsolute) it else propsFile.parentFile.resolve(it) }
                    require(keystoreFile.isFile) { "ramflux.signing.propertiesFile storeFile does not exist" }
                    signingConfigs.maybeCreate("release").apply {
                        storeFile = keystoreFile
                        storePassword = required("storePassword")
                        keyAlias = required("keyAlias")
                        keyPassword = required("keyPassword")
                    }
                }
            buildTypes.getByName("release") {
                isMinifyEnabled = true
                proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
                if (releaseSigning != null) signingConfig = releaseSigning
            }
            // Debug installs beside the release app under its own application id (and so its own Keystore keys,
            // notification channels and push registration); `realrun` below replaces the suffix.
            buildTypes.getByName("debug") { isPseudoLocalesEnabled = true; applicationIdSuffix = ".dev" }
            // Opt-in real runs (scripts/realrun.sh): the debug build under its own application id and
            // launcher label, so it installs beside another build of the app on a shared device.
            buildTypes.create("realrun") {
                initWith(buildTypes.getByName("debug"))
                applicationIdSuffix = ".realrun"
                matchingFallbacks += "debug"
                buildConfigField("boolean", "REALRUN", "true")
            }
            if (providers.gradleProperty("ramflux.realrun").orNull == "true") testBuildType = "realrun"
            packaging.jniLibs.useLegacyPackaging = false
            lint { warningsAsErrors = true; informational += setOf("AndroidGradlePluginVersion", "NewerVersionAvailable", "GradleDependency") }
        }
        extensions.getByType<KotlinAndroidProjectExtension>().jvmToolchain(17)
        dependencies.add("implementation", dependencies.platform(libs.findLibrary("compose-bom").get()))
        listOf("activity-compose", "compose-material", "lifecycle-process", "hilt-android", "hilt-compose", "navigation-runtime", "navigation-ui", "lifecycle-compose", "lifecycle-viewmodel").forEach { dependencies.add("implementation", libs.findLibrary(it).get()) }
        dependencies.add("ksp", libs.findLibrary("hilt-compiler").get())
        listOf("roborazzi", "roborazzi-compose").forEach { dependencies.add("testImplementation", libs.findLibrary(it).get()) }
        offlineRobolectric()
        tasks.withType(Test::class.java).configureEach {
            if (System.getenv("CI") != "true") exclude("**/*ScreenshotTest*")
            // ShellBoardScreenshotTest writes the board captures here; declared so that a build-cache hit
            // restores them instead of skipping the capture (the board comparison fails without them).
            outputs.dir(layout.buildDirectory.dir("outputs/shell-roborazzi"))
            outputs.dir(layout.buildDirectory.dir("outputs/shell-matrix"))
        }
        Unit
    }
}
