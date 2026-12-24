import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins { alias(libs.plugins.kotlin.jvm) }

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin { compilerOptions { jvmTarget = JvmTarget.JVM_17 } }

dependencies { testImplementation(kotlin("test")) }

tasks.test { useJUnitPlatform() }

// ./gradlew :motionphoto:mux --args="foto.heic video.mov salida.heic"
tasks.register<JavaExec>("mux") {
    classpath = sourceSets["main"].runtimeClasspath
    mainClass = "io.github.jefer30039.photobridge.motionphoto.MotionPhotoKt"
}
