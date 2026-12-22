package io.turnbase.gamehost.sandbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;

/**
 * What somebody who has taken over the launcher can still do: the launcher's container, with the
 * same privileges, but with a shell in it.
 */
class LauncherPrivilegesIT {

  private static final String IMAGE = "turnbase/game-sandbox-attacked:it";
  private static final String BUSYBOX = "/usr/local/bin/gvisor-bin/busybox";
  private static final String VOLUME = "sandbox-it-" + UUID.randomUUID();

  private static GenericContainer<?> attacked;

  @BeforeAll
  static void start() {
    SandboxStack.buildImage();
    SandboxStack.build(
        List.of("docker", "build", "-q", "-t", IMAGE, "-"),
        "FROM "
            + SandboxStack.IMAGE
            + "\nCOPY --from=busybox:1.37-musl /bin/busybox "
            + BUSYBOX
            + "\nENTRYPOINT [\""
            + BUSYBOX
            + "\", \"sleep\", \"600\"]\n");
    attacked = SandboxStack.confined(IMAGE, VOLUME);
    attacked.start();
  }

  @AfterAll
  static void stop() {
    attacked.close();
    DockerClientFactory.lazyClient().removeVolumeCmd(VOLUME).exec();
  }

  private static boolean succeeds(String script) throws Exception {
    String withBusybox = "b=" + BUSYBOX + "; " + script;
    return attacked.execInContainer(BUSYBOX, "sh", "-c", withBusybox).getExitCode() == 0;
  }

  /** Without it, a refusal below could mean that the shell itself does not run. */
  @Test
  void theShellWorks() throws Exception {
    assertThat(succeeds("$b mkdir -p /run/bundles/ok && $b test -d /run/bundles/ok")).isTrue();
  }

  /** Group 999 may open the launcher's socket, and a sandbox would inherit it. */
  @Test
  void theStarterDropsTheGroupsKubernetesAdds() throws Exception {
    String hasGroup = "$b grep -q '^Groups:.*999' /proc/self/status";
    assertThat(succeeds(hasGroup)).isTrue();
    assertThat(succeeds("/usr/local/bin/launch " + hasGroup)).isFalse();
    assertThat(succeeds("/usr/local/bin/launch $b true")).isTrue();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "$b nc -w1 127.0.0.1 9 </dev/null 2>&1 | $b grep -qv 'Operation not permitted'",
        "$b mknod /run/bundles/disk b 8 0",
        "$b unshare -n $b true",
        "$b hostname other",
        "$b mount -t cgroup -o loud,rdma c /run/bundles",
        "echo 1 >/proc/sys/kernel/sysrq"
      })
  void isRefusedEverywhere(String attack) throws Exception {
    assertThat(succeeds(attack)).isFalse();
  }

  /**
   * SYS_ADMIN allows these. Only AppArmor refuses them, and Docker Desktop has none. Busybox adds a
   * flag to every mount that the profile refuses by itself; "loud" leaves it out.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "$b mkdir -p /run/bundles/a && $b mount -t proc -o loud proc /run/bundles/a",
        "$b mkdir -p /run/bundles/b && $b mount -o loud,bind /proc /run/bundles/b",
        "$b mount -o loud,remount,rw,bind /proc/sys",
        "$b mkdir -p /run/bundles/c && $b mount -t sysfs -o loud s /run/bundles/c",
        "$b mkdir -p /run/bundles/d && $b mount -t devtmpfs -o loud d /run/bundles/d",
        "$b mkdir -p /run/bundles/e && $b mount -t debugfs -o loud d /run/bundles/e",
        "$b cp $b /run/bundles/program && /run/bundles/program true"
      })
  void isRefusedByAppArmor(String attack) throws Exception {
    assumeAppArmor();
    assertThat(succeeds(attack)).isFalse();
  }

  /** The mounts of /proc that gVisor makes are allowed, read-only, and cannot be made writable. */
  @Test
  void gvisorsOwnMountsOfProcStayReadOnly() throws Exception {
    assumeAppArmor();
    String tmpfs = "$b mount -t tmpfs -o loud,nosuid,nodev,noexec ";
    String remount = "$b mount -o loud,remount,bind,rw,nosuid,nodev,noexec /tmp/proc/sandbox-proc";
    assertThat(
            succeeds(
                tmpfs
                    + "runsc-root /tmp && $b mkdir /tmp/proc && "
                    + tmpfs
                    + "runsc-proc /tmp/proc && $b mkdir /tmp/proc/sandbox-proc"
                    + " && $b mount -t proc -o loud,ro,nosuid,nodev,noexec proc"
                    + " /tmp/proc/sandbox-proc"
                    + " && $b cat /tmp/proc/sandbox-proc/sys/kernel/core_pattern"))
        .isTrue();
    assertThat(succeeds(remount)).isFalse();
    assertThat(succeeds(": >>/tmp/proc/sandbox-proc/sys/kernel/core_pattern")).isFalse();
  }

  private static void assumeAppArmor() {
    assumeTrue(
        DockerClientFactory.lazyClient().infoCmd().exec().getSecurityOptions().stream()
            .anyMatch(option -> option.contains("apparmor")),
        "this Docker has no AppArmor");
  }
}
