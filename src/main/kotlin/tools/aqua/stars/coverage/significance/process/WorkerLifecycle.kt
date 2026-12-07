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

import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readLines

/**
 * Exit codes and memory readings shared by a supervised worker process and its [WorkerSupervisor].
 *
 * A worker ends with [EXIT_QUEUE_EMPTY] when there is no job left and with [EXIT_RECYCLE] when it
 * retires itself (after a number of chunks or above a resident-memory limit) while jobs remain, so
 * that its supervisor starts a fresh process in its place. Any other exit code counts as a crash.
 */
object WorkerLifecycle {
  /** The job queue is empty: the slot is done. */
  const val EXIT_QUEUE_EMPTY = 0

  /** The worker retired itself while jobs remain: start a fresh process in its place. */
  const val EXIT_RECYCLE = 3

  /** Exit code of a process killed by SIGKILL, which is what the kernel's OOM killer sends. */
  const val EXIT_SIGKILL = 137

  private const val KIB_PER_MIB = 1024L

  /**
   * Resident memory of this process in MiB, or `null` where `/proc/self/status` does not exist
   * (anything but Linux). Includes native memory outside the Java heap, which `-Xmx` does not
   * bound.
   */
  fun residentMemoryMib(): Long? = readProcKib(Path.of("/proc/self/status"), "VmRSS:")

  /** Total physical memory of the host in MiB, or `null` where `/proc/meminfo` does not exist. */
  fun totalMemoryMib(): Long? = readProcKib(Path.of("/proc/meminfo"), "MemTotal:")

  /**
   * Worker id stored in a claimed job's `locked_by`: host name, slot and generation, so that a job
   * can be traced to the machine and the process that claimed it.
   *
   * @param slot Worker slot of the supervisor.
   * @param generation How many processes this slot has started before, counting from 0.
   */
  fun workerId(slot: Int, generation: Int): String = "${hostName()}/worker-$slot#$generation"

  private fun hostName(): String =
      System.getenv("HOSTNAME")?.takeIf { it.isNotBlank() }
          ?: try {
            InetAddress.getLocalHost().hostName
          } catch (_: UnknownHostException) {
            "unknown-host"
          }

  private fun readProcKib(file: Path, key: String): Long? {
    if (!file.exists()) return null
    return try {
      file
          .readLines()
          .firstOrNull { it.startsWith(key) }
          ?.substringAfter(key)
          ?.trim()
          ?.substringBefore(" ")
          ?.toLongOrNull()
          ?.let { it / KIB_PER_MIB }
    } catch (_: IOException) {
      null
    }
  }
}
