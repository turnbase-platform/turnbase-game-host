package io.turnbase.gamehost.sandbox;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

/** Packs test classes into a game jar, the way an upload arrives. */
public final class TestJars {

  private TestJars() {}

  /** Each class with everything nested in it, and one resource named {@code data.txt}. */
  public static byte[] of(Class<?>... classes) throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (JarOutputStream jar = new JarOutputStream(bytes)) {
      for (Class<?> type : classes) {
        String directory = type.getPackageName().replace('.', '/') + "/";
        URI own =
            URI.create(
                Objects.requireNonNull(type.getResource(type.getSimpleName() + ".class"))
                    .toString());
        try (DirectoryStream<Path> files =
            Files.newDirectoryStream(
                Objects.requireNonNull(Path.of(own).getParent()),
                type.getSimpleName() + "{,$*}.class")) {
          for (Path file : files) {
            jar.putNextEntry(new JarEntry(directory + file.getFileName()));
            Files.copy(file, jar);
          }
        }
      }
      jar.putNextEntry(new JarEntry("data.txt"));
      jar.write("from the jar".getBytes(StandardCharsets.UTF_8));
    }
    return bytes.toByteArray();
  }
}
