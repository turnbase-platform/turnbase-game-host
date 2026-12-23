# Game sandbox image

One gVisor sandbox per room for every game, whoever wrote it
([ADR-0023](https://github.com/turnbase-platform/turnbase/blob/master/docs/decisions/0023-every-game-in-its-own-gvisor-sandbox.md)).
x86-64 only: the pinned gVisor archive and the system call filter are both for that architecture.

`Dockerfile` builds the launcher and, inside it, the root file system every game runs on.
`sandbox.json` is the OCI specification of one sandbox; `@ID@` is replaced per sandbox.

```bash
./mvnw package
docker build -f sandbox/Dockerfile -t turnbase/game-sandbox:dev .
```

## The launcher's container

`launcher.yml` is how it must be started, and the tests start it from that file. It has no network,
no shell and four capabilities, and shares two Unix sockets with the Game Host: `launcher.sock` gives a
sandbox, `status.sock` says what the sandboxes use and how the last ones died. `turnbase-platform`
holds copies of `launcher.yml`, `seccomp.json` and `apparmor`; after a change run `scripts/sync-sandbox-files.sh` in the umbrella
repository.

- `seccomp.json` allows 247 system calls: Docker's own list without what the launcher never uses
  (32-bit calls, network sockets, shared memory, asynchronous I/O, the newer mount calls and others),
  plus `pivot_root`.
- `apparmor` allows only the mounts gVisor makes, each at its own place, and only the programs in the
  image. Capability `SYS_ADMIN` would otherwise be enough to change the host's settings through a
  second `/proc`. **Load it on every machine that has AppArmor**, or the launcher does not start:

  ```bash
  sudo apparmor_parser -r sandbox/apparmor
  ```

  Docker Desktop's kernel has no AppArmor and ignores it.

`LauncherPrivilegesIT` attacks that container from inside. When gVisor is updated and a sandbox no
longer starts, the refusals are in `sudo dmesg | grep DENIED`.

**Known findings in the image.** It holds a Java runtime, five gVisor programs and this module's
classes, nothing of a distribution. Trivy lists 0 critical and 10 high (2026-12-22), five in each of
`runsc` and `gvisor_sentry`: CVE-2026-97044, -97048, -97049, -97050 and -97053. All are in the HTTP
code of Go's standard library, which neither program can reach here: there is no network, and system
calls for internet sockets are refused. They go away with the next gVisor release built on Go 1.27.5.

## The system call filter in `sandbox.json`

gVisor enforces the filter inside the sandbox, on the game itself. It has two kinds of refusal:

- **Killed**: nothing a game or the JVM does by accident. The launcher sees `SIGSYS` as the exit
  status and logs `reason=forbidden-syscall call=…`. The call comes from gVisor's debug log, which
  `LogTail` reads; its table of names must hold every call of this group. A `clone` without `CLONE_THREAD` (flag 65536) is a new
  process rather than a thread and is in this group.
- **Refused with an error**: `socket` and `socketpair`, because the C library and the JDK probe for a
  user-lookup daemon and for IPv6 during ordinary start-up and file access. There is no network
  behind them either way. `clone3` answers `ENOSYS` (38) because its flags cannot be inspected by a
  filter; the C library then falls back to `clone`.
