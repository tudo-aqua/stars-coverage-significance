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
import java.util.SplittableRandom
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlin.math.abs
import kotlin.math.sqrt
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.greater
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import tools.aqua.stars.coverage.significance.db.tables.ScenarioLeafAssignmentsTable
import tools.aqua.stars.coverage.significance.db.tables.ScenarioTreeRunMutantsTable
import tools.aqua.stars.coverage.significance.db.tables.ScenarioTreeRunsTable

/**
 * Settings of [StartScenarioDrawExperiment].
 *
 * @property treeRunIds Runs of `scenario_tree_runs` to evaluate; `null` for all of them.
 * @property strategies Strategies to run.
 * @property repetitions Repetitions of every randomized strategy (D10).
 * @property seed Base seed. Repetition `k` of a strategy uses the same random stream in every tree
 *   run and with any number of threads.
 * @property suiteSizes Suite sizes at which the curves are read (D10).
 * @property threads Worker threads.
 * @property outputDir Folder for `run_<treeRunId>/`.
 * @property accidentsCsv `accidents.csv` of `exportMutantFailures`, the kill data the trees were
 *   learned from.
 */
data class DrawSettings(
    val treeRunIds: List<Int>? = null,
    val strategies: List<DrawStrategy> = DrawStrategy.entries,
    val repetitions: Int = StartScenarioDrawExperiment.DEFAULT_REPETITIONS,
    val seed: Long = 0L,
    val suiteSizes: List<Int> = StartScenarioDrawExperiment.DEFAULT_SUITE_SIZES,
    val threads: Int = Runtime.getRuntime().availableProcessors(),
    val outputDir: String = StartScenarioDrawExperiment.DEFAULT_OUTPUT_DIR,
    val accidentsCsv: String = StartScenarioDrawExperiment.DEFAULT_ACCIDENTS_CSV,
)

/**
 * Metadata of one tree run's draw experiment, written as `config.json`.
 *
 * @property treeRunId Run in `scenario_tree_runs`.
 * @property oracle Oracle of the tree.
 * @property condition Condition of the tree run.
 * @property leafBound Leaf bound of the tree run.
 * @property poolSize Scenarios of the pool (baseline-violating scenarios removed).
 * @property classCount Leaves that hold pool scenarios.
 * @property trainingMutants Training mutants of the tree run.
 * @property scoringMutants Scoring mutants of the tree run that kill in the pool.
 * @property relevantScenarios Pool scenarios that kill a training or scoring mutant.
 * @property strategies Strategies run.
 * @property repetitions Repetitions of every randomized strategy.
 * @property seed Base seed.
 * @property suiteSizes Suite sizes of the curves.
 * @property threads Worker threads.
 * @property accidentsCsv Kill data used.
 * @property secondsLoad Wall-clock time of loading this run.
 * @property generatedAt Time the files were written.
 */
@Serializable
data class DrawRunInfo(
    val treeRunId: Int,
    val oracle: String,
    val condition: String,
    val leafBound: Int,
    val poolSize: Int,
    val classCount: Int,
    val trainingMutants: List<Int>,
    val scoringMutants: List<Int>,
    val relevantScenarios: Int,
    val strategies: List<String>,
    val repetitions: Int,
    val seed: Long,
    val suiteSizes: List<Int>,
    val threads: Int,
    val accidentsCsv: String,
    val secondsLoad: Double,
    val generatedAt: String,
)

