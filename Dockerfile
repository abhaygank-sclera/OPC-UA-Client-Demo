# Multi-stage build for both applications.
#   docker build --target demo-server  -t opcua-demo/demo-server .
#   docker build --target opcua-client -t opcua-demo/opcua-client .
#   docker build --target data-app     -t opcua-demo/data-app .
# (docker compose up --build does all three.)

FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
COPY demo-server/pom.xml demo-server/pom.xml
COPY opcua-client/pom.xml opcua-client/pom.xml
COPY data-app/pom.xml data-app/pom.xml
COPY demo-server/src demo-server/src
COPY opcua-client/src opcua-client/src
COPY data-app/src data-app/src
RUN --mount=type=cache,target=/root/.m2 mvn -B -q -DskipTests package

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

FROM eclipse-temurin:21-jre AS data-app
WORKDIR /app
COPY --from=build /src/data-app/target/data-app-*-SNAPSHOT.jar /app/data-app.jar
# ./data/app (the H2 database) is relative to /app; mount it to keep the readings.
EXPOSE 8090
ENTRYPOINT ["java", "-jar", "/app/data-app.jar"]
