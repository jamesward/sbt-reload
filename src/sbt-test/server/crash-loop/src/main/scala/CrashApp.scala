import java.nio.file.{ Files, Paths, StandardOpenOption }

// Fails at startup, every time.
object CrashApp:
  def main(args: Array[String]): Unit =
    val starts = Paths.get("target/starts.txt")
    Files.createDirectories(starts.getParent)
    Files.writeString(starts, s"${ProcessHandle.current().pid()}\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND)
    System.err.println("CrashApp failed to start")
    System.exit(2)
