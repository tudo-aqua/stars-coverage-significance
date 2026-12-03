#!/usr/bin/env bash
set -euo pipefail

OUT_DIR="${OUT_DIR:-/out}"

echo "[INFO] Cleaning existing mutations"
rm -rf /repo/src/main/kotlin/tools/aqua/stars/sumo/mutants
rm -rf OUT_DIR

echo "[INFO] Mutating Autopilot.kt"
echo "[INFO] Using the following mutant-kraken configuration:"

cd /repo/src/main/kotlin/tools/aqua/stars/sumo/

more mutantkraken.config.json | cat
echo

echo "[INFO] Run mutant-kraken on Autopilot.kt"
mutant-kraken mutate || true

echo "[INFO] Error expected, as gradle should not be called."

count=$(find mutant-kraken-dist/mutations -type f ! -name 'mutations.json' | grep -c .)
echo "[INFO] Successfully created $count mutants"

MUT_DIR="${1:-mutant-kraken-dist/mutations}"
TARGET_PKG="tools.aqua.stars.sumo.mutants"
SOURCE_PKG="tools.aqua.stars.sumo"
ORIGINAL_SRC="Autopilot.kt"

# Types of $SOURCE_PKG that Autopilot.kt may reference. A mutant is moved into $TARGET_PKG, so
# whichever of them it still mentions has to be imported there; the layered controller uses several
# (the unmutated actuator and the hazard-check counters among them), not just the base class. Only
# the ones actually mentioned are imported, so no generated file carries an unused import.
SAME_PACKAGE_TYPES=(
  ControlCommand
  EgoState
  HighwayLane
  LaneChangeDirection
  Mutant
  MutantManeuver
  SafetyCheck
  SafetyCheckCounters
  VehicleActuator
)
MUTATIONS_JSON="$MUT_DIR/mutations.json"

# ---------------------------------------------------------------------------
# mutations.json is a map from each mutated source file to its "mutations" array. Every record
# names the operator that produced it ("mutation_type") and the file it was written to
# ("mutant_file_name", "<id>_Autopilot.kt"). mutant-kraken writes the records in a fixed order
# (by position in the source, then operator, then replacement), so numbering the mutants in record
# order gives the same AutopilotMutantN for the same Autopilot.kt in every run.
# ---------------------------------------------------------------------------
if [[ ! -f "$MUTATIONS_JSON" ]]; then
  echo "[ERROR] $MUTATIONS_JSON not found." >&2
  exit 1
fi

echo "[INFO] Renaming + repackaging mutant files into ${TARGET_PKG}"
counter=1
mutant_names=()
mutation_types=()

while IFS=$'\t' read -r mutant_file_name mutation_type; do
  # Defensively strip a stray trailing \r from the last field (read only strips \n).
  mutation_type="${mutation_type%$'\r'}"
  file="$MUT_DIR/$mutant_file_name"
  if [[ ! -f "$file" ]]; then
    echo "[ERROR] $file is listed in $MUTATIONS_JSON but does not exist." >&2
    exit 1
  fi

  new_base="AutopilotMutant${counter}"
  new_file="$MUT_DIR/${new_base}.kt"

  perl -0777 -pe "
    # 1) rewrite the first package line
    s/^([ \t]*package)[ \t]+[^\n;]+/\1 $TARGET_PKG/m;

    # 2) rename class/type token Autopilot -> AutopilotMutantX
    s/\bAutopilot\b/$new_base/g;
  " "$file" > "$new_file"

  # 3) import the $SOURCE_PKG types this mutant still references. The import block is inserted
  #    right after the package line; spotlessApply sorts it in afterwards, as it already has to for
  #    everything else these files contain.
  : > "$MUT_DIR/.imports"
  for type in "${SAME_PACKAGE_TYPES[@]}"; do
    if grep -Eq "(^|[^A-Za-z0-9_])${type}([^A-Za-z0-9_]|$)" "$new_file"; then
      if ! grep -Eq "^[ \t]*import[ \t]+${SOURCE_PKG//./\\.}\.${type}[ \t]*$" "$new_file"; then
        echo "import $SOURCE_PKG.$type" >> "$MUT_DIR/.imports"
      fi
    fi
  done
  if [[ -s "$MUT_DIR/.imports" ]]; then
    sed -i "0,/^package /{/^package /r $MUT_DIR/.imports
}" "$new_file"
  fi
  rm -f "$MUT_DIR/.imports"

  rm -f "$file"
  mutant_names+=("$new_base")
  mutation_types+=("$mutation_type")
  counter=$((counter + 1))
done < <(
  jq -r --arg suffix "$ORIGINAL_SRC" '
    to_entries
    | map(select(.key | endswith($suffix)))
    | if length == 0 then error("no mutations.json entry ending in \($suffix)") else .[0] end
    | .value.mutations[]
    | [.mutant_file_name, .mutation_type] | @tsv
  ' "$MUTATIONS_JSON"
)