/**
 * Draw experiments on the leaves of the trees in `scenario_tree_runs` (`docs/test-bed-plan.md`,
 * steps D and E): how many draws each strategy needs until it kills each scoring mutant.
 *
 * Per tree run, the pool is every scenario of `scenario_leaf_assignments` except those where the
 * baseline has an accident (D9); the classes are the tree's leaves; training and scoring mutants
 * come from `scenario_tree_run_mutants`. The kills come from [DrawSettings.accidentsCsv]. The pool
 * size and the killed training pairs are checked against the run's metadata, so that the draws use
 * the data the tree was learned on.
 *
 * Every (tree run, strategy, repetition) is an independent task on a thread pool. Its random stream
 * is derived from ([DrawSettings.seed], strategy, repetition) only, so the results do not depend on
 * the number of threads or the order in which tasks finish.
 *
 * Output per tree run in `<outputDir>/run_<id>/`:
 * - `time_to_kill.csv`: strategy, repetition, mutant, its killing pool scenarios, time to kill.
 * - `suite_size_curves.csv`: per strategy, repetition and suite size, the scoring mutants killed.
 * - `suite_size_summary.csv`: median, quartiles, 5 % and 95 % quantiles and mean of those counts.
 * - `time_to_kill_summary.csv`: per strategy and mutant, mean and median time to kill, and the
 *   expectation `(N + 1) / (K + 1)` of random drawing.
 * - `config.json`: [DrawRunInfo].
 */
object StartScenarioDrawExperiment {

  /** Default output folder. */
  const val DEFAULT_OUTPUT_DIR: String = "postEvaluation/start_scenario_draws"

  /** Default kill data. */
  const val DEFAULT_ACCIDENTS_CSV: String = "postEvaluation/mutant_failures/accidents.csv"

  /** Default repetitions of every randomized strategy (D10). */
  const val DEFAULT_REPETITIONS: Int = 100

  /** Default suite sizes at which the curves are read (D10). */
  val DEFAULT_SUITE_SIZES: List<Int> =
      listOf(1, 5, 10, 20, 30, 50, 80, 100, 200, 300, 500, 800, 1000, 2000)

  private const val PAGE_SIZE = 100_000
  private const val ROLE_BASELINE = "baseline"
  private val TRAINING_ROLES = setOf("train", "train_score")
  private val SCORING_ROLES = setOf("score", "train_score")

  /** |z| above which the random strategy's mean time to kill is reported as off. */
  private const val RANDOM_CHECK_Z = 4.0

  private val json = Json {
    prettyPrint = true
    encodeDefaults = true
  }

  /** One accident row: scenario and controller. */
  private data class Accident(val scenarioId: Int, val controllerId: Int)

  /** A loaded tree run. */
  private class LoadedRun(
      val info: DrawRunInfo,
      val problem: DrawProblem,
      val scoringMutantIds: List<Int>,
  )

  /**
   * Runs the experiment.
   *
   * @param settings The settings.
   */
  fun run(settings: DrawSettings) {
    require(settings.repetitions >= 1) { "repetitions must be at least 1" }
    require(settings.threads >= 1) { "threads must be at least 1" }
    require(settings.strategies.isNotEmpty()) { "No strategy selected" }
    val start = System.nanoTime()

    val accidents = readAccidents(File(settings.accidentsCsv))
    log(start, "${accidents.size} accident rows from ${settings.accidentsCsv}")

    val runIds =
        settings.treeRunIds
            ?: transaction {
              ScenarioTreeRunsTable.select(ScenarioTreeRunsTable.id)
                  .orderBy(ScenarioTreeRunsTable.id)
                  .map { it[ScenarioTreeRunsTable.id].value }
            }
    require(runIds.isNotEmpty()) { "No tree run to evaluate" }
    log(start, "tree runs ${runIds.joinToString()}")

    val runs =
        runIds.map { id ->
          val loadStart = System.nanoTime()
          val run = load(id, accidents, settings, loadStart)
          log(
              start,
              "run $id: pool ${run.problem.poolSize}, ${run.problem.classCount} classes, " +
                  "${run.problem.trainingKills.size} training / ${run.problem.scoringKills.size} " +
                  "scoring mutants, ${run.problem.relevantCount} relevant scenarios")
          run
        }

    val executor = Executors.newFixedThreadPool(settings.threads)
    try {
      val futures: Map<Pair<Int, DrawStrategy>, List<Future<IntArray>>> =
          runs
              .flatMap { run -> settings.strategies.map { run to it } }
              .associate { (run, strategy) ->
                val reps = if (strategy.randomized) settings.repetitions else 1
                (run.info.treeRunId to strategy) to
                    (0 until reps).map { rep ->
                      executor.submit(
                          Callable {
                            DrawStrategies.timeToKill(
                                run.problem,
                                strategy,
                                SplittableRandom(seedOf(settings, strategy, rep)))
                          })
                    }
              }
      log(start, "${futures.values.sumOf { it.size }} tasks on ${settings.threads} threads")

      for (run in runs) {
        val results =
            settings.strategies.associateWith { strategy ->
              futures.getValue(run.info.treeRunId to strategy).map { it.get() }
            }
        val dir = File(settings.outputDir, "run_${run.info.treeRunId}")
        write(dir, run, results, settings)
        checkRandom(run, results[DrawStrategy.RANDOM])
        log(start, "run ${run.info.treeRunId} written to ${dir.absolutePath}")
      }
    } finally {
      executor.shutdownNow()
    }
  }

