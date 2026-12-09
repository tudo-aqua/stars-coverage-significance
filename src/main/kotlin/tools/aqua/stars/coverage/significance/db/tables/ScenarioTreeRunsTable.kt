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

import org.jetbrains.exposed.dao.id.IntIdTable
import org.jetbrains.exposed.sql.TextColumnType
import org.jetbrains.exposed.sql.javatime.CurrentTimestamp
import org.jetbrains.exposed.sql.javatime.timestamp

/**
 * One decision tree learned on starting scenarios (`docs/test-bed-plan.md`, step C), written by
 * `scripts/start_scenario_trees/learn_start_scenario_trees.py`. The tree's leaf per scenario is in
 * [ScenarioLeafAssignmentsTable], the role of every mutant in [ScenarioTreeRunMutantsTable].
 *
 * The table is created here (by [tools.aqua.stars.coverage.significance.db.DbBootstrap]) and only
 * filled by the Python script.
 *
 * @property createdAt Time the run was recorded.
 * @property gitCommit Commit of this repository the script ran on, or `null` if unknown.
 * @property oracle Oracle whose kill matrix the tree was learned on, e.g. `G0`.
 * @property condition Experiment condition (`docs/test-bed-plan.md`, section 5), e.g. `full`.
 * @property leafBound Upper bound on the number of leaves searched in this run.
 * @property seed Seed of the condition and the hyperparameter search.
 * @property configJson The complete configuration of the run as JSON.
 * @property featureColumns Ordered feature columns the tree was trained on; the order is needed to
 *   predict with [modelText] again, because LightGBM aligns features by position.
 * @property nScenarios Scenarios that received a leaf (all scenarios of the feature export).
 * @property nValidScenarios Scenarios of the oracle's pool (scenarios where the baseline violates
 *   the oracle are removed).
 * @property nTrainMutants Mutants whose pairs the tree was trained on.
 * @property nScoreMutants Mutants the condition scores on.
 * @property nTrainKilledPairs Killed (scenario, training mutant) pairs.
 * @property hpNumLeaves Best `num_leaves` of the search.
 * @property hpMaxDepth Best `max_depth` of the search.
 * @property hpMinLeafScenarios Best minimum number of scenarios per leaf of the search.
 * @property hpMinSplitGain Best `min_split_gain` of the search.
 * @property cvAuc Mean weighted ROC-AUC of the best trial over the scored folds.
 * @property cvMode `grouped` (folds grouped by mutant kill group) or `in_sample_fallback` (no fold
 *   could be scored).
 * @property cvFolds Number of folds that were scored.
 * @property learnedNumLeaves Number of leaves of the fitted tree.
 * @property learnedMaxDepth Depth of the fitted tree (root = 0).
 * @property modelText The fitted booster as `Booster.model_to_string()`.
 * @property dotSource Graphviz DOT source of the tree, or `null` if graphviz was unavailable.
 * @property logText Console log of the run.
 * @property secondsLoad Wall-clock time of loading and preparing the data.
 * @property secondsSearch Wall-clock time of the hyperparameter search.
 * @property secondsRefit Wall-clock time of the final fit.
 * @property secondsLabel Wall-clock time of assigning the leaves.
 * @property secondsWrite Wall-clock time of writing the leaf assignments.
 */
object ScenarioTreeRunsTable : IntIdTable("scenario_tree_runs") {
  val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)
  val gitCommit = varchar("git_commit", 64).nullable()
  val oracle = varchar("oracle", 16)
  val condition = varchar("condition", 64)
  val leafBound = integer("leaf_bound")
  val seed = integer("seed")
  val configJson = text("config_json")
  val featureColumns = array("feature_columns", TextColumnType())
  val nScenarios = integer("n_scenarios")
  val nValidScenarios = integer("n_valid_scenarios")
  val nTrainMutants = integer("n_train_mutants")
  val nScoreMutants = integer("n_score_mutants")
  val nTrainKilledPairs = long("n_train_killed_pairs")
  val hpNumLeaves = integer("hp_num_leaves")
  val hpMaxDepth = integer("hp_max_depth")
  val hpMinLeafScenarios = integer("hp_min_leaf_scenarios")
  val hpMinSplitGain = double("hp_min_split_gain")
  val cvAuc = double("cv_auc").nullable()
  val cvMode = varchar("cv_mode", 32)
  val cvFolds = integer("cv_folds")
  val learnedNumLeaves = integer("learned_num_leaves")
  val learnedMaxDepth = integer("learned_max_depth")
  val modelText = text("model_text")
  val dotSource = text("dot_source").nullable()
  val logText = text("log_text").nullable()
  val secondsLoad = double("seconds_load")
  val secondsSearch = double("seconds_search")
  val secondsRefit = double("seconds_refit")
  val secondsLabel = double("seconds_label")
  val secondsWrite = double("seconds_write").nullable()
}
