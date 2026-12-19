"""
Decision trees on starting scenarios (docs/test-bed-plan.md, steps A.2, A.3 and C).

Learns one single-tree LightGBM model per leaf bound on a kill matrix of
(starting scenario, mutant) pairs and assigns a leaf to every starting scenario. Currently
implemented: the oracles G0 (accident), TTC and TG ("dangerous distance", D1), their combinations
TTC_OR_TG and TTC_AND_TG, the lane-change oracle LC, and the condition
"full" (train and score on all mutants, D6 step 1, D7).

Inputs (all files, no database reads):
    <features_dir>/features.csv.gz, features.json   ./gradlew exportStartScenarioFeatures
    <outcomes_dir>/controllers.csv                  ./gradlew exportMutantFailures
    kills_file (scenario_config_id, controller_id per violating row, baseline included):
        G0:      <outcomes_dir>/accidents.csv       ./gradlew exportMutantFailures (the default)
        TTC, TG, TTC_OR_TG, TTC_AND_TG, LC:
                 <dir>/violations.csv               ./gradlew exportOracleViolations --args="--oracle=..."
                 Its thresholds.json, if present, is copied into the run's config as
                 oracle_thresholds.

Outputs:
    database: one row per leaf bound in scenario_tree_runs, plus scenario_leaf_assignments and
              scenario_tree_run_mutants (tables created by exportStartScenarioFeatures); skipped
              with --no-db
    always:   <out_dir>/run_<id>/ with tree.txt, tree.dot, leaf_stats.csv, mutants.csv,
              config.json and run.log

Database: the study database, as for the Kotlin tools (DbBootstrap.kt): PgBouncer on
ls14-sting1.cs.tu-dortmund.de:6432, database, user and password "stars". The environment variables
DB_HOST, DB_PORT, DB_NAME, DB_USER and DB_PASSWORD override single parts, --uri the whole URI.

Exit codes: 0 done, 3 (EXIT_NOTHING_TO_LEARN) no training mutant has a kill, 1 any other error.

Usage:
    python learn_start_scenario_trees.py --config config.full.json [--no-db | --uri postgresql://...]
        [--n-trials N] [--leaf-bounds 16,68] [--set key.sub=json_value ...]
        [--verify-collapse N] [--n-jobs N]

How the rows are built (step C, "collapsed rows"): every valid scenario becomes two rows with the
same features, one labelled 1 with weight = killed (scenario, training mutant) pairs and one
labelled 0 with weight = not-killed pairs. For a single tree this gives the same splits as one row
per pair. Rows with zero weight are kept, so LightGBM's min_data_in_leaf counts 2 rows per
scenario: min_data_in_leaf = 2 * min_leaf_scenarios. --verify-collapse checks the equivalence.

Dependencies: see requirements.txt.
"""

from __future__ import annotations

import argparse
import contextlib
import copy
import csv
import datetime as dt
import io
import json
import os
import subprocess
import sys
import time
from pathlib import Path
from typing import Dict, List, Optional, Tuple

import lightgbm as lgb
import numpy as np
import polars as pl

import tree_report

REPO_ROOT = Path(__file__).resolve().parents[2]
ROLE_BASELINE = "baseline"
ROLE_MUTANT = "mutant"
ORACLES = ("G0", "TTC", "TG", "TTC_OR_TG", "TTC_AND_TG", "LC")

# Exit code when no training mutant has a kill (e.g. an oracle no run violates): nothing is
# learned or written. run_analysis_pipeline.sh skips that oracle on this code; every other error
# exits with 1.
EXIT_NOTHING_TO_LEARN = 3

# The study database; the same defaults and overrides as DbBootstrap.kt.
DB_URI = "postgresql://{user}:{password}@{host}:{port}/{name}".format(
    user=os.environ.get("DB_USER", "stars"),
    password=os.environ.get("DB_PASSWORD", "stars"),
    host=os.environ.get("DB_HOST", "ls14-sting1.cs.tu-dortmund.de"),
    port=os.environ.get("DB_PORT", "6432"),
    name=os.environ.get("DB_NAME", "stars"),
)


# ── Configuration ────────────────────────────────────────────────────────────────────────────────


def load_config(args: argparse.Namespace) -> dict:
    with open(args.config, encoding="utf-8") as f:
        config = json.load(f)
    for item in args.set or []:
        key, _, raw = item.partition("=")
        if not raw:
            sys.exit(f"--set expects key=value, got {item!r}")
        try:
            value = json.loads(raw)
        except json.JSONDecodeError:
            value = raw
        target = config
        parts = key.split(".")
        for part in parts[:-1]:
            target = target.setdefault(part, {})
        target[parts[-1]] = value
    if args.n_trials is not None:
        config["n_trials"] = args.n_trials
    if args.leaf_bounds:
        config["leaf_bounds"] = [int(b) for b in args.leaf_bounds.split(",")]
    if config.get("oracle") not in ORACLES:
        sys.exit(f"Unknown oracle {config.get('oracle')!r}; implemented are {ORACLES}")
    if config["oracle"] != "G0" and not config.get("kills_file"):
        sys.exit(f"Oracle {config['oracle']} needs kills_file (violations.csv of "
                 f"./gradlew exportOracleViolations)")
    return config


