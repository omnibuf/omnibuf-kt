plugins {
    kotlin("multiplatform") version "2.2.10" apply false
    kotlin("jvm") version "2.2.10" apply false
    kotlin("plugin.serialization") version "2.2.10" apply false
}

allprojects {
    group = "com.omnibuf"
    version = findProperty("version")?.toString()?.takeIf { it != "unspecified" } ?: "0.1.0"
}
