plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// Подпись release берётся только из окружения: ключа и паролей в репозитории нет.
val keystorePath = providers.environmentVariable("AIHUB_KEYSTORE").orNull?.takeIf { it.isNotEmpty() }

android {
    namespace = "dev.aihub.mobile"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }
    buildToolsVersion = "37.0.0"

    defaultConfig {
        applicationId = "dev.aihub.mobile"
        minSdk = 26
        targetSdk = 36
        versionCode = 19
        versionName = "0.19.0"
    }

    signingConfigs {
        if (keystorePath != null) create("release") {
            storeFile = file(keystorePath)
            storePassword = providers.environmentVariable("AIHUB_KEYSTORE_PASSWORD").get()
            keyAlias = providers.environmentVariable("AIHUB_KEY_ALIAS").orElse("aihub").get()
            keyPassword = storePassword
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug" // ставится рядом с release, данные не смешиваются
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.findByName("release")
            vcsInfo.include = false // иначе APK менялся бы с каждым коммитом
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures.compose = true
    dependenciesInfo.includeInApk = false // блок зашифрован случайным ключом и мешает сверять APK
    packaging.resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"

    lint {
        warningsAsErrors = true
        // Версии закреплены намеренно, обновление - отдельное решение.
        disable += setOf("GradleDependency", "NewerVersionAvailable", "AndroidGradlePluginVersion", "OldTargetApi")
    }

    testOptions.unitTests {
        isIncludeAndroidResources = true
        all { it.systemProperty("roborazzi.test.record", "true") } // снимки в build/screenshots
    }
}

dependencies {
    implementation(project(":core"))
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.material3)
    implementation(libs.activity.compose)
    implementation(libs.browser)
    implementation(libs.work.runtime)
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test.junit4)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.junit)
    testImplementation(libs.mockwebserver)
    testImplementation(libs.robolectric)
    testImplementation(libs.roborazzi)
    testImplementation(libs.work.testing)
    debugImplementation(libs.compose.ui.test.manifest)
}
