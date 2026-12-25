FROM eclipse-temurin:21-jdk-jammy AS build
WORKDIR /workspace
COPY . .
RUN chmod +x gradlew && ./gradlew --no-daemon :reconciliation-service:bootJar -x test -x integrationTest
FROM eclipse-temurin:21-jre-jammy
RUN apt-get update && apt-get install -y --no-install-recommends curl && rm -rf /var/lib/apt/lists/* && groupadd --gid 10001 payflow && useradd --uid 10001 --gid payflow --no-create-home payflow
WORKDIR /app
COPY --from=build --chown=payflow:payflow /workspace/reconciliation-service/build/libs/app.jar /app/app.jar
USER 10001:10001
ENV PORT=8086
EXPOSE 8086
HEALTHCHECK --interval=10s --timeout=5s --start-period=120s --retries=12 CMD curl --fail --silent "http://localhost:${PORT}/actuator/health/readiness" >/dev/null || exit 1
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
