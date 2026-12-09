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

package tools.aqua.stars.coverage.significance.db.tables

import org.jetbrains.exposed.sql.ReferenceOption
import org.jetbrains.exposed.sql.Table

/**
 * Leaf of a [ScenarioTreeRunsTable] tree for every starting scenario (`docs/test-bed-plan.md`, step
 * C): one row per (run, scenario), including the scenarios removed from the oracle's pool.
 *
 * @property runId Run in [ScenarioTreeRunsTable].
 * @property scenarioConfigId Id in [ScenarioStartingConfigurationTable].
 * @property leafNodeId LightGBM leaf index (`pred_leaf`) of the scenario.
 */
object ScenarioLeafAssignmentsTable : Table("scenario_leaf_assignments") {
  val runId = reference("run_id", ScenarioTreeRunsTable, onDelete = ReferenceOption.CASCADE)
  val scenarioConfigId = integer("scenario_config_id")
  val leafNodeId = integer("leaf_node_id")

  override val primaryKey = PrimaryKey(runId, scenarioConfigId)
}
