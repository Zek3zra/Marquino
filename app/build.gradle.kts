import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

val localSettings = Properties().apply {
    rootProject.file("local.properties").takeIf { it.isFile }?.inputStream()?.use(::load)
}

fun setting(name: String): String = (providers.environmentVariable(name).orNull
    ?: localSettings.getProperty(name, "")).trim()

fun buildStringLiteral(value: String): String = "\"${value.replace("\\", "\\\\").replace("\"", "\\\"")}\""

val supabaseUrl = setting("MARQUINO_SUPABASE_URL")
val supabaseKey = setting("MARQUINO_SUPABASE_PUBLISHABLE_KEY")
require(supabaseUrl.isEmpty() == supabaseKey.isEmpty()) { "Provide both Supabase build settings." }
require(supabaseUrl.isEmpty() || Regex("https://[a-z0-9]+\\.supabase\\.co/?").matches(supabaseUrl)) {
    "Use the HTTPS Project URL from the Marquino Supabase project."
}
require(supabaseKey.isEmpty() || supabaseKey.startsWith("sb_publishable_")) {
    "Use the Supabase publishable key."
}

android {
    namespace = "com.marquino.pos"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.marquino.pos"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
        buildConfigField("String", "SUPABASE_URL", buildStringLiteral(supabaseUrl.trimEnd('/')))
        buildConfigField("String", "SUPABASE_KEY", buildStringLiteral(supabaseKey))
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin { jvmToolchain(17) }

dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.04.01"))
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.room:room-runtime:2.7.1")
    implementation("androidx.room:room-ktx:2.7.1")
    implementation("androidx.work:work-runtime-ktx:2.10.1")
    ksp("androidx.room:room-compiler:2.7.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
