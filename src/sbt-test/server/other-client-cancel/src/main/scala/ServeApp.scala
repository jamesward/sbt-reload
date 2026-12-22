object ServeApp:
  def main(args: Array[String]): Unit =
    val marker = java.io.File("target/pid.txt")
    val tmp    = java.io.File("target/pid.txt.tmp")
    marker.getParentFile.mkdirs()
    java.nio.file.Files.writeString(tmp.toPath, ProcessHandle.current().pid().toString)
    java.nio.file.Files.move(tmp.toPath, marker.toPath, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
    Thread.currentThread().join()
