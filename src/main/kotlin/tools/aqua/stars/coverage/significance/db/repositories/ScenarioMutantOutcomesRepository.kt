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

import org.jetbrains.exposed.sql.batchUpsert
import tools.aqua.stars.coverage.significance.db.dataclasses.ScenarioMutantOutcomeEntry
import tools.aqua.stars.coverage.significance.db.db
import tools.aqua.stars.coverage.significance.db.tables.ScenarioMutantOutcomesTable

/** Repository for [ScenarioMutantOutcomesTable]. */
object ScenarioMutantOutcomesRepository {

  /**
   * Writes [entries] in one transaction, replacing any existing row for the same
   * `(scenarioConfigId, mutantId)`.
   *
   * A plain overwrite, not an additive merge: a chunk-job retry re-runs its whole scenario range
   * from scratch, so the retry's row must replace a stale/partial earlier attempt rather than being
   * combined with it. One transaction per call (a whole chunk) instead of one per row keeps the
   * commit count, and with it the WAL flushes, at one per chunk.
   *
   * @param entries The outcomes to write.
   */
  fun upsertAll(entries: Collection<ScenarioMutantOutcomeEntry>) {
    if (entries.isEmpty()) return
    db {
      ScenarioMutantOutcomesTable.batchUpsert(
          entries,
          ScenarioMutantOutcomesTable.scenarioConfigId,
          ScenarioMutantOutcomesTable.mutantId,
          shouldReturnGeneratedValues = false) { entry ->
            this[ScenarioMutantOutcomesTable.scenarioConfigId] = entry.scenarioConfigId
            this[ScenarioMutantOutcomesTable.mutantId] = entry.mutantId
            this[ScenarioMutantOutcomesTable.accidentAny] = entry.accidentAny
            this[ScenarioMutantOutcomesTable.firstAccidentTick] = entry.firstAccidentTick
            this[ScenarioMutantOutcomesTable.minFrontTtc] = entry.minFrontTtc
            this[ScenarioMutantOutcomesTable.minFrontTg] = entry.minFrontTg
            this[ScenarioMutantOutcomesTable.minRearTtc] = entry.minRearTtc
            this[ScenarioMutantOutcomesTable.minRearTg] = entry.minRearTg
            this[ScenarioMutantOutcomesTable.minRearTtcAfterLc] = entry.minRearTtcAfterLc
            this[ScenarioMutantOutcomesTable.minRearTgAfterLc] = entry.minRearTgAfterLc
            this[ScenarioMutantOutcomesTable.minFrontLeftTtc] = entry.minFrontLeftTtc
            this[ScenarioMutantOutcomesTable.minFrontLeftTg] = entry.minFrontLeftTg
            this[ScenarioMutantOutcomesTable.minFrontRightTtc] = entry.minFrontRightTtc
            this[ScenarioMutantOutcomesTable.minFrontRightTg] = entry.minFrontRightTg
            this[ScenarioMutantOutcomesTable.minRearLeftTtc] = entry.minRearLeftTtc
            this[ScenarioMutantOutcomesTable.minRearLeftTg] = entry.minRearLeftTg
            this[ScenarioMutantOutcomesTable.minRearRightTtc] = entry.minRearRightTtc
            this[ScenarioMutantOutcomesTable.minRearRightTg] = entry.minRearRightTg
            this[ScenarioMutantOutcomesTable.minLcTargetGap] = entry.minLcTargetGap
            this[ScenarioMutantOutcomesTable.minLcTargetTg] = entry.minLcTargetTg
            this[ScenarioMutantOutcomesTable.minLcFarGap] = entry.minLcFarGap
            this[ScenarioMutantOutcomesTable.minLcFarTg] = entry.minLcFarTg
            this[ScenarioMutantOutcomesTable.minLcFarSignalGap] = entry.minLcFarSignalGap
            this[ScenarioMutantOutcomesTable.minCutInSignalGap] = entry.minCutInSignalGap
            this[ScenarioMutantOutcomesTable.minCutInSignalTg] = entry.minCutInSignalTg
            this[ScenarioMutantOutcomesTable.nLaneChanges] = entry.nLaneChanges
            this[ScenarioMutantOutcomesTable.nOtherLaneChanges] = entry.nOtherLaneChanges
            this[ScenarioMutantOutcomesTable.nTicks] = entry.nTicks
            this[ScenarioMutantOutcomesTable.nRuns] = entry.nRuns
            this[ScenarioMutantOutcomesTable.lcWindowTicks] = entry.lcWindowTicks
          }
    }
  }
}
