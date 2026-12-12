# syntax=docker/dockerfile:1

# ---- Build stage ----
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /app

# Download dependencies first to leverage Docker layer caching
COPY pom.xml ./
RUN mvn -B -q dependency:go-offline || true

# Copy application source and build the executable Spring Boot JAR
COPY src ./src
RUN mvn -B -DskipTests package

# ---- Runtime stage ----
FROM eclipse-temurin:21-jre-alpine
WORKDIR /app

# Create directory for JSONL outcomes and run as a non-root user
RUN addgroup -S appgroup && adduser -S appuser -G appgroup \
    && mkdir -p /app/data \
    && chown -R appuser:appgroup /app

COPY --from=build --chown=appuser:appgroup /app/target/*.jar /app/app.jar

USER appuser

EXPOSE 8080

# Render sets PORT dynamically; application.properties binds server.port=${PORT:8080}
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
