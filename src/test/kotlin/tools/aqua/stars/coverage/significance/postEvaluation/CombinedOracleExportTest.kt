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
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * Tests for [CombinedOracleExport.combine] on two small hand-written violation files: rows (1,1)
 * and (2,5) are in both, (3,5) only in TTC, (4,1) and (5,7) only in TG.
 */
class CombinedOracleExportTest {

  private val dir = createTempDirectory("combined").toFile()

  private val ttc =
      File(dir, "ttc.csv").apply {
        writeText(
            "scenario_config_id,controller_id,min_front_ttc,min_rear_ttc_after_lc\n" +
                "1,1,0.5,\n2,5,,1.0\n3,5,0.7,0.9\n")
      }

  private val tg =
      File(dir, "tg.csv").apply {
        writeText(
            "scenario_config_id,controller_id,min_front_tg,min_rear_tg_after_lc\n" +
                "4,1,0.3,\n1,1,0.2,0.4\n2,5,,0.1\n5,7,0.6,\n")
      }

  /** Data rows of [file] as sorted lines, the header dropped. */
  private fun rows(file: File) = file.readLines().drop(1).filter { it.isNotEmpty() }.sorted()

  private fun combine(name: String, first: File = ttc, second: File = tg): Pair<File, Long> {
    val out = File(dir, "$name.csv")
    val (rows, _) =
        CombinedOracleExport.combine(first, second, OracleCombination.parse(name)!!, out)
    return out to rows
  }

  /** OR keeps every row of either file, with the other file's measures empty. */
  @Test
  fun `or keeps the rows of both files`() {
    val (out, n) = combine("ttc_or_tg")
    assertEquals(5, n)
    assertEquals(
        "scenario_config_id,controller_id,min_front_ttc,min_rear_ttc_after_lc," +
            "min_front_tg,min_rear_tg_after_lc,violates_ttc,violates_tg",
        out.readLines().first())
    assertEquals(
        listOf(
            "1,1,0.5,,0.2,0.4,1,1",
            "2,5,,1.0,,0.1,1,1",
            "3,5,0.7,0.9,,,1,0",
            "4,1,,,0.3,,0,1",
            "5,7,,,0.6,,0,1"),
        rows(out))
  }

  /** AND keeps only the rows in both files. */
  @Test
  fun `and keeps the rows in both files`() {
    val (out, n) = combine("ttc_and_tg")
    assertEquals(2, n)
    assertEquals(listOf("1,1,0.5,,0.2,0.4,1,1", "2,5,,1.0,,0.1,1,1"), rows(out))
  }

  /** The column order follows the name, whichever file is the smaller one held in memory. */
  @Test
  fun `column order follows the name, not the file sizes`() {
    val (out, _) = combine("tg_or_ttc", first = tg, second = ttc)
    assertEquals(
        listOf(
            "1,1,0.2,0.4,0.5,,1,1",
            "2,5,,0.1,,1.0,1,1",
            "3,5,,,0.7,0.9,0,1",
            "4,1,0.3,,,,1,0",
            "5,7,0.6,,,,1,0"),
        rows(out))
  }

  /** Names parse case-insensitively; plain oracles are no combination. */
  @Test
  fun `combination names parse`() {
    assertEquals(OracleCombination("ttc", "and", "tg"), OracleCombination.parse("TTC_AND_TG"))
    assertEquals("ttc_or_tg", OracleCombination.parse("ttc_or_tg")!!.name)
    assertNull(OracleCombination.parse("ttc"))
    assertFailsWith<IllegalArgumentException> { OracleCombination.parse("tg_or_tg") }
  }
}
