plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.compose) apply false
}

tasks.register("clean", Delete::class) {
    delete(rootProject.layout.buildDirectory)
}

// Convenience alias: `./gradlew verify16KbElfAlignment` from the repository root
// runs the real gate registered by :office2pdf.
tasks.register("verify16KbElfAlignment") {
    group = "verification"
    description = "Verifies every .so in the final AAR and sample APKs is 16 KB aligned."
    dependsOn(":office2pdf:verify16KbElfAlignment")
}