echo "[INFO] Collected ${#mutant_names[@]} mutants"

# Group mutant indices (1-based, matching mutant_names) by the operator that produced them.
declare -A operator_indices=()
for ((i = 0; i < ${#mutant_names[@]}; i++)); do
  idx=$((i + 1))
  op="${mutation_types[$i]}"
  # Plain assignment with a ":-" default, not "+=" - appending onto a not-yet-existing
  # associative-array key via "+=" trips "unbound variable" under "set -u" in bash.
  operator_indices["$op"]="${operator_indices["$op"]:-}$idx "
done

# ArithmeticReplacementOperator -> arithmeticReplacementOperatorMutants
kotlin_property_name_for_operator() {
  local op="$1"
  local first="${op:0:1}"
  local rest="${op:1}"
  printf '%s%sMutants' "$(tr '[:upper:]' '[:lower:]' <<< "$first")" "$rest"
}

echo "[INFO] Writing mutant registry Kotlin file."
registry_file="$MUT_DIR/AutopilotMutants.kt"

echo "[INFO] Writing registry: $registry_file"

{
  echo "package $TARGET_PKG"
  echo
  echo "import kotlin.reflect.KClass"
  echo "import kotlin.reflect.full.createInstance"
  echo "import $SOURCE_PKG.Mutant"
  echo
  echo "/** AUTO-GENERATED: registry of all Autopilot mutants. */"
  echo "object AutopilotMutants {"

  # One Set<Pair<Int, KClass<out Mutant>>> per mutation operator actually observed (see
  # mutantkraken.config.json's "general.operators" list) - unlike a hand-curated grouping, this
  # always reflects exactly which single-point mutation created each class, not a manual/combined
  # category. Each entry carries its byIndex index alongside the class (not just a bare
  # Set<KClass<out Mutant>>) so byIndex can later be assembled from a combination of these sets
  # (e.g. "(arithmeticReplacementOperatorMutants + logicalReplacementOperatorMutants).toMap()")
  # instead of hand-commenting lines out of one big mapOf(...).
  operator_prop_names=()
  for op in $(printf '%s\n' "${!operator_indices[@]}" | sort); do
    prop_name=$(kotlin_property_name_for_operator "$op")
    operator_prop_names+=("$prop_name")
    echo "  /** All mutants generated by mutant-kraken's [$op] operator, keyed by their [byIndex] index. */"
    echo "  val $prop_name ="
    echo "      setOf("
    read -ra idxs <<< "${operator_indices[$op]}"
    for idx in "${idxs[@]}"; do
      name="${mutant_names[$((idx - 1))]}"
      echo "          $idx to ${name}::class,"
    done
    echo "      )"
    echo
  done

  # Simple union of every operator group above, rather than a separately hand-maintained mapOf(...)
  # - keeps byIndex in sync with the sets above by construction instead of by convention.
  echo "  /** Mapping from index to the corresponding mutant class - the union of every operator group above. */"
  echo "  val byIndex: Map<Int, KClass<out Mutant>> ="
  if [[ ${#operator_prop_names[@]} -eq 0 ]]; then
    echo "      emptyMap()"
  else
    echo "      ("
    for i in "${!operator_prop_names[@]}"; do
      if [[ $i -eq 0 ]]; then
        echo "          ${operator_prop_names[$i]}"
      else
        echo "              + ${operator_prop_names[$i]}"
      fi
    done
    echo "      ).toMap()"
  fi
  echo
  echo "  /**"
  echo "   * Creates a new instance of the [Mutant] at the given [index]."
  echo "   *"
  echo "   * @param index The index of the [Mutant] that should be instantiated."
  echo "   * @return The instantiated Mutant."
  echo "   */"
  echo "  fun create(index: Int): Mutant {"
  echo "    if (index == -1) {"
  echo "      return tools.aqua.stars.sumo.Autopilot()"
  echo "    }"
  echo "    return byIndex[index]?.createInstance() ?: error(\"No mutant for index=\$index\")"
  echo "  }"
  echo
  echo "  /**"
  echo "   * Creates a list of new instances of [Mutant] in the range [from]..[toInclusive]."
  echo "   *"
  echo "   * @param from The start index of the range (inclusive)."
  echo "   * @param toInclusive The end index of the range (inclusive)."
  echo "   * @return A list of new instances of [Mutant] in the range [from]..[toInclusive]."
  echo "   */"
  echo "  fun createRange(from: Int, toInclusive: Int): List<Mutant> ="
  echo "    (from..toInclusive).map { create(it) }"
  echo "}"
} > "$registry_file"

echo "[Info] Copying mutants to /out"
cp -r "${MUT_DIR}"/. "${OUT_DIR}"
