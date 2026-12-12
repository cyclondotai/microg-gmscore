// Standalone so that the installed APK uses Google's published SDK on both phones.
plugins {
    id("com.android.application") version "8.13.2"
    id("org.jetbrains.kotlin.android") version "2.4.0"
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.0"
}

val labSdks = mapOf("sdk1871" to "18.7.1", "sdk1880" to "18.8.0", "sdk1894" to "18.9.4")

android {
    namespace = "ai.cyclon.recaptchalab"
    compileSdk = 36
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }
    defaultConfig {
        applicationId = "ai.cyclon.recaptchalab"
        minSdk = 33
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    flavorDimensions += listOf("client", "sdk")
    productFlavors {
        create("coroutines") {
            dimension = "client"
            buildConfigField("boolean", "USE_TASKS", "false")
        }
        create("tasks") {
            dimension = "client"
            applicationId = "ai.cyclon.recaptchataskslab"
            buildConfigField("boolean", "USE_TASKS", "true")
        }
        labSdks.forEach { (flavor, version) ->
            create(flavor) {
                dimension = "sdk"
                buildConfigField("String", "RECAPTCHA_VERSION", "\"$version\"")
            }
        }
    }
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

// With flavors, AGP's plain lint checks only the default variant.
val lintDebug = tasks.register("lintDebug") {
    group = "verification"
    description = "Lint every debug client and SDK combination."
}
androidComponents.onVariants(androidComponents.selector().withBuildType("debug")) { variant ->
    val name = variant.name.replaceFirstChar { it.uppercase() }
    lintDebug.configure { dependsOn("lint$name") }
}

dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
    labSdks.forEach { (flavor, version) ->
        add("${flavor}Implementation", "com.google.android.recaptcha:recaptcha:$version") {
            version { strictly(version) }
        }
    }
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.10.2")
    implementation(platform("androidx.compose:compose-bom:2026.06.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.4")
}
