# The sandbox launcher and, inside it, the root file system every game sandbox runs on. Built from
# the repository root after `./mvnw package`:
#   docker build -f sandbox/Dockerfile -t turnbase/game-sandbox:dev .
#
# The image starts from nothing: no distribution, no shell, no package manager and no tools, neither
# for the launcher nor for a game. /rootfs is what a game sees, read-only; the launcher runs on the
# same Java files.
FROM eclipse-temurin:21-jdk AS build
RUN jlink --add-modules java.base,java.logging,java.management \
      --strip-debug --no-header-files --no-man-pages --generate-cds-archive --output /jre
COPY target/turnbase-game-host-*-guest-bridge.jar /app/guest-bridge.jar
# The archive is recorded at the paths it is used from: the JVM checks the class path against it.
RUN /jre/bin/java -XX:ArchiveClassesAtExit=/app/sandbox.jsa -XX:TieredStopAtLevel=1 \
      -XX:+UseSerialGC -Xmx160m -cp /app/guest-bridge.jar \
      io.turnbase.gamehost.bridge.SandboxMain --train && \
    test -s /app/sandbox.jsa
# Only the shared libraries the JVM is linked against.
RUN mkdir -p /rootfs/proc /rootfs/tmp && cp -a /jre /app /rootfs/ && \
    find /jre -name '*.so' -o -path '*/bin/java' | xargs -n1 ldd 2>/dev/null | \
      awk '$3 ~ /^\// {print $3} $1 ~ /^\// {print $1}' | grep -vE '^/(jre|opt)/' | sort -u | \
      while read -r lib; do mkdir -p "/rootfs$(dirname "$lib")" && cp -L "$lib" "/rootfs$lib"; done && \
    chmod -R a+rX,a-w /rootfs

# The launcher's own root: the same shared libraries, and the socket's directory. Its group is the Game
# Host's: the socket is readable and writable by it and by nobody else.
RUN mkdir -p /launcher/tmp && cd /rootfs && cp -a $(ls | grep -vxE 'app|jre|proc|tmp') /launcher/ && \
    install -d -g 999 -m 2750 /launcher/run/turnbase-sandbox

FROM gcc:14 AS launch
COPY sandbox/launch.c /src/
RUN gcc -static -O2 -Wall -Wextra -Werror -s -o /launch /src/launch.c

# gVisor, pinned by content. Of what the archive holds, only what starting a sandbox runs: not the
# containerd shim, the metrics server, or the checkpoint and network helpers.
FROM debian:13-slim AS gvisor
RUN apt-get update -qq && apt-get install -yqq --no-install-recommends zstd
ADD --checksum=sha256:4d4a82bee49a3ace8e6828f33a91e5415eeac0e46f43ad1cece21d86fc49f997 \
    https://storage.googleapis.com/gvisor/releases/release/20261214.0/x86_64/gvisor.tar.zstd /tmp/gvisor.tar.zstd
RUN mkdir /gvisor && tar --zstd -xf /tmp/gvisor.tar.zstd -C /gvisor && cd /gvisor && \
    rm containerd-shim-runsc-v1 gvisor-bin/checkpointgofer gvisor-bin/runsc-metric-server \
       gvisor-bin/runsc-netgofer

FROM scratch
COPY --from=build /launcher /
COPY --from=build /rootfs /rootfs
COPY --from=gvisor /gvisor /usr/local/bin
COPY --from=launch /launch /usr/local/bin/launch
COPY target/classes/io/turnbase/gamehost/launcher /opt/launcher/classes/io/turnbase/gamehost/launcher
COPY sandbox/sandbox.json /etc/turnbase/sandbox.json
ENTRYPOINT ["/usr/local/bin/launch", "/rootfs/jre/bin/java", "-XX:+UseSerialGC", "-Xmx64m", "-cp", "/opt/launcher/classes", "io.turnbase.gamehost.launcher.SandboxLauncher"]
