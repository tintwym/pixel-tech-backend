# syntax=docker/dockerfile:1

# Build stage — must match java.version in pom.xml (21)
FROM eclipse-temurin:21-jdk-jammy AS build
WORKDIR /app

COPY mvnw pom.xml ./
COPY .mvn .mvn
RUN chmod +x mvnw \
    && ./mvnw -B -q dependency:resolve dependency:resolve-plugins -DskipTests

# Cache-bust when source changes must force a fresh Maven package.
ARG CACHEBUST=2026-12-30-render
COPY src src
RUN ./mvnw -B -q -DskipTests package \
    && JAR="$(ls target/pixel_tech_backend-*.jar | grep -v '\.original$' | head -1)" \
    && java -Djarmode=tools -jar "$JAR" extract --destination /app/extracted --application-filename app.jar

# Runtime stage
FROM eclipse-temurin:21-jre-jammy AS runtime
WORKDIR /app

RUN groupadd -r spring && useradd -r -g spring spring \
    && apt-get update \
    && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/*

COPY --from=build --chown=spring:spring /app/extracted/ /app/

# Class Data Sharing archive: pre-loads Spring/Hibernate classes so cold starts are faster.
# The training run stops before beans are created, so it needs no database or secrets.
# If it fails, the image still builds and the JVM starts without the archive.
RUN java -XX:ArchiveClassesAtExit=app.jsa -Xlog:cds*=off \
        -Dspring.context.exit=onRefresh \
        -Dspring.jpa.database-platform=org.hibernate.dialect.PostgreSQLDialect \
        -Dspring.jpa.properties.hibernate.boot.allow_jdbc_metadata_access=false \
        -Dspring.jpa.hibernate.ddl-auto=none \
        -jar app.jar > /tmp/cds.log 2>&1 \
    || (cat /tmp/cds.log; rm -f app.jsa); \
    rm -f /tmp/cds.log

USER spring:spring

EXPOSE 8080

# Fast-startup defaults live here so they apply even when JAVA_TOOL_OPTIONS is unset on Render.
ENTRYPOINT ["java", "-XX:SharedArchiveFile=app.jsa", "-XX:MaxRAMPercentage=70.0", "-XX:TieredStopAtLevel=1", "-XX:+UseSerialGC", "-Djava.security.egd=file:/dev/./urandom", "-Dspring.jmx.enabled=false", "-jar", "app.jar"]
