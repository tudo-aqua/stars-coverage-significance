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

package tools.aqua.stars.coverage.significance.postEvaluation.startScenarioDraws

import java.io.File
import java.time.Instant
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Quantiles of one measure over the repetitions, as the draw experiment writes them.
 *
 * @property mean Mean.
 * @property min Minimum.
 * @property q05 5% quantile.
 * @property q25 25% quantile.
 * @property median Median.
 * @property q75 75% quantile.
 * @property q95 95% quantile.
 * @property max Maximum.
 */
@Serializable
data class ReportStats(
    val mean: Double,
    val min: Double,
    val q05: Double,
    val q25: Double,
    val median: Double,
    val q75: Double,
    val q95: Double,
    val max: Double,
)

/**
 * One line of `suite_size_summary.csv`: how many scoring mutants a strategy has killed after
 * [suiteSize] draws.
 *
 * @property strategy Strategy label.
 * @property suiteSize Draws so far.
 * @property killed Killed scoring mutants over the repetitions.
 */
@Serializable
data class ReportSuiteRow(val strategy: String, val suiteSize: Int, val killed: ReportStats)

/**
 * One line of `time_to_kill_summary.csv`: the draws a strategy needs to kill one scoring mutant.
 *
 * @property strategy Strategy label.
 * @property mutantId Controller id of the mutant.
 * @property killingScenarios Scenarios of the pool that kill the mutant.
 * @property timeToKill Draws until the first kill, over the repetitions.
 * @property expectedRandom Expected draws of random drawing without replacement, `(N + 1) / (K +
 *   1)`.
 */
@Serializable
data class ReportMutantRow(
    val strategy: String,
    val mutantId: Int,
    val killingScenarios: Int,
    val timeToKill: ReportStats,
    val expectedRandom: Double,
)

/**
 * One line of the tree's `leaf_stats.csv`.
 *
 * @property leaf Leaf (class) id.
 * @property scenarios Scenarios in the leaf.
 * @property validScenarios Scenarios of the oracle's pool in the leaf.
 * @property killingScenarios Scenarios that kill at least one training mutant.
 * @property killedPairs Killed (scenario, training mutant) pairs.
 * @property killRate Killed pairs per (valid scenario, training mutant).
 */
@Serializable
data class ReportLeaf(
    val leaf: Int,
    val scenarios: Long,
    val validScenarios: Long,
    val killingScenarios: Long,
    val killedPairs: Long,
    val killRate: Double,
)

/**
 * A mutant as the tree learner's `mutants.csv` lists it.
 *
 * @property controllerId Controller id, as in the draw results.
 * @property mutantNumber Number of the mutant class.
 * @property operator Mutation operator.
 * @property role Role in the tree run (`train`, `score`, `never_kills`, ...).
 */
@Serializable
data class ReportMutant(
    val controllerId: Int,
    val mutantNumber: Int,
    val operator: String,
    val role: String,
)

/**
 * The tree a draw run used, from `start_scenario_trees/run_<id>/`.
 *
 * @property gitCommit Commit the tree was learned with.
 * @property validScenarios Scenarios of the oracle's pool.
 * @property trainMutants Training mutants.
 * @property trainKilledPairs Killed (scenario, training mutant) pairs.
 * @property cvAuc Cross-validated AUC of the chosen hyperparameters.
 * @property learnedLeaves Leaves of the refitted tree.
 * @property learnedDepth Depth of the refitted tree.
 * @property thresholds Oracle thresholds the kills were exported with, if any.
 * @property treeText `tree.txt`.
 * @property leaves `leaf_stats.csv`.
 * @property mutants `mutants.csv`, without the never-killing mutants.
 */
@Serializable
data class ReportTree(
    val gitCommit: String?,
    val validScenarios: Long?,
    val trainMutants: Int?,
    val trainKilledPairs: Long?,
    val cvAuc: Double?,
    val learnedLeaves: Int?,
    val learnedDepth: Int?,
    val thresholds: String?,
    val treeText: String,
    val leaves: List<ReportLeaf>,
    val mutants: List<ReportMutant>,
)

/**
 * One draw folder (`run_<id>/` or `run_<id>_score_<oracle>/`).
 *
 * @property folder Folder name.
 * @property treeRunId Tree run of `scenario_tree_runs`.
 * @property oracle Oracle the tree was learned on.
 * @property scoredOn Oracle the draws were scored on.
 * @property leafBound Leaf bound of the tree run.
 * @property poolSize Scenarios that can be drawn.
 * @property classCount Classes (leaves) in the pool.
 * @property scoringMutants Mutants the draws count.
 * @property relevantScenarios Scenarios that kill at least one scoring mutant.
 * @property repetitions Repetitions per strategy.
 * @property strategies Strategies, in the order of the experiment.
 * @property trainKillsCsv Kill file the tree was learned from.
 * @property scoreKillsCsv Kill file of the scoring, or `null` for the training kills.
 * @property generatedAt When the draws were written.
 * @property suite `suite_size_summary.csv`.
 * @property mutants `time_to_kill_summary.csv`.
 * @property tree The tree, or `null` if its folder is missing.
 */
