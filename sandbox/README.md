# Game sandbox image

`Dockerfile` builds the launcher and, inside it, the root file system every game runs on.
`sandbox.json` is the OCI specification of one sandbox; `@ID@` is replaced per sandbox.

## The system call filter in `sandbox.json`

gVisor enforces the filter inside the sandbox, on the game itself. It has two kinds of refusal:

- **Killed**: nothing a game or the JVM does by accident. The launcher sees `SIGSYS` as the exit
  status and logs `reason=forbidden-syscall`. A `clone` without `CLONE_THREAD` (flag 65536) is a new
  process rather than a thread and is in this group.
- **Refused with an error**: `socket` and `socketpair`, because the C library and the JDK probe for a
  user-lookup daemon and for IPv6 during ordinary start-up and file access. There is no network
  behind them either way. `clone3` answers `ENOSYS` (38) because its flags cannot be inspected by a
  filter; the C library then falls back to `clone`.
