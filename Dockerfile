# Game Host. A stock Java 21: games never run in this container, each has a sandbox of its own
# that the launcher beside this container starts (sandbox/Dockerfile, ADR-0023).
#
# Single-stage: the jar is built by `./mvnw verify`/`package` before `docker build` runs (CI
# runs both in the same job), not inside the image — same reasoning as turnbase-platform's
# Dockerfile (conventions.md §5 bootstrap window, IMP-GATE-07).
FROM eclipse-temurin:21-jre-jammy

# observability.md §4: the OpenTelemetry Java agent, attached below via JAVA_TOOL_OPTIONS —
# same artifact and version as turnbase-platform's image.
ADD --chmod=644 https://github.com/open-telemetry/opentelemetry-java-instrumentation/releases/download/v2.31.1/opentelemetry-javaagent.jar /opt/opentelemetry-javaagent.jar

WORKDIR /app

# The launcher's socket directory belongs to group 999 (sandbox/launcher.yml), so the number is
# fixed here and not left to the base image.
RUN groupadd --system --gid 999 turnbase && \
    useradd --system --uid 999 --gid 999 --create-home --shell /bin/false turnbase && \
    mkdir -p /var/lib/turnbase && \
    chown turnbase:turnbase /app /var/lib/turnbase
USER turnbase

# .dockerignore keeps the guest bridge jar, which belongs to the sandbox image, out of this glob.
COPY --chown=turnbase:turnbase target/turnbase-game-host-*.jar app.jar

# local-environment.md §1: 9090 gRPC, 8081 management. Bind address (loopback under compose,
# unset under Kubernetes) is set by MANAGEMENT_SERVER_ADDRESS, not baked into the image.
EXPOSE 9090 8081

# observability.md §4 — same reasoning as turnbase-platform's Dockerfile: only traces go
# through this agent, metrics and logs are Prometheus-scrape and Promtail's jobs instead.
# IMP-M22-12: application.yml's own default is `local`, for a developer's IDE, and `local` seeds users
# with a known password. An image must never do that unless the deployment asks for it.
ENV SPRING_PROFILES_ACTIVE=production

ENV JAVA_TOOL_OPTIONS="-javaagent:/opt/opentelemetry-javaagent.jar" \
    OTEL_SERVICE_NAME=gamehost \
    OTEL_EXPORTER_OTLP_ENDPOINT=http://tempo:4317 \
    OTEL_EXPORTER_OTLP_PROTOCOL=grpc \
    OTEL_TRACES_SAMPLER=parentbased_traceidratio \
    OTEL_TRACES_SAMPLER_ARG=0.1 \
    OTEL_METRICS_EXPORTER=none \
    OTEL_LOGS_EXPORTER=none

ENTRYPOINT ["java", "-jar", "app.jar"]
