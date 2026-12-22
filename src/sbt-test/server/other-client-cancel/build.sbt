scalaVersion := "3.8.4"
run / mainClass := Some("ServeApp")

def pidFile(base: File): File = base / "target" / "pid.txt"

def alive(pid: Long): Boolean = {
  val h = ProcessHandle.of(pid)
  h.isPresent && h.get.isAlive
}

val waitForStart = taskKey[Unit]("Wait until pid.txt is present")
waitForStart := Def.uncached {
  val marker = pidFile(baseDirectory.value)
  var attempts = 0
  while (!marker.exists() && attempts < 60) { Thread.sleep(500); attempts += 1 }
  if (!marker.exists()) sys.error(s"$marker never appeared")
}

val cancelAnotherClientsTask = taskKey[Unit]("Run what sbt runs when another client's task is cancelled")
cancelAnotherClientsTask := Def.uncached { sbt.CancelOtherClient.cancel() }

val assertStillServing = taskKey[Unit]("Assert the runReload fork survived")
assertStillServing := Def.uncached {
  val pid = IO.read(pidFile(baseDirectory.value)).trim.toLong
  Thread.sleep(3000)
  if (!alive(pid)) sys.error(s"the runReload fork (pid=$pid) died when another client's task was cancelled")
  if (!bgJobService.value.jobs.exists(_.spawningTask.key.label == "runReload"))
    sys.error("the runReload job ended")
  streams.value.log.info(s"assertStillServing: pid=$pid is alive")
}
