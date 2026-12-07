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

package tools.aqua.stars.coverage.significance.workers

import java.sql.SQLException
import kotlin.random.Random
import kotlin.system.exitProcess
import org.jetbrains.exposed.exceptions.ExposedSQLException
import tools.aqua.stars.core.evaluation.TSCEvaluation
import tools.aqua.stars.core.evaluation.TickSequence
import tools.aqua.stars.core.evaluation.TickSequence.Companion.asTickSequence
import tools.aqua.stars.core.hooks.defaulthooks.MinTicksPerTickSequenceHook
import tools.aqua.stars.coverage.significance.BUFFER_SIZE
import tools.aqua.stars.coverage.significance.MAX_LENGTH_OF_SCENARIO_IN_SECONDS
import tools.aqua.stars.coverage.significance.db.DbBootstrap
import tools.aqua.stars.coverage.significance.db.repositories.EvaluationRunsRepository
import tools.aqua.stars.coverage.significance.db.repositories.MutantScenarioChunkJobsRepository
import tools.aqua.stars.coverage.significance.db.repositories.MutantsRepository
import tools.aqua.stars.coverage.significance.db.repositories.ScenarioStartingConfigurationRepository
import tools.aqua.stars.coverage.significance.hooks.MaxSecondsEvaluationHook
import tools.aqua.stars.coverage.significance.metrics.ScenarioMutantOutcomeMetric
import tools.aqua.stars.coverage.significance.process.ProcessHelpers
import tools.aqua.stars.coverage.significance.process.ProcessHelpers.installParentDeathWatcher
import tools.aqua.stars.coverage.significance.process.ProcessHelpers.startJavaProcess
import tools.aqua.stars.coverage.significance.process.WorkerLifecycle
import tools.aqua.stars.coverage.significance.tsc.trivialTsc
import tools.aqua.stars.coverage.significance.utils.CliArgs
import tools.aqua.stars.data.sumo.dataclasses.dynamicData.TimeStep
import tools.aqua.stars.data.sumo.libSumo.LibsumoDynamicDataCollector
import tools.aqua.stars.data.sumo.libSumo.LibsumoVersion

/** Attempts of a chunk job before it is marked `FAILED`. */
const val MAX_CHUNK_ATTEMPTS = 3

/** Default number of chunks after which an evaluation worker retires itself. */
const val DEFAULT_MAX_CHUNKS_PER_WORKER = 1_000

/**
 * Default resident memory (MiB) above which an evaluation worker retires itself after its current
 * chunk. Above the default heap of [ProcessHelpers.DEFAULT_MAX_HEAP_MIB], since resident memory
 * also counts the JVM's own and libsumo's native memory.
 */
const val DEFAULT_MAX_WORKER_RSS_MIB = 10_240L

/**
 * Entry point for the evaluation worker.
 *
 * The worker claims and evaluates chunk jobs until the queue is empty, then exits with
 * [WorkerLifecycle.EXIT_QUEUE_EMPTY]. It retires itself earlier, with
 * [WorkerLifecycle.EXIT_RECYCLE], after `maxChunks` chunks or as soon as its resident memory
 * exceeds `maxRssMib` between two chunks, so that its supervisor replaces it with a fresh process.
 * This bounds memory that grows outside the Java heap, which `-Xmx` cannot: in the first full run
 * the workers grew until the kernel's OOM killer killed them one by one and the hosts became
 * unreachable. Recycling does not change any outcome, since every run reloads SUMO with the same
 * seed and creates a fresh controller.
 *
 * @param args Command-line arguments: `--workerId=<id> --runId=<id>`, optionally `--maxChunks=<n>`
 *   (default [DEFAULT_MAX_CHUNKS_PER_WORKER]) and `--maxRssMib=<n>` (default
 *   [DEFAULT_MAX_WORKER_RSS_MIB]).
 */
