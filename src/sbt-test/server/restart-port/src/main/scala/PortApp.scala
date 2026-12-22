// Holds a fixed port, like a dev server, and takes a moment to exit on SIGTERM (a
// shutdown hook), so a replacement started before it exits can't bind the port.
object PortApp:
  def main(args: Array[String]): Unit =
    val socket = java.net.ServerSocket(18095)
    Runtime.getRuntime.addShutdownHook(Thread(() => Thread.sleep(1500)))
    val marker = java.io.File("target/pid.txt")
    val tmp    = java.io.File("target/pid.txt.tmp")
    marker.getParentFile.mkdirs()
    java.nio.file.Files.writeString(tmp.toPath, ProcessHandle.current().pid().toString)
    java.nio.file.Files.move(tmp.toPath, marker.toPath, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
    println(s"PortApp listening on ${socket.getLocalPort}")
    Thread.currentThread().join()
