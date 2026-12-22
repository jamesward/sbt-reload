package sbt

/**
 * What sbt does when any client's running task is cancelled (sbtn Ctrl-C, or the
 * `sbt/cancelRequest` that sbta sends for a cancelled MCP call): its task-engine cancel
 * handler calls `RunningProcesses.killAll()`, which destroys every process sbt's `Fork`
 * registered, whichever client started it. `RunningProcesses` is `private[sbt]`, hence
 * this file's package.
 */
object CancelOtherClient {
  def cancel(): Unit = sbt.internal.util.RunningProcesses.killAll()
}
