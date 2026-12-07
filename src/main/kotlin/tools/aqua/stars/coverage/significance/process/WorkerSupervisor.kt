/*
 * Copyright 2026 The STARS Coverage Significance Authors
 * SPDX-License-Identifier: Apache-2.0
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package tools.aqua.stars.coverage.significance.process

import java.time.Duration
import java.time.Instant
import java.util.PriorityQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import tools.aqua.stars.coverage.significance.process.WorkerLifecycle.EXIT_QUEUE_EMPTY
import tools.aqua.stars.coverage.significance.process.WorkerLifecycle.EXIT_RECYCLE
import tools.aqua.stars.coverage.significance.process.WorkerLifecycle.EXIT_SIGKILL

/**
 * Keeps [slots] worker processes running until each slot's worker reports an empty job queue.
 *
 * A worker that retires itself ([WorkerLifecycle.EXIT_RECYCLE]) is replaced at once. A worker that
 * crashes or is killed (any other exit code, for example 137 from the kernel's OOM killer) is
 * reported immediately and replaced after a backoff that doubles with every consecutive crash of
 * its slot. Only crashes within [crashLoopWindow] of a worker's start count as consecutive, so a
 * worker that dies after hours of work is always replaced, while a slot whose workers keep dying at
 * start-up (a crash loop, for example an unreachable database) is given up after
 * [maxConsecutiveCrashes].
 *
 * The job a dead worker held is not this class's concern: [housekeeping] runs every
 * [housekeepingInterval] (and once at the start) for things like requeueing stale jobs.
 *
 * @property label Name of the worker kind, for log messages.
 * @property slots Number of workers to keep running.
 * @property maxConsecutiveCrashes Consecutive early crashes after which a slot is given up.
 * @property crashLoopWindow A crash this soon after the worker's start counts as consecutive.
 * @property crashBackoff Delay before replacing a crashed worker; doubles per consecutive crash.
 * @property housekeepingInterval Interval of [housekeeping].
 * @property housekeeping Periodic task; a failure is logged and does not stop the supervisor.
 * @property startWorker Starts the worker process of a slot in its given generation.
 */
class WorkerSupervisor(
    val label: String,
    val slots: Int,
    val maxConsecutiveCrashes: Int = 5,
    val crashLoopWindow: Duration = Duration.ofMinutes(10),
    val crashBackoff: Duration = Duration.ofSeconds(5),
    val housekeepingInterval: Duration = Duration.ofMinutes(5),
    val housekeeping: () -> Unit = {},
    val startWorker: (slot: Int, generation: Int) -> Process,
) {
  init {
    require(slots >= 1) { "slots must be at least 1 but was $slots" }
    require(maxConsecutiveCrashes >= 1) {
      "maxConsecutiveCrashes must be at least 1 but was $maxConsecutiveCrashes"
    }
  }

  private data class Worker(
      val slot: Int,
      val generation: Int,
      val process: Process,
      val startedAt: Instant,
  )

  private data class Exit(val worker: Worker, val exitCode: Int)

  private data class Restart(val slot: Int, val dueAtMillis: Long)

  private val exits = LinkedBlockingQueue<Exit>()
  private val running = mutableMapOf<Int, Worker>()
  private val generations = IntArray(slots)
  private val consecutiveCrashes = IntArray(slots)
  private val restarts = PriorityQueue<Restart>(compareBy { it.dueAtMillis })

  /**
   * Runs the workers until every slot is finished: its worker found the queue empty, or the slot
   * was given up after a crash loop. Kills all workers if the calling thread is interrupted.
   *
   * @return `true` if every slot finished with an empty queue, `false` if a slot was given up.
   */
  fun run(): Boolean {
    var activeSlots = slots
    var allSlotsFinishedCleanly = true
    try {
      repeat(slots) { start(it) }
      var nextHousekeepingMillis = System.currentTimeMillis()
      while (activeSlots > 0) {
        if (System.currentTimeMillis() >= nextHousekeepingMillis) {
          runHousekeeping()
          nextHousekeepingMillis = System.currentTimeMillis() + housekeepingInterval.toMillis()
        }
        startDueRestarts()

        val waitMillis =
            (listOfNotNull(nextHousekeepingMillis, restarts.peek()?.dueAtMillis).min() -
                    System.currentTimeMillis())
                .coerceAtLeast(0L)
        val exit = exits.poll(waitMillis, TimeUnit.MILLISECONDS) ?: continue
        running.remove(exit.worker.slot)

        when (exit.exitCode) {
          EXIT_QUEUE_EMPTY -> activeSlots--
          EXIT_RECYCLE -> {
            consecutiveCrashes[exit.worker.slot] = 0
            start(exit.worker.slot)
          }
          else -> {
            if (!handleCrash(exit)) {
              activeSlots--
              allSlotsFinishedCleanly = false
            }
          }
        }
      }
    } catch (e: InterruptedException) {
      running.values.forEach { NamedProcess(nameOf(it), it.process).killProcessTree() }
      Thread.currentThread().interrupt()
      throw e
    }
    return allSlotsFinishedCleanly
  }

  /** Reports a crash and schedules the slot's restart; returns `false` if the slot is given up. */
  private fun handleCrash(exit: Exit): Boolean {
    val worker = exit.worker
    val uptime = Duration.between(worker.startedAt, Instant.now())
    val slot = worker.slot
    consecutiveCrashes[slot] = if (uptime < crashLoopWindow) consecutiveCrashes[slot] + 1 else 1
    val reason =
        if (exit.exitCode == EXIT_SIGKILL) " (SIGKILL: the kernel's OOM killer sends this)" else ""
    System.err.println(
        "$label ${nameOf(worker)} (pid ${worker.process.pid()}) exited with code " +
            "${exit.exitCode}$reason after ${formatUptime(uptime)}.")

    if (consecutiveCrashes[slot] >= maxConsecutiveCrashes) {
      System.err.println(
          "$label slot $slot crashed ${consecutiveCrashes[slot]} times in a row, each within " +
              "${formatUptime(crashLoopWindow)} of its start; giving the slot up.")
      return false
    }
    val backoffMillis = crashBackoff.toMillis() shl (consecutiveCrashes[slot] - 1)
    restarts += Restart(slot, System.currentTimeMillis() + backoffMillis)
    return true
  }

  private fun start(slot: Int) {
    val generation = generations[slot]++
    val worker = Worker(slot, generation, startWorker(slot, generation), Instant.now())
    running[slot] = worker
    worker.process.onExit().thenAccept { exits.put(Exit(worker, it.exitValue())) }
  }

  private fun startDueRestarts() {
    val now = System.currentTimeMillis()
    while (restarts.isNotEmpty() && restarts.peek().dueAtMillis <= now) start(restarts.poll().slot)
  }

  private fun runHousekeeping() {
    try {
      housekeeping()
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
      // Housekeeping (for example a database update) must not take the running workers down with
      // it; the next interval tries again.
      System.err.println("$label housekeeping failed: ${e.message}")
    }
  }

  private fun nameOf(worker: Worker) = "worker-${worker.slot}#${worker.generation}"

  private fun formatUptime(duration: Duration): String =
      "%dh %02dm %02ds"
          .format(duration.toHours(), duration.toMinutesPart(), duration.toSecondsPart())
}