def resolve(path: str) -> Path:
    p = Path(path)
    return p if p.is_absolute() else REPO_ROOT / p


def git_commit() -> Optional[str]:
    try:
        sha = subprocess.run(
            ["git", "rev-parse", "HEAD"], cwd=REPO_ROOT, capture_output=True, text=True, check=True
        ).stdout.strip()
        dirty = subprocess.run(
            ["git", "status", "--porcelain", "--untracked-files=no"],
            cwd=REPO_ROOT, capture_output=True, text=True, check=True,
        ).stdout.strip()
        return sha + ("-dirty" if dirty else "")
    except (OSError, subprocess.CalledProcessError):
        return None


# ── Data ─────────────────────────────────────────────────────────────────────────────────────────


class Data:
    """Features of every scenario plus the cleaned kill matrix of one oracle (steps A.2, A.3)."""

    def __init__(self, config: dict):
        features_dir = resolve(config["features_dir"])
        outcomes_dir = resolve(config["outcomes_dir"])
        kills_file = resolve(config.get("kills_file") or str(outcomes_dir / "accidents.csv"))
        thresholds_file = kills_file.with_name("thresholds.json")
        if config["oracle"] != "G0" and thresholds_file.is_file():
            with open(thresholds_file, encoding="utf-8") as f:
                config["oracle_thresholds"] = json.load(f)
        print(f"Oracle {config['oracle']}, kills from {kills_file}")
        if "oracle_thresholds" in config:
            print(f"Oracle thresholds: {json.dumps(config['oracle_thresholds']['thresholds'])}")

        with open(features_dir / "features.json", encoding="utf-8") as f:
            info = json.load(f)
        self.feature_info = info
        groups: Dict[str, List[str]] = info["featureGroups"]
        enabled = config["feature_groups"]
        unknown = sorted(set(enabled) - set(groups))
        if unknown:
            sys.exit(f"Unknown feature groups {unknown}; the export has {sorted(groups)}")
        self.feature_columns = [c for g, cols in groups.items() if enabled.get(g, False) for c in cols]
        if not self.feature_columns:
            sys.exit("No feature group enabled.")
        print(f"Feature groups enabled:  {', '.join(g for g in groups if enabled.get(g, False))}")
        print(f"Feature groups disabled: {', '.join(g for g in groups if not enabled.get(g, False))}")
        print(f"Feature columns:         {len(self.feature_columns)}")

        df = pl.read_csv(
            features_dir / info["featureFile"],
            columns=["scenario_config_id"] + self.feature_columns,
            schema_overrides={
                "scenario_config_id": pl.Int64,
                **{c: pl.Float32 for c in self.feature_columns},
            },
        ).sort("scenario_config_id")
        if df.height != info["rowCount"]:
            sys.exit(f"features.csv.gz has {df.height} rows, features.json says {info['rowCount']}")
        self.scenario_ids = df["scenario_config_id"].to_numpy()
        self.X = df.select(self.feature_columns).to_numpy().astype(np.float32, copy=False)
        del df
        self.n_scenarios = len(self.scenario_ids)
        print(f"Scenarios:               {self.n_scenarios:,}")

        controllers = pl.read_csv(
            outcomes_dir / "controllers.csv",
            columns=["controller_id", "mutant_number", "class_name", "role", "operator", "rows"],
            infer_schema_length=0,
        ).with_columns(
            pl.col("controller_id").cast(pl.Int64),
            pl.col("mutant_number").cast(pl.Int64),
            pl.col("rows").cast(pl.Int64),
            pl.col("operator").fill_null(""),
        )
        incomplete = controllers.filter(pl.col("rows") != self.n_scenarios)
        if incomplete.height and not config.get("allow_incomplete", False):
            sys.exit(
                f"{incomplete.height} controllers do not have one outcome row per scenario "
                f"({self.n_scenarios:,}), e.g. {incomplete.head(5).rows()}. Finish the evaluation "
                f"or set allow_incomplete (missing rows then count as 'no violation')."
            )
        self.controllers = {r["controller_id"]: r for r in controllers.to_dicts()}
        baselines = [c for c, r in self.controllers.items() if r["role"] == ROLE_BASELINE]
        if len(baselines) != 1:
            sys.exit(f"Expected exactly one baseline controller, found {baselines}")
        self.baseline_id = baselines[0]

        violations = pl.read_csv(
            kills_file,
            columns=["scenario_config_id", "controller_id"],
            schema_overrides={"scenario_config_id": pl.Int64, "controller_id": pl.Int64},
        )
        index = np.searchsorted(self.scenario_ids, violations["scenario_config_id"].to_numpy())
        known = (index < self.n_scenarios) & (
            self.scenario_ids[np.minimum(index, self.n_scenarios - 1)]
            == violations["scenario_config_id"].to_numpy()
        )
        if not known.all():
            sys.exit(f"{int((~known).sum())} violation rows refer to scenarios without features")
        violation_controllers = violations["controller_id"].to_numpy()

        # A.2: kill = mutant violates the oracle and the baseline does not in the same scenario
        # (D9); scenarios the baseline violates leave the pool.
        baseline_rows = index[violation_controllers == self.baseline_id]
        self.valid = np.ones(self.n_scenarios, dtype=bool)
        self.valid[baseline_rows] = False
        self.baseline_violations = self.scenario_ids[np.sort(baseline_rows)]
        print(f"Baseline violations:     {len(baseline_rows):,} scenarios (removed from the pool)")
        print(f"Valid scenarios:         {int(self.valid.sum()):,}")

        mutant_ids = sorted(c for c, r in self.controllers.items() if r["role"] == ROLE_MUTANT)
        kills: Dict[int, np.ndarray] = {}
        for m in mutant_ids:
            rows = np.unique(index[violation_controllers == m])
            kills[m] = rows[self.valid[rows]]
        self.kills = kills

        # Baseline-violating scenarios that at least one mutant avoids (logged, as step A.2 asks).
        if len(baseline_rows):
            mutant_rows = np.isin(violation_controllers, mutant_ids)
            per_scenario = np.bincount(index[mutant_rows], minlength=self.n_scenarios)
            avoided = int((per_scenario[baseline_rows] < len(mutant_ids)).sum())
            print(f"Baseline-violating scenarios some mutant avoids: {avoided:,}")

        # A.3: drop never-killing mutants, group identical kill columns.
        self.never_kills = [m for m in mutant_ids if len(kills[m]) == 0]
        groups_by_column: Dict[bytes, List[int]] = {}
        for m in mutant_ids:
            if len(kills[m]):
                groups_by_column.setdefault(kills[m].tobytes(), []).append(m)
        self.kill_groups: List[List[int]] = sorted(groups_by_column.values(), key=lambda g: g[0])
        self.group_of = {m: gi for gi, g in enumerate(self.kill_groups) for m in g}
        print(
            f"Mutants:                 {len(mutant_ids):,} "
            f"({len(mutant_ids) - len(self.never_kills):,} kill, "
            f"{len(self.never_kills):,} never kill and are dropped)"
        )
        print(f"Distinct kill columns:   {len(self.kill_groups):,}")
        for gi, g in enumerate(self.kill_groups):
            killed = self.scenario_ids[kills[g[0]]]
            shown = ", ".join(str(s) for s in killed[:8]) + (" ..." if len(killed) > 8 else "")
            print(
                f"  group {gi}: {len(killed):,} scenarios [{shown}]; mutants "
                + ", ".join(f"{m} (#{self.controllers[m]['mutant_number']}, "
                            f"{self.controllers[m]['operator'] or '?'})" for m in g)
            )

    def operator(self, m: int) -> str:
        return self.controllers[m]["operator"] or "?"

    def pos_counts(self, mutants: List[int]) -> np.ndarray:
        """Per scenario: number of `mutants` that kill it (0 for invalid scenarios)."""
        counts = np.zeros(self.n_scenarios, dtype=np.float64)
        for m in mutants:
            np.add.at(counts, self.kills[m], 1.0)
        return counts


