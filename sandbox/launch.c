// The first program of the launcher's container: gives up what no sandbox may inherit, makes the
// container's own cgroups writable, then becomes the launcher. Container runtimes mount them read-only, and a sandbox without limits must
// not exist (ADR-0023). Doing it here needs no setting of the container runtime, which Kubernetes
// has none for. Only this container's own cgroup is visible through the mount.
//
// With --log-apart it does something smaller, for every sandbox: standard error becomes descriptor 3,
// for gVisor's log, and the program gets a standard error that leads nowhere. Whatever a game prints
// can then not be mistaken for the log.
#include <fcntl.h>
#include <grp.h>
#include <stdio.h>
#include <string.h>
#include <sys/mount.h>
#include <unistd.h>

static int log_apart(char **program) {
  if (dup2(STDERR_FILENO, 3) < 0) {
    return 1;
  }
  int nowhere = open("/dev/null", O_WRONLY);
  if (nowhere < 0 || dup2(nowhere, STDERR_FILENO) < 0) {
    return 1;
  }
  close(nowhere);
  execv(program[0], program);
  return 1;
}

int main(int argc, char **argv) {
  if (argc > 2 && strcmp(argv[1], "--log-apart") == 0) {
    return log_apart(argv + 2);
  }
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
