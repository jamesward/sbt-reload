# AGENTS.md

Notes for agents working on this plugin. Captures non-obvious gotchas
discovered while debugging, so future sessions don't have to re-derive them.

## Plugin design

- `bgJobService` is a **single, global** `BackgroundJobService` shared by
  every project in the build. `service.jobs` returns jobs from all projects.
  When stopping prior jobs, filter by the full `ScopedKey` (`spawningTask ==
  myScope`), **not** by `spawningTask.key.label` — every project's
  `runReload` has the same label, so a label-only filter kills every
  subproject's fork. This was the original "subproject" bug.
- `runReload` is registered with the service via
  `service.runInBackground(spawningTask, state)`. Pass `Keys.resolvedScoped.value`
  as `spawningTask` so each project/config gets a distinct identity.
- `onUnload` (sbt `reload` / `exit`) intentionally stops **all** runReload
  jobs across the build via `stopAllReloadJobs` (label match). The
  per-scope `stopReloadJobsFor` is for the single-instance-per-scope
  semantics inside `runReloadTask` and `watchOnTermination`.

## Capturing the current scope

- Inside `Def.task { ... }`: `Keys.resolvedScoped.value` is the `ScopedKey`
  of the surrounding task (e.g. `ScopedKey(<projectRef>/Compile, runReload)`).
  `runReloadTask` uses this as the job's `spawningTask`.

### **GOTCHA: `Keys.resolvedScoped` ignores any scope prefix**

`(runReload / Keys.resolvedScoped).value` does **NOT** give you the `runReload`
scope. `resolvedScoped` always resolves to the *enclosing* setting/task's own
key, regardless of the scope you prefix it with. So inside
`runReload / watchOnTermination := { val rs = (runReload / Keys.resolvedScoped).value; ... }`,
`rs` is the `watchOnTermination` key, not `runReload`.

This previously broke `~runReload` cancel: `watchOnTermination` tried to stop
jobs via `service.jobs.filter(_.spawningTask == rs)`, but the job's
`spawningTask` is `<config>/runReload` while `rs` was the `watchOnTermination`
key, so the filter matched nothing and the fork survived the cancel. There is
no scripted assertion on the interactive `~` cancel itself, so it slipped
through; `src/sbt-test/server/cancel` now covers it by invoking the real
`(Compile / runReload / watchOnTermination).value` handler and asserting the
forked PID dies.

- To stop the right job from `watchOnTermination`, capture the setting's own
  scope (`Keys.resolvedScoped.value.scope`, which carries the correct project
  and config axes) and match jobs by **project + config + `runReload` label**
  (`stopReloadJobsForScope`) rather than full `ScopedKey` equality. This still
  isolates the right project/config without depending on the task axis.
- ScopedKey equality includes the project axis (`Select(ProjectRef(...))`)
  and the config axis (`Select(ConfigKey("compile"))`), so two projects'
  runReload tasks compare unequal — exactly what we want for the
  `runReloadTask` skip/stop path, which reuses the *same* `resolvedScoped`
  value for both spawning and matching.

## Scripted tests

- Live under `src/sbt-test/<group>/<test>/` with:
  - `build.sbt` — test project's build
  - `project/plugins.sbt` — pulls in the plugin via
    `addSbtPlugin("com.jamesward" % "sbt-reload" % sys.props("plugin.version"))`
  - `test` — script of `>` commands (sbt tasks) and `$` commands (file ops);
    `#` is a comment
- `build.sbt` at the repo root sets `scriptedLaunchOpts +=
  s"-Dplugin.version=${version.value}"` and `scriptedBufferLog := false`.
  The latter is essential — without it, the per-test sbt's stdout is
  buffered and only printed on failure, which makes debugging painful.
- Run all tests: `./sbta scripted`. Run one: `./sbta 'scripted multi/subprojects'`.
  Pass marker is `[info] + group/test`, fail marker is `[error] x group/test`.
- Scripted copies the test directory into a fresh temp dir
  (`/tmp/sbt_<hash>/`) per run, so no clean step is needed inside the test.

### **GOTCHA: stale plugin jar in coursier cache**

When iterating on the plugin's source, `./sbta scripted` *can silently use a
previously-published version of the plugin from Maven Central* instead of
the freshly published-local jar. Symptoms:

- Source changes have no effect on test behavior.
- New `log.info` calls don't show up in the scripted output.
- Bytecode in `~/.ivy2/local/.../sbt-reload_sbt2_3.jar` contains your
  changes (verify with `unzip -p ... | grep <new-string>`), but the test
  acts like the old code is running.

