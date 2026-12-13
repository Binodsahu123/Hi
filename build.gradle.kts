// Top-level build file
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.google.devtools.ksp) apply false
    alias(libs.plugins.roborazzi) apply false
    alias(libs.plugins.secrets) apply false
}

allprojects {
    tasks.matching { it.name.startsWith("lintVital") || it.name.contains("Lint") }.configureEach {
        enabled = false
    }
    tasks.withType(org.gradle.api.tasks.testing.Test::class.java).configureEach {
        val explicitConscryptMode = providers.systemProperty("robolectric.conscryptMode").orNull
        if (explicitConscryptMode != null) {
            systemProperty("robolectric.conscryptMode", explicitConscryptMode)
        } else {
            val osName = System.getProperty("os.name").orEmpty().lowercase()
            val osArch = System.getProperty("os.arch").orEmpty().lowercase()
            // conscrypt-openjdk-uber 2.5.2 bundled by Robolectric 4.16.1 lacks linux-aarch_64 JNI binaries
            if (osName.contains("linux") && (osArch.contains("aarch64") || osArch.contains("arm64"))) {
                systemProperty("robolectric.conscryptMode", "OFF")
            }
        }
    }
}


