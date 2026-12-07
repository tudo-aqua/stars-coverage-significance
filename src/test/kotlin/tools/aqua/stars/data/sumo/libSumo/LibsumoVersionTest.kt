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

package tools.aqua.stars.data.sumo.libSumo

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Tests for [LibsumoVersion]. Requires the native libsumo/SUMO runtime of the same release as the
 * libsumo dependency in `build.gradle.kts` (as installed in the project's Docker image).
 */
class LibsumoVersionTest {

  /** The bindings version is a release number such as `1.25.0`. */
  @Test
  fun `the bindings version is read from the libsumo jar`() {
    assertTrue(Regex("""\d+\.\d+\.\d+""").matches(LibsumoVersion.bindings()))
  }

  /** The native library reports its bare release number, without the `SUMO` prefix. */
  @Test
  fun `the native version is a bare release number`() {
    assertTrue(Regex("""\d+\.\d+\.\d+""").matches(LibsumoVersion.native()))
  }

  /** With matching releases installed, the check passes and returns the common version. */
  @Test
  fun `matching versions pass the check`() {
    assertEquals(LibsumoVersion.bindings(), LibsumoVersion.requireMatching())
  }
}
