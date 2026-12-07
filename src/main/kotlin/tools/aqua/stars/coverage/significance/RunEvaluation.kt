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

package tools.aqua.stars.coverage.significance

import java.time.Duration
import java.time.Instant
import tools.aqua.stars.coverage.significance.db.DbBootstrap
import tools.aqua.stars.coverage.significance.db.repositories.EvaluationRunsRepository
import tools.aqua.stars.coverage.significance.db.repositories.MutantScenarioChunkJobsRepository
import tools.aqua.stars.coverage.significance.process.ProcessHelpers
import tools.aqua.stars.coverage.significance.process.WorkerLifecycle
import tools.aqua.stars.coverage.significance.process.WorkerSupervisor
import tools.aqua.stars.coverage.significance.workers.DEFAULT_MAX_CHUNKS_PER_WORKER
import tools.aqua.stars.coverage.significance.workers.DEFAULT_MAX_WORKER_RSS_MIB
import tools.aqua.stars.coverage.significance.workers.MAX_CHUNK_ATTEMPTS
import tools.aqua.stars.coverage.significance.workers.startEvaluationWorkerProcess
import tools.aqua.stars.data.sumo.libSumo.LibsumoVersion

/** Default memory (MiB) kept free of evaluation workers for the OS, PostgreSQL and the launcher. */
private const val DEFAULT_RESERVED_MEMORY_MIB = 32_768

/** Default age (minutes) after which a `RUNNING` chunk job counts as abandoned by its worker. */
private const val DEFAULT_STALE_JOB_MINUTES = 30

/**
 * Main entry point for running evaluation workers in parallel on this host.
 *
 * The number of workers is the number of processors minus `bufferProcessors`, but no more than fit
 * into the host's memory: `(total memory - reservedMemoryMib) / maxWorkerRssMib`. A
 * [WorkerSupervisor] keeps them running: a worker that retires itself (after `maxChunksPerWorker`
 * chunks or above `maxWorkerRssMib` resident memory) or crashes is replaced, and every few minutes
 * `RUNNING` jobs older than `staleJobMinutes` go back to the queue, since a killed worker never
 * releases its job itself.
 *
 * @param args Command line arguments, all optional: `--bufferProcessors` (processors to leave free,
 *   default 0), `--workerHeapMib` (default [ProcessHelpers.DEFAULT_MAX_HEAP_MIB]),
 *   `--maxWorkerRssMib` (default [DEFAULT_MAX_WORKER_RSS_MIB]), `--maxChunksPerWorker` (default
 *   [DEFAULT_MAX_CHUNKS_PER_WORKER]), `--reservedMemoryMib` (default [DEFAULT_RESERVED_MEMORY_MIB])
 *   and `--staleJobMinutes` (default [DEFAULT_STALE_JOB_MINUTES]).
 */
@Suppress("ThrowingExceptionInMain")
fun main(args: Array<String>) {
  val bufferProcessors = parseIntArg(args, "--bufferProcessors", 0).coerceAtLeast(0)
  val workerHeapMib = parseIntArg(args, "--workerHeapMib", ProcessHelpers.DEFAULT_MAX_HEAP_MIB)
  val maxWorkerRssMib =
      parseIntArg(args, "--maxWorkerRssMib", DEFAULT_MAX_WORKER_RSS_MIB.toInt()).toLong()
  val maxChunksPerWorker = parseIntArg(args, "--maxChunksPerWorker", DEFAULT_MAX_CHUNKS_PER_WORKER)
  val reservedMemoryMib = parseIntArg(args, "--reservedMemoryMib", DEFAULT_RESERVED_MEMORY_MIB)
  val staleJobMinutes = parseIntArg(args, "--staleJobMinutes", DEFAULT_STALE_JOB_MINUTES)
  require(workerHeapMib > 0 && maxChunksPerWorker > 0 && staleJobMinutes > 0) {
    "workerHeapMib, maxChunksPerWorker and staleJobMinutes must be positive"
  }
  require(maxWorkerRssMib > workerHeapMib) {
    "maxWorkerRssMib ($maxWorkerRssMib) must exceed workerHeapMib ($workerHeapMib): resident " +
        "memory includes the heap"
  }

  val processorBound = (Runtime.getRuntime().availableProcessors() - bufferProcessors)
  val totalMemoryMib = WorkerLifecycle.totalMemoryMib()
  val memoryBound =
      totalMemoryMib?.let { ((it - reservedMemoryMib) / maxWorkerRssMib).toInt() } ?: Int.MAX_VALUE
  val parallelism = minOf(processorBound, memoryBound).coerceAtLeast(1)
  println(
      "Starting evaluation with parallelism=$parallelism (processors-bufferProcessors=" +
          "$processorBound, memory bound=${if (totalMemoryMib == null) "unknown" else memoryBound}" +
          " from ${totalMemoryMib ?: "unknown"} MiB total and $reservedMemoryMib MiB reserved), " +
          "workerHeapMib=$workerHeapMib, maxWorkerRssMib=$maxWorkerRssMib, " +
          "maxChunksPerWorker=$maxChunksPerWorker, staleJobMinutes=$staleJobMinutes.")

  // Fails before any worker starts if the native SUMO library and the Java bindings differ.
  println("SUMO ${LibsumoVersion.requireMatching()} (native library and Java bindings match).")

  DbBootstrap.connect()
  val evaluationRunId =
      EvaluationRunsRepository.getLatest()?.id
          ?: error("No evaluation run found; cannot start evaluation workers.")

  val supervisor =
      WorkerSupervisor(
          label = "evaluation worker",
          slots = parallelism,
          housekeeping = {
            val (requeued, failed) =
                MutantScenarioChunkJobsRepository.requeueStaleJobs(
                    runId = evaluationRunId,
                    claimedBefore = Instant.now() - Duration.ofMinutes(staleJobMinutes.toLong()),
                    maxAttempts = MAX_CHUNK_ATTEMPTS)
            if (requeued + failed > 0) {
              System.err.println(
                  "Stale chunk jobs (claimed over $staleJobMinutes min ago): $requeued requeued, " +
                      "$failed failed after $MAX_CHUNK_ATTEMPTS attempts.")
            }
          },
      ) { slot, generation ->
        startEvaluationWorkerProcess(
            workerId = WorkerLifecycle.workerId(slot, generation),
            evaluationRunId = evaluationRunId,
            maxHeapMib = workerHeapMib,
            maxChunks = maxChunksPerWorker,
            maxRssMib = maxWorkerRssMib)
      }

  check(supervisor.run()) {
    "At least one evaluation worker slot was given up after repeated crashes at start-up."
  }
}

private fun parseIntArg(args: Array<String>, longName: String, defaultValue: Int): Int {
  // Supports: --name=123  and  --name 123
  args
      .firstOrNull { it.startsWith("$longName=") }
      ?.substringAfter("=")
      ?.toIntOrNull()
      ?.let {
        return it
      }

  args
      .indexOfFirst { it == longName }
      .takeIf { it >= 0 && it + 1 < args.size }
      ?.let { idx -> args[idx + 1].toIntOrNull() }
      ?.let {
        return it
      }

  return defaultValue
}
