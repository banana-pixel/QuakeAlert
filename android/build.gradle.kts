// Top-level build file where you can add configuration options common to all sub-projects/modules.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.compose) apply false
    // Declared, never applied at the root: app/build.gradle.kts applies it only when
    // a google-services.json is actually present, so a checkout without Firebase
    // credentials still builds.
    alias(libs.plugins.google.services) apply false
    alias(libs.plugins.spotless)
}

spotless {
    kotlin {
        target("app/src/**/*.kt")
        ktlint(libs.versions.ktlint.get()).editorConfigOverride(
            mapOf(
                "ktlint_function_naming_ignore_when_annotated_with" to "Composable",
                "ktlint_standard_kdoc" to "disabled",
                "ktlint_standard_no-unused-imports" to "enabled",
            )
        )
        ratchetFrom("origin/main")
    }
}