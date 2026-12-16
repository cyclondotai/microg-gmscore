// A standalone publisher fixture. No dependency from GmsCore to this app or its SDK.
plugins {
    id("com.android.application") version "8.13.0"
    id("org.jetbrains.kotlin.android") version "2.1.10"
}

val stageServices by tasks.registering(Sync::class) {
    from(providers.gradleProperty("servicesApk").map {
        require(file(it).isFile) { "Expected -PservicesApk=/absolute/path/to/GmsCore.apk" }
        file(it)
    }.orElse(provider { error("Specify -PservicesApk=/absolute/path/to/GmsCore.apk") })) { rename { "services.apk" } }
    providers.gradleProperty("publisherApk").orNull?.let { apk ->
        require(file(apk).isFile) { "Expected an existing publisher APK" }
        from(file(apk)) { rename { "publisher.apk" } }
    }
    into(layout.buildDirectory.dir("services"))
}

android {
    namespace = "org.microg.test.adshield"
    compileSdk = 35
    defaultConfig {
        minSdk = 34
        targetSdk = 35
        versionCode = 1
        versionName = "1"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    sourceSets["debug"].assets.srcDir(layout.buildDirectory.dir("services"))
}

tasks.named("preBuild") { dependsOn(stageServices) }
androidComponents.beforeVariants(androidComponents.selector().withBuildType("release")) { it.enable = false }

dependencies {
    // Mirror the publisher classpath of PalClientTest. No ad traffic or advertising ID needed.
    for (library in listOf("pal:20.0.1", "basement:18.4.0", "tasks:18.2.0", "ads-identifier:18.0.1")) {
        debugImplementation("com.google.android.gms:play-services-$library") { isTransitive = false }
    }
    debugImplementation("com.google.crypto.tink:tink-android:1.13.0")
}
