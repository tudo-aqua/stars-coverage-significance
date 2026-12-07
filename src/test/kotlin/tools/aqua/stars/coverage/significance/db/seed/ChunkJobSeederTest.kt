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

package tools.aqua.stars.coverage.significance.db.seed

import kotlin.test.Test
import kotlin.test.assertEquals

/** Tests [ChunkJobSeeder.openChunks]. */
class ChunkJobSeederTest {

  /** Without done ranges, the whole range is chunked, with a shorter last chunk. */
  @Test
  fun `chunks the whole range without done ranges`() {
    assertEquals(
        listOf(1L to 200L, 201L to 400L, 401L to 450L),
        ChunkJobSeeder.openChunks(450, 200, emptyList()))
  }

  /** Scenarios seeded later are chunked from the end of the last done job on. */
  @Test
  fun `chunks only the scenarios after the done jobs`() {
    assertEquals(
        listOf(476L to 675L, 676L to 700L),
        ChunkJobSeeder.openChunks(700, 200, listOf(401L..475L, 1L..200L, 201L..400L)))
  }

  /** A gap between done jobs, for example a failed job of an earlier run, becomes its own chunk. */
  @Test
  fun `chunks the gaps between done jobs`() {
    assertEquals(
        listOf(201L to 400L), ChunkJobSeeder.openChunks(600, 200, listOf(1L..200L, 401L..600L)))
  }

  /** Overlapping done ranges and done ranges beyond the last scenario leave nothing open. */
  @Test
  fun `handles overlapping done ranges`() {
    assertEquals(
        emptyList(), ChunkJobSeeder.openChunks(300, 200, listOf(1L..200L, 150L..350L, 100L..120L)))
  }
}
