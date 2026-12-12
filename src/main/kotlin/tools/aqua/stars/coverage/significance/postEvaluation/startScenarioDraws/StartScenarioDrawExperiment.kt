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
 * @property treeRunIds Runs of `scenario_tree_runs` to evaluate; `null` for all of them (of
 *   [oracle], if set). A run given here must match the kill data; a run found by the selection is
 *   skipped with a warning when it does not (it was learned on other data). A selection without any
 *   run only warns.
 * @property oracle Without [treeRunIds], evaluate only the runs of this oracle (`G0`, `TTC`, `TG`);
 *   `null` for every run.
 * @property strategies Strategies to run.
 * @property repetitions Repetitions of every strategy (D10).
 * @property seed Base seed. Repetition `k` of a strategy uses the same random stream in every tree
 *   run and with any number of threads.
 * @property suiteSizes Suite sizes at which the curves are read (D10).
 * @property threads Worker threads.
 * @property outputDir Folder for `run_<treeRunId>/`.
 * @property trainKillsCsv Kill data the trees were learned from: `accidents.csv` of
 *   `exportMutantFailures` (G0) or `violations.csv` of `exportOracleViolations` (TTC, TG).
 * @property scoreKillsCsv Kill data to score on, or `null` to score on [trainKillsCsv]. Set it to
 *   score a tree on another oracle than it was learned on (D27), e.g. a TG tree on `accidents.csv`.
 */
data class DrawSettings(
    val treeRunIds: List<Int>? = null,
    val oracle: String? = null,
    val strategies: List<DrawStrategy> = DrawStrategy.entries,
    val repetitions: Int = StartScenarioDrawExperiment.DEFAULT_REPETITIONS,
    val seed: Long = 0L,
    val suiteSizes: List<Int> = StartScenarioDrawExperiment.DEFAULT_SUITE_SIZES,
    val threads: Int = Runtime.getRuntime().availableProcessors(),
    val outputDir: String = StartScenarioDrawExperiment.DEFAULT_OUTPUT_DIR,
    val trainKillsCsv: String = StartScenarioDrawExperiment.DEFAULT_ACCIDENTS_CSV,
    val scoreKillsCsv: String? = null,
)

