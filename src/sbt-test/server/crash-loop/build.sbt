import sbt.nio.Keys.watchBeforeCommand

scalaVersion := "3.8.4"
run / mainClass := Some("CrashApp")

def startCount(base: File): Int = {
  val f = base / "target" / "starts.txt"
  if (f.exists()) IO.readLines(f).count(_.nonEmpty) else 0
}

def capture(target: File): String = {
  val f = target / "reload" / "compile-output.log"
  if (f.exists()) IO.read(f) else ""
}

def assertStarts(base: File, target: File, expected: Int): Unit = {
  var attempts = 0
  while (startCount(base) < expected && attempts < 60) { Thread.sleep(500); attempts += 1 }
  // Give a (wrong) automatic restart time to happen before counting.
  Thread.sleep(6000)
  val n = startCount(base)
  if (n != expected) sys.error(s"expected $expected start(s), got $n: the crash-loop guard didn't hold")
  val out = capture(target)
  Seq(
    "runReload: CrashApp exited by itself with exit code 2 after ",
    "runReload: not restarting CrashApp automatically, because it exited ",
  ).foreach(l => if (!out.contains(l)) sys.error(s"capture file lacks '$l':\n$out"))
}

val simulateWatchStart = taskKey[Unit]("Invoke runReload's watchBeforeCommand")
simulateWatchStart := Def.uncached { (Compile / runReload / watchBeforeCommand).value() }

val assertOneStart = taskKey[Unit]("Assert CrashApp started once and wasn't restarted")
assertOneStart := Def.uncached { assertStarts(baseDirectory.value, target.value, 1) }

val assertTwoStarts = taskKey[Unit]("Assert the next runReload started CrashApp again, once")
assertTwoStarts := Def.uncached { assertStarts(baseDirectory.value, target.value, 2) }