# ── Condition (docs/test-bed-plan.md, section 5) ─────────────────────────────────────────────────


def select_condition(config: dict, data: Data) -> Tuple[List[int], List[int], Dict[int, str]]:
    """Returns (training mutants, scoring mutants, role per controller).

    Only "full" is implemented: train and score on every killing mutant (one representative per
    kill group with dedup_mutants). The reduced-data conditions of section 5 (random pairs, random
    scenarios, random mutants, by operator) go here.
    """
    kind = config["condition"]["type"]
    dedup = config.get("dedup_mutants", True)
    if kind != "full":
        raise NotImplementedError(f"Condition {kind!r} is not implemented yet; only 'full' is.")

    roles: Dict[int, str] = {}
    candidates: List[int] = []
    for g in data.kill_groups:
        keep = g[:1] if dedup else g
        candidates += keep
        for m in g:
            roles[m] = "train_score" if m in keep else "duplicate"
    for m in data.never_kills:
        roles[m] = "never_kills"
    roles[data.baseline_id] = "baseline"
    for c, r in data.controllers.items():
        roles.setdefault(c, r["role"])  # e.g. aipilot: never a training mutant
    return sorted(candidates), sorted(candidates), roles


# ── Tree fitting ─────────────────────────────────────────────────────────────────────────────────


