package io.turnbase.gamehost.launcher;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * The container's health check, and the only way to look inside it: the image has no shell. Exits
 * with 1 until the launcher listens. Prints the id of every sandbox that has a cgroup, a bundle or
 * gVisor state here, living or not.
 */
public final class LauncherCheck {

  private LauncherCheck() {}

  public static void main(String[] args) throws IOException {
    TreeSet<String> ids = new TreeSet<>();
    for (Path place :
        new Path[] {SandboxLauncher.CGROUP, SandboxLauncher.BUNDLES, Sandbox.RUNSC_STATE}) {
      try (Stream<Path> entries = Files.list(place)) {
        entries
            .map(entry -> entry.getFileName().toString())
            .filter(name -> name.matches(Sandbox.ID_PATTERN + ".*"))
            .forEach(name -> ids.add(name.substring(0, Sandbox.ID_LENGTH)));
      }
    }
    ids.forEach(System.out::println);
    System.exit(Files.exists(SandboxLauncher.socket()) ? 0 : 1);
  }
}
