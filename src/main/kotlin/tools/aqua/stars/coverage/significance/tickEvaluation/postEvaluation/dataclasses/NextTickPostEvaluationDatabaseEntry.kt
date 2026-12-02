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

package tools.aqua.stars.coverage.significance.tickEvaluation.postEvaluation.dataclasses

import tools.aqua.stars.coverage.significance.postEvaluation.dataclasses.DecisionTreeLeafId
import tools.aqua.stars.coverage.significance.postEvaluation.dataclasses.StartingScenarioId
import tools.aqua.stars.coverage.significance.tickEvaluation.db.tables.MetricFailedMonitorsTable

/**
 * Minimal projection of a [MetricFailedMonitorsTable] row used for sampling.
 *
 * @property leafNodeId Decision-tree leaf node assigned to this tick (null if not yet annotated).
 * @property mutantId ID of the mutant evaluated in this tick.
 * @property nextTickG0Failed Whether the G0 accident monitor failed in the following tick (null for
 *   the last tick of a run).
 * @property tscInstanceId Current TSC instance active during this tick.
 * @property scenarioConfigId ID of the scenario starting configuration this tick belongs to.
 */
data class NextTickPostEvaluationDatabaseEntry(
    val leafNodeId: DecisionTreeLeafId?,
    val mutantId: Int,
    val nextTickG0Failed: Boolean?,
    val tscInstanceId: Int,
    val scenarioConfigId: StartingScenarioId,
)