fun main(args: Array<String>) {
  installParentDeathWatcher(args)
  LibsumoVersion.requireMatching()
  DbBootstrap.connect()

  val finalArgs =
      if (args.isEmpty() || args.all { it.isBlank() }) {
        arrayOf("--workerId=1", "--runId=${EvaluationRunsRepository.getLatest()?.id}")
      } else {
        args
      }

  val workerId = CliArgs.requireString(finalArgs, "workerId")
  val runId = CliArgs.requireInt(finalArgs, "runId")
  val maxChunks = CliArgs.optionalInt(finalArgs, "maxChunks") ?: DEFAULT_MAX_CHUNKS_PER_WORKER
  val maxRssMib =
      CliArgs.optionalString(finalArgs, "maxRssMib")?.toLong() ?: DEFAULT_MAX_WORKER_RSS_MIB

  var chunks = 0
  while (true) {
    val job =
        MutantScenarioChunkJobsRepository.claimNextChunkJob(runId = runId, workerId = workerId)
            ?: exitProcess(WorkerLifecycle.EXIT_QUEUE_EMPTY)

    checkNotNull(job.jobId) { "No chunk job found for runId=$runId and workerId=$workerId" }

    try {
      // ScenarioMutantOutcomeMetric reads raw tick data directly and never consults the TSC
      // instance, so a trivial TSC is passed here purely to drive the tick loop without paying
      // for monitor/condition-tree evaluation on every tick (see trivialTsc).
      val eval =
          TSCEvaluation(
              trivialTsc(),
              writePlots = false,
              writePlotDataCSV = false,
              writeSerializedResults = false,
              compareToPreviousRun = false)

      eval.registerPreTickEvaluationHooks(
          MinTicksPerTickSequenceHook(1),
          MaxSecondsEvaluationHook(maxSeconds = MAX_LENGTH_OF_SCENARIO_IN_SECONDS.toInt()))

      eval.registerMetricProviders(ScenarioMutantOutcomeMetric())

      val libsumoDynamicDataCollector = LibsumoDynamicDataCollector()
      val tickSequences = mutableListOf<TickSequence<TimeStep>>()
      val controllerErrors = mutableListOf<String>()
      val scenarios =
          ScenarioStartingConfigurationRepository.getBySequenceRange(job.seqFrom, job.seqTo)
      val expectedCount = job.seqTo - job.seqFrom + 1
      if (scenarios.size.toLong() != expectedCount) {
        val found = scenarios.mapNotNull { it.sequenceNumber }.toSet()
        val missing = (job.seqFrom..job.seqTo).filter { it !in found }
        System.err.println(
            "[$workerId] job ${job.jobId}: ${missing.size} of $expectedCount scenarios missing " +
                "(seq ${missing.joinToString()})")
      }
      // One lookup per chunk: every run of the chunk simulates the same mutant.
      val mutantNumber =
          checkNotNull(MutantsRepository.getById(job.mutantId)) { "Unknown mutant ${job.mutantId}" }
              .mutantNumber
      scenarios.forEach { scenario ->
        val runResult =
            libsumoDynamicDataCollector.runGeneratedScenario(
                runId = runId,
                scenario,
                job.mutantId,
                maxLengthOfScenarioInSeconds = MAX_LENGTH_OF_SCENARIO_IN_SECONDS,
                mutantNumber = mutantNumber)
        libsumoDynamicDataCollector.lastControllerError?.let {
          controllerErrors += "scenario=${scenario.id} mutant=${job.mutantId}: $it"
        }
        tickSequences.add(
            runResult.asTickSequence(
                scenario.id.toString(),
                bufferSize = BUFFER_SIZE,
                iterationOrder = TickSequence.IterationOrder.BACKWARD,
                iterationMode = TickSequence.IterationMode.END_FILLED))
      }
      eval.runEvaluation(tickSequences.asSequence())

      // Recorded on the job rather than per run: a throwing controller is not expected to happen at
      // all (nothing in the controller raises today), so it gets the one table that already holds a
      // chunk's error text instead of a table or column of its own. The job still counts as done —
      // only the throwing run itself was cut short, and its outcome row covers the ticks before the
      // throw.
      MutantScenarioChunkJobsRepository.recordControllerErrors(job.jobId, controllerErrors)

      MutantScenarioChunkJobsRepository.markDone(job.jobId)
    } catch (e: ExposedSQLException) {
      System.err.println("[$workerId] job failed: ${e.message}")
      requeueAfterFailure(job.jobId, e.stackTraceToString(), workerId)
    } catch (exception: SQLException) {
      System.err.println("[$workerId] job failed: ${exception.message}")
      requeueAfterFailure(job.jobId, exception.stackTraceToString(), workerId)
    } catch (@Suppress("TooGenericExceptionCaught") exception: Exception) {
      // Anything else a single chunk can raise (a libsumo error, a malformed scenario row) used to
      // propagate out of this loop and end the worker process, leaving its claimed job locked and
      // the remaining capacity of that process unused. The job is requeued like a database failure
      // instead (three attempts, then FAILED), so one bad chunk costs one chunk. Controller crashes
      // don't reach this handler: they are caught per tick and recorded in `controller_errors`
      // (see LibsumoDynamicDataCollector.runGeneratedScenario).
      System.err.println("[$workerId] job failed: ${exception.message}")
      requeueAfterFailure(job.jobId, exception.stackTraceToString(), workerId)
    }

    chunks++
    val rssMib = WorkerLifecycle.residentMemoryMib()
    if (chunks >= maxChunks || (rssMib != null && rssMib > maxRssMib)) {
      System.err.println(
          "[$workerId] retiring after $chunks chunk(s) at ${rssMib ?: "unknown"} MiB resident " +
              "memory (limits: $maxChunks chunks, $maxRssMib MiB).")
      exitProcess(WorkerLifecycle.EXIT_RECYCLE)
    }
  }
}

