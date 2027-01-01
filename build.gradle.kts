import com.vanniktech.maven.publish.MavenPublishBaseExtension

plugins {
    kotlin("multiplatform") version "2.2.10" apply false
    kotlin("jvm") version "2.2.10" apply false
    kotlin("plugin.serialization") version "2.2.10" apply false
    id("com.vanniktech.maven.publish") version "0.36.0" apply false
}

data class ModulePublishMeta(
    val artifactId: String,
    val displayName: String,
    val description: String,
)

val publishMeta = mapOf(
    "omnibuf-core" to ModulePublishMeta(
        artifactId = "omnibuf-kt",
        displayName = "OmniBuf Kotlin",
        description = "Pure Kotlin Multiplatform v1 wire codec, LazyView, Opaque splicing, and Field #0 schema engine for OmniBuf.",
    ),
    "omnibuf-serialization" to ModulePublishMeta(
        artifactId = "omnibuf-kt-serialization",
        displayName = "OmniBuf Kotlin Serialization",
        description = "kotlinx.serialization BinaryFormat adapter for the OmniBuf v1 wire format.",
    ),
    "omnibuf-protobuf" to ModulePublishMeta(
        artifactId = "omnibuf-kt-protobuf",
        displayName = "OmniBuf Kotlin Protobuf Bridge",
        description = "Dynamic protobuf-kotlin and protobuf-java wire bridge for OmniBuf.",
    ),
    "omnibuf-grpc" to ModulePublishMeta(
        artifactId = "omnibuf-kt-grpc",
        displayName = "OmniBuf Kotlin gRPC",
        description = "gRPC MethodDescriptor Marshaller adapters for OmniBuf Kotlin messages.",
    ),
)

allprojects {
    group = "com.omnibuf"
    version = findProperty("version")?.toString()?.takeIf { it != "unspecified" } ?: "0.1.0"
}

subprojects {
    val meta = publishMeta[name]
    if (meta != null) {
        plugins.withId("com.vanniktech.maven.publish") {
            extensions.configure<MavenPublishBaseExtension> {
                coordinates(
                    groupId = "com.omnibuf",
                    artifactId = meta.artifactId,
                    version = project.version.toString(),
                )

                publishToMavenCentral(automaticRelease = true)

                val hasSigningKey =
                    findProperty("signingInMemoryKey")?.toString()?.isNotBlank() == true ||
                        System.getenv("ORG_GRADLE_PROJECT_signingInMemoryKey")?.isNotBlank() == true
                if (hasSigningKey) {
                    signAllPublications()
                }

                pom {
                    name.set(meta.displayName)
                    description.set(meta.description)
                    inceptionYear.set("2026")
                    url.set("https://omnibuf.com/kt")

                    licenses {
                        license {
                            name.set("The Apache License, Version 2.0")
                            url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                            distribution.set("repo")
                        }
                    }

                    developers {
                        developer {
                            id.set("omnibuf")
                            name.set("OmniBuf Contributors")
                            email.set("noreply@omnibuf.com")
                            url.set("https://github.com/omnibuf")
                        }
                    }

                    scm {
                        url.set("https://github.com/omnibuf/omnibuf-kt")
                        connection.set("scm:git:https://github.com/omnibuf/omnibuf-kt.git")
                        developerConnection.set("scm:git:git@github.com:omnibuf/omnibuf-kt.git")
                    }
                }
            }
        }
    }
}
