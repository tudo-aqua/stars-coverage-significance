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

package tools.aqua.stars.coverage.significance.db.seed

import org.jetbrains.exposed.sql.max
import org.jetbrains.exposed.sql.transactions.transaction
import tools.aqua.stars.coverage.significance.db.dataclasses.MutantScenarioChunkJob
import tools.aqua.stars.coverage.significance.db.repositories.MutantScenarioChunkJobsRepository
import tools.aqua.stars.coverage.significance.db.tables.ScenarioStartingConfigurationTable

/** Seeds chunk jobs into the database. */
object ChunkJobSeeder {

  /**
   * Creates PENDING jobs for every mutant across the full scenario range, except for the sequence
   * numbers that [doneRanges] already cover for that mutant.
   *
   * @param runId Evaluation run ID (single global run).
   * @param mutantIds Mutant IDs to evaluate.
   * @param chunkSize Number of scenarios per chunk (e.g., 500, 1000, 2000).
   * @param scenarioCount Total number of scenarios available.
   * @param doneRanges Sequence ranges of finished jobs, by mutant ID.
   */
  fun seedChunks(
      runId: Int,
      mutantIds: List<Int>,
      chunkSize: Long,
      scenarioCount: Long,
      doneRanges: Map<Int, List<LongRange>> = emptyMap(),
  ) = transaction {
    require(chunkSize > 0) { "chunkSize must be > 0" }
    require(mutantIds.isNotEmpty()) { "mutantIds must not be empty" }

    // Find max sequence number
    var maxSeq =
        ScenarioStartingConfigurationTable.select(
                ScenarioStartingConfigurationTable.sequenceNumber.max())
            .firstOrNull()
            ?.get(ScenarioStartingConfigurationTable.sequenceNumber.max()) ?: 0L

    if (maxSeq <= 0L) {
      // Nothing to seed (no scenarios in DB)
      return@transaction
    }

    maxSeq = minOf(maxSeq, scenarioCount)

    val mutantScenarioChunkJobs =
        mutantIds.flatMap { mutantId ->
          openChunks(maxSeq, chunkSize, doneRanges[mutantId].orEmpty()).map { (from, to) ->
            MutantScenarioChunkJob(runId = runId, mutantId = mutantId, seqFrom = from, seqTo = to)
          }
        }

    println("Write ${mutantScenarioChunkJobs.size} chunk jobs to DB.")
    MutantScenarioChunkJobsRepository.batchInsert(mutantScenarioChunkJobs)
    println("Finished writing chunk jobs to DB.")
  }

  /**
   * Splits the sequence numbers `1..maxSequenceNumber` that no range of [doneRanges] covers into
   * chunks of at most [chunkSize] consecutive sequence numbers. A chunk never spans a done range.
   *
   * @param maxSequenceNumber Largest sequence number to cover.
   * @param chunkSize Maximum number of sequence numbers per chunk.
   * @param doneRanges Inclusive ranges that are already done, in any order, possibly overlapping.
   * @return The inclusive chunks `seqFrom to seqTo`, in ascending order.
   */
  fun openChunks(
      maxSequenceNumber: Long,
      chunkSize: Long,
      doneRanges: List<LongRange>,
  ): List<Pair<Long, Long>> = buildList {
    require(chunkSize > 0) { "chunkSize must be > 0" }
    var next = 1L
    fun addChunksUpTo(last: Long) {
      while (next <= last) {
        val to = minOf(next + chunkSize - 1, last)
        add(next to to)
        next = to + 1
      }
    }
    doneRanges
        .sortedBy { it.first }
        .forEach { done ->
          addChunksUpTo(minOf(done.first - 1, maxSequenceNumber))
          next = maxOf(next, done.last + 1)
        }
    addChunksUpTo(maxSequenceNumber)
  }
}
