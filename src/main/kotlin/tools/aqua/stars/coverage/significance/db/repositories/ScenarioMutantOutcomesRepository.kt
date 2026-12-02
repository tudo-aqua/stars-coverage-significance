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

import org.jetbrains.exposed.sql.upsert
import tools.aqua.stars.coverage.significance.db.dataclasses.ScenarioMutantOutcomeEntry
import tools.aqua.stars.coverage.significance.db.db
import tools.aqua.stars.coverage.significance.db.tables.ScenarioMutantOutcomesTable

/** Repository for [ScenarioMutantOutcomesTable]. */
object ScenarioMutantOutcomesRepository {

  /**
   * Writes [entry], replacing any existing row for the same `(scenarioConfigId, mutantId)`.
   *
   * A plain overwrite, not an additive merge: a chunk-job retry re-runs its whole scenario range
   * from scratch, so the retry's row must replace a stale/partial earlier attempt rather than being
   * combined with it.
   *
   * @param entry The outcome to write.
   */
  fun upsert(entry: ScenarioMutantOutcomeEntry): Unit = db {
    ScenarioMutantOutcomesTable.upsert(
        keys =
            arrayOf(
                ScenarioMutantOutcomesTable.scenarioConfigId,
                ScenarioMutantOutcomesTable.mutantId)) { st ->
          st[scenarioConfigId] = entry.scenarioConfigId
          st[mutantId] = entry.mutantId
          st[accidentAny] = entry.accidentAny
          st[firstAccidentTick] = entry.firstAccidentTick
          st[minFrontTtc] = entry.minFrontTtc
          st[minFrontTg] = entry.minFrontTg
          st[minRearTtc] = entry.minRearTtc
          st[minRearTg] = entry.minRearTg
          st[minRearTtcAfterLc] = entry.minRearTtcAfterLc
          st[minRearTgAfterLc] = entry.minRearTgAfterLc
          st[minFrontLeftTtc] = entry.minFrontLeftTtc
          st[minFrontLeftTg] = entry.minFrontLeftTg
          st[minFrontRightTtc] = entry.minFrontRightTtc
          st[minFrontRightTg] = entry.minFrontRightTg
          st[minRearLeftTtc] = entry.minRearLeftTtc
          st[minRearLeftTg] = entry.minRearLeftTg
          st[minRearRightTtc] = entry.minRearRightTtc
          st[minRearRightTg] = entry.minRearRightTg
          st[nLaneChanges] = entry.nLaneChanges
          st[nTicks] = entry.nTicks
          st[nRuns] = entry.nRuns
          st[lcWindowTicks] = entry.lcWindowTicks
        }
  }
}
