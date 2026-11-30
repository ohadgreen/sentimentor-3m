# syntax=docker/dockerfile:1
# Build context: repository root (docker compose sets it).

# ---- Build stage -------------------------------------------------------------
# Debian-based (glibc) image on purpose: frontend-maven-plugin downloads the
# official Node.js binary, which doesn't run on Alpine (musl).
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /app

COPY pom.xml .
COPY common common
COPY myAppHandler myAppHandler
COPY frontend frontend
# The root pom lists every module, so Maven needs the other module poms to read the reactor.
COPY aiWorker/pom.xml aiWorker/pom.xml

# Vite bakes VITE_* variables into the bundle at build time.
ARG VITE_GOOGLE_CLIENT_ID
ENV VITE_GOOGLE_CLIENT_ID=${VITE_GOOGLE_CLIENT_ID}

# Cache mounts keep Maven dependencies, the Node download and the npm cache between builds.
RUN --mount=type=cache,target=/root/.m2 \
    --mount=type=cache,target=/root/.npm \
    mvn -B -q -pl myAppHandler -am package -DskipTests

# ---- Runtime stage -----------------------------------------------------------
FROM eclipse-temurin:21-jre-alpine
WORKDIR /app

RUN addgroup -S app && adduser -S app -G app
COPY --from=build /app/myAppHandler/target/myAppHandler-*.jar app.jar
USER app

EXPOSE 8081
# Heap follows the container memory limit instead of a hard-coded -Xmx.
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=70 -XX:+ExitOnOutOfMemoryError"
ENTRYPOINT ["java", "-jar", "app.jar"]
