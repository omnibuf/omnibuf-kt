# List available recipes
default:
    @just --list

# Lint Protobuf schemas and regenerate Java, protobuf-kotlin, and OmniBuf Kotlin sources
proto:
    buf lint
    ./gradlew :protoc-gen-omnibuf-kt:installDist --quiet
    buf generate

# Alias for proto code generation
generate: proto

# Build all JVM and KMP artifacts
build:
    ./gradlew assemble

# Run JVM tests across all modules
test:
    ./gradlew :omnibuf-core:jvmTest :omnibuf-serialization:jvmTest :omnibuf-protobuf:test :omnibuf-grpc:test :protoc-gen-omnibuf-kt:test

# Cross-compile KMP targets (JVM, macOS arm64, Linux x64/arm64, iOS, JS, WasmJs)
kmp-compile:
    ./gradlew :omnibuf-core:compileKotlinJvm :omnibuf-core:compileKotlinLinuxX64 :omnibuf-core:compileKotlinLinuxArm64 :omnibuf-core:compileKotlinJs :omnibuf-core:compileKotlinWasmJs :omnibuf-serialization:compileKotlinJvm :omnibuf-serialization:compileKotlinLinuxX64 :omnibuf-serialization:compileKotlinLinuxArm64 :omnibuf-serialization:compileKotlinJs :omnibuf-serialization:compileKotlinWasmJs

# Run the cross-language OmniBuf v1 conformance suite against ./bin/conformance-kt
conformance:
    #!/usr/bin/env bash
    set -euo pipefail
    ./gradlew :conformance-kt:installDist --quiet
    if [[ -n "${CONFORMANCE_RUNNER:-}" ]]; then
        RUNNER="$CONFORMANCE_RUNNER"
    elif [[ -x "../omnibuf-go/bin/conformance-runner" ]]; then
        RUNNER="../omnibuf-go/bin/conformance-runner"
    elif command -v conformance-runner >/dev/null 2>&1; then
        RUNNER="conformance-runner"
    elif command -v go >/dev/null 2>&1; then
        exec go run github.com/omnibuf/omnibuf-go/cmd/conformance-runner@latest ./bin/conformance-kt
    else
        echo "conformance-runner binary not found; set CONFORMANCE_RUNNER or install conformance-runner" >&2
        exit 1
    fi
    "$RUNNER" ./bin/conformance-kt

# Run the 6-category PeerUpdate benchmark suite and write testdata/benchmarks.json
bench *args="":
    #!/usr/bin/env bash
    set -euo pipefail
    if [[ -n "{{args}}" ]]; then
        ./gradlew :benchmarks:run --args="{{args}}" --quiet
    else
        ./gradlew :benchmarks:run --quiet
    fi

# Lint Protobuf schemas with buf
lint:
    buf lint
    buf format -d --exit-code

# Format Protobuf schemas in place with buf
fmt:
    buf format -w

# Full local verification pipeline
ci: lint test kmp-compile conformance
