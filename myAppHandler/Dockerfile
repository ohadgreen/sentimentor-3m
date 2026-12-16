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
COPY myAppHandler/src myAppHandler/src
# frontend-maven-plugin installs Node and runs `npm install` + `npm run build` here
COPY frontend frontend

# Vite bakes VITE_* variables into the bundle at build time
ARG VITE_GOOGLE_CLIENT_ID
ENV VITE_GOOGLE_CLIENT_ID=${VITE_GOOGLE_CLIENT_ID}

RUN --mount=type=cache,target=/root/.m2 \
    --mount=type=cache,target=/root/.npm \
    mvn -B -q package -pl myAppHandler -am -DskipTests \
 && test -f myAppHandler/target/classes/static/index.html


FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
RUN addgroup -S app && adduser -S app -G app
COPY --from=build /app/myAppHandler/target/myAppHandler-1.0.0.jar app.jar
USER app
EXPOSE 8081
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"
ENTRYPOINT ["java", "-jar", "app.jar"]
