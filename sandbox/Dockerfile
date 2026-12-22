# The sandbox launcher and, inside it, the root file system every game sandbox runs on. Built from
# the repository root after `./mvnw package`:
#   docker build -f sandbox/Dockerfile -t turnbase/game-sandbox:dev .
#
# Two unrelated runtimes live here: /opt/launcher runs the launcher on the container's own system,
# /rootfs is what a game sees. /rootfs has no shell, no package manager and no tools.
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

FROM debian:13-slim
RUN apt-get update -qq && apt-get install -yqq --no-install-recommends zstd && \
    rm -rf /var/lib/apt/lists/*
# gVisor, pinned by content. runsc needs the files that ship next to it.
ADD --checksum=sha256:4d4a82bee49a3ace8e6828f33a91e5415eeac0e46f43ad1cece21d86fc49f997 \
    https://storage.googleapis.com/gvisor/releases/release/20261214.0/x86_64/gvisor.tar.zstd /tmp/gvisor.tar.zstd
RUN tar --zstd -xf /tmp/gvisor.tar.zstd -C /usr/local/bin && rm /tmp/gvisor.tar.zstd
COPY --from=build /rootfs /rootfs
COPY --from=build /jre /opt/launcher/jre
COPY target/classes/io/turnbase/gamehost/launcher /opt/launcher/classes/io/turnbase/gamehost/launcher
COPY sandbox/sandbox.json /etc/turnbase/sandbox.json
# The Game Host's group: the socket is readable and writable by it and by nobody else.
RUN groupadd --gid 999 turnbase && install -d -g 999 -m 2750 /run/turnbase-sandbox
ENTRYPOINT ["/opt/launcher/jre/bin/java", "-XX:+UseSerialGC", "-Xmx64m", "-cp", "/opt/launcher/classes", "io.turnbase.gamehost.launcher.SandboxLauncher"]
