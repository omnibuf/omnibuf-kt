import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm")
    kotlin("plugin.serialization")
    `maven-publish`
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
    compileOnly("io.grpc:grpc-api:1.72.0")

    testImplementation(kotlin("test"))
    testImplementation("io.grpc:grpc-api:1.72.0")
    testImplementation("io.grpc:grpc-inprocess:1.72.0")
    testImplementation("io.grpc:grpc-stub:1.72.0")
}

tasks.test {
    useJUnitPlatform()
}

publishing {
    publications {
        create<MavenPublication>("maven") {
            from(components["java"])
            artifactId = "omnibuf-kt-grpc"
        }
    }
}
