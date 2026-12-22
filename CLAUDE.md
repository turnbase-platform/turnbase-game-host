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

## The Java version thing, stated once

**Host JVM is Java 21. Guest is Espresso running Java 21.** The base image is **GraalVM CE for
JDK 21** (`21.0.2-graalce`).

There is **no GraalVM CE build for JDK 23.** The "CE 23" label that appears in older notes was the
deprecated GraalVM *product*-version scheme, not a JDK version. If you find yourself looking for a
CE 23 image, that is the trail you are on — stop.

**Espresso is not a JDK-level install.** `gu` was removed in GraalVM for JDK 21+, so Espresso arrives
as **Maven artifacts in this repo's pom**, not as something provisioned into the image.

## Package layout

Root package `io.turnbase.gamehost`. The build floor of `conventions.md` §6 applies — wrapper,
Spotless, JaCoCo, exact dependency versions.

**Spring Modulith does not apply here.** ADR-0014 is about the monolith's twelve features; the Game
Host is one bounded thing.

## The trust boundary is the whole point of this service

- **Every game is untrusted, official ones included** ([ADR-0023](../docs/decisions/0023-every-game-in-its-own-gvisor-sandbox.md)).
  `turnbase.gamehost.runtime=sandbox` runs one gVisor sandbox per room. `espresso` is still the default until
  `IMP-M22-07`; it is **not** a security boundary. Add nothing that only works under Espresso.
- **Every byte from a sandbox is written by an attacker.** `SandboxWire.readReply` and `EnvelopeCodec` are the
  places that check it: bound the size before allocating, and turn anything malformed into a game failure,
  never an exception. Nothing inside `bridge` is a control: the game shares that JVM.
- **Fail closed.** No launcher means no game (`UNAVAILABLE`). Never fall back to Espresso.
- **`launcher` stays small and dependency-free.** It is the only privileged code: it gets no network, no
  credentials, and no library beyond the JDK.
- **The platform cannot read game state, and neither can this service interpret it.** State crosses
  the boundary as an opaque payload. Anything that looks like inspecting it is a defect.
- **`espresso-spike-results.md` is normative for the Espresso runtime.** It disproved the assumption that the
  guest context blocks filesystem and network calls. What actually enforces isolation is the
  **container**, not the context — and Docker Compose enforces neither, so "it ran locally" is not
  "it is allowed".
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
Jackson 2 guest and keeps `com.fasterxml.jackson.*` (ADR-0016 §2); `HostJacksonImportsTest` enforces the split.