Cause: dynver computes `version` from the latest git tag. If `HEAD` is on a
release tag (e.g. `v0.0.2`), the local version equals a published version,
and the test's resolver picks the cached Maven Central jar at
`~/.cache/coursier/v1/https/repo1.maven.org/maven2/com/jamesward/sbt-reload_sbt2_3/<v>/`.

Fixes (any one):

1. Delete the cached jar before iterating:
   ```
   rm -rf ~/.cache/coursier/v1/https/repo1.maven.org/maven2/com/jamesward/sbt-reload_sbt2_3
   ```
2. Develop on a commit that isn't a release tag so dynver appends
   `+N-<sha>-SNAPSHOT`.
3. Temporarily override `version` in `build.sbt` to a SNAPSHOT.

To verify which jar scripted actually loaded, look at the `Wrote ...pom`
and `published ... to /home/.../ivy2/local/...` lines (those are the
local publish), then check whether the test inside the temp build used the
strings only present in the new bytecode. `find ~/.cache ~/.ivy2 -name
"sbt-reload*.jar"` enumerates all candidate jars on disk.

Note: sbt 2.x's local publish appears to be content-addressed — if the
generated jar bytes are identical to what's already at the destination,
the file's mtime won't update even though the publish "succeeded". Don't
use mtime alone to confirm a fresh build; check the contents.

## Other notes

- `enablePlugins(SbtPlugin)` in the root `build.sbt` is what makes the
  `scripted` task available. Don't remove it.
- `inConfig(Compile)(reloadSettings) ++ inConfig(Test)(reloadSettings)`
  registers `runReload` in both configs. Each ends up with its own
  ScopedKey (config axis differs), so per-scope stop logic naturally
  treats `Compile/runReload` and `Test/runReload` as independent jobs.
- `Def.uncached(runReloadTask.value)` opts out of sbt 2.x action caching
  for `runReload` — necessary because the side effect (a long-running
  fork) is not a cacheable artifact.

## Per-project independent restart (skip-when-unchanged)

`runReload` keeps a per-scope fingerprint of its inputs in a
plugin-internal `ConcurrentHashMap[ScopedKey[?], Vector[String]]`. On
each invocation the task:

1. Builds a fingerprint from the current `fullClasspathAsJars`,
   `run / mainClass`, and `runReloadArgs`.
2. Checks `service.jobs.exists(_.spawningTask == thisScope)` to see if
   a fork is still alive.
3. If both are true (running fork + fingerprint matches the last
   recorded value) it logs at debug and returns without stopping or
   restarting. Otherwise it stops the prior job (if any), starts a new
   fork, and records the new fingerprint.

The fingerprint is cleared per-scope on `watchOnTermination` and
globally on `onUnload`. This is what makes aggregated `~Test/runReload`
restart only the project whose sources actually changed: the others'
classpaths come back identical and they take the no-op path.

### **GOTCHA: VirtualFileRef.toString is the path, not the content hash**

`HashedVirtualFileRef extends VirtualFileRef`. `VirtualFileRef.toString`
(from `BasicVirtualFileRef`) returns just `id` — the encoded path. It
does **not** include the content hash. Two different builds of the same
source file produce the same `toString`.

To get a content-aware fingerprint, call `.contentHashStr()` on the
`HashedVirtualFileRef` directly:

```scala
val fingerprint =
  classpath.map(_.data.contentHashStr).toVector
```

Symptom of using `toString`: `runReload` always takes the skip path even
after a real source change, so the fork doesn't pick up new code.

## reloadOutput: capture, restart-awareness, and cross-scope reads

- `runReload` tees the fork's logged output to
  `<Compile|Test target>/reload/<config>-output.log` via `TeeLogger` and
  records that file in a plugin-internal `ConcurrentHashMap[ScopedKey,File]`
  (`captureFiles`) keyed by the fork's `spawningTask`.
- `OutputReader.poll` (pure, unit-tested in `OutputReaderSuite`) does the
  incremental, line-aligned read. It takes a per-file `ReadState(epoch,offset)`
  and the writer's current epoch. **Restart detection is epoch-based**:
  `runReload` bumps a per-file epoch (`outputEpochs`) the instant it truncates
  the capture file for a new fork, so the reader resets to byte 0 even when the
  new fork's output is already longer than the old offset. A length-only
  truncation check (`offset > len`) misses that and drops the head of the new
  output — the original "no output after reload" bug. (Length-shrink is kept as
  a backstop for the truncation/epoch-bump race window.)

