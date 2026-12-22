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

How the launcher container must be started, and which privileges it needs for that, is in
`turnbase-platform/deploy/compose/docker-compose.sandbox.yml`. It has no network and shares one Unix
socket with the Game Host.

## The system call filter in `sandbox.json`

gVisor enforces the filter inside the sandbox, on the game itself. It has two kinds of refusal:

- **Killed**: nothing a game or the JVM does by accident. The launcher sees `SIGSYS` as the exit
  status and logs `reason=forbidden-syscall`. A `clone` without `CLONE_THREAD` (flag 65536) is a new
  process rather than a thread and is in this group.
- **Refused with an error**: `socket` and `socketpair`, because the C library and the JDK probe for a
  user-lookup daemon and for IPv6 during ordinary start-up and file access. There is no network
  behind them either way. `clone3` answers `ENOSYS` (38) because its flags cannot be inspected by a
  filter; the C library then falls back to `clone`.
