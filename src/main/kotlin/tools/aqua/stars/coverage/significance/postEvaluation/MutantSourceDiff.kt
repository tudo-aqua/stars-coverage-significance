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
import kotlinx.serialization.Serializable

/**
 * One line of a mutant's diff against the unmutated `Autopilot.kt`, as in `git diff`.
 *
 * @property kind `" "` for context, `"-"` for a line of `Autopilot.kt` the mutant replaced, `"+"`
 *   for a line the mutant has instead.
 * @property line Line number in `Autopilot.kt` (context and `-` lines), `null` for `+` lines.
 * @property text The line, without trailing whitespace.
 */
@Serializable data class DiffLine(val kind: String, val line: Int?, val text: String)

/**
 * What one generated mutant changed.
 *
 * @property operator Mutation operator, from the generated comment.
 * @property line Line of the mutation in `Autopilot.kt`, from the generated comment.
 * @property oldValue Code the mutation replaced, from the generated comment.
 * @property newValue Code the mutation put in its place (empty for a removal).
 * @property diff The change as diff lines with [MutantSourceDiff.CONTEXT_LINES] lines of context,
 *   or empty if the mutant no longer lines up with `Autopilot.kt`.
 */
data class Mutation(
    val operator: String,
    val line: Int,
    val oldValue: String,
    val newValue: String,
    val diff: List<DiffLine>,
)

/**
 * Reads a generated `AutopilotMutant<N>.kt` and diffs it against the unmutated `Autopilot.kt`.
 *
 * A mutant is `Autopilot.kt` with another package, extra imports, another class name, one inserted
 * `AUTO GENERATED COMMENT` and one changed expression. After removing the first four, the files
 * differ only around the mutation, so trimming their common prefix and suffix leaves the change.
 */
object MutantSourceDiff {

  /** Unchanged lines shown before and after the change. */
  const val CONTEXT_LINES: Int = 2

  /** A larger changed region means the mutant was generated from another `Autopilot.kt`. */
  private const val MAX_CHANGED_LINES = 8

  private val mutationComment =
      Regex(
          """Mutation Operator: (\w+) Line number: (\d+) Id:\s*[\w-]+,\s*Old Operator:\s*(.*), New Operator:\s*(.*)""")

  private val mutantClassName = Regex("""\bAutopilotMutant\d+\b""")

  /**
   * Parses [mutantFile] and diffs it against [original].
   *
   * @param mutantFile A generated mutant source file.
   * @param original The lines of the unmutated `Autopilot.kt`.
   * @return The mutation, or `null` if the file or its generated comment is missing.
   */
  fun read(mutantFile: File, original: List<String>): Mutation? {
    if (!mutantFile.isFile) return null
    val lines = mutantFile.readLines()
    val start = lines.indexOfFirst { "AUTO GENERATED COMMENT" in it }
    if (start < 0) return null
    val end = (start until lines.size).firstOrNull { "*/" in lines[it] } ?: return null
    val comment =
        lines
            .subList(start, end + 1)
            .joinToString(" ") {
              it.substringBefore("*/").trim().removePrefix("/**").removePrefix("*").trim()
            }
            .trim()
    val match = mutationComment.find(comment) ?: return null

    // The comment opens with "/**" on the line before the one holding "AUTO GENERATED COMMENT".
    val commentStart = if (lines.getOrNull(start - 1)?.trim() == "/**") start - 1 else start
    val withoutComment = lines.filterIndexed { i, _ -> i !in commentStart..end }
    return Mutation(
        operator = match.groupValues[1],
        line = match.groupValues[2].toInt(),
        oldValue = match.groupValues[3].trim(),
        newValue = match.groupValues[4].trim(),
        diff = diff(original, withoutComment.map { mutantClassName.replace(it, "Autopilot") }),
    )
  }

  /** Diff of two files that differ in one region, ignoring package, import and blank lines. */
  private fun diff(original: List<String>, mutant: List<String>): List<DiffLine> {
    val a = comparable(original)
    val b = comparable(mutant)
    var prefix = 0
    while (prefix < a.size && prefix < b.size && a[prefix].second == b[prefix].second) prefix++
    var suffix = 0
    while (suffix < a.size - prefix &&
        suffix < b.size - prefix &&
        a[a.size - 1 - suffix].second == b[b.size - 1 - suffix].second) suffix++

    val removed = a.subList(prefix, a.size - suffix)
    val added = b.subList(prefix, b.size - suffix)
    if (removed.isEmpty() && added.isEmpty()) return emptyList()
    if (removed.size > MAX_CHANGED_LINES || added.size > MAX_CHANGED_LINES) return emptyList()

    val before = a.subList(maxOf(0, prefix - CONTEXT_LINES), prefix)
    val after = a.subList(a.size - suffix, minOf(a.size, a.size - suffix + CONTEXT_LINES))
    return before.map { DiffLine(" ", it.first, it.second) } +
        removed.map { DiffLine("-", it.first, it.second) } +
        added.map { DiffLine("+", null, it.second) } +
        after.map { DiffLine(" ", it.first, it.second) }
  }

  /** `(1-based line number, line)` pairs without package, import and blank lines. */
  private fun comparable(lines: List<String>): List<Pair<Int, String>> =
      lines
          .mapIndexed { i, l -> i + 1 to l.trimEnd() }
          .filterNot { (_, l) ->
            l.isBlank() || l.startsWith("package ") || l.startsWith("import ")
          }
}
