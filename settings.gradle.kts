pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
}

rootProject.name = "omnibuf-kt"

include(
    ":omnibuf-core",
    ":omnibuf-serialization",
    ":omnibuf-protobuf",
    ":omnibuf-grpc",
    ":protoc-gen-omnibuf-kt",
    ":conformance-kt",
    ":benchmarks",
)
