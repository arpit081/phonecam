plugins { id("com.android.application") }

android {
    namespace = "com.phonecam"
    compileSdk = 37
    defaultConfig {
        applicationId = "com.phonecam"
        minSdk = 29
        targetSdk = 36 // 37 adds a runtime permission for local network access
        versionCode = 1
        versionName = "1.0"
    }
}

dependencies { testImplementation("junit:junit:4.13.2") }
