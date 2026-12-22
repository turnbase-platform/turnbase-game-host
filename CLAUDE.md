# turnbase-game-host — CLAUDE.md

The Game Host (Spring Boot 4.1, ADR-0016). Runs game backends and speaks gRPC to the Platform Monolith. Docker image
`turnbase/game-host`, plus `turnbase/game-sandbox` (the launcher, built from `sandbox/`).

**This file is additive** — the corpus, registry, conventions and session workflow live in the parent
repository:

| | |
|---|---|
| Registry | `../docs/implementation/registry.md` — `IMP-M0-04`, `IMP-M3-02…04`, `IMP-M3-09` |
| Conventions | `../docs/implementation/conventions.md` — **normative** |
| Design | `../docs/specs/game-host/game-host-internals.md`, `../docs/decisions/0023-every-game-in-its-own-gvisor-sandbox.md` |

## Java 21, on both sides

The Game Host and the runtime inside a sandbox are both stock Java 21 (Temurin). GraalVM and Espresso were removed by
`IMP-M22-07`; anything that mentions them describes the past.

## Package layout

Root package `io.turnbase.gamehost`. The build floor of `conventions.md` §6 applies — wrapper,
Spotless, JaCoCo, exact dependency versions.

**Spring Modulith does not apply here.** ADR-0014 is about the monolith's twelve features; the Game
Host is one bounded thing.

## The trust boundary is the whole point of this service

- **Every game is untrusted, official ones included** ([ADR-0023](../docs/decisions/0023-every-game-in-its-own-gvisor-sandbox.md)).
  One gVisor sandbox per room runs it; there is no other runtime and no setting that turns the sandbox off.
- **Every byte from a sandbox is written by an attacker.** `SandboxWire.readReply` and `EnvelopeCodec` are the
  places that check it: bound the size before allocating, and turn anything malformed into a game failure,
  never an exception. Nothing inside `bridge` is a control: the game shares that JVM.
- **Fail closed.** No launcher means no game (`UNAVAILABLE`). Never run a game in this JVM.
- **`launcher` stays small and dependency-free.** It is the only privileged code: it gets no network, no
  credentials, and no library beyond the JDK.
- **The platform cannot read game state, and neither can this service interpret it.** State crosses
  the boundary as an opaque payload. Anything that looks like inspecting it is a defect.
- Every effect address is validated against the producing session's membership at fan-out.

## Before you commit

```bash
./mvnw spotless:apply
./mvnw verify
./mvnw verify -Pintegration
```

**Error Prone and NullAway fail the compile** ([ADR-0015](../docs/decisions/0015-static-analysis-error-prone-nullaway.md));
every package is `@NullMarked`. The generated gRPC stubs from `turnbase-common` are excluded from
NullAway's scope — if you see it complaining about generated code, the exclusion is wrong, not the
code.

`git config core.hooksPath .githooks` once, to get the `pre-push` fast-fail.

`turnbase-common` and `turnbase-sdk` are pinned by exact version — never `-SNAPSHOT` in a committed
pom (`conventions.md` §5).

## If a specification is wrong

**Stop, and fix the document in the parent repository first.** Where
`orchestration-gamehost-protocol.md` disagrees with `gamehost.proto`, the proto wins for wire shape —
but raise the disagreement rather than silently following one.

**JSON:** host-side code is Jackson 3 (`tools.jackson`). The `bridge` package is shaded into the
Jackson 2 guest bridge and keeps `com.fasterxml.jackson.*` (ADR-0016 §2); `HostJacksonImportsTest` enforces the split.
