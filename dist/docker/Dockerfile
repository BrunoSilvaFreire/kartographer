# syntax=docker/dockerfile:1
#
# Runtime image for the Kartographer CLI and daemon.
#
# Build it from the staged distribution bundle, not from the repository root:
#
#   ./gradlew :dist:stageBundle
#   docker build -f dist/docker/Dockerfile -t kartographer:dev dist/build/bundle
#
# The bundle already contains both launchers in bin/ and their shared jars in lib/, so the
# image is just a Java runtime plus that tree. `:dist:containerBuild` wraps the two commands.
FROM eclipse-temurin:21-jre-jammy

LABEL org.opencontainers.image.title="Kartographer" \
      org.opencontainers.image.description="Scriptable build pipelines for polyglot repositories" \
      org.opencontainers.image.source="https://github.com/BrunoSilvaFreire/kartographer" \
      org.opencontainers.image.documentation="https://github.com/BrunoSilvaFreire/kartographer/blob/master/README.md" \
      org.opencontainers.image.licenses="MIT"

# A fixed non-root identity. The daemon runs arbitrary task code, so the container must never
# default to root.
RUN groupadd --system --gid 1001 kartographer \
    && useradd --system --uid 1001 --gid kartographer --create-home \
        --home-dir /home/kartographer --shell /bin/bash kartographer \
    && mkdir -p /opt/kartographer /workspace /tmp/kartographer \
    && chown kartographer:kartographer /workspace /tmp/kartographer

COPY --chown=kartographer:kartographer bin /opt/kartographer/bin
COPY --chown=kartographer:kartographer lib /opt/kartographer/lib
COPY --chown=kartographer:kartographer LICENSE /opt/kartographer/LICENSE

# Both launchers live in bin/; the CLI resolves the daemon launcher next to itself. The daemon
# socket has to be somewhere the non-root user can create and bind it.
ENV PATH="/opt/kartographer/bin:${PATH}" \
    XDG_RUNTIME_DIR="/tmp/kartographer" \
    KARTOGRAPHER_DAEMON_SOCKET="/tmp/kartographer/daemon.sock"

USER kartographer
WORKDIR /workspace

ENTRYPOINT ["/opt/kartographer/bin/kartographer"]
CMD ["--help"]
