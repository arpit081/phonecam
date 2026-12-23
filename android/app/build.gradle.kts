plugins { id("com.android.application") }

android {
    namespace = "com.phonecam"
    compileSdk = 37
    defaultConfig {
        applicationId = "com.phonecam"
        minSdk = 29
        targetSdk = 36 // 37 adds a runtime permission for local network access
        versionCode = 3
        versionName = "1.2"
    }
}

dependencies {
    implementation("com.google.zxing:core:3.5.3") // reads the pairing QR code
    testImplementation("junit:junit:4.13.2")
}