def balanced_weights(pos: np.ndarray, neg: np.ndarray) -> np.ndarray:
    """Collapsed-row weights [pos..., neg...] with both classes scaled to the same total."""
    total_pos, total_neg = pos.sum(), neg.sum()
    scale = total_neg / total_pos if total_pos > 0 else 1.0
    return np.concatenate([pos * scale, neg])


def weighted_auc(scores: np.ndarray, pos_w: np.ndarray, neg_w: np.ndarray) -> float:
    """ROC-AUC of per-scenario scores with positive and negative pair weights per scenario.

    Equal to sklearn's roc_auc_score on the collapsed rows with sample weights (ties count half);
    computed over the distinct scores, of which a tree has only as many as leaves.
    """
    uniq, inv = np.unique(scores, return_inverse=True)
    p = np.bincount(inv, weights=pos_w, minlength=len(uniq))
    n = np.bincount(inv, weights=neg_w, minlength=len(uniq))
    total_p, total_n = p.sum(), n.sum()
    if total_p <= 0 or total_n <= 0:
        return float("nan")
    neg_below = np.cumsum(n) - n
    return float((p * (neg_below + 0.5 * n)).sum() / (total_p * total_n))


def make_params(hp: dict, n_jobs: int, seed: int) -> dict:
    return dict(
        objective="binary",
        learning_rate=1.0,
        num_leaves=hp["num_leaves"],
        max_depth=hp["max_depth"],
        min_data_in_leaf=2 * hp["min_leaf_scenarios"],
        min_split_gain=hp["min_split_gain"],
        num_threads=n_jobs,
        seed=seed,
        deterministic=True,
        force_col_wise=True,
        verbose=-1,
    )


DATASET_PARAMS = {"feature_pre_filter": False, "verbose": -1}


def make_dataset(X2: np.ndarray, weights: np.ndarray, feature_names: List[str],
                 reference: Optional[lgb.Dataset] = None) -> lgb.Dataset:
    n = len(X2) // 2
    label = np.concatenate([np.ones(n), np.zeros(n)])
    ds = lgb.Dataset(X2, label=label, weight=weights, feature_name=feature_names,
                     params=DATASET_PARAMS, reference=reference, free_raw_data=True)
    return ds.construct()


def fit(ds: lgb.Dataset, hp: dict, n_jobs: int, seed: int) -> lgb.Booster:
    return lgb.train(make_params(hp, n_jobs, seed), ds, num_boost_round=1)


def make_folds(train: List[int], data: Data, n_folds: int, seed: int) -> List[List[int]]:
    """Folds of training mutants: grouped by kill group, stratified by operator.

    Mutants with identical kill columns always share a fold (otherwise the held-out fold would be
    scored on columns the tree was trained on). Groups are dealt round-robin per operator after a
    seeded shuffle.
    """
    groups: Dict[int, List[int]] = {}
    for m in train:
        groups.setdefault(data.group_of[m], []).append(m)
    by_operator: Dict[str, List[int]] = {}
    for gi, ms in groups.items():
        by_operator.setdefault(data.operator(ms[0]), []).append(gi)
    rng = np.random.default_rng(seed)
    folds: List[List[int]] = [[] for _ in range(n_folds)]
    k = 0
    for op in sorted(by_operator):
        gis = sorted(by_operator[op])
        rng.shuffle(gis)
        for gi in gis:
            folds[k % n_folds] += groups[gi]
            k += 1
    return [sorted(f) for f in folds]


