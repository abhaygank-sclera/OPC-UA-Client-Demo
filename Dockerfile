# Multi-stage build for both applications.
#   docker build --target demo-server  -t opcua-demo/demo-server .
#   docker build --target opcua-client -t opcua-demo/opcua-client .
# (docker compose up --build builds the client; it does not run the demo server.)

FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
COPY demo-server/pom.xml demo-server/pom.xml
COPY opcua-client/pom.xml opcua-client/pom.xml
# mock-vdms is a module of the root pom, so Maven needs its pom; it is not built into an image.
COPY mock-vdms/pom.xml mock-vdms/pom.xml
COPY demo-server/src demo-server/src
COPY opcua-client/src opcua-client/src
RUN --mount=type=cache,target=/root/.m2 mvn -B -q -DskipTests -pl demo-server,opcua-client -am package

FROM eclipse-temurin:21-jre AS demo-server
WORKDIR /app
COPY --from=build /src/demo-server/target/demo-server-*-exec.jar /app/demo-server.jar
# ./security/server (certificate, PKI) is relative to /app; mount it to keep the certificate.
EXPOSE 4840
ENTRYPOINT ["java", "-jar", "/app/demo-server.jar"]

FROM eclipse-temurin:21-jre AS opcua-client
WORKDIR /app
COPY --from=build /src/opcua-client/target/opcua-client-*-SNAPSHOT.jar /app/opcua-client.jar
# ./security/client (certificate, PKI) and ./data (sensor cache) are relative to /app.
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/opcua-client.jar"]
