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
 * Role of every controller in a [ScenarioTreeRunsTable] run, after the cleaning of
 * `docs/test-bed-plan.md` step A.3.
 *
 * @property runId Run in [ScenarioTreeRunsTable].
 * @property mutantId Id in [MutantsTable].
 * @property role One of `train`, `score`, `train_score` (both, as in the full run), `duplicate`
 *   (same kill column as the representative of its [killGroup]), `never_kills` or `baseline`.
 * @property killGroup Group of mutants with identical kill columns, or `null` for a mutant that
 *   never kills and for the baseline.
 */
object ScenarioTreeRunMutantsTable : Table("scenario_tree_run_mutants") {
  val runId = reference("run_id", ScenarioTreeRunsTable, onDelete = ReferenceOption.CASCADE)
  val mutantId = integer("mutant_id")
  val role = varchar("role", 16)
  val killGroup = integer("kill_group").nullable()

  override val primaryKey = PrimaryKey(runId, mutantId)
}
