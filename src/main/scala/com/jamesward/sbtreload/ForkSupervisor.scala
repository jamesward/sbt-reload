package com.jamesward.sbtreload

import sbt.util.Logger

import scala.annotation.tailrec
import scala.concurrent.duration.*
import scala.sys.process.Process

import ForkLifecycle.{ AfterSelfExit, StopReason }

/** The forked app process, as the supervisor sees it. */
private[sbtreload] trait RunningFork:
  def isAlive: Boolean

  /** The exit code. Blocks until the process has exited and its output is drained. */
  def exitCode(): Int

  /** Ask the process to exit (SIGTERM). */
  def destroy(): Unit

private[sbtreload] object RunningFork:
  /**
   * A fork from `ForkRun.fork`. Unlike `ForkRun.run`, that doesn't register the process in
   * sbt's `RunningProcesses`, whose `killAll()` runs whenever any client's task is cancelled.
   * So a JVM shutdown hook stands in for the one cleanup `RunningProcesses` gave: the app
   * doesn't outlive the sbt server.
   */
  def apply(process: Process): RunningFork =
    val hook = Thread(() => process.destroy())
    Runtime.getRuntime.addShutdownHook(hook)
    ProcessFork(process, hook)

  private final case class ProcessFork(process: Process, hook: Thread) extends RunningFork:
    override def isAlive: Boolean = process.isAlive()
    override def exitCode(): Int =
      val code = process.exitValue()
      try Runtime.getRuntime.removeShutdownHook(hook)
      catch case _: IllegalStateException => () // the JVM is already shutting down
      code
    override def destroy(): Unit = process.destroy()

/**
 * Runs a `runReload` fork inside its background job until the job is stopped, logging every
 * stop and every exit. A fork that exits by itself during a `~runReload` watch is started
 * again in the same job, unless it exited within [[ForkLifecycle.MinUptimeForRestart]] of
 * starting.
 *
 * The job is stopped by interrupting its thread (`BackgroundJobService.stop`). A stop waits
 * for the process to exit, so a replacement fork never races the old one for its port.
 */
private[sbtreload] object ForkSupervisor:

  val StopTimeout: FiniteDuration = 30.seconds

  def supervise(
      mainClass: String,
      start: () => RunningFork,
      watching: () => Boolean,
      stopReason: () => Option[StopReason],
      log: Logger,
      nanoTime: () => Long = () => System.nanoTime(),
      pollEvery: FiniteDuration = 100.millis,
  ): Unit =
    def stopped(code: Option[Int]): Unit =
      log.info(ForkLifecycle.stoppedMessage(mainClass, stopReason(), code))

    @tailrec def loop(): Unit =
      val startedAt = nanoTime()
      val fork = start()
      awaitExit(fork, pollEvery) match
        case None => stopped(stop(fork, nanoTime, pollEvery))
        case Some(code) =>
          // An exit that races a stop is the stop's: don't restart a job that is being stopped.
          if Thread.currentThread().isInterrupted then stopped(Some(code))
          else
            val uptime = (nanoTime() - startedAt).nanos
            val decision = ForkLifecycle.afterSelfExit(uptime, watching())
            log.warn(ForkLifecycle.selfExitMessage(mainClass, code, uptime))
            decision match
              case AfterSelfExit.Restart =>
                log.info(ForkLifecycle.afterSelfExitMessage(mainClass, decision, uptime))
                loop()
              case AfterSelfExit.QuickExit | AfterSelfExit.NotWatching =>
                log.warn(ForkLifecycle.afterSelfExitMessage(mainClass, decision, uptime))

    loop()

  /** The exit code once the fork exits by itself, or `None` when this thread is interrupted. */
  private def awaitExit(fork: RunningFork, pollEvery: FiniteDuration): Option[Int] =
    try
      while fork.isAlive do Thread.sleep(pollEvery.toMillis)
      Some(fork.exitCode())
    catch case _: InterruptedException => None

  /** Destroy the fork and wait up to [[StopTimeout]] for it to exit, ignoring further interrupts. */
  private def stop(fork: RunningFork, nanoTime: () => Long, pollEvery: FiniteDuration): Option[Int] =
    fork.destroy()
    val deadline = nanoTime() + StopTimeout.toNanos
    @tailrec def await(): Option[Int] =
      if !fork.isAlive then
        val code =
          try Some(fork.exitCode())
          catch case _: InterruptedException => None
        if code.isDefined then code else await()
      else if nanoTime() > deadline then None
      else
        try Thread.sleep(pollEvery.toMillis)
        catch case _: InterruptedException => ()
        await()
    await()
end ForkSupervisor
