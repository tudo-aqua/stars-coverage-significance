/*
 * Copyright 2025-2026 The STARS Coverage Significance Authors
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

import java.net.URI

plugins {
  kotlin("jvm") version "2.2.0"
  application
  id("com.diffplug.spotless") version "7.0.2"
  id("io.gitlab.arturbosch.detekt") version "1.23.8"
  kotlin("plugin.serialization") version "2.3.0"
}

repositories {
  mavenCentral()
  maven { url = URI("https://repo.eclipse.org/content/repositories/sumo-releases/") }
  maven { url = URI("https://central.sonatype.com/repository/maven-snapshots/") }
}

dependencies {
  testImplementation(kotlin("test-junit5"))
  testImplementation("org.junit.jupiter:junit-jupiter-api:5.9.2")
  testRuntimeOnly("org.junit.jupiter:junit-jupiter-engine:5.9.2")
  implementation(group = "tools.aqua", name = "stars-core")
  testImplementation(testFixtures("tools.aqua:stars-core"))
  implementation(group = "tools.aqua", name = "stars-logic-kcmftbl")
  detektPlugins(
      group = "io.gitlab.arturbosch.detekt", name = "detekt-rules-libraries", version = "1.23.8")

  implementation("org.jetbrains.exposed:exposed-core:0.53.0")
  implementation("org.jetbrains.exposed:exposed-jdbc:0.53.0")
  implementation("org.jetbrains.exposed:exposed-java-time:0.53.0")

  runtimeOnly("org.postgresql:postgresql:42.7.3")
  implementation(
      group = "org.jetbrains.kotlinx", name = "kotlinx-serialization-json", version = "1.9.0")
  implementation(group = "org.eclipse.sumo", name = "libsumo", version = "1.25.0")
  implementation("com.zaxxer:HikariCP:5.1.0")
}

detekt {
  basePath = rootProject.projectDir.absolutePath
  config.setFrom(files(rootProject.file("contrib/detekt-rules.yml")))
}

spotless {
  kotlin {
    licenseHeaderFile(rootProject.file("contrib/license-header.template.kt")).also {
      it.updateYearWithLatest(true)
    }
    ktfmt()
  }
  kotlinGradle {
    licenseHeaderFile(
            rootProject.file("contrib/license-header.template.kt"),
            "(import |@file|plugins |dependencyResolutionManagement|rootProject.name)")
        .also { it.updateYearWithLatest(true) }
    ktfmt()
  }
}

tasks.test { useJUnitPlatform() }

application { mainClass.set("tools.aqua.stars.coverage.significance.RunEvaluationKt") }

val prepareDatabaseAndSeedWithScenariosAndMutants by
    tasks.registering(JavaExec::class) {
      group = "application"
      description = "Prepares the database and seed the scenarios and mutants."
      dependsOn(tasks.run.get().taskDependencies)

      mainClass.set(
          "tools.aqua.stars.coverage.significance.PrepareDatabaseAndSeedWithScenariosAndMutantsKt")
      classpath = sourceSets.main.get().runtimeClasspath

      // optional
      // jvmArgs = listOf("-Xmx64g")
      // args = listOf("--flag", "value")
    }

val createChunkJobs by
    tasks.registering(JavaExec::class) {
      group = "application"
      description = "Create chunk jobs."
      dependsOn(tasks.run.get().taskDependencies)

      mainClass.set("tools.aqua.stars.coverage.significance.CreateChunkJobsKt")
      classpath = sourceSets.main.get().runtimeClasspath

      // optional
      // jvmArgs = listOf("-Xmx64g")
      // args = listOf("--flag", "value")
    }

val runEvaluation by
    tasks.registering(JavaExec::class) {
      group = "application"
      description = "Runs the evaluation."
      dependsOn(tasks.run.get().taskDependencies)

      mainClass.set("tools.aqua.stars.coverage.significance.RunEvaluationKt")
      classpath = sourceSets.main.get().runtimeClasspath

      // optional
      // jvmArgs = listOf("-Xmx64g")
      // args = listOf("--flag", "value")
    }

val startProgressMonitor by
    tasks.registering(JavaExec::class) {
      group = "application"
      description = "Start the progress monitor for evaluation."
      dependsOn(tasks.run.get().taskDependencies)

      mainClass.set("tools.aqua.stars.coverage.significance.StartProgressMonitorKt")
      classpath = sourceSets.main.get().runtimeClasspath

      // optional
      // jvmArgs = listOf("-Xmx64g")
      // args = listOf("--flag", "value")
    }

val runThresholdSweep by
    tasks.registering(JavaExec::class) {
      group = "application"
      description =
          "Threshold sweep for the TTC and TG oracles (test-bed plan step A.2a). Args: --maxPoolLoss=."
      dependsOn(tasks.run.get().taskDependencies)

      mainClass.set("tools.aqua.stars.coverage.significance.RunThresholdSweepKt")
      classpath = sourceSets.main.get().runtimeClasspath

      jvmArgs = listOf("-Xmx16g")
    }

val exportMutantFailures by
    tasks.registering(JavaExec::class) {
      group = "application"
      description =
          "Downloads the accident rows of scenario_mutant_outcomes for postEvaluation/mutant_failures/index.html. Args: --outputDir=, --mutantSourceDir=, --autopilotSource=."
      dependsOn(tasks.run.get().taskDependencies)

      mainClass.set("tools.aqua.stars.coverage.significance.RunMutantFailureExportKt")
      classpath = sourceSets.main.get().runtimeClasspath
      workingDir = rootProject.projectDir
    }

val exportDrawReport by
    tasks.registering(JavaExec::class) {
      group = "application"
      description =
          "Collects the draw results into data.js for postEvaluation/start_scenario_draws/index.html (files only, no database). Args: --drawDir=, --treeDir=."
      dependsOn(tasks.run.get().taskDependencies)

      mainClass.set("tools.aqua.stars.coverage.significance.RunDrawReportKt")
      classpath = sourceSets.main.get().runtimeClasspath
      workingDir = rootProject.projectDir
    }

val exportOracleViolations by
    tasks.registering(JavaExec::class) {
      group = "application"
      description =
          "Writes the (scenario, controller) rows of scenario_mutant_outcomes that violate the TTC or TG oracle to postEvaluation/oracle_violations/<oracle>/; ttc_or_tg and ttc_and_tg combine the two exports without the database. Args: --oracle=ttc|tg|ttc_or_tg|ttc_and_tg, --front=, --rear=, --rearMode=always|after_lane_change, --fromSweep=, --outputDir=."
      dependsOn(tasks.run.get().taskDependencies)

      mainClass.set("tools.aqua.stars.coverage.significance.RunOracleViolationExportKt")
      classpath = sourceSets.main.get().runtimeClasspath
      workingDir = rootProject.projectDir
    }

val exportStartScenarioFeatures by
    tasks.registering(JavaExec::class) {
      group = "application"
      description =
          "Writes one feature row per starting scenario for the decision trees to postEvaluation/start_scenario_trees/data/ and creates the tree result tables. Args: --outputDir=, --ttcNotClosing=, --vehicleLength=."
      dependsOn(tasks.run.get().taskDependencies)

      mainClass.set("tools.aqua.stars.coverage.significance.RunStartScenarioFeatureExportKt")
      classpath = sourceSets.main.get().runtimeClasspath
      workingDir = rootProject.projectDir
    }

val runStartScenarioDraws by
    tasks.registering(JavaExec::class) {
      group = "application"
      description =
          "Draw experiments (random, grouped) on the leaves of scenario_tree_runs, written to postEvaluation/start_scenario_draws/. Args: --treeRuns=, --oracle=, --strategies=, --repetitions=, --seed=, --suiteSizes=, --threads=, --outputDir=, --trainKillsCsv= (alias --accidentsCsv=), --scoreKillsCsv=."
      dependsOn(tasks.run.get().taskDependencies)

      mainClass.set("tools.aqua.stars.coverage.significance.RunStartScenarioDrawsKt")
      classpath = sourceSets.main.get().runtimeClasspath
      workingDir = rootProject.projectDir
    }

val runManualReplay by
    tasks.registering(JavaExec::class) {
      group = "application"
      description =
          "Re-simulates one (scenario, mutant) run: writes an FCD trace for sumoData/fcdReplay/fcdReplay.py and the per-tick TTC/TG values behind the min_* columns of scenario_mutant_outcomes to sumoData/fcdReplay/. Args: --scenarioId=, --mutantNumber= or --mutantId=, --outputDir=."
      dependsOn(tasks.run.get().taskDependencies)

      mainClass.set("tools.aqua.stars.coverage.significance.RunManualReplayKt")
      classpath = sourceSets.main.get().runtimeClasspath
      workingDir = rootProject.projectDir
    }

kotlin { jvmToolchain(21) }
