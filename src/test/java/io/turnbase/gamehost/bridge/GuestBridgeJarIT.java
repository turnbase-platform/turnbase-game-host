package io.turnbase.gamehost.bridge;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.JarFile;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * The shaded {@code guest-bridge} jar is what the sandbox image is built from. Seen once: a jar
 * with the SDK in it but not the bridge itself.
 */
class GuestBridgeJarIT {

  @Test
  void shadedJarCarriesTheBridgeEntrypointAndTheSdk() throws IOException {
    Path jar;
    try (Stream<Path> files = Files.list(Path.of("target"))) {
      jar =
          files
              .filter(p -> p.getFileName().toString().endsWith("-guest-bridge.jar"))
              .findFirst()
              .orElseThrow();
    }
    try (JarFile jarFile = new JarFile(jar.toFile())) {
      assertThat(jarFile.getEntry("io/turnbase/gamehost/bridge/GameEntrypoint.class")).isNotNull();
      assertThat(jarFile.getEntry("io/turnbase/gdk/context/InitContext.class")).isNotNull();
    }
  }
}
