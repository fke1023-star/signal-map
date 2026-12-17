import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Keys live in local.properties (not committed) or in environment variables (for CI builds).
val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun secret(name: String): String =
    (localProps.getProperty(name) ?: System.getenv(name) ?: "").trim()

android {
    namespace = "app.signalmap"
    compileSdk = 34

    defaultConfig {
        applicationId = "app.signalmap"
        minSdk = 29          // Android 10+: needed for 5G NR signal readings
        targetSdk = 34
        versionCode = 13
        versionName = "1.0.0"

        buildConfigField("String", "SUPABASE_URL", "\"${secret("SUPABASE_URL")}\"")
        buildConfigField("String", "SUPABASE_ANON_KEY", "\"${secret("SUPABASE_ANON_KEY")}\"")
    }

    // Fixed release key (from the GitHub secrets SIGNING_KEYSTORE_B64 / SIGNING_PASSWORD).
    // Every version must be signed with the same key: Android only installs an update over an
    // app with the same signature, and carrier privileges (ARA-M on the SIM) match its certificate.
    val ksFile = (System.getenv("SIGNING_KEYSTORE") ?: localProps.getProperty("SIGNING_KEYSTORE"))?.let { file(it) }
    val ksPass = System.getenv("SIGNING_PASSWORD") ?: localProps.getProperty("SIGNING_PASSWORD")
    val hasFixedKey = ksFile != null && ksFile.exists() && !ksPass.isNullOrEmpty()
    signingConfigs {
        if (hasFixedKey) {
            create("fixed") {
                storeFile = ksFile
                storePassword = ksPass
                keyAlias = "signalmap"
                keyPassword = ksPass
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = if (hasFixedKey) signingConfigs.getByName("fixed") else signingConfigs.getByName("debug")
        }
    }
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
    buildFeatures {
        buildConfig = true
        viewBinding = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging {
        resources.excludes += setOf("META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*", "META-INF/versions/9/OSGI-INF/MANIFEST.MF")
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("org.osmdroid:osmdroid-android:6.1.18")
    implementation("com.google.android.gms:play-services-location:21.3.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("commons-net:commons-net:3.11.1")
    implementation("com.github.mwiede:jsch:0.2.20")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
