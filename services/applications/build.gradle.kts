import java.io.File
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import org.gradle.api.GradleException
import org.springframework.boot.gradle.plugin.SpringBootPlugin

buildscript {
    // Security floor for what the Spring Boot plugin brings. Remove it when the plugin brings that version or later.
    dependencies {
        constraints {
            classpath("org.apache.commons:commons-lang3:3.18.0")
        }
    }
}

plugins {
    java
    application
    id("org.springframework.boot") version "4.2.1"
}

group = "jobboard"
version = "0.1.0"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

repositories {
    mavenCentral()
}

dependencies {
    // Spring Boot 4 BOM: versions of every starter and library below come from it (do not pin them here).
    implementation(platform(SpringBootPlugin.BOM_COORDINATES))

    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.boot:spring-boot-starter-security")
    implementation("org.springframework.boot:spring-boot-starter-security-oauth2-resource-server")
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    implementation("org.springframework.boot:spring-boot-starter-kafka")
    // Prometheus /metrics: actuator exposes only the prometheus endpoint, see application.properties.
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    // Boot 4 modular: the actuator starter does not bring micrometer-core, so the metrics starter is added as a fallback.
    implementation("org.springframework.boot:spring-boot-starter-micrometer-metrics")
    implementation("io.micrometer:micrometer-registry-prometheus")
    runtimeOnly("org.flywaydb:flyway-database-postgresql") // without it Flyway says "Unsupported Database: PostgreSQL"
    runtimeOnly("org.postgresql:postgresql") // version from the Boot BOM (42.7.15)
    implementation("io.opentelemetry:opentelemetry-api") // version from the Boot BOM when managed, else 1.68.0 as in services/users
    implementation("net.logstash.logback:logstash-logback-encoder:9.0")

    // Security floors for what kafka-clients brings. Remove each one when the Boot BOM brings that version or later.
    constraints {
        implementation("org.xerial.snappy:snappy-java:1.1.10.11")
        implementation("at.yawk.lz4:lz4-java:1.11.4")
    }

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
    testImplementation("org.springframework.boot:spring-boot-starter-security-test")
    testImplementation("org.springframework.boot:spring-boot-testcontainers")
    testImplementation("org.testcontainers:testcontainers-postgresql") // version from the Boot BOM (2.0.5)
}

application {
    mainClass = "jobboard.applications.Application"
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

// Default tier: no Docker, no broker. Tests that need Postgres or Kafka carry @Tag("integration") and run in integrationTest.
tasks.test {
    useJUnitPlatform {
        excludeTags("integration")
    }
    testLogging {
        events("skipped", "failed")
    }
}

// Integration tier: real Postgres (Testcontainers) and the dev Kafka broker (KafkaIT). Run by `just applications-test-integration`.
tasks.register<Test>("integrationTest") {
    group = "verification"
    description = "Runs the tests tagged integration (needs Docker, or the dev Kafka broker for KafkaIT)"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform {
        includeTags("integration")
    }
    testLogging {
        events("skipped", "failed")
    }
}