class Search:
    """Optuna search for one leaf bound (D4): trials are scored by grouped CV over the training
    mutants; the scoring mutants of the condition are never used here."""

    def __init__(self, data: Data, X2: np.ndarray, train: List[int], config: dict, n_jobs: int):
        self.data, self.config, self.n_jobs = data, config, n_jobs
        self.seed = config["seed"]
        valid = data.valid
        self.X_valid = data.X[valid]
        names = data.feature_columns

        pos = data.pos_counts(train)[valid]
        self.full_pos, self.full_neg = pos, len(train) - pos
        self.full_ds = make_dataset(X2, balanced_weights(self.full_pos, self.full_neg), names)

        n_groups = len({data.group_of[m] for m in train})
        n_folds = min(config["cv_folds"], n_groups)
        self.folds = []
        if n_folds >= 2:
            for fold in make_folds(train, data, n_folds, self.seed):
                fit_mutants = [m for m in train if m not in fold]
                score_pos = data.pos_counts(fold)[valid]
                if score_pos.sum() == 0:
                    print(f"  fold {fold}: its mutants kill no valid scenario; not scored")
                    continue
                fit_pos = data.pos_counts(fit_mutants)[valid]
                ds = make_dataset(
                    X2, balanced_weights(fit_pos, len(fit_mutants) - fit_pos), names,
                    reference=self.full_ds,
                )
                self.folds.append((fold, ds, score_pos, len(fold) - score_pos))
        self.cv_mode = "grouped" if self.folds else "in_sample_fallback"
        print(
            f"CV: {len(self.folds)} scored fold(s) over {n_groups} kill group(s) "
            f"(cv_folds={config['cv_folds']}), mode {self.cv_mode}"
        )
        if self.folds:
            for fold, _, _, _ in self.folds:
                print(f"  fold mutants: {fold}")
        if self.cv_mode == "in_sample_fallback":
            print("  WARNING: fewer than two kill groups; trials are scored in-sample.")
        elif len(self.folds) < 5:
            print(f"  NOTE: only {len(self.folds)} folds; the CV estimate is coarse.")

    def score(self, hp: dict) -> float:
        if self.cv_mode == "in_sample_fallback":
            booster = fit(self.full_ds, hp, self.n_jobs, self.seed)
            return weighted_auc(booster.predict(self.X_valid), self.full_pos, self.full_neg)
        aucs = []
        for _, ds, score_pos, score_neg in self.folds:
            booster = fit(ds, hp, self.n_jobs, self.seed)
            aucs.append(weighted_auc(booster.predict(self.X_valid), score_pos, score_neg))
        aucs = [a for a in aucs if not np.isnan(a)]
        return float(np.mean(aucs)) if aucs else 0.5

    def run(self, leaf_bound: int) -> Tuple[dict, float]:
        import optuna
        from tqdm import tqdm

        optuna.logging.set_verbosity(optuna.logging.WARNING)
        space = self.config["search"]
        lo_leaves = min(space["num_leaves_min"], leaf_bound)

        def objective(trial: "optuna.Trial") -> float:
            hp = dict(
                num_leaves=trial.suggest_int("num_leaves", lo_leaves, leaf_bound, log=True),
                max_depth=trial.suggest_int("max_depth", *space["max_depth"]),
                min_leaf_scenarios=trial.suggest_int(
                    "min_leaf_scenarios", *space["min_leaf_scenarios"], log=True
                ),
                min_split_gain=trial.suggest_float("min_split_gain", *space["min_split_gain"]),
            )
            return self.score(hp)

        n_trials = self.config["n_trials"]
        study = optuna.create_study(
            direction="maximize", sampler=optuna.samplers.TPESampler(seed=self.seed)
        )
        with tqdm(total=n_trials, desc=f"  bound {leaf_bound}", unit="trial",
                  dynamic_ncols=True, ascii=True, file=sys.__stdout__) as bar:
            def on_end(st, _trial):
                try:
                    bar.set_postfix(best_auc=f"{st.best_value:.4f}")
                except ValueError:
                    pass
                bar.update(1)

            study.optimize(objective, n_trials=n_trials, callbacks=[on_end])
        print(f"  Best CV AUC : {study.best_value:.4f}")
        print(f"  Best params : {study.best_params}")
        return study.best_params, float(study.best_value)


# ── Collapse check (step C) ──────────────────────────────────────────────────────────────────────


def tree_signature(booster: lgb.Booster) -> list:
    """Structure of the tree (split features, thresholds, missing direction, leaf values)."""
    out = []

    def walk(node):
        if "split_feature" not in node:
            out.append(("leaf", round(node["leaf_value"], 6)))
            return
        out.append((node["split_feature"], round(float(node["threshold"]), 6),
                    node.get("default_left")))
        walk(node["left_child"])
        walk(node["right_child"])

    walk(booster.dump_model()["tree_info"][0]["tree_structure"])
    return out


def verify_collapse(data: Data, train: List[int], n: int, config: dict, n_jobs: int) -> None:
    """Fits one tree on raw (scenario, mutant) pairs and one on collapsed rows for a subset of
    scenarios (every killing one included) and asserts the same structure."""
    rng = np.random.default_rng(config["seed"])
    valid_idx = np.flatnonzero(data.valid)
    killing = np.unique(np.concatenate([data.kills[m] for m in train]))
    others = np.setdiff1d(valid_idx, killing)
    n_others = max(0, min(len(others), n - len(killing)))
    subset = np.sort(np.concatenate([killing, rng.choice(others, n_others, replace=False)]))
    X = data.X[subset]

    kill = np.zeros((len(subset), len(train)), dtype=bool)
    position = {s: i for i, s in enumerate(subset)}
    for j, m in enumerate(train):
        for s in data.kills[m]:
            kill[position[s], j] = True
    pos = kill.sum(axis=1).astype(float)
    neg = len(train) - pos

    hp = dict(num_leaves=16, max_depth=8, min_leaf_scenarios=1, min_split_gain=0.0)
    names = data.feature_columns

    collapsed = fit(make_dataset(np.concatenate([X, X]), balanced_weights(pos, neg), names),
                    hp, n_jobs, config["seed"])

    y_raw = kill.ravel().astype(float)
    X_raw = np.repeat(X, len(train), axis=0)
    scale = neg.sum() / pos.sum()
    w_raw = np.where(y_raw == 1, scale, 1.0)
    raw_params = make_params(hp, n_jobs, config["seed"])
    raw_params["min_data_in_leaf"] = len(train)  # one scenario = len(train) pair rows
    ds_raw = lgb.Dataset(X_raw, label=y_raw, weight=w_raw, feature_name=names,
                         params=DATASET_PARAMS)
    raw = lgb.train(raw_params, ds_raw, num_boost_round=1)

    a, b = tree_signature(collapsed), tree_signature(raw)
    if a != b:
        sys.exit(f"Collapse check FAILED on {len(subset):,} scenarios:\n collapsed {a}\n raw {b}")
    n_leaves = sum(1 for t in a if t[0] == "leaf")
    print(f"Collapse check passed on {len(subset):,} scenarios ({len(subset) * len(train):,} "
          f"pairs, {n_leaves} leaves): identical tree structure.")