  /** Seed of one repetition of one strategy (SplitMix64 finalizer over the inputs). */
  private fun seedOf(settings: DrawSettings, strategy: DrawStrategy, repetition: Int): Long {
    var z =
        settings.seed * -0x61c8864680b583ebL + strategy.ordinal * 0x632BE59BD9B4E019L + repetition
    z = (z xor (z ushr 30)) * -0x40a7b892e31b1a47L
    z = (z xor (z ushr 27)) * -0x6b2fb644ecceee15L
    return z xor (z ushr 31)
  }

  private fun readAccidents(file: File): List<Accident> {
    require(file.isFile) { "$file not found; run ./gradlew exportMutantFailures first" }
    val lines = file.readLines().filter { it.isNotBlank() }
    val header = lines.first().split(",")
    val scenario = header.indexOf("scenario_config_id")
    val controller = header.indexOf("controller_id")
    require(scenario >= 0 && controller >= 0) { "$file lacks scenario_config_id/controller_id" }
    return lines.drop(1).map {
      val fields = it.split(",")
      Accident(fields[scenario].toInt(), fields[controller].toInt())
    }
  }

  private fun load(
      runId: Int,
      accidents: List<Accident>,
      settings: DrawSettings,
      loadStart: Long,
  ): LoadedRun {
    val runRow = transaction {
      ScenarioTreeRunsTable.selectAll().where { ScenarioTreeRunsTable.id eq runId }.singleOrNull()
          ?: error("Tree run $runId does not exist")
    }
    val roles = transaction {
      val t = ScenarioTreeRunMutantsTable
      t.select(t.mutantId, t.role)
          .where { t.runId eq runId }
          .associate { it[t.mutantId] to it[t.role] }
    }
    val baseline = roles.filterValues { it == ROLE_BASELINE }.keys.singleOrNull()
    val training = roles.filterValues { it in TRAINING_ROLES }.keys.sorted()
    val scoringAll = roles.filterValues { it in SCORING_ROLES }.keys.sorted()

    // D9: scenarios where the baseline has an accident are not in the pool.
    val excluded = accidents.filter { it.controllerId == baseline }.map { it.scenarioId }.toSet()
    val killsOf: Map<Int, Set<Int>> =
        accidents
            .filter { it.scenarioId !in excluded }
            .groupBy({ it.controllerId }, { it.scenarioId })
            .mapValues { it.value.toSet() }
    val relevantIds =
        (training + scoringAll).flatMap { killsOf[it].orEmpty() }.toSortedSet().toIntArray()
    val relevantIndex = relevantIds.withIndex().associate { it.value to it.index }

    // Stream the leaves: class sizes over the pool, the class of every relevant scenario.
    val poolIds = ArrayList<Int>()
    val leafCounts = HashMap<Int, Int>()
    val relevantLeaf = IntArray(relevantIds.size) { -1 }
    var lastId = Int.MIN_VALUE
    while (true) {
      val a = ScenarioLeafAssignmentsTable
      val page = transaction {
        a.select(a.scenarioConfigId, a.leafNodeId)
            .where { (a.runId eq runId) and (a.scenarioConfigId greater lastId) }
            .orderBy(a.scenarioConfigId, SortOrder.ASC)
            .limit(PAGE_SIZE)
            .map { it[a.scenarioConfigId] to it[a.leafNodeId] }
      }
      if (page.isEmpty()) break
      for ((scenario, leaf) in page) {
        if (scenario in excluded) continue
        poolIds += scenario
        leafCounts.merge(leaf, 1, Int::plus)
        relevantIndex[scenario]?.let { relevantLeaf[it] = leaf }
      }
      lastId = page.last().first
    }
    check(relevantLeaf.all { it >= 0 }) {
      "Run $runId: some killing scenarios have no leaf assignment"
    }
    check(poolIds.size == runRow[ScenarioTreeRunsTable.nValidScenarios]) {
      "Run $runId: the pool has ${poolIds.size} scenarios, the tree run had " +
          "${runRow[ScenarioTreeRunsTable.nValidScenarios]}; ${settings.accidentsCsv} or the " +
          "scenarios changed since the tree was learned"
    }
    val trainingPairs = training.sumOf { killsOf[it].orEmpty().size.toLong() }
    check(trainingPairs == runRow[ScenarioTreeRunsTable.nTrainKilledPairs]) {
      "Run $runId: $trainingPairs killed training pairs, the tree run had " +
          "${runRow[ScenarioTreeRunsTable.nTrainKilledPairs]}; ${settings.accidentsCsv} changed"
    }

    val leaves = leafCounts.keys.sorted()
    val classOf = leaves.withIndex().associate { it.value to it.index }
    val scoring = scoringAll.filter { killsOf[it].orEmpty().isNotEmpty() }
    if (scoring.size < scoringAll.size) {
      println("Run $runId: ${scoringAll.size - scoring.size} scoring mutants kill nowhere; skipped")
    }
    fun killIndices(mutant: Int): IntArray =
        killsOf[mutant].orEmpty().map { relevantIndex.getValue(it) }.sorted().toIntArray()

    val problem =
        DrawProblem(
            classSizes = IntArray(leaves.size) { leafCounts.getValue(leaves[it]) },
            poolScenarioIds = poolIds.toIntArray(),
            relevantScenarioIds = relevantIds,
            relevantClasses = IntArray(relevantIds.size) { classOf.getValue(relevantLeaf[it]) },
            trainingKills = training.map { killIndices(it) },
            scoringKills = scoring.map { killIndices(it) },
        )
    val info =
        DrawRunInfo(
            treeRunId = runId,
            oracle = runRow[ScenarioTreeRunsTable.oracle],
            condition = runRow[ScenarioTreeRunsTable.condition],
            leafBound = runRow[ScenarioTreeRunsTable.leafBound],
            poolSize = problem.poolSize,
            classCount = problem.classCount,
            trainingMutants = training,
            scoringMutants = scoring,
            relevantScenarios = problem.relevantCount,
            strategies = settings.strategies.map { it.label },
            repetitions = settings.repetitions,
            seed = settings.seed,
            suiteSizes = settings.suiteSizes,
            threads = settings.threads,
            accidentsCsv = settings.accidentsCsv,
            secondsLoad = (System.nanoTime() - loadStart) / 1e9,
            generatedAt = "",
        )
    return LoadedRun(info, problem, scoring)
  }

