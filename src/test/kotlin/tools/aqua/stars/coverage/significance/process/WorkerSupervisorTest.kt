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

import java.nio.file.Paths
import java.time.Duration
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import tools.aqua.stars.coverage.significance.process.WorkerLifecycle.EXIT_QUEUE_EMPTY
import tools.aqua.stars.coverage.significance.process.WorkerLifecycle.EXIT_RECYCLE

/** Tests for [WorkerSupervisor], with real child processes that exit with a chosen code. */
class WorkerSupervisorTest {

  /** Every start, as (slot, generation). */
  private val starts = Collections.synchronizedList(mutableListOf<Pair<Int, Int>>())

  /** Starts a process that exits with [exitCode] and records the start. */
  private fun exitingWith(slot: Int, generation: Int, exitCode: Int): Process {
    starts += slot to generation
    val java = Paths.get(System.getProperty("java.home"), "bin", "java").toString()
    return ProcessBuilder(
            java,
            "-cp",
            System.getProperty("java.class.path"),
            "tools.aqua.stars.coverage.significance.process.ExitWithCodeKt",
            exitCode.toString())
        .inheritIO()
        .start()
  }

  /** A recycled or crashed worker is replaced until its slot reports an empty queue. */
  @Test
  fun `recycled and crashed workers are replaced until the queue is empty`() {
    // Slot 0: recycles, crashes once (as if OOM-killed), then finds the queue empty.
    // Slot 1: finds the queue empty at once.
    val exitCodes =
        mapOf(
            0 to listOf(EXIT_RECYCLE, WorkerLifecycle.EXIT_SIGKILL, EXIT_QUEUE_EMPTY),
            1 to listOf(EXIT_QUEUE_EMPTY))
    val supervisor =
        WorkerSupervisor(
            label = "test worker",
            slots = 2,
            crashBackoff = Duration.ofMillis(10),
        ) { slot, generation ->
          exitingWith(slot, generation, exitCodes.getValue(slot)[generation])
        }

    assertTrue(supervisor.run())
    assertEquals(listOf(0 to 0, 0 to 1, 0 to 2), starts.filter { it.first == 0 })
    assertEquals(listOf(1 to 0), starts.filter { it.first == 1 })
  }

  /** A slot whose workers keep crashing right after their start is given up. */
  @Test
  fun `a crash loop gives the slot up`() {
    val supervisor =
        WorkerSupervisor(
            label = "test worker",
            slots = 1,
            maxConsecutiveCrashes = 3,
            crashBackoff = Duration.ofMillis(10),
        ) { slot, generation ->
          exitingWith(slot, generation, exitCode = 1)
        }

    assertFalse(supervisor.run())
    assertEquals(3, starts.size)
  }

  /** Housekeeping runs at the start, and a failing housekeeping task stops nothing. */
  @Test
  fun `housekeeping runs and its failure does not stop the workers`() {
    var housekeepingRuns = 0
    val supervisor =
        WorkerSupervisor(
            label = "test worker",
            slots = 1,
            housekeeping = {
              housekeepingRuns++
              error("database unavailable")
            },
        ) { slot, generation ->
          exitingWith(slot, generation, if (generation < 2) EXIT_RECYCLE else EXIT_QUEUE_EMPTY)
        }

    assertTrue(supervisor.run())
    assertEquals(1, housekeepingRuns)
    assertEquals(3, starts.size)
  }
}