### **GOTCHA: `reloadOutput` reads running jobs, not its own task axis (project-aware)**

`reloadOutput` does **not** read its own scope's capture file. It iterates the
live `bgJobService.value.jobs`, filters to `runReload` jobs in its own config,
maps each to its registered capture file, and prints. This is what lets bare
`reloadOutput` at the aggregate root surface a *subproject's* running fork —
the original multi-project "no output captured yet" bug came from each
aggregated invocation reading its own (empty) scope's path.

**Fork selection is project-aware** (`reloadOutputTask`), to fix the
multi-subproject duplication bug (`src/sbt-test/multi/output-dup`): when the
invoking project has its own running fork, only that fork is reported; the task
falls back to reporting *every* running fork in the config **only** when the
invoking scope has no fork of its own. Mechanics:

```scala
val myProject = Keys.resolvedScoped.value.scope.project   // resolvedScoped gotcha:
                                                          // key is reloadOutput, but its
                                                          // scope carries project+config
val ownForks  = allForks.filter(_._1.scope.project == myProject)
val targets   = if ownForks.nonEmpty then ownForks else allForks
```

- Why: `reloadOutput` iterating *all* forks meant `a/reloadOutput` dumped every
  other subproject's output too, so a line common to N forks (a shared startup
  banner) printed N times — the reported "same line 4 times" bug. Preferring the
  invoking project's own fork makes `a/reloadOutput` show only `a`, while bare
  `reloadOutput` at an aggregate root (which has no fork of its own) still surfaces
  the subprojects' forks via the fallback.
- `multi` (the project-id line prefix) is `targets.size > 1`, so the common
  single-project case (own fork found) prints unprefixed; only the aggregate-root
  fallback with >1 fork prefixes each line with the project id.

Two more consequences to preserve:

- `reloadOutput / aggregate := false`. Because the task already reports on the
  relevant fork(s), letting it aggregate would print output once per aggregated
  subproject.
- `reloadOutput / fileInputs` is a **build-wide** glob
  (`<root>/target ** /reload/<config>-output.log`), not the own-scope file, so
  `~reloadOutput` streams fork output even when invoked from the root.
  `src/sbt-test/multi/output` covers the cross-scope read (asserts the running
  Compile fork is visible from the root via `bgJobService`);
  `src/sbt-test/multi/output-dup` covers project-aware scoping (asserts
  `a/reloadOutput` reports only `a`, not `b`/`c`/`d`). The latter reads
  `reloadOutput`'s own persisted task-`streams` `out` file
  (`<buildBase>/target/out/**/<project>/streams/compile/reloadOutput/_global/streams/out`)
  to assert on exactly what `reloadOutput` printed without capturing the console.

### **GOTCHA: don't print the "no new output" status per fork**

`reloadOutputTask` iterates the running fork(s) it reports (this project's own
fork, or every fork in the config at an aggregate-root fallback), but it must only
print **actual new output lines** per fork (prefixed by project id when more than
one fork is reported). The per-fork "no new output" / "no output captured yet"
status from `OutputReader.poll` is deliberately **not** printed — with N running
forks that floods the console with N identical status lines on every call, and
under `~reloadOutput` (which re-runs on each capture-file change) every trigger
reprints all N. The original report was a 4-project build showing
`[login]/[www]/[mcp]/[api] reloadOutput: no new output` four times each under
`~Test/reloadOutput`.

Instead, the task tracks whether *any* fork produced new lines and, only when
none did, emits a **single** unprefixed `reloadOutput: no new output`. So a
manual one-shot poll still gets one confirmation line, while a streaming
`~reloadOutput` stays quiet except for real output. `OutputReader.Result.message`
is still produced (and unit-tested in `OutputReaderSuite`) — the plugin just
doesn't surface it per fork anymore.

### **GOTCHA (sbt limitation): two concurrent `~` watches on one server drop events**

Running `~runReload` in one client and `~reloadOutput` in another (same sbt
server) is unreliable: the first triggered rebuild works, but after that one of
the two watch sessions stops receiving file-change events. This is an **sbt
limitation, not a plugin bug** — it reproduces with two plain `~compile`
sessions and zero plugin code:

```
# client 1
sbt --jvm-client "~compile"     # started first
# client 2
sbt --jvm-client "~compile"     # started second
# edit a source 3 times:
#   client 1 (first):  1 trigger   <- goes deaf after the first rebuild
#   client 2 (second): 3 triggers  <- keeps working
```

