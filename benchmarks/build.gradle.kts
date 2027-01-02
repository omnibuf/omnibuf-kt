import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm")
    kotlin("plugin.serialization")
    application
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

application {
    mainClass.set("com.omnibuf.bench.BenchmarkMain")
}

dependencies {
    implementation(project(":omnibuf-core"))
    implementation(project(":omnibuf-serialization"))
    implementation(project(":omnibuf-protobuf"))
    implementation(project(":conformance-kt"))
    implementation("com.google.protobuf:protobuf-java:4.37.1")
    implementation("com.google.protobuf:protobuf-kotlin:4.37.1")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-protobuf:1.13.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")

    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
}

tasks.named<JavaExec>("run") {
    workingDir = rootProject.projectDir
}
