package io.turnbase.gamehost.artifact;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.DockerImageName;

/**
 * The object store of the local stack (ADR-0028), the same image and arguments as
 * turnbase-platform's test container. It knows two keys: an administrator to put files in place,
 * and one with exactly the rights this service has in the stack.
 */
final class SeaweedFsContainer extends GenericContainer<SeaweedFsContainer> {

  static final String BUCKET = "turnbase-bundles";
  static final String ADMIN = "test-admin";
  static final String READER = "test-game-host";

  private static final int S3_PORT = 8333;

  SeaweedFsContainer() {
    super(
        DockerImageName.parse(
            "chrislusf/seaweedfs:4.59"
                + "@sha256:99e4fa17c0e5e449e75faa67957a6216b4c342f9c5ab868474c25d5f028c3aef"));
    withExposedPorts(S3_PORT);
    withCopyToContainer(
        Transferable.of(
            """
            {"identities": [
              {"name": "admin",
               "credentials": [{"accessKey": "%1$s", "secretKey": "%2$s"}],
               "actions": ["Admin", "Read", "Write", "List", "Tagging"]},
              {"name": "game-host",
               "credentials": [{"accessKey": "%3$s", "secretKey": "%4$s"}],
               "actions": ["Read:%5$s/artifacts/*"]}]}
            """
                .formatted(ADMIN, secretOf(ADMIN), READER, secretOf(READER), BUCKET)),
        "/etc/seaweedfs/s3.json");
    withCommand(
        "server",
        "-dir=/data",
        "-s3",
        "-s3.config=/etc/seaweedfs/s3.json",
        "-ip=127.0.0.1",
        "-ip.bind=127.0.0.1",
        "-s3.ip.bind=0.0.0.0",
        "-s3.port.iceberg=0",
        "-s3.port.lance=0",
        "-master.telemetry=false",
        "-master.volumeSizeLimitMB=1024",
        "-volume.max=20");
    waitingFor(Wait.forHttp("/healthz").forPort(S3_PORT).forStatusCode(200));
  }

  static String secretOf(String accessKey) {
    return accessKey + "-secret";
  }

  String url() {
    return "http://" + getHost() + ":" + getMappedPort(S3_PORT);
  }
}