Root cause (from `sbt/internal/Continuous.scala`): watches are per-channel
(`watchStates` keyed by channel), but they share a single
`globalFileTreeRepository` in the one `State`, which `beforeCommand`/
`afterCommand` swap in/out and stash under a single `stashedRepo` attribute key.
With two channels the shared registration/stamp state gets disturbed after the
first trigger and the *first-started* watch stops seeing events. Verified
empirically: single `~runReload` catches every change; `~runReload` +
`~reloadOutput` catches only the first; the victim is whichever `~` started
first (usually `~runReload`).

The supported pattern (documented in README) sidesteps it: run **one**
`~runReload` and, from the other client, call the **one-shot** `reloadOutput`
(non-blocking poll), not `~reloadOutput`. Verified: with a single `~runReload`
session, three successive edits all triggered, and a one-shot `reloadOutput`
after each showed the new output. Do not "fix" this by adding a second `~`.

## Forced restart (`reloadRestart`)

`reloadRestart` reuses the same launch implementation as `runReload` with a
`forceRestart` flag. It must canonicalize its enclosing resolved scope to the
`runReload` `ScopedKey` before reading fingerprints or matching/stopping/spawning
jobs. Registering the fork under `reloadRestart` would make `reloadStatus`,
`reloadOutput`, watch cancellation, and single-instance-per-scope behavior miss
it.

A forced invocation compiles first, bypasses both the unchanged-fingerprint skip
and the pause branch once, and then records the new fingerprint. It deliberately
does **not** remove the scope from `pausedScopes`; an explicit restart while
paused leaves subsequent automatic `runReload` invocations paused. If no fork is
running, `reloadRestart` starts one.

## Cross-client pause/resume (`reloadPause` / `reloadResume`)

`reloadPause` / `reloadResume` let one sbt client suspend another client's
running `~runReload`. sbt 2.x runs a single persistent server shared by every
connected client, so any plugin-object state is shared across clients — the
same property `reloadOutput` relies on. Pause state lives in a plugin-global
`ConcurrentHashMap.newKeySet[String]` (`pausedScopes`): `reloadPause` adds the
scope, `reloadResume` removes it, and `runReloadTask` checks membership before
deciding to restart.

- **Keyed by project+config, not `ScopedKey`.** Same `Keys.resolvedScoped`
  gotcha as `watchOnTermination`: inside `reloadPause`/`reloadResume`,
  `Keys.resolvedScoped.value` resolves to the `reloadPause`/`reloadResume` key,
  **not** `runReload`. So the registry is keyed by a project+config string
  (`scopeId(scope)`), and `runReloadTask` looks up `scopeId(rs.scope)` where
  `rs` is its own `runReload` `ScopedKey`. The task axis differs but the project
  and config axes match, so the lookup hits. Matching on full `ScopedKey` would
  never match (task axis differs).
- **The pause branch must not update the fingerprint.** When paused,
  `runReloadTask` returns *before* the `lastInputs.put(rs, fingerprint)` that the
  restart path performs. This is deliberate: it leaves `lastInputs` holding the
  *currently-running* fork's fingerprint, so `reloadResume` can immediately invoke
  normal `runReload` reconciliation and detect whether inputs changed. If the pause
  branch updated the fingerprint, resume would take the skip-when-unchanged path and
  never pick up edits made during the pause.
- **Resume only reconciles an existing fork.** `reloadResumeTask` removes the pause,
  checks for a live canonical `runReload` job in the same project/config, and dynamically
  evaluates `runReloadTask(forceRestart = false)` only when one exists. This gives
  changed-input restart and unchanged-input no-op semantics without unexpectedly starting
  an app when a scope was paused before its first `runReload`.
- **Compile still happens while paused.** `runReloadTask` is a `Def.task`, so all
  its `.value` inputs (including `fullClasspathAsJars`, which forces compile) are
  evaluated eagerly regardless of the pause branch. Pausing therefore still
  recompiles on each triggered `~runReload`; it only suppresses the stop/restart
  of the fork. This is fine (and surfaces compile errors early) — just don't
  assume pause makes `runReload` a true no-op.
- **Cleanup.** `pausedScopes` is cleared per-scope in `watchOnTermination`
  (`pausedScopes.remove(scopeId(termScope))`) and entirely in `onUnload`, so a
  stale pause can't outlive the watch session or an sbt `reload`.

### `reloadStatus`