/**
 * Metadata of one tree run's draw experiment, written as `config.json`.
 *
 * @property treeRunId Run in `scenario_tree_runs`.
 * @property oracle Oracle of the tree.
 * @property condition Condition of the tree run.
 * @property leafBound Leaf bound of the tree run.
 * @property poolSize Scenarios drawn from: those the baseline does not violate under the scoring
 *   oracle.
 * @property trainPoolSize Scenarios the baseline does not violate under the tree's own oracle (the
 *   tree run's valid scenarios); equal to [poolSize] unless cross-scoring.
 * @property classCount Leaves that hold pool scenarios.
 * @property trainingMutants Training mutants of the tree run.
 * @property scoringMutants Scoring mutants that kill in the pool: those of the tree run, or, when
 *   cross-scoring, one mutant per distinct kill set of the scoring oracle.
 * @property relevantScenarios Pool scenarios that kill a training or scoring mutant.
 * @property strategies Strategies run.
 * @property repetitions Repetitions of every strategy.
 * @property seed Base seed.
 * @property suiteSizes Suite sizes of the curves.
 * @property threads Worker threads.
 * @property trainKillsCsv Kill data of the tree's oracle (pool check, class weights).
 * @property scoreKillsCsv Kill data scored on, or `null` for [trainKillsCsv].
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
    val trainPoolSize: Int,
    val classCount: Int,
    val trainingMutants: List<Int>,
    val scoringMutants: List<Int>,
    val relevantScenarios: Int,
    val strategies: List<String>,
    val repetitions: Int,
    val seed: Long,
    val suiteSizes: List<Int>,
    val threads: Int,
    val trainKillsCsv: String,
    val scoreKillsCsv: String?,
    val secondsLoad: Double,
    val generatedAt: String,
)

/**
 * Draw experiments on the leaves of the trees in `scenario_tree_runs` (`docs/test-bed-plan.md`,
 * steps D and E): how many draws each strategy needs until it kills each scoring mutant.
 *
 * Per tree run, the pool is every scenario of `scenario_leaf_assignments` except those the baseline
 * violates (D9); the classes are the tree's leaves; training and scoring mutants come from
 * `scenario_tree_run_mutants`. The kills come from [DrawSettings.trainKillsCsv]. The pool size and
 * the killed training pairs are checked against the run's metadata, so that the draws use the data
 * the tree was learned on.
 *
 * With [DrawSettings.scoreKillsCsv] a tree is scored on another oracle (D27). The leaves still give
 * the classes, since they are assigned to every scenario, but the pool, the D9 filter and the
 * scoring mutants come from the scoring oracle. The scoring mutants are every mutant that kills in
 * that pool, one per distinct kill set (the lowest id), as the tree learner's `dedup_mutants` does.
 * A tree learned on the scoring oracle itself is therefore scored on the same mutants, and random
 * drawing is the same for every tree scored on that pool. The class weights of grouped-weighted
 * still come from the tree's own oracle, restricted to the pool, so no scoring label reaches a
 * strategy.
 *
 * Every (tree run, strategy, repetition) is an independent task on a thread pool. Its random stream
 * is derived from ([DrawSettings.seed], strategy, repetition) only, so the results do not depend on
 * the number of threads or the order in which tasks finish.
 *
 * Output per tree run in `<outputDir>/run_<id>/` (`run_<id>_score_<oracle>/` when cross-scoring):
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

  /** Default repetitions of every strategy (D10). */
  const val DEFAULT_REPETITIONS: Int = 100

  /** Default suite sizes at which the curves are read (D10). */
  val DEFAULT_SUITE_SIZES: List<Int> =
      listOf(1, 5, 10, 20, 30, 50, 80, 100, 200, 300, 500, 800, 1000, 2000)

  private const val PAGE_SIZE = 100_000
  private const val ROLE_BASELINE = "baseline"
  private val TRAINING_ROLES = setOf("train", "train_score")
  private val SCORING_ROLES = setOf("score", "train_score")
  private val NON_MUTANT_ROLES = setOf(ROLE_BASELINE, "aipilot")

  /** |z| above which the random strategy's mean time to kill is reported as off. */
  private const val RANDOM_CHECK_Z = 4.0

  private val json = Json {
    prettyPrint = true
    encodeDefaults = true
  }

  /**
   * One violating (scenario, controller) row of a kill file.
   *
   * @property scenarioId Scenario id.
   * @property controllerId Controller id (the baseline included).
   */
  internal data class KillRow(val scenarioId: Int, val controllerId: Int)

  /**
   * The draw problem of one tree run, with the numbers to check against the run's metadata.
   *
   * @property problem The draw problem.
   * @property trainingMutants Training mutants of the tree run.
   * @property scoringMutants Scoring mutants, in the order of [DrawProblem.scoringKills].
   * @property trainPoolSize Leaf-assigned scenarios the baseline does not violate under the
   *   training oracle.
   * @property trainKilledPairs Killed (scenario, training mutant) pairs in that pool.
   * @property skippedScoring Scoring candidates without a kill in the pool.
   * @property duplicateScoring Scoring candidates dropped because a lower id has the same kills.
   */
  internal class Assembled(
      val problem: DrawProblem,
      val trainingMutants: List<Int>,
      val scoringMutants: List<Int>,
      val trainPoolSize: Int,
      val trainKilledPairs: Long,
      val skippedScoring: Int,
      val duplicateScoring: Int,
  )

  /** A loaded tree run. */
  private class LoadedRun(
      val info: DrawRunInfo,
      val problem: DrawProblem,
      val scoringMutantIds: List<Int>,
      val outputName: String,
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

    val trainRows = readKills(File(settings.trainKillsCsv))
    log(start, "${trainRows.size} kill rows from ${settings.trainKillsCsv}")
    val scoreRows = settings.scoreKillsCsv?.let { readKills(File(it)) }
    if (scoreRows != null) {
      log(start, "${scoreRows.size} kill rows to score on from ${settings.scoreKillsCsv}")
    }

    val selected = settings.treeRunIds == null
    val runIds =
        settings.treeRunIds
            ?: transaction {
              val t = ScenarioTreeRunsTable
              t.select(t.id)
                  .apply { settings.oracle?.let { o -> where { t.oracle eq o } } }
                  .orderBy(t.id)
                  .map { it[t.id].value }
            }
    if (runIds.isEmpty() && selected) {
      // E.g. an oracle the learner skipped because no mutant violates it: nothing to draw.
      println(
          "WARNING: no tree run" +
              (settings.oracle?.let { " of oracle $it" } ?: "") +
              " in scenario_tree_runs; nothing to draw")
      return
    }
    require(runIds.isNotEmpty()) { "No tree run to evaluate" }
    log(start, "tree runs ${runIds.joinToString()}")

    val skipped = mutableListOf<Int>()
    val runs =
        runIds.mapNotNull { id ->
          val loadStart = System.nanoTime()
          val run =
              try {
                load(id, trainRows, scoreRows, settings, loadStart)
              } catch (e: IllegalStateException) {
                // A selected run learned on other kill data cannot be drawn with these kills.
                if (!selected) throw e
                println("WARNING: skipping run $id: ${e.message}")
                skipped += id
                return@mapNotNull null
              }
          log(
              start,
              "run $id: pool ${run.problem.poolSize}, ${run.problem.classCount} classes, " +
                  "${run.problem.trainingKills.size} training / ${run.problem.scoringKills.size} " +
                  "scoring mutants, ${run.problem.relevantCount} relevant scenarios")
          run
        }
    if (skipped.isNotEmpty()) log(start, "skipped runs ${skipped.joinToString()}")
    check(runs.isNotEmpty()) { "Every selected tree run was skipped" }

    val executor = Executors.newFixedThreadPool(settings.threads)
    try {
      val futures: Map<Pair<Int, DrawStrategy>, List<Future<IntArray>>> =
          runs
              .flatMap { run -> settings.strategies.map { run to it } }
              .associate { (run, strategy) ->
                (run.info.treeRunId to strategy) to
                    (0 until settings.repetitions).map { rep ->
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
        val dir = File(settings.outputDir, run.outputName)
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
        settings.seed * -0x61c8864680b583ebL +
            strategy.seedStream * 0x632BE59BD9B4E019L +
            repetition
    z = (z xor (z ushr 30)) * -0x40a7b892e31b1a47L
    z = (z xor (z ushr 27)) * -0x6b2fb644ecceee15L
    return z xor (z ushr 31)
  }

  private fun readKills(file: File): List<KillRow> {
    require(file.isFile) {
      "$file not found; run ./gradlew exportMutantFailures or exportOracleViolations first"
    }
    val lines = file.readLines().filter { it.isNotBlank() }
    val header = lines.first().split(",")
    val scenario = header.indexOf("scenario_config_id")
    val controller = header.indexOf("controller_id")
    require(scenario >= 0 && controller >= 0) { "$file lacks scenario_config_id/controller_id" }
    return lines.drop(1).map {
      val fields = it.split(",")
      KillRow(fields[scenario].toInt(), fields[controller].toInt())
    }
  }

  private fun load(
      runId: Int,
      trainRows: List<KillRow>,
      scoreRows: List<KillRow>?,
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
    val a = assemble(leafAssignments(runId), roles, trainRows, scoreRows)

    check(a.trainPoolSize == runRow[ScenarioTreeRunsTable.nValidScenarios]) {
      "Run $runId: the pool has ${a.trainPoolSize} scenarios, the tree run had " +
          "${runRow[ScenarioTreeRunsTable.nValidScenarios]}; ${settings.trainKillsCsv} or the " +
          "scenarios changed since the tree was learned"
    }
    check(a.trainKilledPairs == runRow[ScenarioTreeRunsTable.nTrainKilledPairs]) {
      "Run $runId: ${a.trainKilledPairs} killed training pairs, the tree run had " +
          "${runRow[ScenarioTreeRunsTable.nTrainKilledPairs]}; ${settings.trainKillsCsv} changed"
    }
    if (a.skippedScoring > 0) {
      println("Run $runId: ${a.skippedScoring} scoring mutants kill nowhere; skipped")
    }
    if (a.duplicateScoring > 0) {
      println(
          "Run $runId: ${a.duplicateScoring} scoring mutants have the same kills as a lower id; " +
              "skipped")
    }

    val problem = a.problem
    val info =
        DrawRunInfo(
            treeRunId = runId,
            oracle = runRow[ScenarioTreeRunsTable.oracle],
            condition = runRow[ScenarioTreeRunsTable.condition],
            leafBound = runRow[ScenarioTreeRunsTable.leafBound],
            poolSize = problem.poolSize,
            trainPoolSize = a.trainPoolSize,
            classCount = problem.classCount,
            trainingMutants = a.trainingMutants,
            scoringMutants = a.scoringMutants,
            relevantScenarios = problem.relevantCount,
            strategies = settings.strategies.map { it.label },
            repetitions = settings.repetitions,
            seed = settings.seed,
            suiteSizes = settings.suiteSizes,
            threads = settings.threads,
            trainKillsCsv = settings.trainKillsCsv,
            scoreKillsCsv = settings.scoreKillsCsv,
            secondsLoad = (System.nanoTime() - loadStart) / 1e9,
            generatedAt = "",
        )
    val outputName =
        settings.scoreKillsCsv?.let { "run_${runId}_score_${oracleName(File(it))}" } ?: "run_$runId"
    return LoadedRun(info, problem, a.scoringMutants, outputName)
  }

  /** The leaf of every scenario of [runId], read in pages of scenario ids. */
  private fun leafAssignments(runId: Int): Sequence<Pair<Int, Int>> = sequence {
    val a = ScenarioLeafAssignmentsTable
    var lastId = Int.MIN_VALUE
    while (true) {
      val page = transaction {
        a.select(a.scenarioConfigId, a.leafNodeId)
            .where { (a.runId eq runId) and (a.scenarioConfigId greater lastId) }
            .orderBy(a.scenarioConfigId, SortOrder.ASC)
            .limit(PAGE_SIZE)
            .map { it[a.scenarioConfigId] to it[a.leafNodeId] }
      }
      if (page.isEmpty()) break
      yieldAll(page)
      lastId = page.last().first
    }
  }

  /**
   * Name of the oracle of a kill file, for the output folder: `g0` for `accidents.csv`, the folder
   * name (`ttc`, `tg`) for `violations.csv`, else the file name.
   */
  private fun oracleName(file: File): String =
      when (file.name) {
        "accidents.csv" -> "g0"
        "violations.csv" -> file.absoluteFile.parentFile?.name ?: file.nameWithoutExtension
        else -> file.nameWithoutExtension
      }

  /**
   * Builds the draw problem of one tree run from its leaf assignments and the kill rows, without
   * the database.
   *
   * @param leaves `(scenario, leaf)` of every scenario the tree labelled.
   * @param roles Role of every controller in the tree run (`scenario_tree_run_mutants`).
   * @param trainRows Kill rows of the tree's own oracle.
   * @param scoreRows Kill rows of the scoring oracle, or `null` to score on [trainRows] with the
   *   tree run's scoring mutants.
   * @return The problem and the numbers to check against the run's metadata.
   */
  internal fun assemble(
      leaves: Sequence<Pair<Int, Int>>,
      roles: Map<Int, String>,
      trainRows: List<KillRow>,
      scoreRows: List<KillRow>?,
  ): Assembled {
    val baseline = roles.filterValues { it == ROLE_BASELINE }.keys.singleOrNull()
    val training = roles.filterValues { it in TRAINING_ROLES }.keys.sorted()

    // D9 per oracle: scenarios the baseline violates are not in that oracle's pool.
    fun baselineViolations(rows: List<KillRow>): Set<Int> =
        rows.filter { it.controllerId == baseline }.map { it.scenarioId }.toSet()
    fun killsOutside(rows: List<KillRow>, excluded: Set<Int>): Map<Int, Set<Int>> =
        rows
            .filter { it.scenarioId !in excluded }
            .groupBy({ it.controllerId }, { it.scenarioId })
            .mapValues { it.value.toSet() }

    val trainExcluded = baselineViolations(trainRows)
    val trainKillsOf = killsOutside(trainRows, trainExcluded)
    val scoreExcluded = scoreRows?.let { baselineViolations(it) } ?: trainExcluded
    val scoreKillsOf = scoreRows?.let { killsOutside(it, scoreExcluded) } ?: trainKillsOf
    // Training kills inside the drawn pool, for the class weights of grouped-weighted.
    val drawTrainKillsOf = trainKillsOf.mapValues { (_, k) -> k.filterNot { it in scoreExcluded } }

    val candidates =
        if (scoreRows == null) roles.filterValues { it in SCORING_ROLES }.keys.sorted()
        else roles.filterValues { it !in NON_MUTANT_ROLES }.keys.sorted()
    val killing = candidates.filter { scoreKillsOf[it].orEmpty().isNotEmpty() }
    val scoring =
        if (scoreRows == null) killing
        else killing.groupBy { scoreKillsOf.getValue(it).sorted() }.values.map { it.min() }.sorted()

    val relevantIds =
        (training.flatMap { drawTrainKillsOf[it].orEmpty() } +
                scoring.flatMap { scoreKillsOf[it].orEmpty() })
            .toSortedSet()
            .toIntArray()
    val relevantIndex = relevantIds.withIndex().associate { it.value to it.index }

    // Stream the leaves: class sizes over the pool, the class of every relevant scenario.
    var trainPoolSize = 0
    val leafCounts = HashMap<Int, Int>()
    val relevantLeaf = IntArray(relevantIds.size) { -1 }
    for ((scenario, leaf) in leaves) {
      if (scenario !in trainExcluded) trainPoolSize++
      if (scenario in scoreExcluded) continue
      leafCounts.merge(leaf, 1, Int::plus)
      relevantIndex[scenario]?.let { relevantLeaf[it] = leaf }
    }
    check(relevantLeaf.all { it >= 0 }) { "Some killing scenarios have no leaf assignment" }

    val leafIds = leafCounts.keys.sorted()
    val classOf = leafIds.withIndex().associate { it.value to it.index }
    fun indices(kills: Collection<Int>?): IntArray =
        kills.orEmpty().map { relevantIndex.getValue(it) }.sorted().toIntArray()

    return Assembled(
        problem =
            DrawProblem(
                classSizes = IntArray(leafIds.size) { leafCounts.getValue(leafIds[it]) },
                relevantScenarioIds = relevantIds,
                relevantClasses = IntArray(relevantIds.size) { classOf.getValue(relevantLeaf[it]) },
                trainingKills = training.map { indices(drawTrainKillsOf[it]) },
                scoringKills = scoring.map { indices(scoreKillsOf[it]) },
            ),
        trainingMutants = training,
        scoringMutants = scoring,
        trainPoolSize = trainPoolSize,
        trainKilledPairs = training.sumOf { trainKillsOf[it].orEmpty().size.toLong() },
        skippedScoring = candidates.size - killing.size,
        duplicateScoring = killing.size - scoring.size,
    )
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
