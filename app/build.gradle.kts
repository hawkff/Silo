plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

fun gitOutput(vararg args: String): Provider<String> = providers.exec {
    workingDir = rootDir
    commandLine(listOf("git") + args)
}.standardOutput.asText.map { it.trim() }

// A clean checkout at a vMAJOR.MINOR.PATCH tag is named after the tag without the "v"; any other build is named after its commit.
val commitName = gitOutput("describe", "--always", "--dirty", "--exclude=*", "--abbrev=12").get()
val releaseTag = gitOutput("tag", "--no-column", "--points-at", "HEAD", "--sort=-version:refname").get().lines()
    .firstOrNull { Regex("""v\d+\.\d+\.\d+""").matches(it) }

android {
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }
    buildToolsVersion = "37.0.0"
    defaultConfig {
        applicationId = "xyz.serenitty.silo"
        minSdk = 24
        targetSdk = 37
        versionName = if (releaseTag != null && !commitName.endsWith("-dirty")) releaseTag.removePrefix("v") else commitName
        buildConfigField("int", "HELPER_VERSION", providers.gradleProperty("silo.helperVersion").get())
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    lint {
        disable += setOf("MissingTranslation", "ExtraTranslation", "GoogleAppIndexingWarning", "InvalidFragmentVersionForActivityResult")
    }
    buildFeatures {
        aidl = true
        buildConfig = true
        compose = true
    }
    namespace = "xyz.serenitty.silo"
}

/** Puts the firewall's helper app, unsigned, into Silo's assets. */
abstract class PackHelper @Inject constructor(private val files: FileSystemOperations) : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val apk: RegularFileProperty

    @get:OutputDirectory
    abstract val assets: DirectoryProperty

    @TaskAction
    fun pack() {
        files.sync {
            from(apk)
            into(assets)
            rename { "firewall-helper.apk" }
        }
    }
}

val packHelper = tasks.register<PackHelper>("packHelper") {
    dependsOn(":helper:assembleRelease")
    apk = project(":helper").layout.buildDirectory.file("outputs/apk/release/helper-release-unsigned.apk")
}

androidComponents {
    onVariants { it.sources.assets?.addGeneratedSourceDirectory(packHelper, PackHelper::assets) }
    onVariants(selector().withBuildType("release")) { variant ->
        // Commits on the first-parent chain, so a single-commit history gives 1 and each later commit adds one.
        val versionCode = gitOutput("rev-parse", "--is-shallow-repository").flatMap { shallow ->
            if (shallow == "true") {
                throw GradleException("Release version code requires full Git history; run git fetch --unshallow.")
            }
            gitOutput("rev-list", "--first-parent", "--count", "HEAD").map { it.toInt() }
        }
        variant.outputs.forEach { it.versionCode.set(versionCode) }
    }
    onVariants(selector().withBuildType("debug")) { variant ->
        variant.outputs.forEach { it.versionCode.set((System.currentTimeMillis() / 1000).toInt()) }
    }
}

dependencies {
    implementation(libs.androidx.fragment)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.documentfile)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.bouncycastle.bcprov)
    implementation(libs.apksig)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.haze)
    implementation(libs.haze.glass)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.espresso.core)
}
