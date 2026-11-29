# syntax=docker/dockerfile:1.7
# One build, two runtime images:  docker build --target app .  |  docker build --target simulator .
# compose.yaml builds both. Tests are not run here: `./mvnw verify` (Testcontainers) is the quality gate.

# ---------------------------------------------------------------------------------------------- build
FROM eclipse-temurin:21-jdk-noble AS build
WORKDIR /src
# unzip: without it mvnw swaps the pinned -bin.zip for a .tar.gz, whose checksum then fails the wrapper's SHA-256 check
RUN apt-get update && apt-get install -y --no-install-recommends unzip && rm -rf /var/lib/apt/lists/*
# maven-toolchains-plugin requires a JDK 21 toolchain: point it at this image's JDK.
RUN mkdir -p /root/.m2 && printf '%s\n' \
    '<toolchains><toolchain><type>jdk</type><provides><version>21</version></provides>' \
    '<configuration><jdkHome>/opt/java/openjdk</jdkHome></configuration></toolchain></toolchains>' > /root/.m2/toolchains.xml
COPY mvnw pom.xml ./
COPY .mvn .mvn
COPY risk-model/pom.xml risk-model/
COPY simulator/pom.xml simulator/
COPY app/pom.xml app/
COPY ml-training/pom.xml ml-training/
COPY risk-model/src risk-model/src
COPY simulator/src simulator/src
COPY app/src app/src
RUN --mount=type=cache,target=/root/.m2/repository \
    chmod +x mvnw && ./mvnw -B -ntp -q -DskipTests -pl app,simulator -am package \
 && cp app/target/app-*.jar /app.jar && cp simulator/target/simulator-*-exec.jar /simulator.jar

# -------------------------------------------------------------------------------------------- runtime
FROM eclipse-temurin:21-jre-noble AS runtime
RUN groupadd --system payshield && useradd --system --gid payshield --no-create-home --shell /usr/sbin/nologin payshield
WORKDIR /opt/payshield
USER payshield
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError -Djava.security.egd=file:/dev/urandom"

FROM runtime AS simulator
COPY --from=build --chown=payshield:payshield /simulator.jar simulator.jar
EXPOSE 8090
HEALTHCHECK --interval=5s --timeout=3s --start-period=40s --retries=12 \
  CMD bash -c 'exec 3<>/dev/tcp/127.0.0.1/8090 && printf "GET /actuator/health HTTP/1.0\r\n\r\n" >&3 && grep -q "\"UP\"" <&3'
ENTRYPOINT ["java", "-jar", "simulator.jar"]

FROM runtime AS app
COPY --from=build --chown=payshield:payshield /app.jar app.jar
EXPOSE 8080
HEALTHCHECK --interval=5s --timeout=3s --start-period=60s --retries=12 \
  CMD bash -c 'exec 3<>/dev/tcp/127.0.0.1/8080 && printf "GET /actuator/health/readiness HTTP/1.0\r\n\r\n" >&3 && grep -q "\"UP\"" <&3'
ENTRYPOINT ["java", "-jar", "app.jar"]
