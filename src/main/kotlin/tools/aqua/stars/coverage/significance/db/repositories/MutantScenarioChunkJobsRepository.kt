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

package tools.aqua.stars.coverage.significance.db.repositories

import java.time.Instant
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.SqlExpressionBuilder.neq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.plus
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.vendors.ForUpdateOption
import tools.aqua.stars.coverage.significance.db.dataclasses.ChunkJobsProgress
import tools.aqua.stars.coverage.significance.db.dataclasses.JobStatus
import tools.aqua.stars.coverage.significance.db.dataclasses.MutantScenarioChunkJob
import tools.aqua.stars.coverage.significance.db.tables.MutantScenarioChunkJobsTable
import tools.aqua.stars.coverage.significance.db.tables.MutantScenarioChunkJobsTable.attempts
import tools.aqua.stars.coverage.significance.db.tables.MutantScenarioChunkJobsTable.mutant
import tools.aqua.stars.coverage.significance.db.tables.MutantScenarioChunkJobsTable.seqFrom
import tools.aqua.stars.coverage.significance.db.tables.MutantScenarioChunkJobsTable.seqTo
import tools.aqua.stars.coverage.significance.db.tables.MutantScenarioChunkJobsTable.status

/** Repository for managing chunk jobs related to mutant scenario runs. */
object MutantScenarioChunkJobsRepository {

  /** Characters of a job's `errorText` kept; the same cap [markFailedOrRequeue] applies. */
  private const val MAX_ERROR_TEXT_CHARS = 10_000

  /** Rows fetched per round trip by [getDoneRangesByMutant], so the result is streamed. */
  private const val DONE_RANGES_FETCH_SIZE = 100_000

  /** Removes all entries from the database. */
  fun clearTable() = transaction { MutantScenarioChunkJobsTable.deleteAll() }

  /**
   * Removes every job that is not [JobStatus.DONE], of every run.
   *
   * @return The number of removed jobs.
   */
  fun deleteUnfinished(): Int = transaction {
    MutantScenarioChunkJobsTable.deleteWhere { status neq JobStatus.DONE }
  }

  /**
   * Returns the sequence ranges of the [JobStatus.DONE] jobs of [runId], by mutant ID.
   *
   * @param runId The run whose done jobs to return.
   * @return The inclusive ranges `seqFrom..seqTo` by mutant ID, unsorted.
   */
  fun getDoneRangesByMutant(runId: Int): Map<Int, List<LongRange>> = transaction {
    val rangesByMutant = mutableMapOf<Int, MutableList<LongRange>>()
    MutantScenarioChunkJobsTable.select(mutant, seqFrom, seqTo)
        .where { (MutantScenarioChunkJobsTable.run eq runId) and (status eq JobStatus.DONE) }
        .fetchSize(DONE_RANGES_FETCH_SIZE)
        .forEach { row ->
          rangesByMutant.getOrPut(row[mutant].value) { mutableListOf() } += row[seqFrom]..row[seqTo]
        }
    rangesByMutant
  }

  /**
   * Inserts a list of chunk jobs into the database.
   *
   * @param mutantScenarioChunkJobs List of chunk jobs to insert.
   */
  fun batchInsert(mutantScenarioChunkJobs: List<MutantScenarioChunkJob>) = transaction {
    MutantScenarioChunkJobsTable.batchInsert(mutantScenarioChunkJobs) { chunkJob ->
      this[MutantScenarioChunkJobsTable.run] = chunkJob.runId
      this[mutant] = chunkJob.mutantId
      this[seqFrom] = chunkJob.seqFrom
      this[seqTo] = chunkJob.seqTo
      this[status] = chunkJob.status
      this[attempts] = chunkJob.attempts
    }
  }

  /**
   * Retrieves the progress of chunk jobs for a given run ID.
   *
   * The counts cover all jobs of the run. If [since] is given, the throughput fields
   * ([ChunkJobsProgress.firstStartedAt] and [ChunkJobsProgress.completedSinceFirstStartedAt]) only
   * cover the jobs started and finished since then, so jobs kept from an earlier `createChunkJobs`
   * and the pause before it do not distort the estimate.
   *
   * @param runId The id of the run to get progress for.
   * @param since Start of the throughput measurement, or `null` for all jobs of the run.
   * @return A [ChunkJobsProgress] object containing the progress details.
   */
  fun getProgress(runId: Int, since: Instant? = null): ChunkJobsProgress = transaction {
    val cnt = MutantScenarioChunkJobsTable.id.count()

    // Returns rows: (status, count)
    val byStatus =
        MutantScenarioChunkJobsTable.select(status, cnt)
            .where { MutantScenarioChunkJobsTable.run eq runId }
            .groupBy(status)
            .associate { row -> row[status] to row[cnt] }

    val pending = byStatus[JobStatus.PENDING] ?: 0L
    val running = byStatus[JobStatus.RUNNING] ?: 0L
    val done = byStatus[JobStatus.DONE] ?: 0L
    val failed = byStatus[JobStatus.FAILED] ?: 0L
    val total = pending + running + done + failed

    val minStartedAt = MutantScenarioChunkJobsTable.startedAt.min()
    val firstStartedAt =
        MutantScenarioChunkJobsTable.select(minStartedAt)
            .where {
              (MutantScenarioChunkJobsTable.run eq runId) and
                  (since?.let { MutantScenarioChunkJobsTable.startedAt greaterEq it } ?: Op.TRUE)
            }
            .firstOrNull()
            ?.get(minStartedAt)

    val completedSinceFirstStartedAt =
        if (since == null) {
          done + failed
        } else {
          MutantScenarioChunkJobsTable.select(cnt)
              .where {
                (MutantScenarioChunkJobsTable.run eq runId) and
                    (status inList listOf(JobStatus.DONE, JobStatus.FAILED)) and
                    (MutantScenarioChunkJobsTable.finishedAt greaterEq since)
              }
              .single()[cnt]
        }

    ChunkJobsProgress(
        total = total,
        pending = pending,
        running = running,
        done = done,
        failed = failed,
        firstStartedAt = firstStartedAt,
        completedSinceFirstStartedAt = completedSinceFirstStartedAt,
    )
  }

