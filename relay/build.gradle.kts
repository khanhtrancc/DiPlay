plugins {
    id("com.android.library")
}

// Phone relay protocol (docs/PHONE_RELAY.md), copied unchanged from the Phone-Hub and HU-Controller
// repositories: frames, control and session messages, the source client. Keep the three copies identical.
android {
    namespace = "com.shilapi.relay"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        minSdk = 23
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    testImplementation(libs.junit)
}
