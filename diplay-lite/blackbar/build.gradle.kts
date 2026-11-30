
plugins {
    id("com.android.application")
}

android {
    namespace = "com.shilapi.blackbar"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.shilapi.blackbar"
        minSdk = 17
        targetSdk = 19
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    lint {

        checkReleaseBuilds = false
    }
}

dependencies {
}
