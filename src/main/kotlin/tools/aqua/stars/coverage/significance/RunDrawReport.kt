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

import tools.aqua.stars.coverage.significance.postEvaluation.startScenarioDraws.DrawReport
import tools.aqua.stars.coverage.significance.utils.CliArgs

/**
 * Collects the draw results into `data.js` for the static report
 * `postEvaluation/start_scenario_draws/index.html`. Reads only files, no database.
 *
 * @param args `--drawDir=<dir>` (default [DrawReport.DEFAULT_DRAW_DIR]) and `--treeDir=<dir>`
 *   (default [DrawReport.DEFAULT_TREE_DIR]).
 */
fun main(args: Array<String>) {
  DrawReport.run(
      drawDir = CliArgs.optionalString(args, "drawDir") ?: DrawReport.DEFAULT_DRAW_DIR,
      treeDir = CliArgs.optionalString(args, "treeDir") ?: DrawReport.DEFAULT_TREE_DIR,
  )
}
