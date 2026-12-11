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

/** RFC 4180 CSV writing for the post-evaluation exports; `null` becomes an empty field. */
object Csv {

  /** The whole table as CSV text, header first. */
  fun table(header: List<String>, rows: List<List<Any?>>): String = buildString {
    appendLine(line(header))
    for (row in rows) appendLine(line(row))
  }

  /** One CSV line without the line break. */
  fun line(fields: List<Any?>): String = fields.joinToString(",") { field(it) }

  /** One field, quoted when it holds a comma, a quote or a line break. */
  fun field(value: Any?): String {
    val s = value?.toString() ?: return ""
    return if (s.any { it == ',' || it == '"' || it == '\n' }) "\"${s.replace("\"", "\"\"")}\""
    else s
  }
}
