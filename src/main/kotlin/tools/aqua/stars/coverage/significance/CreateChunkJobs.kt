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

import tools.aqua.stars.coverage.significance.db.DbBootstrap
import tools.aqua.stars.coverage.significance.db.dataclasses.EvaluationRunEntry
import tools.aqua.stars.coverage.significance.db.repositories.EvaluationRunsRepository
import tools.aqua.stars.coverage.significance.db.repositories.MutantScenarioChunkJobsRepository
import tools.aqua.stars.coverage.significance.db.repositories.MutantsRepository
import tools.aqua.stars.coverage.significance.db.repositories.ScenarioStartingConfigurationRepository
import tools.aqua.stars.coverage.significance.db.seed.ChunkJobSeeder
import tools.aqua.stars.coverage.significance.utils.CliArgs

/** Number of scenarios per chunk job. */
private const val CHUNK_SIZE = 200L

/**
 * Creates the chunk jobs for all mutants and scenarios.
 *
 * By default, the jobs are added to the latest evaluation run, which is created only if none
 * exists. Its [tools.aqua.stars.coverage.significance.db.dataclasses.JobStatus.DONE] jobs stay in
 * the table and every other job is removed. The run then gets jobs for the sequence numbers that no
 * done job of the same mutant covers, so scenarios seeded later, and jobs that did not finish, are
 * evaluated in the same run without repeating finished work.
 *
 * Stop the evaluation before running this: the jobs of running workers are removed as well.
 *
 * @param args `--skipEvaluated=false` clears the whole chunk job table and creates a new evaluation
 *   run, so every scenario is evaluated again (default `true`).
 */
fun main(args: Array<String>) {
  val skipEvaluated = CliArgs.optionalBoolean(args, "skipEvaluated", default = true)
  DbBootstrap.connectAndCreateSchema()

  val latestRunId = EvaluationRunsRepository.getLatest()?.id
  val evaluationRunId: Int
  val doneRanges: Map<Int, List<LongRange>>
  if (skipEvaluated && latestRunId != null) {
    evaluationRunId = latestRunId
    println("Continuing evaluation run: $evaluationRunId")
    println("Removed ${MutantScenarioChunkJobsRepository.deleteUnfinished()} unfinished job(s).")
    doneRanges = MutantScenarioChunkJobsRepository.getDoneRangesByMutant(evaluationRunId)
    println("Kept ${doneRanges.values.sumOf { it.size }} done job(s).")
  } else {
    MutantScenarioChunkJobsRepository.clearTable()
    println("Cleared the chunk job table.")
    evaluationRunId = EvaluationRunsRepository.insertAndGetId(EvaluationRunEntry())
    println("Created evaluation run: $evaluationRunId")
    doneRanges = emptyMap()
  }

  val mutantIds = MutantsRepository.getAllIds()

  println("Seeding chunk jobs...")
  ChunkJobSeeder.seedChunks(
      runId = evaluationRunId,
      mutantIds = mutantIds,
      chunkSize = CHUNK_SIZE,
      scenarioCount = ScenarioStartingConfigurationRepository.getMaxSequenceNumber(),
      doneRanges = doneRanges)
  // The progress monitor measures the throughput from here on.
  EvaluationRunsRepository.markChunkJobsCreated(evaluationRunId)
}
