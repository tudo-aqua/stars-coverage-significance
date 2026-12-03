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

import tools.aqua.stars.core.tsc.TSC
import tools.aqua.stars.coverage.significance.db.DbBootstrap
import tools.aqua.stars.coverage.significance.db.dataclasses.TSCInstanceEntry
import tools.aqua.stars.coverage.significance.db.db
import tools.aqua.stars.coverage.significance.db.repositories.MutantsRepository
import tools.aqua.stars.coverage.significance.db.repositories.TSCInstancesRepository
import tools.aqua.stars.coverage.significance.db.repositories.TSCsRepository
import tools.aqua.stars.coverage.significance.db.seed.MutantGenerator
import tools.aqua.stars.coverage.significance.gridTrafficGenerator.DEFAULT_SEED_BATCH_SIZE
import tools.aqua.stars.coverage.significance.gridTrafficGenerator.GridTrafficScenarioGenerator
import tools.aqua.stars.coverage.significance.gridTrafficGenerator.printGridTrafficScenarioStatistics
import tools.aqua.stars.coverage.significance.gridTrafficGenerator.seedGridTrafficScenarios
import tools.aqua.stars.coverage.significance.tsc.tsc
import tools.aqua.stars.coverage.significance.tsc.tscWithStaticDistances
import tools.aqua.stars.coverage.significance.tsc.tscWithoutCriticalSituations
import tools.aqua.stars.coverage.significance.utils.CliArgs
import tools.aqua.stars.coverage.significance.utils.ConsoleProgress
import tools.aqua.stars.coverage.significance.utils.getJsonString
import tools.aqua.stars.coverage.significance.utils.toTSCEntry
import tools.aqua.stars.sumo.mutants.AutopilotMutants

/** Seeds the database with the TSC and mutants used in the project. */
val tscListToUseInProject = listOf(tsc(), tscWithStaticDistances(), tscWithoutCriticalSituations())

/**
 * Seed and precompute necessary data for coverage significance evaluation.
 *
 * @param args Scenario generator arguments (see [GridTrafficScenarioGenerator.fromArgs]), plus
 *   `--batchSize=<n>` (scenarios per insert transaction, default [DEFAULT_SEED_BATCH_SIZE]) and
 *   `--dryRun=true`, which only generates the scenarios and prints their statistics, without a
 *   database.
 */
fun main(args: Array<String>) {
  val generator = GridTrafficScenarioGenerator.fromArgs(args)
  if (CliArgs.optionalBoolean(args, "dryRun", default = false)) {
    printGridTrafficScenarioStatistics(generator)
    return
  }

  DbBootstrap.connectAndCreateSchema()

  // Add TSCs to db
  tscListToUseInProject.forEach { tsc ->
    val tscId = TSCsRepository.upsertAndGetId(entry = tsc.toTSCEntry())
    insertAllTSCInstance(tsc, tscId)
  }

  seedGridTrafficScenarios(
      generator, batchSize = CliArgs.optionalInt(args, "batchSize") ?: DEFAULT_SEED_BATCH_SIZE)

  // Seed mutants
  seedMutants(seedBaseLine = true, seedMutants = true)
}

/**
 * Seed all mutants and the baseline mutant into the database.
 *
 * @param seedBaseLine Whether to seed the baseline mutant.
 * @param seedMutants Whether to seed the mutants.
 * @param numberOfMutants The number of mutants to seed. If null, all mutants are seeded.
 */
private fun seedMutants(
    seedBaseLine: Boolean = true,
    seedMutants: Boolean = true,
    numberOfMutants: Int? = null
): List<Int> {
  println("Seeding mutants into the database...")
  val existing = MutantsRepository.getAllIds()
  // When all "MutantGenerator.expectedMutantCount " mutants exist and the number of mutants to seed
  // is not specified, return early.
  val expectedMutantCount = numberOfMutants ?: AutopilotMutants.byIndex.size
  if (existing.isNotEmpty() && existing.size == expectedMutantCount) {
    println("Database already seeded with $expectedMutantCount mutants.")
    return existing
  }

  println(
      "Expected mutant count: $expectedMutantCount. Existing mutants in database: ${existing.size}. Seeding mutants...")

  // A new number of mutants was specified. Therefore, clean previously generated mutants.
  MutantsRepository.cleanTable()

  val mutantIds = mutableListOf<Int>()

  // Seed mutants
  if (seedBaseLine) {
    mutantIds += MutantGenerator.seedBaseline()
  }
  if (seedMutants) {
    mutantIds += MutantGenerator.seed(numberOfMutants = numberOfMutants)
    //    mutantIds += MutantGenerator.seed(onlyInsertMutantsWithMutantNumber = listOf(19))
  }

  println("Finished seeding mutants. Total mutants in database: ${mutantIds.size}")
  return mutantIds
}

/**
 * Inserts all TSC instances into the database if they are not already present.
 *
 * @param tsc The TSC whose instances are to be inserted.
 * @param tscId The database ID of the TSC.
 */
private fun insertAllTSCInstance(tsc: TSC<*, *, *, *>, tscId: Int) = db {
  println("Checking existing TSCInstances in Db...")
  val existingEntries = TSCInstancesRepository.countByTSC(tscId)
  if (existingEntries == tsc.instanceCount.toLong()) {
    println("TSCInstances are already in Db.")
    return@db
  }
  println("TSCInstances not found in Db. Inserting...")
  val consoleProgress = ConsoleProgress(tsc.instanceCount.toInt())
  println("Inserting ${tsc.instanceCount} TSCInstances into Db.")
  tsc.possibleTSCInstances.forEach { tscInstance ->
    consoleProgress.step()
    TSCInstancesRepository.insertIfAbsentReturnId(
        TSCInstanceEntry(
            tscId = tscId,
            instanceJson = tscInstance.getJsonString(),
            humanReadableString = tscInstance.toString()))
  }
  println("Finished inserting TSCInstances.")
}
