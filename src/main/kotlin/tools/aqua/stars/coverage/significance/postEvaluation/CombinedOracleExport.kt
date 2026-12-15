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

package tools.aqua.stars.coverage.significance.postEvaluation

import java.io.File
import java.time.Instant
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * An oracle combined from two exported oracles: `<first>_or_<second>` (a run violates either) or
 * `<first>_and_<second>` (a run violates both), e.g. `ttc_or_tg`.
 *
 * @property first First component oracle, e.g. `ttc`.
 * @property operator `or` or `and`.
 * @property second Second component oracle, e.g. `tg`.
 */
data class OracleCombination(val first: String, val operator: String, val second: String) {
  init {
    require(operator in OPERATORS) { "operator must be one of $OPERATORS, not $operator" }
    require(first != second) { "The two oracles of a combination must differ" }
  }

  /** Folder and oracle name, e.g. `ttc_or_tg`. */
  val name: String
    get() = "${first}_${operator}_$second"

  /** Whether a row violating [inFirst] and [inSecond] violates the combination. */
  fun violates(inFirst: Boolean, inSecond: Boolean): Boolean =
      if (operator == "or") inFirst || inSecond else inFirst && inSecond

  /** Parsing of combination names. */
  companion object {
    /** Operators a combination can use. */
    val OPERATORS: Set<String> = setOf("or", "and")

    private val pattern = Regex("""([a-z0-9]+)_(or|and)_([a-z0-9]+)""")

    /**
     * The combination named [name] (case ignored), or `null` when [name] is a plain oracle.
     *
     * @param name E.g. `ttc_or_tg` or `TTC_AND_TG`.
     */
    fun parse(name: String): OracleCombination? =
        pattern.matchEntire(name.lowercase())?.destructured?.let { (a, op, b) ->
          OracleCombination(a, op, b)
        }
  }
}

/**
 * Thresholds of a combined oracle: the component oracles' thresholds, as their exports recorded
 * them.
 *
 * @property oracle Name of the combination, e.g. `ttc_or_tg`.
 * @property operator `or` or `and`.
 * @property components Thresholds of the two component oracles, in the order of the name.
 */
@Serializable
data class CombinedThresholds(
    val oracle: String,
    val operator: String,
    val components: List<OracleThresholds>,
)

/**
 * Contents of `thresholds.json` of a combined oracle, next to its `violations.csv`.
 *
 * @property thresholds The component thresholds.
 * @property rows Rows written to `violations.csv`.
 * @property controllers Controllers with at least one row, the baseline included.
 * @property componentFiles The two `violations.csv` the rows were combined from.
 * @property generatedAt Export time (ISO-8601, UTC).
 * @property seconds Wall-clock time of the export.
 */
@Serializable
data class CombinedViolationInfo(
    val thresholds: CombinedThresholds,
    val rows: Long,
    val controllers: Int,
    val componentFiles: List<String>,
    val generatedAt: String,
    val seconds: Double,
)

/**
 * Combines the exports of two oracles of [OracleViolationExport] into the `violations.csv` of an
 * [OracleCombination], without the database.
 *
 * A (scenario, controller) row violates `a_or_b` when it is in either file and `a_and_b` when it is
 * in both. The baseline rows are combined by the same rule, so the D9 filter downstream removes the
 * scenarios where the baseline violates the combined oracle. The output has the two key columns
 * first, as `accidents.csv`, then the measure columns of both files (empty where a file has no
 * row), then `violates_<a>` and `violates_<b>` (0 or 1). The component thresholds are those of the
 * two exports, which must therefore exist; re-export the combination after either changes.
 */
object CombinedOracleExport {

  /** The two key columns of every violation file. */
  private const val KEY_COLUMNS = 2

  private val json = Json {
    prettyPrint = true
    encodeDefaults = true
  }
  private val readJson = Json { ignoreUnknownKeys = true }

