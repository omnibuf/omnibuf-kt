import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm")
    kotlin("plugin.serialization")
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
    api(project(":omnibuf-serialization"))
    api(project(":omnibuf-protobuf"))
    compileOnly("io.grpc:grpc-api:1.86.0")

    testImplementation(kotlin("test"))
    testImplementation("io.grpc:grpc-api:1.86.0")
    testImplementation("io.grpc:grpc-inprocess:1.86.0")
    testImplementation("io.grpc:grpc-stub:1.86.0")
}

tasks.test {
    useJUnitPlatform()
}