# ── Leaf statistics ──────────────────────────────────────────────────────────────────────────────


def leaf_statistics(leaves: np.ndarray, data: Data, train: List[int], score: List[int],
                    booster: lgb.Booster) -> pl.DataFrame:
    values = tree_report.leaf_values(booster.dump_model()["tree_info"][0]["tree_structure"])
    pos_train = data.pos_counts(train)
    pos_score = data.pos_counts(score)
    df = pl.DataFrame({
        "leaf_node_id": leaves,
        "valid": data.valid,
        "killed_pairs": pos_train,
        "killing": pos_train > 0,
        "score_killed_pairs": pos_score,
    })
    stats = (
        df.group_by("leaf_node_id")
        .agg(
            pl.len().alias("n_scenarios"),
            pl.col("valid").sum().alias("n_valid_scenarios"),
            pl.col("killing").sum().alias("n_killing_scenarios"),
            pl.col("killed_pairs").sum().cast(pl.Int64).alias("killed_pairs"),
            pl.col("score_killed_pairs").sum().cast(pl.Int64).alias("score_killed_pairs"),
        )
        .with_columns(
            (pl.col("killed_pairs") / (pl.col("n_valid_scenarios") * len(train))).alias("kill_rate"),
            pl.col("leaf_node_id").replace_strict(
                {k: 1.0 / (1.0 + np.exp(-v)) for k, v in values.items()},
                default=None, return_dtype=pl.Float64,
            ).alias("p_model"),
        )
        .sort("leaf_node_id")
    )
    return stats


def table_text(df: pl.DataFrame) -> str:
    """Whole table as text (all rows and columns), without pandas/pyarrow."""
    with pl.Config(tbl_formatting="ASCII_MARKDOWN", tbl_rows=-1, tbl_cols=-1, tbl_width_chars=250,
                   fmt_str_lengths=60, tbl_hide_dataframe_shape=True, float_precision=6,
                   tbl_hide_column_data_types=True):
        return str(df)


# ── Database ─────────────────────────────────────────────────────────────────────────────────────

TABLES = ("scenario_tree_runs", "scenario_leaf_assignments", "scenario_tree_run_mutants")


@contextlib.contextmanager
def db_cursor(uri: str):
    """Cursor in one transaction: committed on success, rolled back on error, always closed."""
    import psycopg2

    conn = psycopg2.connect(uri)
    try:
        with conn, conn.cursor() as cur:
            yield cur
    finally:
        conn.close()


def check_tables(uri: str) -> None:
    with db_cursor(uri) as cur:
        for t in TABLES:
            cur.execute("SELECT to_regclass(%s)", (t,))
            if cur.fetchone()[0] is None:
                sys.exit(f"Table {t} does not exist. Run ./gradlew exportStartScenarioFeatures "
                         f"first; it creates the tree tables.")


def insert_run(uri: str, run: dict, roles: Dict[int, str], data: Data) -> int:
    import psycopg2.extras

    columns = list(run)
    with db_cursor(uri) as cur:
        cur.execute(
            f"INSERT INTO scenario_tree_runs ({', '.join(columns)}) "
            f"VALUES ({', '.join(['%s'] * len(columns))}) RETURNING id",
            [run[c] for c in columns],
        )
        run_id = cur.fetchone()[0]
        psycopg2.extras.execute_values(
            cur,
            "INSERT INTO scenario_tree_run_mutants (run_id, mutant_id, role, kill_group) VALUES %s",
            [(run_id, m, role, data.group_of.get(m)) for m, role in sorted(roles.items())],
        )
    return run_id


