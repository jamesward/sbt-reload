import java.nio.file.{ Files, Paths, StandardOpenOption }

// The first start exits by itself (exit code 3) after 6 s, past the 5 s crash-loop guard.
// Every later start keeps running.
object SelfExitApp:
  def main(args: Array[String]): Unit =
    val starts = Paths.get("target/starts.txt")
    Files.createDirectories(starts.getParent)
    val pid = ProcessHandle.current().pid()
    Files.writeString(starts, s"$pid\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND)
    println(s"SelfExitApp started, pid=$pid")
    if Files.readAllLines(starts).size == 1 then
      Thread.sleep(6000)
      System.exit(3)
    else Thread.currentThread().join()
