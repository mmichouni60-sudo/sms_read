plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.kapt")
}
// The lower version is a test fixture built exclusively by GitHub CI.
val currentVersionCode = 5
val currentVersionName = "0.1.4"
val upgradeFixture = providers.gradleProperty("smsReadUpgradeFixture").orNull
require(upgradeFixture == null || (upgradeFixture == "true" &&
    providers.environmentVariable("GITHUB_ACTIONS").orNull == "true")) {
    "The lower-version upgrade fixture is restricted to CI"
}
android {
    namespace = "com.smsread.app"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.smsread.app"
        minSdk = 26
        targetSdk = 35
        versionCode = if (upgradeFixture == "true") currentVersionCode - 1 else currentVersionCode
        versionName = if (upgradeFixture == "true") "$currentVersionName-upgrade-fixture" else currentVersionName
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("net.zetetic:sqlcipher-android:4.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    kapt("androidx.room:room-compiler:2.6.1")
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
}
