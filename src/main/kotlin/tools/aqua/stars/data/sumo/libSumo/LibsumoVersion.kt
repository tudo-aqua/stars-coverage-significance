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

import java.util.Properties
import org.eclipse.sumo.libsumo.Simulation

/**
 * Versions of the libsumo Java bindings and of the native SUMO library they call.
 *
 * Java loads the native library by name and never checks its version, so bindings of one SUMO
 * release can run on the native library of another. That is unsupported: a call can fail, or
 * silently simulate with the other release's behaviour. [requireMatching] turns this into an error
 * before any simulation runs.
 */
object LibsumoVersion {
  private const val POM_PROPERTIES = "/META-INF/maven/org.eclipse.sumo/libsumo/pom.properties"

  /** Version of the libsumo Java bindings on the classpath, from their Maven metadata. */
  fun bindings(): String =
      checkNotNull(Simulation::class.java.getResourceAsStream(POM_PROPERTIES)) {
            "The libsumo jar has no $POM_PROPERTIES; cannot determine its version."
          }
          .use { stream -> Properties().apply { load(stream) } }
          .getProperty("version")
          .let { checkNotNull(it) { "$POM_PROPERTIES has no version." } }

  /**
   * Version of the native SUMO library, as reported by the library itself (for example `1.25.0`).
   * Loads the library if it is not loaded yet.
   */
  fun native(): String {
    Simulation.preloadLibraries()
    return Simulation.getVersion().second.removePrefix("SUMO").trim()
  }

  /**
   * Throws if the native SUMO library and the Java bindings come from different SUMO releases.
   *
   * @return The common version.
   */
  fun requireMatching(): String {
    val bindings = bindings()
    val native = native()
    check(native == bindings) {
      "SUMO version mismatch: the native library is $native but the libsumo Java bindings are " +
          "$bindings. Install SUMO $bindings (see the Dockerfile) or change the libsumo " +
          "dependency in build.gradle.kts, so that both match."
    }
    return native
  }
}
