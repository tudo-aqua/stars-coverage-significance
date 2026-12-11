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

package tools.aqua.stars.coverage.significance.tickEvaluation

import org.jetbrains.exposed.sql.transactions.transaction
import tools.aqua.stars.coverage.significance.db.DbBootstrap

/**
 * Materialized-view bootstrap for the relocated old tick-level pipeline (every view here is built
 * `FROM metric_failed_monitors`) — split out of [DbBootstrap] since these views are no longer part
 * of the active pipeline's schema. Callable by hand after [DbBootstrap.connect].
 *
 * The old pipeline's tables (`decision_tree_runs`, `decision_tree_mutant_splits`,
 * `decision_tree_leaf_assignment_chunks`) are not created by [DbBootstrap] either:
 * `scripts/tick_evaluation/decision_tree_g0.py` creates them itself.
 */
object TickEvaluationDbBootstrap {

  /**
   * Materialized views, in dependency order, as (name, defining query).
   *
   * The per-leaf views are aggregates, not per-tick copies: a per-tick view repeats a row for every
   * (decision tree run, tick) pair, ~1.3 billion rows per run.
   */
  private val materializedViews: List<Pair<String, String>> =
      listOf(
          "mutant_scenario_g0_violations" to
              """
              SELECT "mutant_id",
                     "scenario_config_id",
                     COALESCE(BOOL_OR("next_tick_monitor_g0_Accidents_failed"), false) AS any_g0_violation
              FROM metric_failed_monitors
              GROUP BY "mutant_id", "scenario_config_id"
              """,
          "scenario_mutant_kill_count" to
              """
              SELECT scenario_config_id,
                     SUM(CASE WHEN any_g0_violation THEN 1 ELSE 0 END) AS mutants_killed
              FROM mutant_scenario_g0_violations
              GROUP BY scenario_config_id
              """,
          // One row per (decision tree run, leaf, scenario): whether any mutant that has a tick of
          // that scenario in that leaf violated G0 in that scenario.
          "dc_leaf_scenarios" to
              """
              SELECT d.run_id                    AS decision_tree_run_id,
                     d.leaf_node_id,
                     m.scenario_config_id,
                     COUNT(*)                    AS tick_count,
                     BOOL_OR(v.any_g0_violation) AS any_g0_violation
              FROM metric_failed_monitors m
                   JOIN decision_tree_leaf_assignments d
                        ON m.id = d.metric_failed_monitor_id
                   JOIN mutant_scenario_g0_violations v
                        ON m.mutant_id = v.mutant_id
                       AND m.scenario_config_id = v.scenario_config_id
              GROUP BY d.run_id, d.leaf_node_id, m.scenario_config_id
              """,
          // One row per (decision tree run, leaf, mutant): ticks in that leaf, and how many of them
          // are followed by a G0 violation. See DtLeafMutantTickCountsView.
          "dt_leaf_mutant_tick_counts" to
              """
              SELECT d.run_id     AS decision_tree_run_id,
                     d.leaf_node_id,
                     m.mutant_id,
                     COUNT(*)     AS total_ticks,
                     COUNT(*) FILTER (WHERE m."next_tick_monitor_g0_Accidents_failed") AS failing_ticks
              FROM metric_failed_monitors m
                   JOIN decision_tree_leaf_assignments d
                        ON m.id = d.metric_failed_monitor_id
              GROUP BY d.run_id, d.leaf_node_id, m.mutant_id
              """,
      )

  /**
   * Creates the [materializedViews] that don't exist yet and refreshes those that do, so the views
   * pick up ticks and decision tree runs added since they were built.
   */
  fun buildMaterializedViews() {
    DbBootstrap.connect()
    transaction {
      for ((name, query) in materializedViews) {
        val exists =
            exec("SELECT 1 FROM pg_matviews WHERE matviewname = '$name'") { it.next() } == true
        if (exists) {
          println("Refreshing materialized view $name ...")
          exec("REFRESH MATERIALIZED VIEW $name")
        } else {
          println("Creating materialized view $name ...")
          exec("CREATE MATERIALIZED VIEW $name AS ${query.trimIndent()}")
        }
      }
    }
  }
}
