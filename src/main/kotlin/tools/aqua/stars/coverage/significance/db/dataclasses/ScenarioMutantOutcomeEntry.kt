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

package tools.aqua.stars.coverage.significance.db.dataclasses

/**
 * One row of [tools.aqua.stars.coverage.significance.db.tables.ScenarioMutantOutcomesTable], as
 * written directly by [tools.aqua.stars.coverage.significance.metrics.ScenarioMutantOutcomeMetric].
 *
 * The table's real key is `(scenarioConfigId, mutantId)`, so this entry has no surrogate id.
 */
data class ScenarioMutantOutcomeEntry(
    val scenarioConfigId: Int,
    val mutantId: Int,
    val accidentAny: Boolean,
    val firstAccidentTick: Long?,
    val minFrontTtc: Float?,
    val minFrontTg: Float?,
    val minRearTtc: Float?,
    val minRearTg: Float?,
    val minRearTtcAfterLc: Float?,
    val minRearTgAfterLc: Float?,
    val minFrontLeftTtc: Float?,
    val minFrontLeftTg: Float?,
    val minFrontRightTtc: Float?,
    val minFrontRightTg: Float?,
    val minRearLeftTtc: Float?,
    val minRearLeftTg: Float?,
    val minRearRightTtc: Float?,
    val minRearRightTg: Float?,
    val minLcTargetGap: Float?,
    val minLcTargetTg: Float?,
    val minLcFarGap: Float?,
    val minLcFarTg: Float?,
    val minLcFarSignalGap: Float?,
    val minCutInSignalGap: Float?,
    val minCutInSignalTg: Float?,
    val nLaneChanges: Long,
    val nOtherLaneChanges: Long,
    val nTicks: Long,
    val nRuns: Long,
    val lcWindowTicks: Int,
)
