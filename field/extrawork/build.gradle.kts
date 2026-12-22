// Skein Field: prompt, parsing and approval of extra-work records. Pure
// Kotlin/JVM with no network and no I/O; network code lives in `:field:net`.
plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.junit)
}
