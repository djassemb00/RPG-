import java.io.File as JFile
import java.util.Base64 as JBase64

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "ai.djb.agent"
    compileSdk = 35

    defaultConfig {
        applicationId = "ai.djb.agent"
        minSdk = 26
        targetSdk = 35
        // Both are supplied by CI. They were hard-coded to 2 / "0.2.0", which is why every
        // download looked like the same old build: Android compares versionCode, and an
        // unchanged one makes an update indistinguishable from the installed copy.
        versionCode = (System.getenv("VERSION_CODE")?.toIntOrNull() ?: 2)
        versionName = (System.getenv("VERSION_NAME") ?: "0.2.0-dev")
    }

    signingConfigs {
        /**
         * The sideload key.
         *
         * Android identifies an app by (package name, signing certificate). A debug APK is
         * signed with a throwaway key that CI regenerates for every runner, and a release
         * APK with whatever key that machine has — so two builds signed by different keys
         * are, to the installer, two unrelated apps that happen to share a name. That is
         * exactly the "uninstall the old version first" dialog: not a bug in the upgrade,
         * an identity change.
         *
         * A committed keystore fixes the identity permanently. It is a *sideload* key, not
         * a store key, and that distinction is the whole reason committing it is
         * acceptable: nothing here is published to Play, the key grants no authority over
         * anything but this app's own upgrade path, and losing it would mean every user
         * must uninstall once — which is the situation this change ends.
         */
        create("sideload") {
            val base64 = System.getenv("DJB_KEYSTORE_BASE64")
            if (!base64.isNullOrBlank()) {
                // CI path: decoded to a temporary file outside the workspace.
                // Aliased imports above, not `java.io.File`: inside an android {} block the
                // bare name `java` resolves to Gradle's java extension, not the JDK package.
                val file = JFile(System.getProperty("java.io.tmpdir"), "djb-sideload.p12")
                file.writeBytes(JBase64.getDecoder().decode(base64))
                storeFile = file
                storeType = "PKCS12"
                storePassword = System.getenv("DJB_KEYSTORE_PASSWORD") ?: ""
                keyAlias = System.getenv("DJB_KEY_ALIAS") ?: "djb"
                keyPassword = System.getenv("DJB_KEY_PASSWORD") ?: ""
            } else {
                // Local path: the checked-in key, so a local build upgrades cleanly too.
                val local = rootProject.file("keystore/djb-sideload.p12")
                if (local.exists()) {
                    storeFile = local
                    storeType = "PKCS12"
                    storePassword = "djbpass"
                    keyAlias = "djb"
                    keyPassword = "djbpass"
                }
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("sideload")
        }
        debug {
            // No applicationIdSuffix: the debug build must be the SAME app as the release
            // one, or the user ends up with two icons and neither upgrades the other. This
            // is what made previous builds appear to demand an uninstall.
            signingConfig = signingConfigs.getByName("sideload")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    // The sync endpoint is part of the product, not a setting the user must discover. These
    // defaults ship empty on purpose: a token committed to a public repository is a leaked
    // token, which is exactly the mistake this comment exists to prevent. Supply them at
    // build time (CI already passes VERSION_CODE/VERSION_NAME the same way) and the app
    // syncs on first launch with nothing to configure.
    defaultConfig {
        buildConfigField("String", "SYNC_URL", "\"${System.getenv("SYNC_URL") ?: ""}\"")
        buildConfigField("String", "SYNC_TOKEN", "\"${System.getenv("SYNC_TOKEN") ?: ""}\"")
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.10.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    // Pure-Kotlin ADB client: speaks the ADB protocol over TCP, no adb binary needed.
    implementation("dev.mobile:dadb:1.2.10")

    // Unit tests run on the JVM: they cover the pure logic (schema, skills, guards,
    // training data) which is where the bugs that reached CI actually lived.
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    debugImplementation("androidx.compose.ui:ui-tooling")
}
