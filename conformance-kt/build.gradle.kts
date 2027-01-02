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

sourceSets {
    main {
        java.srcDir("src/main/gen/java")
        kotlin.srcDir("src/main/gen/kotlin")
        kotlin.srcDir("src/main/gen/omnibuf")
    }
}

application {
    mainClass.set("com.omnibuf.conformance.ConformanceMain")
}

dependencies {
    implementation(project(":omnibuf-core"))
    implementation(project(":omnibuf-serialization"))
    implementation(project(":omnibuf-protobuf"))
    implementation("com.google.protobuf:protobuf-java:4.37.1")
    implementation("com.google.protobuf:protobuf-kotlin:4.37.1")

    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
}