/**
 * Records the failed job's failure (by [jobId]) and requeues it (up to 3 attempts) for another
 * worker to pick up, then backs off with jitter before this worker's loop reclaims its next job.
 *
 * Both steps are defensive against the DB still being unavailable: if a transient connection issue
 * (e.g. a saturated PgBouncer under many parallel worker processes) caused the original failure,
 * [MutantScenarioChunkJobsRepository.markFailedOrRequeue] itself needs a DB connection and could
 * throw too — left uncaught, that would crash this whole worker process instead of letting it back
 * off and try again. The backoff (with random jitter, not a fixed delay) also matters on its own:
 * without it, a failed job goes straight back to `PENDING` with no delay, so the very next loop
 * iteration can reclaim and re-fail it immediately, turning a brief DB blip into a tight retry
 * storm that hammers the DB harder right when it's already struggling — jitter spreads many
 * workers' retries out instead of them all hammering PgBouncer in lockstep.
 *
 * @param jobId The failed job's id.
 * @param error Stack trace text to record against the job.
 * @param workerId This worker's id, for the log message if requeuing itself fails.
 */
private fun requeueAfterFailure(jobId: Long, error: String, workerId: String) {
  try {
    MutantScenarioChunkJobsRepository.markFailedOrRequeue(jobId, error, MAX_CHUNK_ATTEMPTS)
  } catch (e: SQLException) {
    System.err.println(
        "[$workerId] failed to record job failure (DB still unavailable?): ${e.message}")
  }
  Thread.sleep(2_000L + Random.nextLong(3_000L))
}

/**
 * Starts an evaluation worker process.
 *
 * @param workerId The ID of the worker.
 * @param evaluationRunId The ID of the evaluation run.
 * @param maxHeapMib Maximum Java heap of the worker in MiB.
 * @param maxChunks Chunks after which the worker retires itself.
 * @param maxRssMib Resident memory in MiB above which the worker retires itself.
 * @return The started process.
 */
fun startEvaluationWorkerProcess(
    workerId: String,
    evaluationRunId: Int,
    maxHeapMib: Int = ProcessHelpers.DEFAULT_MAX_HEAP_MIB,
    maxChunks: Int = DEFAULT_MAX_CHUNKS_PER_WORKER,
    maxRssMib: Long = DEFAULT_MAX_WORKER_RSS_MIB,
): Process =
    startJavaProcess(
        mainClass = "tools.aqua.stars.coverage.significance.workers.EvaluationWorkerKt",
        args =
            listOf(
                "--workerId=$workerId",
                "--runId=$evaluationRunId",
                "--maxChunks=$maxChunks",
                "--maxRssMib=$maxRssMib",
                "--parentPid=${ProcessHandle.current().pid()}",
            ),
        maxHeapMib = maxHeapMib)
