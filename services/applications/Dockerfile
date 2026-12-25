# Build context: services/applications. The build stage runs installDist and downloadOtelAgent on a JDK 21 image; the
# downloaded agent must match the sha256 pinned in gradle.properties or the build fails. Runtime is a JRE on Alpine.
# Pinned tags were checked on the registry on 2026-11-25. No secret enters an ARG, ENV or layer.
FROM eclipse-temurin:21.0.13.1_2-jdk-alpine-3.23 AS build
WORKDIR /src
# Dependencies first: these layers change only when the build files change, so an edit under src/ reuses them.
# The wrapper and gradle/ come with the build files.
COPY gradlew settings.gradle.kts build.gradle.kts gradle.properties ./
COPY gradle ./gradle
RUN ./gradlew --no-daemon -Dorg.gradle.jvmargs=-Xmx768m dependencies --configuration runtimeClasspath > /dev/null
COPY . .
RUN ./gradlew --no-daemon -Dorg.gradle.jvmargs=-Xmx768m installDist downloadOtelAgent

FROM eclipse-temurin:21.0.13.1_2-jre-alpine-3.23
WORKDIR /app
COPY --from=build /src/build/install/applications /app/applications
COPY --from=build /src/build/otel/opentelemetry-javaagent.jar /app/otel/opentelemetry-javaagent.jar
ENV JAVA_OPTS="-Xmx256m -javaagent:/app/otel/opentelemetry-javaagent.jar -Dotel.javaagent.logging=application -Dotel.instrumentation.kafka.producer-propagation.enabled=false"
USER 10001:10001
EXPOSE 8084
CMD ["/app/applications/bin/applications"]