@Serializable
data class ReportRun(
    val folder: String,
    val treeRunId: Int,
    val oracle: String,
    val scoredOn: String,
    val leafBound: Int,
    val poolSize: Int,
    val classCount: Int,
    val scoringMutants: Int,
    val relevantScenarios: Int,
    val repetitions: Int,
    val strategies: List<String>,
    val trainKillsCsv: String?,
    val scoreKillsCsv: String?,
    val generatedAt: String?,
    val suite: List<ReportSuiteRow>,
    val mutants: List<ReportMutantRow>,
    val tree: ReportTree?,
)

/**
 * Content of `data.json` / `data.js`, read by `postEvaluation/start_scenario_draws/index.html`.
 *
 * @property generatedAt When the report was written.
 * @property drawDir Folder the draw results were read from.
 * @property runs Every draw folder, sorted by tree run and folder name.
 */
@Serializable
data class DrawReportData(val generatedAt: String, val drawDir: String, val runs: List<ReportRun>)

/**
 * Collects the results of [StartScenarioDrawExperiment] into one file for the static page
 * `postEvaluation/start_scenario_draws/index.html`. It reads only files: every draw folder of
 * [DEFAULT_DRAW_DIR] and, for its tree, `start_scenario_trees/run_<id>/`. It needs no database, so
 * it runs wherever the results were copied to.
 */
object DrawReport {
  /** Folder of the draw results, where `data.js` and `data.json` are written. */
  const val DEFAULT_DRAW_DIR: String = StartScenarioDrawExperiment.DEFAULT_OUTPUT_DIR

  /** Folder of the tree runs. */
  const val DEFAULT_TREE_DIR: String = "postEvaluation/start_scenario_trees"

  private val json = Json { encodeDefaults = true }

  private val folderPattern = Regex("""run_(\d+)(?:_score_(\w+))?""")

  /**
   * Writes `data.json` and `data.js` to [drawDir].
   *
   * @param drawDir Folder with the `run_*` draw folders.
   * @param treeDir Folder with the `run_<id>` tree folders.
   */
  fun run(drawDir: String = DEFAULT_DRAW_DIR, treeDir: String = DEFAULT_TREE_DIR) {
    val dir = File(drawDir)
    require(dir.isDirectory) {
      "$drawDir does not exist; run ./gradlew runStartScenarioDraws first"
    }
    val folders =
        dir.listFiles { f -> f.isDirectory && folderPattern.matches(f.name) }
            .orEmpty()
            .sortedWith(
                compareBy(
                    { folderPattern.matchEntire(it.name)!!.groupValues[1].toInt() }, { it.name }))
    var runs =
        folders.mapNotNull { folder ->
          if (!File(folder, "config.json").isFile) {
            println("WARNING: skipping ${folder.name}: no config.json")
            null
          } else readRun(folder, File(treeDir))
        }
    // A G0 tree scored on G0 again (run_<id>_score_g0 next to run_<id>) repeats its own draws.
    val plain = runs.filter { it.folder == "run_${it.treeRunId}" }.map { it.treeRunId }.toSet()
    val (repeats, shown) =
        runs.partition {
          it.folder != "run_${it.treeRunId}" && it.scoredOn == it.oracle && it.treeRunId in plain
        }
    if (repeats.isNotEmpty()) {
      println(
          "Skipping ${repeats.size} folders scored on the tree's own oracle again " +
              "(${repeats.joinToString { it.folder }})")
    }
    runs = shown
    require(runs.isNotEmpty()) { "No draw folder with config.json in $drawDir" }

    val data = DrawReportData(Instant.now().toString(), drawDir, runs)
    val dataJson = json.encodeToString(DrawReportData.serializer(), data)
    File(dir, "data.json").writeText(dataJson)
    // A script file loads from file:// as well, where fetch() of data.json is blocked.
    File(dir, "data.js").writeText("window.DRAW_RESULTS = $dataJson;\n")
    println(
        "Wrote $drawDir/data.json and data.js: ${runs.size} draw folders " +
            "(${runs.joinToString { it.folder }}). Open $drawDir/index.html.")
  }

