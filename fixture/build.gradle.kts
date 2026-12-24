// Test screens for scripts/gauntlet: plain Android views, no libraries. Never shipped.
plugins { id("com.android.application") }

android {
    namespace = "com.dash.fixture"
    compileSdk = 37
    defaultConfig {
        applicationId = "com.dash.fixture"
        minSdk = 33
        targetSdk = 37
        versionCode = 1
        versionName = "1"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
