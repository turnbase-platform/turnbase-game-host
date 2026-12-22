// The first program of the launcher's container: gives up what no sandbox may inherit, makes the
// container's own cgroups writable, then becomes the launcher. Container runtimes mount them read-only, and a sandbox without limits must
// not exist (ADR-0023). Doing it here needs no setting of the container runtime, which Kubernetes
// has none for. Only this container's own cgroup is visible through the mount.
#include <grp.h>
#include <stdio.h>
#include <sys/mount.h>
#include <unistd.h>

int main(int argc, char **argv) {
  if (argc < 2) {
    fputs("usage: launch program [argument...]\n", stderr);
    return 2;
  }
  // Kubernetes adds the group that may open the launcher's socket to every process of this container
  // (fsGroup), so each sandbox would inherit it. The launcher owns the socket and does not need it.
  if (setgroups(0, NULL) != 0) {
    perror("launch: the groups cannot be dropped");
    return 1;
  }
  // The flags the mount has already, without MS_RDONLY.
  if (mount(NULL, "/sys/fs/cgroup", NULL,
            MS_REMOUNT | MS_BIND | MS_NOSUID | MS_NODEV | MS_NOEXEC | MS_RELATIME, NULL) != 0) {
    perror("launch: /sys/fs/cgroup cannot be made writable");
    return 1;
  }
  execv(argv[1], argv + 1);
  perror("launch: cannot start the launcher");
  return 1;
}
