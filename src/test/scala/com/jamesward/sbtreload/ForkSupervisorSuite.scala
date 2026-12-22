package com.jamesward.sbtreload

import sbt.util.{ Level, Logger }

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.{ AtomicBoolean, AtomicInteger, AtomicLong }
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

import ForkLifecycle.{ AfterSelfExit, MinUptimeForRestart, StopReason }

class ForkSupervisorSuite extends munit.FunSuite:

  private final class RecordingLogger extends Logger:
    val lines = ConcurrentLinkedQueue[(Level.Value, String)]()
    override def trace(t: => Throwable): Unit = ()
    override def success(message: => String): Unit = ()
    override def log(level: Level.Value, message: => String): Unit = { lines.add(level -> message); () }
    def messages: List[String] = lines.asScala.toList.map(_._2)

  /** A fork that has already exited with `code`, `uptime` after it started (on the fake clock). */
  private final case class ExitedFork(code: Int) extends RunningFork:
    override def isAlive: Boolean = false
    override def exitCode(): Int = code
    override def destroy(): Unit = ()

  /** A fork that runs until destroyed, then exits with 143 (SIGTERM) after a short delay. */
  private final class ServingFork extends RunningFork:
    val destroyed = AtomicBoolean(false)
    private val destroyedAt = AtomicLong(0L)
    override def isAlive: Boolean = !destroyed.get || System.nanoTime() < destroyedAt.get + 200.millis.toNanos
    override def exitCode(): Int = 143
    override def destroy(): Unit =
      destroyedAt.set(System.nanoTime())
      destroyed.set(true)

  /** Supervise forks that exit with the given (exit code, uptime) pairs, in order. */
  private def superviseExits(exits: List[(Int, FiniteDuration)], watching: Boolean): (Int, RecordingLogger) =
    val clock = AtomicLong(0L)
    val started = AtomicInteger(0)
    val log = RecordingLogger()
    def start(): RunningFork =
      val (code, uptime) = exits(started.getAndIncrement())
      clock.addAndGet(uptime.toNanos)
      ExitedFork(code)
    ForkSupervisor.supervise("App", () => start(), () => watching, () => None, log, () => clock.get, 1.milli)
    (started.get, log)

  test("afterSelfExit restarts only during a watch, and not after a quick exit"):
    assertEquals(ForkLifecycle.afterSelfExit(MinUptimeForRestart, watching = true), AfterSelfExit.Restart)
    assertEquals(ForkLifecycle.afterSelfExit(MinUptimeForRestart - 1.milli, watching = true), AfterSelfExit.QuickExit)
    assertEquals(ForkLifecycle.afterSelfExit(1.hour, watching = false), AfterSelfExit.NotWatching)

  test("a fork that exits by itself during a watch is logged with its exit code and started again"):
    val (started, log) = superviseExits(List(3 -> 6.seconds, 0 -> 10.seconds, 1 -> 1.second), watching = true)
    assertEquals(started, 3)
    assertEquals(
      log.messages,
      List(
        "runReload: App exited by itself with exit code 3 after 6.0 s",
        "runReload: starting App again, because it exited by itself during the watch",
        "runReload: App exited by itself with exit code 0 after 10.0 s",
        "runReload: starting App again, because it exited by itself during the watch",
        "runReload: App exited by itself with exit code 1 after 1.0 s",
        "runReload: not restarting App automatically, because it exited 1.0 s after starting (under 5.0 s); " +
          "it starts again on the next source change",
      ),
    )

  test("a fork that exits right after starting isn't restarted (crash-loop guard)"):
    val (started, log) = superviseExits(List(1 -> 300.millis), watching = true)
    assertEquals(started, 1)
    assert(log.messages.last.startsWith("runReload: not restarting App automatically"), log.messages)
    assert(log.lines.asScala.forall(_._1 == Level.Warn), log.lines)

  test("a fork that exits by itself outside a watch is logged and not restarted"):
    val (started, log) = superviseExits(List(0 -> 1.minute), watching = false)
    assertEquals(started, 1)
    assertEquals(
      log.messages,
      List(
        "runReload: App exited by itself with exit code 0 after 60.0 s",
        "runReload: not restarting App, because no ~runReload watch is running for it",
      ),
    )

  test("a stop destroys the fork, waits for it to exit, and logs the reason and exit code"):
    val fork = ServingFork()
    val started = AtomicInteger(0)
    val log = RecordingLogger()
    val job = Thread(() =>
      ForkSupervisor.supervise(
        "App",
        () => { started.incrementAndGet(); fork },
        () => true,
        () => Some(StopReason.WatchEnded("CancelWatch")),
        log,
        pollEvery = 10.millis,
      )
    )
    job.start()
    Thread.sleep(100)
    job.interrupt()
    job.join(5000)
    assert(!job.isAlive, "the job didn't finish after its stop")
    assert(fork.destroyed.get)
    assert(!fork.isAlive, "the stop returned before the fork exited")
    assertEquals(started.get, 1)
    assertEquals(
      log.messages,
      List("runReload: stopped App (watchOnTermination, the watch ended (CancelWatch); exit code 143)"),
    )

  test("stop lines name the hook that stopped the fork"):
    assertEquals(
      ForkLifecycle.stoppedMessage("App", Some(StopReason.Unload), Some(143)),
      "runReload: stopped App (onUnload, the build is reloading or sbt is exiting; exit code 143)",
    )
    assertEquals(
      ForkLifecycle.stoppedMessage("App", Some(StopReason.InputsChanged), Some(143)),
      "runReload: stopped App (stopReloadJobsFor, its inputs changed; exit code 143)",
    )
    assertEquals(
      ForkLifecycle.stoppedMessage("App", None, None),
      "runReload: stopped App (bgStop or sbt shutting down; it didn't exit in time)",
    )
end ForkSupervisorSuite
