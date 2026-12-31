plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.mtlive.mnotify"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.mtlive.mnotify"
        minSdk = 29
        targetSdk = 34
        versionCode = 2
        versionName = "1.1"
        // İki telefon da arm64; x86_64 emülatör için. 32 bitlik kopyalar
        // (Conscrypt'in yerel kütüphanesi) APK'yı birkaç MB şişiriyordu.
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
    packaging {
        resources.excludes += setOf(
            "/META-INF/{AL2.0,LGPL2.1}",
            "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
            "META-INF/DEPENDENCIES"
        )
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation(platform("androidx.compose:compose-bom:2024.10.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    // LocalLifecycleOwner buraya taşındı; compose-ui'daki eski kopya deprecate.
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")

    // QR üretme ve okuma. zxing:core saf Java, Android bağımlılığı yok.
    implementation("com.google.zxing:core:3.5.3")
    implementation("androidx.camera:camera-camera2:1.4.2")
    implementation("androidx.camera:camera-lifecycle:1.4.2")
    implementation("androidx.camera:camera-view:1.4.2")

    // Shell yetkisi: telefonun kendi adbd'sine bağlanan istemci (Apache-2.0).
    // Android 11+ kablosuz hata ayıklama eşleşmesi TLS 1.3 ister (Conscrypt).
    // adbd'nin hatırladığı istemci sertifikası Bouncy Castle'ın ASN.1
    // sınıflarıyla elle kuruluyor; bcpkix 2 MB daha getiriyordu.
    implementation("com.github.MuntashirAkon:libadb-android:3.1.1")
    implementation("org.conscrypt:conscrypt-android:2.10.0")
    // libadb-android 1.81 çekiyor; onun yayımlanmış açıkları var.
    implementation("org.bouncycastle:bcprov-jdk15to18:1.87")

    // Auth, Chats, Directory ve Pairing saf Kotlin; Android'siz JVM testleri yetiyor.
    testImplementation("junit:junit:4.13.2")
    // Saf Kotlin olup JSON kullanan sınıflar (Forward biçimleri) için gerçek org.json.
    testImplementation("org.json:json:20250517")
}
