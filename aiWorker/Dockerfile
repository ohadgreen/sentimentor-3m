# syntax=docker/dockerfile:1
# Build context: repository root (docker compose sets it).

# ---- Build stage -------------------------------------------------------------
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /app

COPY pom.xml .
COPY common common
COPY aiWorker aiWorker
# The root pom lists every module, so Maven needs the other module poms to read the reactor.
COPY myAppHandler/pom.xml myAppHandler/pom.xml

# Spring AI milestone versions resolve from the Spring Milestones repo declared in aiWorker/pom.xml.
RUN --mount=type=cache,target=/root/.m2 \
    mvn -B -q -pl aiWorker -am package -DskipTests

# ---- Runtime stage -----------------------------------------------------------
FROM eclipse-temurin:21-jre-alpine
WORKDIR /app

RUN addgroup -S app && adduser -S app -G app
COPY --from=build /app/aiWorker/target/aiWorker-*.jar app.jar
USER app

EXPOSE 8082
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=70 -XX:+ExitOnOutOfMemoryError"
ENTRYPOINT ["java", "-jar", "app.jar"]
