plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.kapt")
}

val repoSlug = providers.environmentVariable("GITHUB_REPOSITORY")
    .orElse("shbhmprdhi/MiCamTestBench").get()
require(repoSlug.matches(Regex("""[\w.-]+/[\w.-]+""")))
val buildNumber = providers.environmentVariable("GITHUB_RUN_NUMBER").orElse("1").get().toInt()
val revision = providers.environmentVariable("GITHUB_SHA").orElse("local").get()
val releaseName = providers.environmentVariable("APP_VERSION").orElse("0.1.3-dev.$buildNumber").get()

android {
    namespace = "dev.micam.bench"
    compileSdk = 36
    ndkVersion = "28.2.13676358"
    defaultConfig {
        applicationId = "dev.micam.bench"
        minSdk = 33
        targetSdk = 36
        versionCode = buildNumber
        versionName = releaseName
        ndk { abiFilters += "arm64-v8a" }
        buildConfigField("String", "GITHUB_REPOSITORY", "\"$repoSlug\"")
        buildConfigField("String", "COMMIT_SHA", "\"$revision\"")
    }
    buildFeatures { buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
kotlin { jvmToolchain(17) }
dependencies {
    implementation("androidx.core:core:1.15.0")
    implementation("androidx.room:room-runtime:2.7.2")
    kapt("androidx.room:room-compiler:2.7.2")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    implementation(project(":core-network"))
    implementation(project(path = ":core-protocol", configuration = "nativeAar"))
}