  private fun write(
      dir: File,
      run: LoadedRun,
      results: Map<DrawStrategy, List<IntArray>>,
      settings: DrawSettings,
  ) {
    dir.mkdirs()
    val mutants = run.scoringMutantIds
    val killing = run.problem.scoringKills.map { it.size }

    File(dir, "time_to_kill.csv").bufferedWriter().use { out ->
      out.appendLine("strategy,repetition,mutant_id,killing_scenarios,time_to_kill")
      for ((strategy, reps) in results) {
        reps.forEachIndexed { rep, ttk ->
          ttk.forEachIndexed { m, t ->
            out.appendLine("${strategy.label},$rep,${mutants[m]},${killing[m]},$t")
          }
        }
      }
    }

    val summary = StringBuilder("strategy,suite_size,mean,min,q05,q25,median,q75,q95,max\n")
    File(dir, "suite_size_curves.csv").bufferedWriter().use { out ->
      out.appendLine("strategy,repetition,suite_size,killed_mutants,scoring_mutants")
      for ((strategy, reps) in results) {
        for (size in settings.suiteSizes) {
          val killed = reps.map { ttk -> ttk.count { it <= size } }
          killed.forEachIndexed { rep, k ->
            out.appendLine("${strategy.label},$rep,$size,$k,${mutants.size}")
          }
          summary.appendLine("${strategy.label},$size,${stats(killed.map { it.toDouble() })}")
        }
      }
    }
    File(dir, "suite_size_summary.csv").writeText(summary.toString())

    File(dir, "time_to_kill_summary.csv").bufferedWriter().use { out ->
      out.appendLine(
          "strategy,mutant_id,killing_scenarios,mean,min,q05,q25,median,q75,q95,max,expected_random")
      for ((strategy, reps) in results) {
        mutants.indices.forEach { m ->
          val expected = (run.problem.poolSize + 1.0) / (killing[m] + 1.0)
          out.appendLine(
              "${strategy.label},${mutants[m]},${killing[m]}," +
                  "${stats(reps.map { it[m].toDouble() })},$expected")
        }
      }
    }

    val info = run.info.copy(generatedAt = Instant.now().toString())
    File(dir, "config.json").writeText(json.encodeToString(DrawRunInfo.serializer(), info) + "\n")
  }

