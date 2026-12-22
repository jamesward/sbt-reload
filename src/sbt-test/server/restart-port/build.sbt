scalaVersion := "3.8.4"
run / mainClass := Some("PortApp")

def pidFile(base: File): File = base / "target" / "pid.txt"
def baselineFile(base: File): File = base / "target" / "baseline-pid.txt"

def alive(pid: Long): Boolean = {
  val h = ProcessHandle.of(pid)
  h.isPresent && h.get.isAlive
}

val waitForStart = taskKey[Unit]("Wait until pid.txt is present (written once the port is bound)")
waitForStart := Def.uncached {
  val marker = pidFile(baseDirectory.value)
  var attempts = 0
  while (!marker.exists() && attempts < 40) { Thread.sleep(500); attempts += 1 }
  if (!marker.exists()) sys.error(s"$marker never appeared: the fork didn't bind its port")
}

val recordPid = taskKey[Unit]("Copy pid.txt to baseline-pid.txt")
recordPid := Def.uncached { IO.copyFile(pidFile(baseDirectory.value), baselineFile(baseDirectory.value)) }

// No retries: reloadRestart must not return before the old fork has exited.
val assertBaselineDead = taskKey[Unit]("Assert the old fork exited before reloadRestart returned")
assertBaselineDead := Def.uncached {
  val pid = IO.read(baselineFile(baseDirectory.value)).trim.toLong
  if (alive(pid)) sys.error(s"the old fork (pid=$pid) is still alive after reloadRestart returned")
}

val assertPidChanged = taskKey[Unit]("Assert a new fork owns the port")
assertPidChanged := Def.uncached {
  val cur = IO.read(pidFile(baseDirectory.value)).trim
  val old = IO.read(baselineFile(baseDirectory.value)).trim
  if (cur == old) sys.error(s"expected a new fork, but pid is still $cur")
}