  /**
   * Writes `violations.csv` and `thresholds.json` of [combination] to `<outputDir>/<name>/`.
   *
   * @param combination The oracle to export.
   * @param outputDir Parent folder of the component exports and of the output.
   * @return The folder written to.
   */
  fun run(
      combination: OracleCombination,
      outputDir: String = OracleViolationExport.DEFAULT_OUTPUT_DIR
  ): File {
    val start = System.nanoTime()
    val components = listOf(combination.first, combination.second)
    val inputs = components.map { File(File(outputDir, it), "violations.csv") }
    val infos =
        components.zip(inputs).map { (oracle, file) ->
          val info = File(file.parentFile, "thresholds.json")
          require(file.isFile && info.isFile) {
            "$file or its thresholds.json is missing; run ./gradlew exportOracleViolations " +
                "--args=\"--oracle=$oracle\" first"
          }
          readJson.decodeFromString(OracleViolationInfo.serializer(), info.readText()).thresholds
        }
    println(
        "Oracle ${combination.name}: " +
            infos.joinToString(" ${combination.operator.uppercase()} ") {
              "${it.oracle} (front < ${it.front}, rear ${it.rearMode} < ${it.rear})"
            })

    val dir = File(outputDir, combination.name).apply { mkdirs() }
    val (rows, controllers) =
        combine(inputs[0], inputs[1], combination, File(dir, "violations.csv"))

    val info =
        CombinedViolationInfo(
            thresholds = CombinedThresholds(combination.name, combination.operator, infos),
            rows = rows,
            controllers = controllers,
            componentFiles = inputs.map { it.invariantSeparatorsPath },
            generatedAt = Instant.now().toString(),
            seconds = (System.nanoTime() - start) / 1e9)
    File(dir, "thresholds.json")
        .writeText(json.encodeToString(CombinedViolationInfo.serializer(), info))
    println(
        "Wrote $rows rows of $controllers controllers to ${dir.absolutePath} " +
            "in %.1f s".format(info.seconds))
    return dir
  }

  /**
   * Combines two violation files into [output]. The smaller file is held in memory; the larger one
   * is streamed, so the TG export (about 15 million rows) never has to fit.
   *
   * @param first `violations.csv` of [OracleCombination.first].
   * @param second `violations.csv` of [OracleCombination.second].
   * @param combination How the two are combined.
   * @param output The file to write.
   * @return The rows written and the number of distinct controllers among them.
   */
  fun combine(
      first: File,
      second: File,
      combination: OracleCombination,
      output: File
  ): Pair<Long, Int> {
    val firstHeader = header(first)
    val secondHeader = header(second)
    val firstValues = firstHeader.size - KEY_COLUMNS
    val secondValues = secondHeader.size - KEY_COLUMNS
    val firstIsSmall = first.length() <= second.length()
    val small = if (firstIsSmall) first else second
    val large = if (firstIsSmall) second else first

    // Key -> measure fields of the small file's rows; removed when the large file has the key too.
    val held = HashMap<Long, List<String>>()
    forEachRow(small) { key, fields -> held[key] = fields }

    var rows = 0L
    val controllers = HashSet<Int>()
    output.bufferedWriter().use { out ->
      out.appendLine(
          Csv.line(
              listOf("scenario_config_id", "controller_id") +
                  firstHeader.drop(KEY_COLUMNS) +
                  secondHeader.drop(KEY_COLUMNS) +
                  listOf("violates_${combination.first}", "violates_${combination.second}")))

      fun write(key: Long, firstFields: List<String>?, secondFields: List<String>?) {
        if (!combination.violates(firstFields != null, secondFields != null)) return
        val scenario = (key ushr 32).toInt()
        val controller = key.toInt()
        out.appendLine(
            Csv.line(
                listOf(scenario, controller) +
                    (firstFields ?: List(firstValues) { "" }) +
                    (secondFields ?: List(secondValues) { "" }) +
                    listOf(if (firstFields != null) 1 else 0, if (secondFields != null) 1 else 0)))
        controllers += controller
        rows++
      }

      forEachRow(large) { key, fields ->
        val other = held.remove(key)
        if (firstIsSmall) write(key, other, fields) else write(key, fields, other)
      }
      // Rows only in the small file.
      for ((key, fields) in held) {
        if (firstIsSmall) write(key, fields, null) else write(key, null, fields)
      }
    }
    return rows to controllers.size
  }

  private fun header(file: File): List<String> {
    val header = file.bufferedReader().use { it.readLine() }?.split(',').orEmpty()
    require(header.take(KEY_COLUMNS) == listOf("scenario_config_id", "controller_id")) {
      "$file does not start with scenario_config_id,controller_id"
    }
    return header
  }

  /** Calls [action] with the packed key and the measure fields of every data row of [file]. */
  private fun forEachRow(file: File, action: (Long, List<String>) -> Unit) {
    file.bufferedReader().useLines { lines ->
      lines.drop(1).forEach { line ->
        if (line.isEmpty()) return@forEach
        val fields = line.split(',')
        val key = (fields[0].toLong() shl 32) or (fields[1].toLong() and 0xFFFF_FFFFL)
        action(key, fields.subList(KEY_COLUMNS, fields.size))
      }
    }
  }
}
