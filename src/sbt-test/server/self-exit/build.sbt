import sbt.nio.Keys.{ watchBeforeCommand, watchOnTermination }
import sbt.nio.Watch

scalaVersion := "3.8.4"
run / mainClass := Some("SelfExitApp")

def starts(base: File): Vector[Long] = {
  val f = base / "target" / "starts.txt"
  if (f.exists()) IO.readLines(f).filter(_.nonEmpty).map(_.trim.toLong).toVector else Vector.empty
}

def alive(pid: Long): Boolean = {
  val h = ProcessHandle.of(pid)
  h.isPresent && h.get.isAlive
}

def capture(target: File): String = {
  val f = target / "reload" / "compile-output.log"
  if (f.exists()) IO.read(f) else ""
}

// Run the REAL `runReload / watchBeforeCommand`, as sbt does before each `~runReload`
// iteration, so the plugin knows a watch is running (scripted can't drive `~`).
val simulateWatchStart = taskKey[Unit]("Invoke runReload's watchBeforeCommand")
simulateWatchStart := Def.uncached { (Compile / runReload / watchBeforeCommand).value() }

val simulateWatchCancel = taskKey[Unit]("Invoke runReload's watchOnTermination handler")
simulateWatchCancel := Def.uncached {
  val fn = (Compile / runReload / watchOnTermination).value
  fn(Watch.CancelWatch, "runReload", 1, state.value)
  ()
}

val assertRestarted = taskKey[Unit]("Assert the fork that exited by itself was started again and logged")
assertRestarted := Def.uncached {
  val log = streams.value.log
  val base = baseDirectory.value
  var attempts = 0
  while (starts(base).size < 2 && attempts < 60) { Thread.sleep(500); attempts += 1 }
  val pids = starts(base)
  if (pids.size != 2) sys.error(s"expected the fork to be started again (2 starts), got ${pids.size}: $pids")
  if (alive(pids(0))) sys.error(s"the first fork (pid=${pids(0)}) should have exited by itself")
  if (!alive(pids(1))) sys.error(s"the restarted fork (pid=${pids(1)}) isn't alive")
  val out = capture(target.value)
  Seq(
    "runReload: SelfExitApp exited by itself with exit code 3 after ",
    "runReload: starting SelfExitApp again, because it exited by itself during the watch",
  ).foreach(l => if (!out.contains(l)) sys.error(s"capture file lacks '$l':\n$out"))
  log.info(s"assertRestarted: starts=$pids")
}

val assertStoppedByWatch = taskKey[Unit]("Assert the watch's end stopped the fork and said why")
assertStoppedByWatch := Def.uncached {
  val pids = starts(baseDirectory.value)
  var attempts = 0
  while (alive(pids.last) && attempts < 20) { Thread.sleep(500); attempts += 1 }
  if (alive(pids.last)) sys.error(s"fork (pid=${pids.last}) is still alive after watchOnTermination")
  val line = "runReload: stopped SelfExitApp (watchOnTermination, the watch ended (CancelWatch); exit code 143)"
  val out = capture(target.value)
  if (!out.contains(line)) sys.error(s"capture file lacks '$line':\n$out")
  if (starts(baseDirectory.value).size != 2) sys.error("a fork stopped by the watch's end must not be restarted")
}