def write_leaves(uri: str, run_id: int, scenario_ids: np.ndarray, leaves: np.ndarray) -> None:
    buf = io.StringIO()
    for s, leaf in zip(scenario_ids.tolist(), leaves.tolist()):
        buf.write(f"{run_id}\t{s}\t{leaf}\n")
    buf.seek(0)
    with db_cursor(uri) as cur:
        cur.copy_expert(
            "COPY scenario_leaf_assignments (run_id, scenario_config_id, leaf_node_id) FROM STDIN",
            buf,
        )


def update_run(uri: str, run_id: int, values: dict) -> None:
    with db_cursor(uri) as cur:
        cur.execute(
            f"UPDATE scenario_tree_runs SET {', '.join(f'{k} = %s' for k in values)} WHERE id = %s",
            list(values.values()) + [run_id],
        )


# ── Main ─────────────────────────────────────────────────────────────────────────────────────────


def run_leaf_bound(bound: int, data: Data, X2: np.ndarray, train: List[int], score: List[int],
                   roles: Dict[int, str], config: dict, args: argparse.Namespace,
                   load_log: str, seconds_load: float, commit: Optional[str]) -> None:
    n_jobs = args.n_jobs
    with tree_report.capture_stdout() as log:
        print(f"\n=== Oracle {config['oracle']}, condition {config['condition']['type']}, "
              f"leaf bound {bound} ===")
        t0 = time.perf_counter()
        search = Search(data, X2, train, config, n_jobs)
        best, cv_auc = search.run(bound)
        seconds_search = time.perf_counter() - t0

        t0 = time.perf_counter()
        booster = fit(search.full_ds, best, n_jobs, config["seed"])
        seconds_refit = time.perf_counter() - t0
        model = booster.dump_model()["tree_info"][0]
        n_leaves = model["num_leaves"]
        depth = tree_report.actual_tree_depth(model["tree_structure"])
        print(f"Leaves: {n_leaves} (bound {bound}, tuned {best['num_leaves']})  |  "
              f"depth: {depth} (tuned bound {best['max_depth']})")
        if n_leaves <= 1:
            print("WARNING: the tree has a single leaf (no split found); grouped drawing with it "
                  "is the same as random drawing.")

        t0 = time.perf_counter()
        leaves = booster.predict(data.X, pred_leaf=True).reshape(-1).astype(np.int32)
        seconds_label = time.perf_counter() - t0

        stats = leaf_statistics(leaves, data, train, score, booster)
        total_pairs = int(data.pos_counts(train).sum())
        assert int(stats["killed_pairs"].sum()) == total_pairs, "killed pairs lost between leaves"
        stats_by_leaf = {r["leaf_node_id"]: r for r in stats.to_dicts()}

        names = data.feature_columns
        gain = booster.feature_importance(importance_type="gain")
        splits = booster.feature_importance(importance_type="split")
        importance = (
            pl.DataFrame({"feature": names, "gain": gain.tolist(), "splits": splits.tolist()})
            .filter(pl.col("splits") > 0)
            .sort("gain", descending=True)
        )
        print("\nFeature importances (used splits only, by gain):")
        print(table_text(importance))
        print()
        tree_text_buf = io.StringIO()
        real = sys.stdout
        sys.stdout = tree_text_buf
        try:
            tree_report.print_tree(booster, names, stats_by_leaf)
        finally:
            sys.stdout = real
        tree_text = tree_text_buf.getvalue()
        print(tree_text)
        print(f"Leaf summary ({len(stats)} leaves; kill rate = killed training pairs / "
              f"(valid scenarios x {len(train)} training mutants)):")
        print(table_text(stats))
        dot = tree_report.generate_dot(booster, stats_by_leaf)

    run_row = dict(
        git_commit=commit,
        oracle=config["oracle"],
        condition=config["condition"]["type"],
        leaf_bound=bound,
        seed=config["seed"],
        config_json=json.dumps(config, sort_keys=True),
        feature_columns=names,
        n_scenarios=data.n_scenarios,
        n_valid_scenarios=int(data.valid.sum()),
        n_train_mutants=len(train),
        n_score_mutants=len(score),
        n_train_killed_pairs=total_pairs,
        hp_num_leaves=best["num_leaves"],
        hp_max_depth=best["max_depth"],
        hp_min_leaf_scenarios=best["min_leaf_scenarios"],
        hp_min_split_gain=best["min_split_gain"],
        cv_auc=None if search.cv_mode == "in_sample_fallback" else cv_auc,
        cv_mode=search.cv_mode,
        cv_folds=len(search.folds),
        learned_num_leaves=n_leaves,
        learned_max_depth=depth,
        model_text=booster.model_to_string(),
        dot_source=dot,
        log_text=None,
        seconds_load=seconds_load,
        seconds_search=seconds_search,
        seconds_refit=seconds_refit,
        seconds_label=seconds_label,
        seconds_write=None,
    )
    full_log = load_log + log.getvalue()

    run_id: Optional[int] = None
    if args.uri:
        run_id = insert_run(args.uri, run_row, roles, data)
        print(f"Run {run_id} recorded; writing {data.n_scenarios:,} leaf assignments ...")
        t0 = time.perf_counter()
        write_leaves(args.uri, run_id, data.scenario_ids, leaves)
        seconds_write = time.perf_counter() - t0
        print(f"  done in {seconds_write:.1f} s")
        full_log += f"Leaf assignments written in {seconds_write:.1f} s\n"
        update_run(args.uri, run_id, {"log_text": full_log, "seconds_write": seconds_write})

    name = f"run_{run_id}" if run_id is not None else (
        f"local_{dt.datetime.now().strftime('%Y%m%d_%H%M%S')}_bound{bound}")
    out = resolve(args.out_dir) / name
    out.mkdir(parents=True, exist_ok=True)
    (out / "tree.txt").write_text(tree_text, encoding="utf-8")
    if dot is not None:
        (out / "tree.dot").write_text(dot, encoding="utf-8")
    stats.write_csv(out / "leaf_stats.csv")
    with open(out / "mutants.csv", "w", newline="", encoding="utf-8") as f:
        w = csv.writer(f)
        w.writerow(["controller_id", "mutant_number", "operator", "role", "kill_group",
                    "killed_valid_scenarios"])
        for m, role in sorted(roles.items()):
            c = data.controllers[m]
            w.writerow([m, c["mutant_number"], c["operator"], role, data.group_of.get(m, ""),
                        len(data.kills.get(m, ()))])
    meta = {k: v for k, v in run_row.items() if k not in ("model_text", "dot_source", "log_text")}
    (out / "config.json").write_text(json.dumps(meta, indent=2, default=str), encoding="utf-8")
    (out / "model.txt").write_text(run_row["model_text"], encoding="utf-8")
    (out / "run.log").write_text(full_log, encoding="utf-8")
    print(f"Files written to {out}")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__,
                                     formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--config", default=str(Path(__file__).with_name("config.full.json")))
    parser.add_argument("--uri", default=DB_URI, metavar="POSTGRES_URI",
                        help="Database to record the runs in (default: the study database, see "
                             "above; postgresql://user:pass@host:port/db)")
    parser.add_argument("--no-db", action="store_true",
                        help="Write only the files, nothing to the database")
    parser.add_argument("--out-dir", default="postEvaluation/start_scenario_trees",
                        help="Folder for run_<id>/ (relative paths are relative to the repository)")
    parser.add_argument("--n-trials", type=int, default=None, help="Override config n_trials")
    parser.add_argument("--leaf-bounds", default=None, help="Override config leaf_bounds, e.g. 16,68")
    parser.add_argument("--set", action="append", metavar="KEY=JSON",
                        help="Override any config key, dotted for nested keys, "
                             "e.g. --set feature_groups.raw-grid=true")
    parser.add_argument("--n-jobs", type=int, default=os.cpu_count() or 1,
                        help="LightGBM threads (default: all cores)")
    parser.add_argument("--verify-collapse", type=int, default=0, metavar="N",
                        help="Before the search, check on N scenarios that collapsed rows and raw "
                             "pairs give the same tree")
    parser.add_argument("--verify-only", action="store_true",
                        help="Stop after --verify-collapse")
    args = parser.parse_args()
    if args.no_db:
        args.uri = None

    config = load_config(args)
    if args.uri:
        print(f"Database: {args.uri.rsplit('@', 1)[-1]}")
        check_tables(args.uri)
    commit = git_commit()

    with tree_report.capture_stdout() as load_log:
        print(f"Config: {json.dumps(config, sort_keys=True)}")
        print(f"Git commit: {commit}")
        t0 = time.perf_counter()
        data = Data(config)
        train, score, roles = select_condition(config, data)
        print(f"Condition {config['condition']['type']}: {len(train)} training mutant(s) "
              f"{train}, {len(score)} scoring mutant(s)")
        if not train:
            print("No training mutant kills anywhere; there is nothing to learn.", file=sys.stderr)
            sys.exit(EXIT_NOTHING_TO_LEARN)
        X_valid = data.X[data.valid]
        X2 = np.concatenate([X_valid, X_valid])
        del X_valid
        seconds_load = time.perf_counter() - t0
        print(f"Loaded and prepared in {seconds_load:.1f} s "
              f"({len(X2):,} collapsed rows x {X2.shape[1]} features)")
        if args.verify_collapse:
            verify_collapse(data, train, args.verify_collapse, config, args.n_jobs)
    if args.verify_only:
        return

    for bound in config["leaf_bounds"]:
        run_leaf_bound(bound, data, X2, train, score, roles, copy.deepcopy(config), args,
                       load_log.getvalue(), seconds_load, commit)


if __name__ == "__main__":
    main()
