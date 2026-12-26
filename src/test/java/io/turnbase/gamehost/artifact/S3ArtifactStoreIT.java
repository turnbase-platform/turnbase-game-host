package io.turnbase.gamehost.artifact;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Exception;

/**
 * §7.1 against a real object store — conventions.md §3: Testcontainers, never a hand-started stack.
 * The service's own key only reads game code (ADR-0028), so every test uses a key with exactly
 * those rights.
 */
@Testcontainers
class S3ArtifactStoreIT {

  @Container private static final SeaweedFsContainer OBJECT_STORE = new SeaweedFsContainer();

  private static final String BUCKET = SeaweedFsContainer.BUCKET;
  private static final String JAR = "artifacts/tic-tac-toe/1.0.0/backend.jar";
  private static final String UPLOAD = "incoming/tic-tac-toe/1.0.0/bundle.zip";

  private static S3Client admin;
  private static S3Client reader;

  @TempDir Path destinationDir;

  @BeforeAll
  static void putFilesInPlace() {
    admin = new ArtifactStoreConfig().artifactStoreClient(propertiesOf(SeaweedFsContainer.ADMIN));
    reader = new ArtifactStoreConfig().artifactStoreClient(propertiesOf(SeaweedFsContainer.READER));
    admin.createBucket(b -> b.bucket(BUCKET));
    admin.putObject(b -> b.bucket(BUCKET).key(JAR), RequestBody.fromBytes(new byte[] {1, 2, 3}));
    admin.putObject(b -> b.bucket(BUCKET).key(UPLOAD), RequestBody.fromBytes(new byte[] {4}));
  }

  @AfterAll
  static void closeClients() {
    admin.close();
    reader.close();
  }

  private static ArtifactStoreProperties propertiesOf(String accessKey) {
    return new ArtifactStoreProperties(
        OBJECT_STORE.url(), BUCKET, "us-east-1", accessKey, SeaweedFsContainer.secretOf(accessKey));
  }

  private static ArtifactStore store() {
    return new S3ArtifactStore(reader, propertiesOf(SeaweedFsContainer.READER));
  }

  @Test
  void downloadsWithAReadOnlyKey() throws Exception {
    Path destination = destinationDir.resolve("backend.jar");

    store().download("tic-tac-toe", "1.0.0", destination);

    assertThat(Files.readAllBytes(destination)).containsExactly(1, 2, 3);
  }

  /** Not as "access denied", which would look like a broken setup. */
  @Test
  void aMissingJarIsReportedAsMissingWithAReadOnlyKey() {
    assertThatThrownBy(
            () -> store().download("no-such-game", "1.0.0", destinationDir.resolve("backend.jar")))
        .isInstanceOf(ArtifactNotFoundException.class);
  }

  @Test
  void theReadOnlyKeyReachesNothingElse() {
    assertRefused(() -> reader.getObjectAsBytes(b -> b.bucket(BUCKET).key(UPLOAD)));
    assertRefused(() -> reader.listObjectsV2(b -> b.bucket(BUCKET).prefix("artifacts/")));
    assertRefused(
        () ->
            reader.putObject(
                b -> b.bucket(BUCKET).key(JAR), RequestBody.fromBytes(new byte[] {9})));
    assertRefused(() -> reader.deleteObject(b -> b.bucket(BUCKET).key(JAR)));

    assertThat(admin.getObjectAsBytes(b -> b.bucket(BUCKET).key(JAR)).asByteArray())
        .containsExactly(1, 2, 3);
  }

  private static void assertRefused(ThrowingCallable call) {
    assertThatThrownBy(call)
        .isInstanceOfSatisfying(S3Exception.class, e -> assertThat(e.statusCode()).isEqualTo(403));
  }
}