`reloadStatus` reports one of `not running` / `running` / `running (paused)` for its
scope. It derives "running" from the live `bgJobService.jobs` (matched by project +
config + `runReload` label, **not** full `ScopedKey` — same `resolvedScoped` gotcha as
pause/resume) and "paused" from `pausedScopes.contains(scopeId(scope))`. It only reads
shared state, so it reflects a fork/pause started by any client. The `server/pause`
scripted test exercises all three states (the build can independently observe the
running dimension via `bgJobService`; the paused dimension is validated behaviorally by
`assertNotRestarted` plus the printed `reloadStatus` line).

### Testing pause without an interactive `~`

`src/sbt-test/server/pause` proves the semantics without running an interactive
`~runReload` (scripted can't drive `~`), the same way `server/cancel` tests
`watchOnTermination`: it invokes the real tasks directly.

The trick for asserting "pause blocked a restart" is that pausing must be
distinguishable from the ordinary skip-when-unchanged no-op. So the test
**changes the inputs** (`touchSource` rewrites a `// MARKER` line, exactly like
`multi/independent-restart`) so that *without* the pause the fork would restart.
It then `$ delete target/pid.txt` and calls `runReload` while paused;
`assertNotRestarted` confirms (a) the baseline PID is still alive and (b)
`pid.txt` was **not** recreated (no new fork wrote it). `reloadResume` then
immediately reconciles the changed fingerprint: `assertPidChanged` sees a new PID
and `assertBaselineDead` confirms the old fork was stopped. The same fixture first
pauses/resumes without any running fork and asserts that resume does not start one.

## Verifying liveness in scripted tests

Use a PID-based liveness check rather than shutdown hooks (which may not
fire under `Process.destroyForcibly`).

- Each app writes its own PID to a marker file via an atomic move:
  ```scala
  val pid = ProcessHandle.current().pid()
  Files.writeString(tmp.toPath, pid.toString)
  Files.move(tmp.toPath, marker.toPath, ATOMIC_MOVE, REPLACE_EXISTING)
  ```
- A test task reads the PID and checks
  `ProcessHandle.of(pid).isPresent && handle.isAlive`. Linux PIDs are
  not reused for a long time, so this is reliable for short tests.
- The forked JVM's working directory is the project's `baseDirectory`, so
  `target/pid.txt` resolves per-project even in multi-project builds. The
  plugin sets this explicitly (`forkOpts.withWorkingDirectory(baseDirectory.value)`
  in `runReloadTask`) — do **not** inherit `(run / forkOptions).value.workingDirectory`.

### **GOTCHA: `run / forkOptions` workingDirectory drifts across sbt 2.0.x (multi-project CWD)**

sbt keeps changing what `run / forkOptions` reports for `workingDirectory`,
which repeatedly broke multi-project forks writing relative paths like
`target/pid.txt`:

- **2.0.4**: `workingDirectory = None` (forked run inherited sbt's own CWD =
  the build root).
- **2.0.6**: `workingDirectory = Some(ThisBuild / baseDirectory)` (the build
  root), because `newRunnerSettings` sets `run / baseDirectory := (ThisBuild /
  baseDirectory).value` and `runForkOptionsTask` does
  `.withWorkingDirectory(Some(baseDirectory.value))`.

Either way, a subproject's `(run / forkOptions).value.workingDirectory` points
at the **build root**, not the subproject dir. An early fix used
`userForkOpts.workingDirectory.orElse(Some(baseDirectory.value))`, but that only
substitutes when sbt leaves it `None` (2.0.4) — under 2.0.6 the `orElse` never
fires, so every subproject fork ran in the build root and its `target/pid.txt`
landed in `<root>/target`, not `<subproject>/target`. Symptom: every
`multi/*` scripted test fails with `<sub>/target/pid.txt never appeared` while
single-project `server/*` tests pass (there root base == project base).

Fix: **always** pin the fork to the plugin scope's own `baseDirectory.value`
(the Compile/Test-scoped value, which is `thisProject.value.base` and is *not*
affected by the `inTask(run)` `baseDirectory := ThisBuild/baseDirectory`
override), regardless of what `run / forkOptions` reports. If sbt changes this
again, this is the first place to look.

### **GOTCHA: action cache memoizes test tasks across calls**

sbt 2.x runs every task through `ActionCache`. If a custom task's
declared inputs (`.value` calls) don't change between two invocations in
the same session, the cache returns the previous result and **the task
body never runs again**. This bites scripted tests that depend on side
effects: a `waitForStarted` task that polls the filesystem will silently
not poll the second time, even though the file state has changed.

Fix: wrap the body in `Def.uncached`:

```scala
waitForStarted := Def.uncached {
  // body runs every time the task is invoked
  ...
}
```

Apply this to every helper task in a scripted build that:
- has side effects (file IO, sleep, mutation),
- depends on filesystem state that isn't an explicit `.value` input, or
- is expected to re-run on every `>` invocation in the test script.

Symptom: a task is invoked multiple times in the test script but only
logs from the first call appear; later assertions fail with stale state
(e.g., FileNotFoundException for a file written between calls).

## Fork lifecycle (issue #37)

### **GOTCHA: sbt kills `ForkRun.run` processes when any client's task is cancelled**

`ForkRun.run` (via `Fork.blockForExitCode`) registers the process in sbt's
`RunningProcesses`. sbt's task-engine cancel handler (`EvaluateTask`, both 2.0.x and
2.1.x) calls `RunningProcesses.killAll()` when **any** client's running task is
cancelled: sbtn Ctrl-C, or the `sbt/cancelRequest` that sbta sends for a cancelled MCP
call. That killed a `~runReload` fork serving for another client: no output, no exit
code, and the watch kept monitoring. Reproduced on sbt 2.0.10 + 0.0.8 and on 2.1.3 by
sending `sbt/cancelRequest` for a sleeping task from a second client.

