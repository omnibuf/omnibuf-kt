import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm")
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
    mainClass.set("com.omnibuf.plugin.ProtocGenOmniBufKt")
}

dependencies {
    implementation(project(":omnibuf-core"))
    implementation("com.google.protobuf:protobuf-java:4.36.2")

    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
}