  /**
   * Acceptance of step D/E: the random strategy's mean time to kill matches `(N + 1) / (K + 1)`.
   */
  private fun checkRandom(run: LoadedRun, reps: List<IntArray>?) {
    if (reps == null || reps.size < 2) return
    var worst = 0.0
    run.scoringMutantIds.indices.forEach { m ->
      val values = reps.map { it[m].toDouble() }
      val mean = values.average()
      val sd = sqrt(values.sumOf { (it - mean) * (it - mean) } / (values.size - 1))
      val expected = (run.problem.poolSize + 1.0) / (run.problem.scoringKills[m].size + 1.0)
      val z = if (sd > 0) (mean - expected) / (sd / sqrt(values.size.toDouble())) else 0.0
      worst = maxOf(worst, abs(z))
      if (abs(z) > RANDOM_CHECK_Z) {
        println(
            "WARNING run ${run.info.treeRunId}: random mean time to kill of mutant " +
                "${run.scoringMutantIds[m]} is $mean, expected $expected (z = $z)")
      }
    }
    println(
        "Run ${run.info.treeRunId}: random check over ${reps.size} repetitions, largest |z| = " +
            "%.2f".format(worst))
  }

  /** `mean,min,q05,q25,median,q75,q95,max` of [values] (quantiles linearly interpolated). */
  private fun stats(values: List<Double>): String {
    val sorted = values.sorted()
    fun q(p: Double): Double {
      val x = p * (sorted.size - 1)
      val lo = x.toInt()
      val hi = minOf(lo + 1, sorted.size - 1)
      return sorted[lo] + (sorted[hi] - sorted[lo]) * (x - lo)
    }
    return listOf(
            sorted.average(),
            sorted.first(),
            q(0.05),
            q(0.25),
            q(0.5),
            q(0.75),
            q(0.95),
            sorted.last())
        .joinToString(",")
  }

  private fun log(startNanos: Long, message: String) =
      println("[%7.1f s] %s".format((System.nanoTime() - startNanos) / 1e9, message))
}