So `runReload` starts the app with `ForkRun.fork` (not registered) and supervises the
process itself (`ForkSupervisor`), with a JVM shutdown hook per fork in place of the
cleanup `RunningProcesses` gave on server exit. Don't go back to `ForkRun.run`:
`server/other-client-cancel` calls `RunningProcesses.killAll()` (from a `package sbt`
file in its `project/`, since it's `private[sbt]`) and fails if the fork dies.

- **Stops are logged by the job, with a reason.** The stopping side records a
  `StopReason` in `stopReasons` (keyed by the job's `spawningTask`) and interrupts the
  job; the job destroys the process, waits up to 30 s for it to exit, and logs the
  reason and exit code. The wait is what keeps a replacement fork from failing to bind
  the old fork's port (`server/restart-port`; on `main` the old fork was still alive
  when `reloadRestart` returned).
- **"During a watch"** is `watchingScopes` (project + config): `runReload /
  watchBeforeCommand` adds the scope before every watch iteration, including the first,
  and `watchOnTermination` removes it *before* stopping, so a fork that exits while the
  watch ends isn't restarted. Scripted tests can't drive `~`, so `server/self-exit` and
  `server/crash-loop` invoke the real `watchBeforeCommand` function, like
  `server/cancel` does for `watchOnTermination`.
- **Restart rule:** a self-exit during a watch restarts the app in the same job (same
  classpath and arguments, appending to the capture file), unless it exited less than
  `ForkLifecycle.MinUptimeForRestart` (5 s) after starting. Then the job ends, and the
  next `runReload` (the next source change) finds no running fork and starts one.
- On sbt 2.1.x, another client's `reload` ends the watch itself (sbt prints "Watch for
  ... stopped because the build is being reloaded"). On 2.0.x the watch kept running
  after `onUnload` stopped the fork, and then stopped receiving file events.

## Agent tooling

- Follow the `zen-of-projects` Skill (extract with `./sbta extractSkillsJars` into the gitignored `.kiro/skills/`); this file records only project-specific facts and exceptions.
- For Scala 3 code (writing or reviewing it), follow `zen-of-scala`.
- For design, domain modeling, effects and testing strategy, follow `zen-of-james`.
- MCP server `sbta` (this build's `./sbta --mcp`, configured in `.mcp.json` and `.kiro/settings/mcp.json`, approved in `.claude/settings.json`): use it for all sbt work: `compile`, `test` (`full` for all), `run`, `check` after editing Scala 3 sources, `glob-search` / `inspect` / `symbol-location` for symbols, `sbt-task` for any other command. Its tools are deferred in Claude Code: load them with ToolSearch (search `sbta`). If it's unavailable, say so and use `./sbta <command>`. Logs: `project/target/sbta/mcp.log`.
- Full validation: `./sbta "Test / compile; testFull; scripted"` (plugin; sbt 2 only, so plain `scripted`, not `+scripted`). No Docker or paid tests.
- Maintenance routine: `.factory/MAINTENANCE.md` (weekly), following the `zen-of-projects` Skill.
