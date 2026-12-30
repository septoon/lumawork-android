import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
}

val localProperties = Properties().apply {
    rootProject.file("local.properties").takeIf { it.isFile }?.inputStream()?.use(::load)
}
val signingProperties = Properties().apply {
    rootProject.file("keystore.properties").takeIf { it.isFile }?.inputStream()?.use(::load)
}
fun xcconfigValue(key: String): String? = rootProject.file("../LumaWork/Secrets.xcconfig")
    .takeIf { it.isFile }
    ?.readLines()
    ?.firstOrNull { it.substringBefore('=').trim() == key }
    ?.substringAfter('=')
    ?.trim()
    ?.takeIf(String::isNotEmpty)
fun buildConfigString(value: String): String = "\"${value.replace("\\", "\\\\").replace("\"", "\\\"")}\""
val fuelArchiveOwnerEmail = providers.gradleProperty("FUEL_ARCHIVE_OWNER_EMAIL").orNull
    ?: localProperties.getProperty("FUEL_ARCHIVE_OWNER_EMAIL")
    ?: xcconfigValue("FUEL_ARCHIVE_OWNER_EMAIL")
    ?: ""
val speedTestUrl = providers.gradleProperty("LUMAWORK_SPEED_TEST_URL")
    .orElse(providers.environmentVariable("LUMAWORK_SPEED_TEST_URL")).orNull
    ?: localProperties.getProperty("LUMAWORK_SPEED_TEST_URL")
val requestsConfigKeys = listOf(
    "DION_CHAT_URL",
    "TELEGRAM_APP_URL",
    "TELEGRAM_WEB_URL",
    "SIMPLEONE_CURRENT_USER_DYNAMIC_ID",
    "SIMPLEONE_ASSIGNED_USER_DYNAMIC_ID",
    "SIMPLEONE_RESOLVED_DATE_OPTION_ID",
    "SIMPLEONE_CLOSED_MONTH_FIRST_OPTION_ID",
    "SIMPLEONE_CLOSED_MONTH_SECOND_OPTION_ID",
)
val releaseVersionCode = providers.gradleProperty("releaseVersionCode").orNull?.toIntOrNull() ?: 64
val releaseVersionName = providers.gradleProperty("releaseVersionName").orNull ?: "0.2.0"
val releaseStoreFile = signingProperties.getProperty("storeFile")?.takeIf(String::isNotBlank)
val releaseKeyAlias = signingProperties.getProperty("keyAlias")?.takeIf(String::isNotBlank)
val releaseStorePassword = providers.environmentVariable("LUMAWORK_ANDROID_STORE_PASSWORD").orNull
val releaseKeyPassword = providers.environmentVariable("LUMAWORK_ANDROID_KEY_PASSWORD").orNull
val hasReleaseSigning = listOf(
    releaseStoreFile,
    releaseKeyAlias,
    releaseStorePassword,
    releaseKeyPassword,
).all { !it.isNullOrBlank() }

android {
    namespace = "ru.lumastack.lumawork"
    compileSdk = 37
    compileSdkMinor = 2

    defaultConfig {
        applicationId = "ru.lumastack.lumawork"
        minSdk = 26
        targetSdk = 37
        testInstrumentationRunner = "ru.lumastack.lumawork.data.tools.RarImportInstrumentation"
        versionCode = releaseVersionCode
        versionName = releaseVersionName

        buildConfigField("boolean", "LOCAL_ONLY", "false")
        buildConfigField("String", "FUEL_ARCHIVE_OWNER_EMAIL", buildConfigString(fuelArchiveOwnerEmail))
        buildConfigField("String", "API_ORIGIN", "\"https://api.work.lumastack.ru\"")
        buildConfigField("String", "SIMPLEONE_API_ORIGIN", "\"https://sd.servionica.ru/v1\"")
        buildConfigField("String", "LUMAWORK_SPEED_TEST_URL", buildConfigString(speedTestUrl.orEmpty()))
        requestsConfigKeys.forEach { key ->
            val value = providers.gradleProperty(key).orNull
                ?: localProperties.getProperty(key)
                ?: xcconfigValue(key)
                ?: ""
            buildConfigField("String", key, buildConfigString(value))
        }
    }

    signingConfigs {
        create("release") {
            if (hasReleaseSigning) {
                storeFile = rootProject.file(requireNotNull(releaseStoreFile))
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        create("demo") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".demo"
            versionNameSuffix = "-demo"
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += "debug"
            buildConfigField("boolean", "LOCAL_ONLY", "true")
            buildConfigField("String", "API_ORIGIN", buildConfigString("https://engineer-demo.invalid"))
            buildConfigField("String", "SIMPLEONE_API_ORIGIN", buildConfigString("https://simpleone-demo.invalid"))
            buildConfigField("String", "FUEL_ARCHIVE_OWNER_EMAIL", buildConfigString("demo@example.invalid"))
            buildConfigField("String", "LUMAWORK_SPEED_TEST_URL", buildConfigString(""))
            requestsConfigKeys.forEach { key -> buildConfigField("String", key, buildConfigString("")) }
        }
        release {
            buildConfigField(
                "String", "LUMAWORK_SPEED_TEST_URL",
                buildConfigString(speedTestUrl ?: "https://app.lumastack.ru/network-speed"),
            )
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = true
        compose = true
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation("org.maplibre.gl:android-sdk:13.0.2")
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.core)
    debugImplementation(libs.androidx.compose.ui.tooling)

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.androidx.browser)
    implementation(libs.zxing.embedded)
    implementation(libs.zxing.core)
    implementation(libs.libarchive)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
