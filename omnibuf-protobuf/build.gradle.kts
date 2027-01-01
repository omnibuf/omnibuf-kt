import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm")
    id("com.vanniktech.maven.publish")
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

dependencies {
    api(project(":omnibuf-core"))
    api("com.google.protobuf:protobuf-java:4.37.1")
    api("com.google.protobuf:protobuf-kotlin:4.37.1")

    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
}
