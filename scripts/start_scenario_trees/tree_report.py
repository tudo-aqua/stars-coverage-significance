"""
Printing, DOT export and log capture for the single-tree LightGBM models of
learn_start_scenario_trees.py.

Adapted from scripts/tick_evaluation/decision_tree_g0.py on the branch tick-evaluation: the leaves are
labelled with starting-scenario and killed-pair counts instead of tick counts.
"""

from __future__ import annotations

import contextlib
import io
import math
import re
import sys
from typing import Dict, List, Optional

import lightgbm as lgb


def actual_tree_depth(node: dict) -> int:
    """Depth of the fitted tree (root = 0), read from the structure.

    `num_leaves` and `max_depth` are upper bounds for the search, not guarantees: leaf-wise growth
    can stop early (minimum leaf size, minimum gain), so the real values are read back from the
    model.
    """
    if "split_feature" not in node:
        return 0
    return 1 + max(actual_tree_depth(node["left_child"]), actual_tree_depth(node["right_child"]))


def leaf_values(node: dict, out: Optional[Dict[int, float]] = None) -> Dict[int, float]:
    """Leaf index -> raw leaf value. A tree without any split has a single leaf with index 0."""
    if out is None:
        out = {}
    if "split_feature" not in node:
        out[node.get("leaf_index", 0)] = node["leaf_value"]
    else:
        leaf_values(node["left_child"], out)
        leaf_values(node["right_child"], out)
    return out


def _sigmoid(x: float) -> float:
    return 1.0 / (1.0 + math.exp(-x))


def _leaf_text(leaf_id: int, stats: Dict[int, dict]) -> str:
    s = stats.get(leaf_id)
    if s is None:
        return f"leaf {leaf_id}"
    return (
        f"leaf {leaf_id}: kill rate {s['kill_rate']:.3g} "
        f"(scenarios {s['n_scenarios']:,}, killing scenarios {s['n_killing_scenarios']:,}, "
        f"killed pairs {s['killed_pairs']:,})"
    )


def _print_node(node: dict, feature_names: List[str], stats: Dict[int, dict], depth: int) -> None:
    prefix = "|   " * depth
    if "split_feature" not in node:
        print(f"{prefix}|--- {_leaf_text(node.get('leaf_index', 0), stats)}")
        return

    fname = feature_names[node["split_feature"]]
    threshold = node["threshold"]
    decision = node.get("decision_type", "<=")

    # LightGBM trees are strictly binary: a missing value is not a branch of its own but folded
    # into the child that "default_left" points at, learned per split. Showing it makes visible
    # why the same feature and threshold can reappear deeper in the tree.
    missing_type = node.get("missing_type", "None")
    default_left = node.get("default_left", True)
    left_note = " (missing -> here)" if missing_type != "None" and default_left else ""
    right_note = " (missing -> here)" if missing_type != "None" and not default_left else ""

    # LightGBM represents 0/1 splits as ~1e-35; show them as 0.
    shown = 0 if isinstance(threshold, float) and abs(threshold) < 1e-10 else threshold
    print(f"{prefix}|--- {fname} {decision} {shown}{left_note}")
    _print_node(node["left_child"], feature_names, stats, depth + 1)
    print(f"{prefix}|--- {fname} > {shown}{right_note}")
    _print_node(node["right_child"], feature_names, stats, depth + 1)


def print_tree(booster: lgb.Booster, feature_names: List[str], stats: Dict[int, dict]) -> None:
    """Print the single tree of `booster` in sklearn `export_text` style, with leaf statistics."""
    model = booster.dump_model()
    _print_node(model["tree_info"][0]["tree_structure"], feature_names, stats, 0)


def _replace_leaf_labels(dot_source: str, stats: Dict[int, dict]) -> str:
    """Replace LightGBM's leaf labels by scenario and killed-pair counts (line by line, because
    the graphviz HTML labels contain <br/>)."""
    result = []
    for line in dot_source.split("\n"):
        m = re.match(r"^(\s*)(leaf(\d+))\s*\[label=", line)
        if m:
            leaf_id = int(m.group(3))
            s = stats.get(leaf_id, {})
            label = (
                f"<leaf {leaf_id}: kill rate {s.get('kill_rate', float('nan')):.3g}<br/>"
                f"scenarios: {s.get('n_scenarios', 0):,}<br/>"
                f"killing scenarios: {s.get('n_killing_scenarios', 0):,}<br/>"
                f"killed pairs: {s.get('killed_pairs', 0):,}>"
            )
            result.append(f"{m.group(1)}{m.group(2)} [label={label}] ;")
        else:
            result.append(line)
    return "\n".join(result)


def generate_dot(booster: lgb.Booster, stats: Dict[int, dict]) -> Optional[str]:
    """Graphviz DOT source of the tree with relabelled leaves, or None without graphviz."""
    try:
        graph = lgb.create_tree_digraph(
            booster, tree_index=0, show_info=["split_gain", "internal_count"], precision=4
        )
        return _replace_leaf_labels(graph.source, stats)
    except Exception as exc:  # graphviz missing or failing must not stop the run
        print(f"Warning: could not generate DOT ({exc}). Install graphviz: pip install graphviz")
        return None


@contextlib.contextmanager
def capture_stdout():
    """Tee sys.stdout into a StringIO buffer; yields the buffer."""
    buf = io.StringIO()
    real = sys.stdout

    class _Tee:
        def write(self, data: str) -> int:
            real.write(data)
            buf.write(data)
            return len(data)

        def flush(self) -> None:
            real.flush()

        def isatty(self) -> bool:
            return getattr(real, "isatty", lambda: False)()

    sys.stdout = _Tee()
    try:
        yield buf
    finally:
        sys.stdout = real
