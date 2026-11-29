# syntax=docker/dockerfile:1.7
# Targets:
#   render     app + simulator in ONE container (Render Free: one 512 MB / 0.1 CPU instance, one $PORT)   <- default
#   app        the app alone           (compose.yaml)
#   simulator  the simulator alone     (compose.yaml)
# Tests are not run here: `./mvnw verify` (Testcontainers) is the quality gate, in CI and locally.

# ------------------------------------------------------------------------------------------------ build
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
 && cp app/target/app-*.jar /app.jar && cp simulator/target/simulator-*-exec.jar /simulator.jar \
 # a per-build version for the ES-module URLs (see application-prod.yml): changes whenever any static file changes
 && find app/src/main/resources/static -type f -print0 | sort -z | xargs -0 sha256sum | sha256sum | cut -c1-12 > /assets.version

# ---------------------------------------------------------------------------------------------- runtime
# Alpine JRE: the smallest maintained Temurin 21 runtime. JVM flags tuned for a tiny CPU share:
#   SerialGC (no GC threads to compete for 0.1 CPU), C1 only (JIT stops stealing startup CPU; steady state is I/O-bound),
#   heap sized explicitly per process so app + simulator fit 512 MB together, OOM = exit (the platform restarts us).
FROM eclipse-temurin:21-jre-alpine AS runtime
RUN addgroup -S payshield && adduser -S -G payshield -H -s /sbin/nologin payshield
WORKDIR /opt/payshield
ENV JAVA_FLAGS_COMMON="-XX:+UseSerialGC -XX:TieredStopAtLevel=1 -XX:ReservedCodeCacheSize=40m -Xss512k -XX:+ExitOnOutOfMemoryError -Djava.security.egd=file:/dev/urandom"

# Extracted jars (no nested-jar class loading) + a CDS archive recorded by a training start. The training run starts each
# application up to context refresh and exits: no database (Hibernate skips JDBC metadata, Flyway off), dummy secrets.
# If the archive ever does not match the runtime, the JVM ignores it and starts normally (slower), it never fails.
FROM runtime AS cds
COPY --from=build /app.jar /simulator.jar /tmp/
RUN java -Djarmode=tools -jar /tmp/app.jar extract --destination app \
 && java -Djarmode=tools -jar /tmp/simulator.jar extract --destination simulator \
 && export DUMMY=cds-training-dummy-secret-00000000000000000000 \
 && java $JAVA_FLAGS_COMMON -XX:ArchiveClassesAtExit=app/app.jsa -Dspring.context.exit=onRefresh \
      -Dspring.profiles.active=prod -DDATABASE_URL=jdbc:postgresql://127.0.0.1:1/none -DDATABASE_USERNAME=x -DDATABASE_PASSWORD=x \
      -Dspring.datasource.hikari.initialization-fail-timeout=-1 -Dspring.flyway.enabled=false -Dspring.jpa.hibernate.ddl-auto=none \
      -Dspring.jpa.properties.hibernate.boot.allow_jdbc_metadata_access=false \
      -Dspring.jpa.database-platform=org.hibernate.dialect.PostgreSQLDialect \
      -Dpayshield.scheduling.enabled=false -DPAYSHIELD_WEBHOOK_SECRET=$DUMMY -DSIM_API_KEY=$DUMMY \
      -jar app/app.jar \
 && java $JAVA_FLAGS_COMMON -XX:ArchiveClassesAtExit=simulator/simulator.jsa -Dspring.context.exit=onRefresh \
      -DSIM_API_KEY=$DUMMY -DSIM_ADMIN_TOKEN=$DUMMY -DPAYSHIELD_WEBHOOK_SECRET=$DUMMY \
      -jar simulator/simulator.jar \
 && ls -l app/app.jsa simulator/simulator.jsa

FROM runtime AS simulator
COPY --from=cds --chown=payshield:payshield /opt/payshield/simulator simulator
USER payshield
EXPOSE 8090
HEALTHCHECK --interval=5s --timeout=3s --start-period=120s --retries=30 \
  CMD wget -qO- http://127.0.0.1:8090/actuator/health | grep -q '"UP"' || exit 1
ENTRYPOINT ["sh", "-c", "exec java $JAVA_FLAGS_COMMON ${SIM_JAVA_OPTS:--Xmx64m} -XX:SharedArchiveFile=simulator/simulator.jsa -jar simulator/simulator.jar"]

FROM runtime AS app
COPY --from=cds --chown=payshield:payshield /opt/payshield/app app
COPY --from=build /assets.version assets.version
USER payshield
EXPOSE 8080
HEALTHCHECK --interval=5s --timeout=3s --start-period=180s --retries=60 \
  CMD wget -qO- http://127.0.0.1:${PORT:-8080}/actuator/health/readiness | grep -q '"UP"' || exit 1
ENTRYPOINT ["sh", "-c", "export PAYSHIELD_ASSETS_VERSION=$(cat assets.version); exec java $JAVA_FLAGS_COMMON ${APP_JAVA_OPTS:--Xmx200m} -XX:SharedArchiveFile=app/app.jsa -jar app/app.jar"]

# Render: both processes, one container. The simulator listens on loopback only; Render exposes nothing but $PORT.
FROM runtime AS render
COPY --from=cds --chown=payshield:payshield /opt/payshield/app app
COPY --from=cds --chown=payshield:payshield /opt/payshield/simulator simulator
COPY --from=build /assets.version assets.version
COPY --chmod=755 scripts/render-entrypoint.sh entrypoint.sh
USER payshield
ENV SPRING_PROFILES_ACTIVE=prod
EXPOSE 10000
ENTRYPOINT ["./entrypoint.sh"]
