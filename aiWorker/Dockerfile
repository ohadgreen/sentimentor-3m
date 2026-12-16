# syntax=docker/dockerfile:1
# Build context: repository root (see docker-compose.prod.yml)

FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /app

# Reactor poms (the root pom lists all three modules, so all must exist)
COPY pom.xml .
COPY common/pom.xml common/
COPY myAppHandler/pom.xml myAppHandler/
COPY aiWorker/pom.xml aiWorker/

COPY common/src common/src
COPY aiWorker/src aiWorker/src

# Spring AI 1.0.0-M5 resolves from the Spring Milestones repo declared in aiWorker/pom.xml
RUN --mount=type=cache,target=/root/.m2 \
    mvn -B -q package -pl aiWorker -am -DskipTests


FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
RUN addgroup -S app && adduser -S app -G app
COPY --from=build /app/aiWorker/target/aiWorker-1.0.0.jar app.jar
USER app
EXPOSE 8082
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"
ENTRYPOINT ["java", "-jar", "app.jar"]
