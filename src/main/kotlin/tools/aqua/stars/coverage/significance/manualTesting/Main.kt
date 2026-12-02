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

package tools.aqua.stars.coverage.significance.manualTesting

import tools.aqua.stars.core.evaluation.TSCEvaluation
import tools.aqua.stars.core.evaluation.TickSequence
import tools.aqua.stars.core.evaluation.TickSequence.Companion.asTickSequence
import tools.aqua.stars.core.hooks.defaulthooks.MinTicksPerTickSequenceHook
import tools.aqua.stars.core.metrics.evaluation.TotalTickDifferenceMetric
import tools.aqua.stars.coverage.significance.BUFFER_SIZE
import tools.aqua.stars.coverage.significance.MAX_LENGTH_OF_SCENARIO_IN_SECONDS
import tools.aqua.stars.coverage.significance.db.DbBootstrap
import tools.aqua.stars.coverage.significance.db.repositories.MutantsRepository
import tools.aqua.stars.coverage.significance.db.repositories.ScenarioStartingConfigurationRepository
import tools.aqua.stars.coverage.significance.hooks.MaxSecondsEvaluationHook
import tools.aqua.stars.coverage.significance.tickEvaluation.metrics.FailedMonitorsMetric
import tools.aqua.stars.coverage.significance.tsc.tsc
import tools.aqua.stars.coverage.significance.utils.TSCTikzRenderer
import tools.aqua.stars.data.sumo.dataclasses.dynamicData.TickDifferenceMilliseconds
import tools.aqua.stars.data.sumo.dataclasses.dynamicData.TickUnitMilliseconds
import tools.aqua.stars.data.sumo.dataclasses.dynamicData.TimeStep
import tools.aqua.stars.data.sumo.dataclasses.dynamicData.Vehicle
import tools.aqua.stars.data.sumo.libSumo.LibsumoDynamicDataCollector

/**
 * This is a manual testing utility to run a single scenario and collect the dynamic data using
 * libsumo, then evaluate it using the TSCEvaluation. It can be used to quickly test changes to the
 * evaluation logic or metrics without running the entire evaluation pipeline.
 *
 * Uses the exact same [LibsumoDynamicDataCollector] as `RunEvaluation.kt`'s worker path (see
 * `evaluationWorker.kt`) — same network/vType files, same vehicle-placement sequence, same
 * mutant-control loop — so a tick replayed here matches what's recorded in the database. This used
 * to run through a separate `LibsumoMutantDataCollector` copy in this package that had quietly
 * drifted from the production implementation (most importantly, it was missing the
 * `vehicle.setSpeed()` re-application after `vehicle.moveTo()` that `forcePlaceVehicles` does, and
 * it loaded a stray `sumoData/fcdReplay/fcdReplay.add.xml` with an extra `has.driverstate.device`
 * param on the ego vType that the production `sumoData/experiment/vTypes.add.xml` doesn't have) —
 * both are exactly the kind of divergence a single shared implementation can't develop.
 */
fun main() {
  val tscTTC = tsc()
  val tscTikz = TSCTikzRenderer.render(tscTTC)

  DbBootstrap.connect()
  val libsumoDynamicDataCollector = LibsumoDynamicDataCollector()

  val runId = 1
  val mutantIds =
      setOf(
          56, // replace with actual mutant ID from DB
          //          2,
          //          3,
      )
  //
  //  val scenarioIds = db {
  //    MetricFailedMonitorsRepository.getAll()
  //        .orderBy(MetricFailedMonitorsTable.monitorG0Failed, SortOrder.DESC)
  //        .orderBy(MetricFailedMonitorsTable.startingScenarioConfiguration, SortOrder.ASC)
  //        .limit(100)
  //        .map { it[MetricFailedMonitorsTable.startingScenarioConfiguration].value }
  //        .distinct()
  //        .toMutableList()
  //  }
  //  scenarioIds += 1 // replace with actual scenario ID from DB

  val scenarioIds = setOf(145901) // replace with actual scenario ID from DB

  val tickSequences = mutableListOf<TickSequence<TimeStep>>()

  mutantIds.forEach { mutantId ->
    checkNotNull(MutantsRepository.getById(mutantId)) {
      "Mutant with id $mutantId not found in database. Please make sure to insert a mutant with this id before running the manual testing main function."
    }

    scenarioIds.forEach { scenarioId ->
      val scenario = ScenarioStartingConfigurationRepository.getById(scenarioId)
      checkNotNull(scenario) {
        "Scenario with id $scenarioId not found in database. Please make sure to insert a scenario with this id before running the manual testing main function."
      }

      //    val manualScenario =
      //        GeneratedScenario(
      //                spawns =
      //                    listOf(
      //                        Spawn(
      //                            row = MIDDLE_ROW,
      //                            lane = RIGHT_LANE,
      //                            positionMeters = 100.0f,
      //                            type = GridVehicleType.EGO),
      //                        Spawn(
      //                            row = MIDDLE_ROW,
      //                            lane = CENTER_LANE,
      //                            positionMeters = 100.0f,
      //                            type = GridVehicleType.CALM),
      //                        Spawn(
      //                            row = TOP_ROW,
      //                            lane = RIGHT_LANE,
      //                            positionMeters = 130.0f,
      //                            type = GridVehicleType.CALM),
      //                    ))
      //            .toScenarioStartingConfigurationEntry(id = 0)

      val libSumoTicks =
          libsumoDynamicDataCollector.runGeneratedScenario(
              runId = runId, scenario = scenario, mutantId = mutantId, writeFCDReplayFile = true)
      val ticksUntilFirstAccident = libSumoTicks.takeUntilFirstAccident()

      tickSequences.add(
          ticksUntilFirstAccident.asTickSequence(
              scenarioId.toString(),
              bufferSize = BUFFER_SIZE,
              iterationOrder = TickSequence.IterationOrder.BACKWARD,
              iterationMode = TickSequence.IterationMode.END_FILLED))
    }
  }

  println(
      """
    Inside /sumoData/fcdReplay:
    python fcdReplay.py -k fcdReplay.sumocfg -f fcdReplay.fcd.xml
  """
          .trimIndent())

  val staticTsc = tsc()

  val eval =
      TSCEvaluation(
          staticTsc,
          writePlots = false,
          writePlotDataCSV = false,
          writeSerializedResults = false,
          compareToPreviousRun = false)

  eval.clearHooks()
  eval.registerPreTickEvaluationHooks(
      MinTicksPerTickSequenceHook(2),
      MaxSecondsEvaluationHook(maxSeconds = MAX_LENGTH_OF_SCENARIO_IN_SECONDS.toInt()))

  val totalTickDifferenceMetric =
      TotalTickDifferenceMetric<
          Vehicle, TimeStep, TickUnitMilliseconds, TickDifferenceMilliseconds>()

  //  val failedMonitorsMetric =
  //      FailedMonitorsPerTickMetric(
  //          writeToDb = false, writeVehicleStateImages = true, writeVehicleStateVideo = true)

  val failedMonitorsMetric = FailedMonitorsMetric(writeToDb = false)

  eval.registerMetricProviders(failedMonitorsMetric, totalTickDifferenceMetric)

  eval.runEvaluation(tickSequences.asSequence())
}

private fun List<TimeStep>.takeUntilFirstAccident(): List<TimeStep> {
  val firstAccidentIndex = indexOfFirst { it.collisionsInTick.isNotEmpty() }
  return if (firstAccidentIndex == -1) this else take(firstAccidentIndex + 1)
}
