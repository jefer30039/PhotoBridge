plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

dependencies {
    implementation(project(":server"))
    runtimeOnly(libs.slf4j.simple)
}

application { mainClass = "io.github.jefer30039.photobridge.devserver.MainKt" }
