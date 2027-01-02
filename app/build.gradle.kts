import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties

// Release signing is optional and kept out of git: if keystore.properties
// is absent (e.g. on a fresh clone or in CI), the release build type stays
// unsigned, which is what the GitHub release workflow expects.
val keystorePropertiesFile = rootProject.file("keystore.properties")
val keystoreProperties = Properties()
val releaseKeystoreFile =
    if (keystorePropertiesFile.exists()) {
        keystorePropertiesFile.inputStream().use(keystoreProperties::load)
        val missingProperties =
            listOf("storeFile", "storePassword", "keyAlias", "keyPassword")
                .filter { keystoreProperties.getProperty(it).isNullOrBlank() }
        if (missingProperties.isNotEmpty()) {
            throw GradleException(
                "Invalid keystore.properties: missing ${missingProperties.joinToString()}.",
            )
        }
        rootProject.file(keystoreProperties.getProperty("storeFile")).also {
            if (!it.isFile) {
                throw GradleException(
                    "Release signing keystore does not exist: ${it.absolutePath}",
                )
            }
        }
    } else {
        null
    }

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.chmouel.chouterm"
    buildToolsVersion = "37.0.0"
    ndkVersion = "27.1.12297006"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }

    defaultConfig {
        applicationId = "com.chmouel.chouterm"
        minSdk = 26
        targetSdk = 37
        versionCode = providers.gradleProperty("choutermCode").orNull?.toInt() ?: 1
        versionName = providers.gradleProperty("choutermVersion").orNull ?: "dev"
    }

    testOptions.unitTests.all {
        it.systemProperty("robolectric.dependency.repo.url", "https://repo.maven.apache.org/maven2")
    }

    signingConfigs {
        if (releaseKeystoreFile != null) {
            create("release") {
                storeFile = releaseKeystoreFile
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        debug {
            ndk.abiFilters += listOf("arm64-v8a", "x86_64")
        }
        release {
            ndk.abiFilters += listOf("arm64-v8a", "x86_64")
            if (releaseKeystoreFile != null) {
                signingConfig = signingConfigs.getByName("release")
            }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
        create("optimized") {
            initWith(getByName("release"))
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += "release"
            ndk.abiFilters.remove("x86_64")
            proguardFiles("proguard-optimized.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions.unitTests.isIncludeAndroidResources = true

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    buildFeatures {
        compose = true
    }
}

abstract class BuildNative : Exec() {
    @get:OutputDirectory abstract val jniDir: DirectoryProperty
    @get:Input abstract val abis: ListProperty<String>
    @get:Internal abstract val ndk: DirectoryProperty

    override fun exec() {
        args(ndk.get().asFile, jniDir.get().asFile, *abis.get().toTypedArray())
        super.exec()
    }
}

androidComponents {
    val ndkPath = sdkComponents.ndkDirectory
    val zigVersion = providers.exec { commandLine("zig", "version") }.standardOutput.asText
    val rustVersion = providers.exec { commandLine("rustc", "--version") }.standardOutput.asText

    onVariants { variant ->
        val name = variant.name.replaceFirstChar { it.uppercase() }
        val architectures = android.buildTypes.getByName(variant.buildType!!).ndk.abiFilters.sorted()
        val buildNative = tasks.register<BuildNative>("build${name}Native") {
            workingDir = rootDir
            executable = "hack/build-native"
            ndk.set(ndkPath)
            abis.set(architectures)
            inputs.file(ndkPath.map { it.file("source.properties") })
            inputs.property("zig", zigVersion)
            inputs.property("rust", rustVersion)
            inputs.property("libclang", providers.environmentVariable("LIBCLANG_PATH").orElse("system"))
            inputs.files("../hack/build-native", "../native/Cargo.toml", "../native/Cargo.lock", "../native/build.rs")
            inputs.dir("../native/src")
            inputs.dir("../native/vendor/herdr-protocol/src")
            inputs.file("../native/vendor/herdr-protocol/Cargo.toml")
        }
        variant.sources.jniLibs?.addGeneratedSourceDirectory(buildNative, BuildNative::jniDir)
    }
    onVariants(selector().withBuildType("optimized")) { variant ->
        variant.packaging.jniLibs.useLegacyPackaging.set(true)
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(libs.datastore)
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.compose.ui.test)
    implementation(platform(libs.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
}
