import java.io.File
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import org.gradle.api.GradleException
import java.security.MessageDigest

plugins {
    kotlin("jvm") version "2.4.21"
    kotlin("plugin.serialization") version "2.4.21"
    application
}

val ktorVersion = "3.6.1"

group = "jobboard"
version = "0.1.0"

kotlin {
    jvmToolchain(21)
}

repositories {
    mavenCentral()
}

dependencies {
    implementation("io.ktor:ktor-server-core-jvm:$ktorVersion")
    implementation("io.ktor:ktor-server-netty-jvm:$ktorVersion")
    implementation("io.ktor:ktor-server-content-negotiation-jvm:$ktorVersion")
    implementation("io.ktor:ktor-serialization-kotlinx-json-jvm:$ktorVersion")
    implementation("io.ktor:ktor-server-status-pages-jvm:$ktorVersion")
    implementation("io.ktor:ktor-server-call-id-jvm:$ktorVersion")
    implementation("io.ktor:ktor-server-call-logging-jvm:$ktorVersion")
    implementation("io.ktor:ktor-server-auth-jvm:$ktorVersion")
    implementation("io.ktor:ktor-server-auth-jwt-jvm:$ktorVersion")
    implementation("com.zaxxer:HikariCP:7.1.0")
    implementation("org.postgresql:postgresql:42.7.15")
    implementation("org.flywaydb:flyway-core:13.13.0")
    implementation("org.flywaydb:flyway-database-postgresql:13.13.0")
    implementation("org.apache.kafka:kafka-clients:4.3.2")
    implementation("io.opentelemetry:opentelemetry-api:1.68.0")
    implementation("io.github.edgar2701:smart-cache:0.2.0")
    // smart-cache logs through System.Logger; this sends it to logback instead of plain text on stderr.
    runtimeOnly("org.slf4j:slf4j-jdk-platform-logging:2.0.19")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-protobuf:1.11.0")
    implementation("ch.qos.logback:logback-classic:1.6.8")
    implementation("net.logstash.logback:logstash-logback-encoder:9.0")

    // Security floors for transitive libraries: Jackson 2 (java-jwt), Jackson 3 (logstash encoder) and Guava (jwks-rsa).
    // Remove each one when the library that brings it asks for that version or later.
    implementation(platform("com.fasterxml.jackson:jackson-bom:2.22.3"))
    implementation(platform("tools.jackson:jackson-bom:3.1.8"))
    constraints {
        implementation("com.google.guava:guava:33.7.2-jre")
    }

    testImplementation("org.testcontainers:testcontainers-postgresql:2.0.5")
    // The tests look into Valkey with their own client. Keep it at the version smart-cache brings.
    testImplementation("io.valkey:valkey-glide:2.6.0")
    testImplementation("io.ktor:ktor-server-test-host-jvm:$ktorVersion")
    testImplementation(kotlin("test"))
    testImplementation(platform("org.junit:junit-bom:6.1.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

application {
    mainClass.set("jobboard.users.MainKt")
}

// OpenTelemetry Java agent: the version and sha256 are pinned in gradle.properties. Always re-verifies the jar
// in build/otel/ (never committed); a download that does not match the pin fails the build.
val otelAgentVersion: String = providers.gradleProperty("otelAgentVersion").get()
val otelAgentSha256: String = providers.gradleProperty("otelAgentSha256").get()
val otelAgentJar = layout.buildDirectory.file("otel/opentelemetry-javaagent.jar")

fun sha256Of(file: File): String =
    MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }

val downloadOtelAgent by tasks.registering {
    group = "observability"
    description = "Downloads the pinned OpenTelemetry Java agent into build/otel/ and checks its sha256"
    val target = otelAgentJar.get().asFile
    outputs.file(target)
    outputs.upToDateWhen { false }
    doLast {
        if (target.isFile && sha256Of(target) == otelAgentSha256) return@doLast
        target.parentFile.mkdirs()
        val tmp = File(target.parentFile, target.name + ".tmp")
        val url = URI(
            "https://github.com/open-telemetry/opentelemetry-java-instrumentation/releases/download/" +
                "v$otelAgentVersion/opentelemetry-javaagent.jar",
        ).toURL()
        try {
            val connection = url.openConnection().apply {
                connectTimeout = 10_000
                readTimeout = 30_000
            }
            try {
                connection.getInputStream().use { input -> tmp.outputStream().use { input.copyTo(it) } }
            } catch (e: IOException) {
                throw GradleException(
                    "downloadOtelAgent: could not download opentelemetry-javaagent $otelAgentVersion " +
                        "(${e.javaClass.simpleName}); check the network connection and retry",
                    e,
                )
            }
            val actual = sha256Of(tmp)
            check(actual == otelAgentSha256) {
                "opentelemetry-javaagent $otelAgentVersion: sha256 mismatch (expected $otelAgentSha256, got $actual); download discarded"
            }
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            // Any failure (network, timeout, checksum) leaves no partial or unverified file behind.
            tmp.delete()
        }
    }
}

// Dev token printer: `just users-token <uuid>` (args: <uuid> <private-key-pem>). Test sources, never shipped.
tasks.register<JavaExec>("devToken") {
    group = "application"
    description = "Prints a dev RS256 bearer token for a user id"
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("jobboard.users.DevTokenKt")
}

// Default tier: no Docker, no broker. Tests that need Postgres, Valkey or Kafka carry a tag and run in integrationTest.
tasks.test {
    useJUnitPlatform {
        excludeTags("integration", "kafka")
    }
    testLogging {
        events("skipped", "failed")
    }
}

// Integration tier: real Postgres (Testcontainers) and Valkey, plus KafkaRelayIT. Run by `just users-test-integration`.
tasks.register<Test>("integrationTest") {
    group = "verification"
    description = "Runs the tests tagged integration or kafka (needs Docker, or the dev Kafka broker for KafkaRelayIT)"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform {
        includeTags("integration", "kafka")
    }
    testLogging {
        events("skipped", "failed")
    }
}
