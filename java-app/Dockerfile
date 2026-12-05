# Stage 1: Build with Maven and Java 25
FROM docker.io/library/maven:3.9-eclipse-temurin-25 AS builder

WORKDIR /build

COPY pom.xml .
RUN mvn -B -q dependency:go-offline

COPY src ./src
RUN mvn -B -q compile dependency:copy-dependencies -DincludeScope=runtime -DoutputDirectory=target/lib

# Stage 2: Minimal Java 25 JRE runtime
FROM docker.io/library/eclipse-temurin:25-jre

RUN groupadd --system edgeguard \
    && useradd --system --gid edgeguard --create-home edgeguard \
    && mkdir -p /app/data \
    && chown -R edgeguard:edgeguard /app

WORKDIR /app

COPY --from=builder --chown=edgeguard:edgeguard /build/target/classes /app/classes
COPY --from=builder --chown=edgeguard:edgeguard /build/target/lib /app/lib

ENV EDGEGUARD_DB_PATH=/app/data/edgeguard.db \
    EDGEGUARD_HTTP_BIND=0.0.0.0 \
    EDGEGUARD_HTTP_PORT=8080 \
    EDGEGUARD_BIND_ADDRESS=0.0.0.0 \
    EDGEGUARD_PORT=5050 \
    EDGEGUARD_RMI_HOST=127.0.0.1 \
    EDGEGUARD_RMI_PORT=1099

EXPOSE 8080 5050

USER edgeguard

ENTRYPOINT ["java", "-cp", "/app/classes:/app/lib/*", "com.edgeguard.EdgeGuardBackendLauncher"]
