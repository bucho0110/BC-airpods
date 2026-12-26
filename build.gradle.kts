plugins {
    id("com.android.application") version "8.3.2"
    id("org.jetbrains.kotlin.android") version "1.9.22"
}

android {
    namespace = "com.bctool.airpods"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.bctool.airpods"
        minSdk = 29
        targetSdk = 34
        versionCode = 1000
        versionName = "1.0.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("org.lsposed.hiddenapibypass:hiddenapibypass:6.1")
}

// 설치 파일만 전달해도 라이선스 전문이 함께 가도록 assets에 넣는다
val licenseDir = layout.buildDirectory.dir("generated/licenses")
val copyLicenses = tasks.register<Copy>("copyLicenses") {
    from("LICENSE", "THIRD_PARTY_NOTICES.md")
    into(licenseDir)
}
android.sourceSets["main"].assets.srcDir(licenseDir)
tasks.named("preBuild") { dependsOn(copyLicenses) }
