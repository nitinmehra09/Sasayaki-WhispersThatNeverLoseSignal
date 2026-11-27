import dev.detekt.gradle.extensions.DetektExtension
import org.jlleitschuh.gradle.ktlint.KtlintExtension

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.ktlint) apply false
    alias(libs.plugins.detekt) apply false
}

subprojects {
    val configureLinters: () -> Unit = {
        if (!pluginManager.hasPlugin("org.jlleitschuh.gradle.ktlint")) {
            apply(plugin = "org.jlleitschuh.gradle.ktlint")
        }
        if (!pluginManager.hasPlugin("dev.detekt")) {
            apply(plugin = "dev.detekt")
        }

        extensions.configure<KtlintExtension> {
            android.set(project.path == ":app-android" || project.path == ":transports:ble-mesh")
            ignoreFailures.set(false)
            filter {
                exclude("**/generated/**")
                exclude("**/build/**")
            }
        }

        extensions.configure<DetektExtension> {
            buildUponDefaultConfig.set(true)
            allRules.set(false)
            config.setFrom(rootProject.files("config/detekt/detekt.yml"))
        }
    }

    pluginManager.withPlugin("com.android.application") { configureLinters() }
    pluginManager.withPlugin("com.android.library") { configureLinters() }
    pluginManager.withPlugin("org.jetbrains.kotlin.jvm") { configureLinters() }
}
