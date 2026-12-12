pluginManagement {
    // The standalone lab and SDK 18.9.4 use Kotlin 2.4 metadata. AGP 8.13 ships an older D8.
    buildscript {
        repositories {
            google()
            mavenCentral()
        }
        dependencies { classpath("com.android.tools:r8:9.1.57") }
    }
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}
rootProject.name = "RecaptchaLab"
