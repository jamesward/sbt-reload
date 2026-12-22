package com.jamesward.sbtreload

import scala.concurrent.duration.*

/**
 * Pure rules and log lines for a `runReload` fork's lifecycle: why it was stopped, and
 * what happens when it exits by itself.
 */
private[sbtreload] object ForkLifecycle:

  /**
   * A fork that exits by itself sooner than this after it started is treated as failing
   * at startup and is not restarted automatically (the crash-loop guard).
   */
  val MinUptimeForRestart: FiniteDuration = 5.seconds

  /** Why the plugin stopped a fork. Each case names the hook that stopped it. */
  enum StopReason derives CanEqual:
    /** `runReload` replaced the fork because its inputs changed (`stopReloadJobsFor`). */
    case InputsChanged

    /** `reloadRestart` replaced the fork (`stopReloadJobsFor`). */
    case ForcedRestart

    /** The `~runReload` watch ended (`watchOnTermination`), with sbt's `Watch.Action`. */
    case WatchEnded(action: String)

    /** The build unloaded, on sbt `reload` or `exit` (`onUnload`). */
    case Unload

    def describe: String = this match
      case InputsChanged      => "stopReloadJobsFor, its inputs changed"
      case ForcedRestart      => "stopReloadJobsFor, reloadRestart"
      case WatchEnded(action) => s"watchOnTermination, the watch ended ($action)"
      case Unload             => "onUnload, the build is reloading or sbt is exiting"

  /** What to do after a fork exited by itself. */
  enum AfterSelfExit derives CanEqual:
    case Restart
    case QuickExit
    case NotWatching

  def afterSelfExit(uptime: FiniteDuration, watching: Boolean): AfterSelfExit =
    if !watching then AfterSelfExit.NotWatching
    else if uptime < MinUptimeForRestart then AfterSelfExit.QuickExit
    else AfterSelfExit.Restart

  private def seconds(d: FiniteDuration): String =
    f"${d.toMillis / 1000.0}%.1f s"

  def stoppedMessage(mainClass: String, reason: Option[StopReason], exitCode: Option[Int]): String =
    val why = reason.fold("bgStop or sbt shutting down")(_.describe)
    val code = exitCode.fold("it didn't exit in time")(c => s"exit code $c")
    s"runReload: stopped $mainClass ($why; $code)"

  def selfExitMessage(mainClass: String, exitCode: Int, uptime: FiniteDuration): String =
    s"runReload: $mainClass exited by itself with exit code $exitCode after ${seconds(uptime)}"

  def afterSelfExitMessage(mainClass: String, decision: AfterSelfExit, uptime: FiniteDuration): String =
    decision match
      case AfterSelfExit.Restart =>
        s"runReload: starting $mainClass again, because it exited by itself during the watch"
      case AfterSelfExit.QuickExit =>
        s"runReload: not restarting $mainClass automatically, because it exited ${seconds(uptime)} after " +
          s"starting (under ${seconds(MinUptimeForRestart)}); it starts again on the next source change"
      case AfterSelfExit.NotWatching =>
        s"runReload: not restarting $mainClass, because no ~runReload watch is running for it"
end ForkLifecycle
