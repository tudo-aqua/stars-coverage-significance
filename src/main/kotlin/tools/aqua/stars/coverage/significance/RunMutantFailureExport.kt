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

import tools.aqua.stars.coverage.significance.db.DbBootstrap
import tools.aqua.stars.coverage.significance.postEvaluation.MutantFailureExport
import tools.aqua.stars.coverage.significance.utils.CliArgs

/**
 * Downloads the accident outcomes of `scenario_mutant_outcomes` for the static report
 * `postEvaluation/mutant_failures/index.html`.
 *
 * The database connection comes from the usual `DB_HOST`, `DB_PORT`, ... environment variables.
 *
 * @param args `--outputDir=<dir>` (default [MutantFailureExport.DEFAULT_OUTPUT_DIR]),
 *   `--mutantSourceDir=<dir>` (default [MutantFailureExport.DEFAULT_MUTANT_SOURCE_DIR]) and
 *   `--autopilotSource=<file>` (default [MutantFailureExport.DEFAULT_AUTOPILOT_SOURCE]).
 */
fun main(args: Array<String>) {
  DbBootstrap.connect()
  MutantFailureExport.run(
      outputDir =
          CliArgs.optionalString(args, "outputDir") ?: MutantFailureExport.DEFAULT_OUTPUT_DIR,
      mutantSourceDir =
          CliArgs.optionalString(args, "mutantSourceDir")
              ?: MutantFailureExport.DEFAULT_MUTANT_SOURCE_DIR,
      autopilotSource =
          CliArgs.optionalString(args, "autopilotSource")
              ?: MutantFailureExport.DEFAULT_AUTOPILOT_SOURCE,
  )
}
