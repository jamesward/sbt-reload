# sbt-reload

[![javadocs.dev](https://www.javadocs.dev/com.jamesward/sbt-reload_sbt2_3/badge.svg)](https://www.javadocs.dev/com.jamesward/sbt-reload_sbt2_3/latest)

An sbt 2.x plugin that auto-restarts your Scala application on source changes. Like [sbt-revolver](https://github.com/spray/sbt-revolver), but built on sbt 2.x primitives.

## Install

Add to `project/plugins.sbt`:

```scala
addSbtPlugin("com.jamesward" % "sbt-reload" % "<version>")
```

No other configuration needed — the plugin auto-activates on all JVM projects.

## Usage

### Watch mode

```
./sbta ~runReload
```

For a `Test`-scoped main:

```
./sbta ~Test/runReload
```

This will:
1. Compile and start your app in a forked JVM
2. Watch for source changes
3. On change: stop the running app, recompile, restart
4. Press Enter to exit watch mode (stops the app)

If the app exits by itself while the watch is running (it crashed, or something
outside sbt killed it), `runReload` logs its exit code and starts it again:

```
[warn] runReload: AppTest exited by itself with exit code 137 after 42.1 s
[info] runReload: starting AppTest again, because it exited by itself during the watch
```

If it exits less than 5 seconds after starting (for example, it fails at startup),
it isn't restarted automatically, so a broken app doesn't restart in a loop. It
starts again on the next source change:

```
[warn] runReload: AppTest exited by itself with exit code 1 after 0.4 s
[warn] runReload: not restarting AppTest automatically, because it exited 0.4 s after starting (under 5.0 s); it starts again on the next source change
```

Every stop is logged with the hook that stopped the app and its exit code, for example
`runReload: stopped AppTest (watchOnTermination, the watch ended (CancelWatch); exit code 143)`.
The other reasons are `stopReloadJobsFor, its inputs changed`, `stopReloadJobsFor, reloadRestart`
and `onUnload, the build is reloading or sbt is exiting`.

### Forced restart

`runReload` normally keeps a healthy fork when its classpath, main class, and
arguments are unchanged. To explicitly replace the fork regardless of that
fingerprint, use:

```
./sbta reloadRestart
./sbta Test/reloadRestart   # Test-scoped main
```

`reloadRestart` compiles first, then stops and starts the app only if compilation
succeeds. If no fork is running, it starts one. It also works while the scope is
paused, overriding the pause for that one explicit restart while leaving the
scope paused afterward. The replacement is still registered as the scope's
canonical `runReload` job, so `reloadStatus`, `reloadOutput`, watch cancellation,
and project/config isolation continue to work normally.

### Pausing and resuming from another client

Because sbt 2.x runs a persistent server shared by every connected client, one client
can pause and later resume another client's running `~runReload`. While a scope is
paused, `runReload` invocations for that project/config keep the current fork running and
do **not** restart it, even when sources change:

```
./sbta reloadPause         # pause Compile-scoped runReload
./sbta Test/reloadPause     # pause Test-scoped runReload
./sbta reloadResume        # resume it
```

This is useful when a second client (for example an AI agent) is driving edits and wants
to make several changes without the watching `~runReload` restarting the app on each one.
The agent calls `reloadPause`, makes its edits, then calls `reloadResume`.

Semantics:

- Pause/resume are scoped per project and per config, exactly like `runReload`. Issuing
  them from an aggregate root pauses/resumes every aggregated subproject's scope.
- While paused, source changes are recompiled but the fork is **not** restarted, so the
  running app keeps serving old bytecode until you resume.
- `reloadResume` immediately reconciles an existing fork using the normal input
  fingerprint: changed inputs restart before the task returns; unchanged inputs keep the
  current fork. A paused scope with no running fork is only resumed — it is not started.
- Pause state is cleared automatically when the `~runReload` watch exits
  (`watchOnTermination`) and on sbt `reload`/`exit` (`onUnload`).

### Checking reloader status

`reloadStatus` reports, for a scope (project + config), whether a `runReload` fork is
currently running and whether it is paused:

```
./sbta reloadStatus        # Compile scope
./sbta Test/reloadStatus   # Test scope
```

It prints one of:

- `not running` — no `runReload` fork is alive for this scope
- `running` — a fork is alive and not paused
- `running (paused)` — a fork is alive but paused via `reloadPause`

Like `reloadOutput` and `reloadPause`/`reloadResume`, it reads the shared sbt server
state, so it reflects a fork or pause started by any connected client.

### Watching output from another client (e.g. an AI agent)

sbt 2.x runs a persistent server that multiple clients can connect to. When one
client runs `~runReload`, its forked app's output is also captured to a
per-config file so a *different* client can view it read-only:

```
./sbta reloadOutput        # Compile-scoped runReload output
./sbta Test/reloadOutput   # Test-scoped runReload output
```

`reloadOutput` prints whatever the running app has emitted since the last call
and returns immediately (it does not stream/block, so it never starves the
shared server's command loop). An agent can poll it after triggering a rebuild
to see what the app printed. The capture file is truncated each time `runReload`
starts the app, and `reloadOutput` resets accordingly — so the first output of a freshly restarted
fork is shown in full, even if it is longer than what the previous fork emitted.

`reloadOutput` is **project-aware**, keyed off the live background-job service
rather than its own task axis. When the project you invoke it in has its own
running `runReload` fork (e.g. `myapp/reloadOutput`, or bare `reloadOutput` in a
single-project build), it shows **only that project's** output. Only when the
invoking scope has no fork of its own — typically an aggregate root that just
aggregates subprojects — does it fall back to reporting *every* running fork in
the config. So in a multi-project build you can still run `reloadOutput` from the
aggregate root and see whichever subproject's fork is running, without a
subproject-scoped call dumping every other subproject's output. When more than
one fork is reported (the aggregate-root fallback), each line is prefixed with the
project id. The config axis is always honored: `reloadOutput` shows Compile forks,
`Test/reloadOutput` shows Test forks.

When no fork has produced anything since the last call, `reloadOutput` prints a
single `reloadOutput: no new output` line — not one line per running fork. This
keeps a streaming `~reloadOutput` quiet (it only prints real output) while still
giving a manual one-shot poll a single confirmation that there was nothing new.

> **Do not run `~reloadOutput`.** Use the one-shot `reloadOutput` (poll it
> after triggering a rebuild); do not run it under sbt's watch.
>
> sbt has a limitation where two concurrent continuous (`~`) builds on one
> server share a single file-watch repository, and after the first triggered
> rebuild one of the two watch sessions stops receiving further file-change
> events (the session started *first* goes deaf). This is **not** specific to
> this plugin — it reproduces with two plain `~compile` sessions and no plugin
> involved — but running `~reloadOutput` alongside `~runReload` is a natural way
> to hit it, and the casualty is usually `~runReload`, which silently stops
> restarting on edits.
>
> The intended pattern for "watch + observe from another client": run **one**
> `~runReload` watch, and from the other client **poll the one-shot
> `reloadOutput`** (it is a non-blocking poll by design — see above). A single
> `~` session restarts reliably on every change, and each one-shot `reloadOutput`
> call returns whatever the app has emitted since the last poll.

### Multi-project builds

`runReload` is scoped per project and per config, so each
`<project>/<config>/runReload` manages its own forked JVM and its own capture
file. This has two consequences:

- Aggregated `~runReload` (run from a project that aggregates others) restarts
  only the subproject(s) whose inputs actually changed. Each scope keeps a
  content fingerprint of its classpath, `run / mainClass`, and `runReloadArgs`;
  if a scope's fingerprint is unchanged and its fork is still alive, that scope
  takes a no-op path instead of restarting.
- Stopping is isolated to the matching scope. Exiting `~runReload` stops only
  that scope's fork (matched by project + config), not other subprojects'.
  `reload`/`exit` stop every `runReload` fork across the build.


## Configuration

### Main class

Uses `run / mainClass` by default. Override if needed:

```scala
run / mainClass := Some("com.example.MyApp")
```

Or for Test scope:

```scala
Test / run / mainClass := Some("com.example.TestServer")
```

### JVM options

```scala
run / javaOptions ++= Seq("-Xmx512m", "-Dconfig.file=dev.conf")
```

### App arguments

```scala
runReloadArgs := Seq("--port", "8080")
```

### Environment variables

```scala
run / envVars := Map("DATABASE_URL" -> "jdbc:postgresql://localhost/dev")
```

## How it works

- Uses sbt's `BackgroundJobService` to manage the forked process lifecycle
- Stops prior `runReload` jobs before starting a new one (single-instance per
  project/config by default). A stop waits for the old app to exit (up to 30 s),
  so the new one can bind the same port
- Starts the app with `ForkRun.fork` and watches the process itself, so it can log
  the exit code when the app exits by itself and start it again during a watch.
  Unlike `run`, the app isn't one of the processes sbt kills when any client's task
  is cancelled (sbtn Ctrl-C, or a cancelled sbta MCP call), so another client
  cancelling its own command doesn't stop your app
- On compile failure, the running app keeps serving — no restart until the build succeeds
- On watch exit (Enter or client disconnect), only the forked process for the
  exiting scope is terminated via `watchOnTermination`, matched by project +
  config so other subprojects' forks keep running
- On sbt `reload` or `exit`, cleanup runs via `onUnload`, stopping every
  `runReload` fork across the build
- `reloadOutput` is fed by `runReload`, which wraps the fork's background logger
  in a tee that writes each line to `target/reload/<config>-output.log` (under
  sbt 2.x's per-project output `target`, not `<base>/target`). The live
  `~runReload` view is unaffected because the tee still forwards to the original
  logger. `reloadOutput` reads new bytes since its last call (line-aligned), and
  resets to the start of the file whenever `runReload` restarts the fork (which
  truncates the capture file), so it is a non-blocking poll rather than a stream.
  An automatic restart after the app exited by itself appends to the same file,
  so the exit and restart lines stay readable

## Requirements

- sbt 2.0.0+

## License

Apache-2.0