  /** Reads one draw folder and its tree. */
  internal fun readRun(folder: File, treeDir: File): ReportRun {
    val config = Json.parseToJsonElement(File(folder, "config.json").readText()).jsonObject
    val treeRunId = config.int("treeRunId") ?: error("${folder.name}: config.json lacks treeRunId")
    val oracle = config.string("oracle") ?: "?"
    val scoreSuffix = folderPattern.matchEntire(folder.name)?.groupValues?.get(2).orEmpty()
    val scoreKills = config.string("scoreKillsCsv")
    return ReportRun(
        folder = folder.name,
        treeRunId = treeRunId,
        oracle = oracle,
        scoredOn = if (scoreSuffix.isNotEmpty()) scoreSuffix.uppercase() else oracle,
        leafBound = config.int("leafBound") ?: 0,
        poolSize = config.int("poolSize") ?: 0,
        classCount = config.int("classCount") ?: 0,
        scoringMutants = config["scoringMutants"]?.jsonArray?.size ?: 0,
        relevantScenarios = config.int("relevantScenarios") ?: 0,
        repetitions = config.int("repetitions") ?: 0,
        strategies = config["strategies"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty(),
        // Draws before 2026-12-11 named the training file accidentsCsv.
        trainKillsCsv = config.string("trainKillsCsv") ?: config.string("accidentsCsv"),
        scoreKillsCsv = scoreKills,
        generatedAt = config.string("generatedAt"),
        suite =
            readCsv(File(folder, "suite_size_summary.csv")).map {
              ReportSuiteRow(it.getValue("strategy"), it.int("suite_size"), it.stats())
            },
        mutants =
            readCsv(File(folder, "time_to_kill_summary.csv")).map {
              ReportMutantRow(
                  strategy = it.getValue("strategy"),
                  mutantId = it.int("mutant_id"),
                  killingScenarios = it.int("killing_scenarios"),
                  timeToKill = it.stats(),
                  expectedRandom = it.double("expected_random"),
              )
            },
        tree = readTree(File(treeDir, "run_$treeRunId")),
    )
  }

  /** Reads a tree folder, or returns `null` if it is missing. */
  private fun readTree(dir: File): ReportTree? {
    val configFile = File(dir, "config.json")
    if (!configFile.isFile) {
      println("WARNING: no tree folder $dir; the page shows the draws without the tree")
      return null
    }
    val config = Json.parseToJsonElement(configFile.readText()).jsonObject
    val thresholds =
        config.string("config_json")?.let { raw ->
          (Json.parseToJsonElement(raw) as? JsonObject)?.get("oracle_thresholds")?.toString()
        }
    return ReportTree(
        gitCommit = config.string("git_commit"),
        validScenarios = config.double("n_valid_scenarios")?.toLong(),
        trainMutants = config.int("n_train_mutants"),
        trainKilledPairs = config.double("n_train_killed_pairs")?.toLong(),
        cvAuc = config.double("cv_auc"),
        learnedLeaves = config.int("learned_num_leaves"),
        learnedDepth = config.int("learned_max_depth"),
        thresholds = thresholds,
        treeText = File(dir, "tree.txt").takeIf { it.isFile }?.readText().orEmpty(),
        leaves =
            readCsv(File(dir, "leaf_stats.csv")).map {
              ReportLeaf(
                  leaf = it.int("leaf_node_id"),
                  scenarios = it.long("n_scenarios"),
                  validScenarios = it.long("n_valid_scenarios"),
                  killingScenarios = it.long("n_killing_scenarios"),
                  killedPairs = it.long("killed_pairs"),
                  killRate = it.double("kill_rate"),
              )
            },
        mutants =
            readCsv(File(dir, "mutants.csv"))
                .filter { it["role"] != "never_kills" }
                .map {
                  ReportMutant(
                      controllerId = it.int("controller_id"),
                      mutantNumber = it.int("mutant_number"),
                      operator = it["operator"].orEmpty(),
                      role = it["role"].orEmpty(),
                  )
                },
    )
  }

  /**
   * Reads a CSV file the pipeline wrote: a header line and fields without commas or quotes. A
   * missing file gives no rows.
   */
  internal fun readCsv(file: File): List<Map<String, String>> {
    if (!file.isFile) return emptyList()
    val lines = file.readLines().filter { it.isNotBlank() }
    if (lines.isEmpty()) return emptyList()
    val header = lines.first().split(',')
    return lines.drop(1).map { line -> header.zip(line.split(',')).toMap() }
  }

  private fun Map<String, String>.int(key: String): Int = double(key).toInt()

  private fun Map<String, String>.long(key: String): Long = double(key).toLong()

  private fun Map<String, String>.double(key: String): Double =
      getValue(key).toDoubleOrNull() ?: error("Column $key is not a number: ${get(key)}")

  private fun Map<String, String>.stats(): ReportStats =
      ReportStats(
          mean = double("mean"),
          min = double("min"),
          q05 = double("q05"),
          q25 = double("q25"),
          median = double("median"),
          q75 = double("q75"),
          q95 = double("q95"),
          max = double("max"),
      )

  private fun JsonObject.primitive(key: String): JsonPrimitive? =
      get(key)?.takeUnless { it is JsonNull } as? JsonPrimitive

  private fun JsonObject.string(key: String): String? = primitive(key)?.contentOrNull

  private fun JsonObject.int(key: String): Int? =
      primitive(key)?.let { it.intOrNull ?: it.doubleOrNull?.toInt() }

  private fun JsonObject.double(key: String): Double? = primitive(key)?.doubleOrNull
}