  /**
   * Claims the next available chunk job for processing.
   *
   * @param runId The id of the run to claim a job from.
   * @param workerId The identifier of the worker claiming the job.
   * @return The claimed [MutantScenarioChunkJob] or null if no pending jobs
   */
  fun claimNextChunkJob(runId: Int, workerId: String): MutantScenarioChunkJob? = transaction {
    val row =
        MutantScenarioChunkJobsTable.select(
                MutantScenarioChunkJobsTable.id,
                MutantScenarioChunkJobsTable.run,
                mutant,
                seqFrom,
                seqTo)
            .where { (MutantScenarioChunkJobsTable.run eq runId) and (status eq JobStatus.PENDING) }
            .orderBy(MutantScenarioChunkJobsTable.id to SortOrder.ASC)
            .limit(1)
            .forUpdate(
                ForUpdateOption.PostgreSQL.ForUpdate(
                    ForUpdateOption.PostgreSQL.MODE.SKIP_LOCKED, MutantScenarioChunkJobsTable))
            .firstOrNull() ?: return@transaction null

    val jobId = row[MutantScenarioChunkJobsTable.id].value
    val now = Instant.now()

    MutantScenarioChunkJobsTable.update({ MutantScenarioChunkJobsTable.id eq jobId }) {
      it[status] = JobStatus.RUNNING
      it[attempts] = attempts + 1
      it[lockedBy] = workerId
      it[lockedAt] = now
      it[startedAt] = now
      // errorText is intentionally left untouched here: markFailedOrRequeue appends to it, so
      // clearing it on claim would erase every earlier attempt's error right before the next one
      // could be appended.
    }

    MutantScenarioChunkJob(
        jobId = jobId,
        runId = row[MutantScenarioChunkJobsTable.run].value,
        mutantId = row[mutant].value,
        seqFrom = row[seqFrom],
        seqTo = row[seqTo],
    )
  }

  /**
   * Marks the specified chunk job as done.
   *
   * @param jobId The ID of the job to mark as done.
   */
  fun markDone(jobId: Long) = transaction {
    MutantScenarioChunkJobsTable.update({ MutantScenarioChunkJobsTable.id eq jobId }) {
      it[status] = JobStatus.DONE
      it[finishedAt] = Instant.now()
      it[lockedAt] = null
      it[lockedBy] = null
    }
  }

  /**
   * Appends controller errors of a chunk's runs to the job's `errorText`, leaving its status alone.
   *
   * A controller that throws (see
   * [tools.aqua.stars.data.sumo.libSumo.LibsumoDynamicDataCollector.lastControllerError]) costs
   * exactly its own run, not the chunk: the remaining scenarios are still simulated and stored, so
   * the job is not failed or requeued. Reusing `errorText` keeps this in the one table that already
   * records what went wrong in a chunk, instead of adding a table or a column for an event that is
   * not expected to occur at all.
   *
   * @param jobId The job whose runs hit controller errors.
   * @param errors One entry per failing run.
   */
  fun recordControllerErrors(jobId: Long, errors: List<String>) = transaction {
    if (errors.isEmpty()) return@transaction

    val previousErrorText =
        MutantScenarioChunkJobsTable.select(MutantScenarioChunkJobsTable.errorText)
            .where { MutantScenarioChunkJobsTable.id eq jobId }
            .forUpdate()
            .singleOrNull()
            ?.get(MutantScenarioChunkJobsTable.errorText)

    val appendedErrorText = buildString {
      if (previousErrorText != null) {
        append(previousErrorText)
        append("\n\n")
      }
      append("--- Controller errors (${errors.size} run(s), job completed) ---\n")
      append(errors.joinToString("\n\n"))
    }

    MutantScenarioChunkJobsTable.update({ MutantScenarioChunkJobsTable.id eq jobId }) {
      it[errorText] = appendedErrorText.take(MAX_ERROR_TEXT_CHARS)
    }
  }

  /**
   * Marks the specified chunk job as failed or requeues it based on the number of attempts.
   *
   * The error is appended to any existing `errorText` (prefixed with the attempt number) rather
   * than replacing it, so the failure history of every attempt survives across retries instead of
   * only the most recent one being visible.
   *
   * @param jobId The ID of the job to mark as failed or requeue.
   * @param error The error message associated with the failure.
   * @param maxAttempts The maximum number of attempts before marking as failed.
   */
  fun markFailedOrRequeue(jobId: Long, error: String, maxAttempts: Int) = transaction {
    val row =
        MutantScenarioChunkJobsTable.select(attempts, MutantScenarioChunkJobsTable.errorText)
            .where { MutantScenarioChunkJobsTable.id eq jobId }
            .forUpdate()
            .singleOrNull()
    val appendedErrorText =
        appendAttemptError(
            row?.get(MutantScenarioChunkJobsTable.errorText), row?.get(attempts) ?: 0, error)

    // Retry path: only if attempts < maxAttempts
    val retried =
        MutantScenarioChunkJobsTable.update({
          (MutantScenarioChunkJobsTable.id eq jobId) and (attempts less maxAttempts)
        }) {
          it[status] = JobStatus.PENDING
          it[errorText] = appendedErrorText
          it[lockedBy] = null
          it[lockedAt] = null
          // Do not set finishedAt on retry
        }

    if (retried == 0) {
      // Final fail path
      MutantScenarioChunkJobsTable.update({ MutantScenarioChunkJobsTable.id eq jobId }) {
        it[status] = JobStatus.FAILED
        it[errorText] = appendedErrorText
        it[lockedBy] = null
        it[lockedAt] = null
        it[finishedAt] = Instant.now()
      }
    }
  }

  /**
   * Returns the jobs of a worker that is gone to the queue: every `RUNNING` job of [runId] claimed
   * before [claimedBefore] goes back to `PENDING`, or to `FAILED` once it has used [maxAttempts].
   *
   * A worker killed mid-chunk (by the OOM killer, a native crash in libsumo, or a lost host) never
   * reaches [markDone] or [markFailedOrRequeue], so without this its job would stay `RUNNING`
   * forever. The stale rows are locked with `SKIP LOCKED` before they are changed, so supervisors
   * on several hosts can run this concurrently. A worker that is merely slow and finishes after its
   * job was requeued is harmless: its outcomes are upserts, which the rerun overwrites.
   *
   * @param runId The run whose jobs to check.
   * @param claimedBefore Jobs claimed before this instant count as stale.
   * @param maxAttempts Attempts after which a stale job fails instead of being requeued.
   * @return The number of requeued and the number of failed jobs.
   */
  fun requeueStaleJobs(runId: Int, claimedBefore: Instant, maxAttempts: Int): Pair<Int, Int> =
      transaction {
        val stale =
            MutantScenarioChunkJobsTable.select(
                    MutantScenarioChunkJobsTable.id,
                    attempts,
                    MutantScenarioChunkJobsTable.lockedBy,
                    MutantScenarioChunkJobsTable.lockedAt,
                    MutantScenarioChunkJobsTable.errorText)
                .where {
                  (MutantScenarioChunkJobsTable.run eq runId) and
                      (status eq JobStatus.RUNNING) and
                      (MutantScenarioChunkJobsTable.lockedAt less claimedBefore)
                }
                .forUpdate(
                    ForUpdateOption.PostgreSQL.ForUpdate(
                        ForUpdateOption.PostgreSQL.MODE.SKIP_LOCKED, MutantScenarioChunkJobsTable))
                .toList()

        var failed = 0
        stale.forEach { row ->
          val attempt = row[attempts]
          val requeue = attempt < maxAttempts
          if (!requeue) failed++
          val error =
              "Worker ${row[MutantScenarioChunkJobsTable.lockedBy]} claimed the job at " +
                  "${row[MutantScenarioChunkJobsTable.lockedAt]} and never finished it."
          MutantScenarioChunkJobsTable.update({
            MutantScenarioChunkJobsTable.id eq row[MutantScenarioChunkJobsTable.id]
          }) {
            it[status] = if (requeue) JobStatus.PENDING else JobStatus.FAILED
            it[errorText] =
                appendAttemptError(row[MutantScenarioChunkJobsTable.errorText], attempt, error)
            it[lockedBy] = null
            it[lockedAt] = null
            if (!requeue) it[finishedAt] = Instant.now()
          }
        }
        (stale.size - failed) to failed
      }

  /** Appends [error] (capped), headed by its [attempt], to [previousErrorText]. */
  private fun appendAttemptError(previousErrorText: String?, attempt: Int, error: String) =
      buildString {
        if (previousErrorText != null) {
          append(previousErrorText)
          append("\n\n")
        }
        append("--- Attempt $attempt ---\n")
        append(error.take(MAX_ERROR_TEXT_CHARS))
      }
}
