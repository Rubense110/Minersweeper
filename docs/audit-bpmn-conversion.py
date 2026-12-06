"""Replay issue #23 on the read-only T1/T2 handover, using PM4Py 2.7.11.13."""
import argparse
from collections import Counter, defaultdict
import csv
import io
import json
from pathlib import Path
from statistics import mean, median
import sys
from zipfile import ZipFile

from bpmn_normalization import NORMALIZED_MODE, structural_bpmn_metrics
from familiarity import convert_bpmn, measure_bpmn
from petri import prepare_artifact, validate_graph
from yinyang_metrics import branch
import pm4py
from pm4py.objects.bpmn.obj import BPMN
from pm4py.objects.petri_net.obj import Marking, PetriNet
from pm4py.objects.petri_net.utils.petri_utils import add_arc_from_to


def read_rows(path):
    with path.open(newline="") as file:
        return list(csv.DictReader(file))


def members(campaign, memberships):
    """Join digest memberships to per-copy provenance in each final export."""
    by_run = defaultdict(list)
    for row in read_rows(memberships):
        for condition in ("T1", "T2"):
            run = f'{row["dataset"]}-{row["seed"]}-{condition}'
            by_run[run].extend((row["model"], solution) for solution in
                               json.loads(row[f"{condition}_solution_ids"]))
    for run, entries in sorted(by_run.items()):
        with ZipFile(campaign / "runs" / run / "experiment.zip") as archive:
            source = {row["solution_id"]: row for row in csv.DictReader(
                io.StringIO(archive.read("solutions.csv").decode("utf-8"))
            )}
        for model, solution in entries:
            row = source[solution]
            if row["is_pareto"] != "True" or row["is_feasible"] != "True" or row["evaluation_error"]:
                raise ValueError(f"Ineligible membership for {run}/{solution}")
            miner = json.loads(row["pipeline_full"])["miner"]
            yield {
                **row, "model": model, "condition": run.rsplit("-", 1)[-1],
                "family": miner.get("family") or miner["key"], "variant": miner["variant"],
                "activities": len({node["label"] for node in json.loads(row["transitions"])
                                   if not node["invisible"]}),
                "quality": json.loads(row["metrics"]), "stored_familiarity": json.loads(row["familiarity"] or "null"),
            }


def describe(graph):
    output = structural_bpmn_metrics(graph)
    counts = Counter((flow.get_source(), flow.get_target()) for flow in graph.get_flows())
    gateways = [node for node in graph.get_nodes() if isinstance(node, BPMN.Gateway)]
    output.update({
        "boundary": sum(not node.get_in_arcs() or not node.get_out_arcs() for node in gateways),
        "trivial": sum(len(node.get_in_arcs()) == len(node.get_out_arcs()) == 1 for node in gateways),
        "inclusive": sum(isinstance(node, BPMN.InclusiveGateway) for node in gateways),
        "mixed_and": sum(isinstance(node, BPMN.ParallelGateway)
                         and len(node.get_in_arcs()) > 1 and len(node.get_out_arcs()) > 1 for node in gateways),
        "duplicate_flows": sum(count - 1 for count in counts.values()),
    })
    return output


def evaluate(model, base, behavior):
    pnml = base / f"{model}.pnml"
    metadata = json.loads(pnml.with_suffix(".json").read_text())
    prepared = prepare_artifact({**metadata, "pnml": pnml.read_text()})
    validate_graph(prepared)
    net, initial, final = pm4py.read_pnml(str(pnml), auto_guess_final_marking=False)
    if len(prepared["final_markings"]) != 1 or any(arc.weight != 1 for arc in net.arcs):
        raise ValueError(f"Unsupported Petri net {model}")
    for field, actual in (("initial_marking", initial), ("final_marking", final)):
        if {item["place_id"]: item["tokens"] for item in prepared[field]} != {
            place.name: count for place, count in actual.items()
        }:
            raise ValueError(f"Marking mismatch for {model}")
    graph = convert_bpmn(net, initial, final, mode=NORMALIZED_MODE)
    before = measure_bpmn(graph, net)
    before["metrics"].update(describe(graph))
    has_routing_edits = before["metrics"]["mixed_gateways"] or before["metrics"]["trivial"]
    normalized_graph = (convert_bpmn(net, initial, final, mode=NORMALIZED_MODE)
                        if behavior and has_routing_edits else graph)
    after = measure_bpmn(normalized_graph, net, mode=NORMALIZED_MODE)
    after["metrics"].update(describe(normalized_graph))
    after["branch"] = branch(*(after["metrics"][key] for key in ("elc", "cfc", "t")))
    result = {
        "before": before, "after": after,
        "tau": sum(transition.label is None for transition in net.transitions),
        "marked_internal_final": any(place.out_arcs for place in final),
        "multi_place_final": len(final) > 1,
    }
    if behavior:
        if not any(after["normalization"].values()):
            result["behavior"] = "unchanged_topology"
        else:
            try:
                with behavior.Deadline(5):
                    result["behavior"] = behavior.compare_languages(
                        behavior.bpmn_lts(graph), behavior.bpmn_lts(normalized_graph),
                    )["status"]
            except (behavior.BoundExceeded, behavior.UnsupportedSemantics, behavior.DeadlineExceeded) as error:
                result["behavior"] = type(error).__name__
    return result


def summarize(rows, model_results):
    before = [model_results[row["model"]]["before"] for row in rows]
    after = [model_results[row["model"]]["after"] for row in rows]
    groups = before, after
    return {
        "copies": len(rows),
        "digests": len({row["model"] for row in rows}),
        "with": {key: [sum(item["metrics"][key] > 0 for item in group) for group in groups]
                 for key in ("mixed_gateways", "split_join_violations", "trivial", "boundary",
                             "inclusive", "mixed_and", "duplicate_flows")},
        "totals": {key: [sum(item["metrics"][key] for item in group) for group in groups]
                   for key in ("nodes", "flows", "gateways", "mixed_gateways", "split_join_violations")},
        "means": {key: [round(mean(item["metrics"][key] for item in group), 6) for group in groups]
                  for key in ("nodes", "flows", "mgd", "agd", "gm", "cnc", "cfc_cardoso", "elc", "cfc", "t")},
        "changed": {key: sum(first["metrics"][key] != second["metrics"][key]
                             for first, second in zip(before, after))
                    for key in ("nodes", "flows", "mgd", "agd", "gm", "cnc", "cfc_cardoso", "elc", "cfc", "t")},
        "branch_transitions": dict(sorted(Counter(
            f'{first["branch"]} -> {second["branch"]}' for first, second in zip(before, after)
        ).items())),
        "direction_corrected": sum(item["gateway_direction_corrections"] > 0 for item in before),
        "marked_internal_final": sum(model_results[row["model"]]["marked_internal_final"] for row in rows),
        "multi_place_final": sum(model_results[row["model"]]["multi_place_final"] for row in rows),
        "mean_silent_transitions": round(mean(model_results[row["model"]]["tau"] for row in rows), 4),
    }


def split_probe(directory):
    output = {}
    for name, kind in (("DATABASED", BPMN.ExclusiveGateway), ("PARALLEL", BPMN.ParallelGateway),
                       ("INCLUSIVE", BPMN.InclusiveGateway)):
        net, initial, final = PetriNet(), Marking(), Marking()
        nodes = {}
        for tag, ident, value, *rest in (line.split("\t") for line in
                                        (directory / f"issue23-{name}.tsv").read_text().splitlines()):
            if tag == "p":
                place = nodes[ident] = PetriNet.Place(ident)
                net.places.add(place)
                if int(value):
                    initial[place] = int(value)
                if int(rest[0]):
                    final[place] = int(rest[0])
            elif tag == "t":
                transition = nodes[ident] = PetriNet.Transition(ident, value or None)
                net.transitions.add(transition)
            elif tag == "a":
                add_arc_from_to(nodes[ident], nodes[value], net)
            else:
                raise ValueError(f"Unexpected probe row type: {tag}")
        native = BPMN()
        start, split, join, end = BPMN.StartEvent(), kind(), kind(), BPMN.NormalEndEvent()
        native.add_flow(BPMN.SequenceFlow(start, split))
        for label in ("A", "B"):
            task = BPMN.Task(name=label)
            native.add_flow(BPMN.SequenceFlow(split, task))
            native.add_flow(BPMN.SequenceFlow(task, join))
        native.add_flow(BPMN.SequenceFlow(join, end))
        converted = convert_bpmn(net, initial, final)
        output[name] = {
            "native": {**measure_bpmn(native, net)["metrics"], **describe(native)},
            "round_trip": {**measure_bpmn(converted, net)["metrics"], **describe(converted)},
            "normalized": measure_bpmn(converted, net, mode=NORMALIZED_MODE)["metrics"],
            "petri_silent_transitions": sum(transition.label is None for transition in net.transitions),
        }
    return output


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive_docs", type=Path, help="docs under traspaso-local-20261126")
    parser.add_argument("--check-behavior", action="store_true", help="use the archived finite-state trace checker")
    parser.add_argument("--split-probe-dir", type=Path, help="read the synthetic Java converter probe output")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    root = args.archive_docs
    study = root / "estudios/yinyang-bpmn-20261105"
    campaign = root / "campanas/restricciones-bpmn-20261106"
    base = root / "resultados/exclusividad-estructural-t1-t2-bpmn-20261124/models"
    behavior = None
    if args.check_behavior:
        sys.path.append(str(study))
        import behavior

    rows = list(members(campaign, base.parent / "memberships.csv"))
    models = {model: evaluate(model, base, behavior) for model in sorted({row["model"] for row in rows})}
    groups = defaultdict(list)
    for row in rows:
        result = models[row["model"]]["before"]
        stored = row["stored_familiarity"]
        if row["condition"] == "T2":
            if not stored or any(stored[key] != result[key] for key in ("version", "branch", "classification", "gateway_direction_corrections")):
                raise ValueError(f'Frozen campaign classification mismatch: {row["evaluation_id"]}')
            if any(stored["metrics"][key] != result["metrics"][key] for key in ("elc", "cfc", "t")):
                raise ValueError(f'Frozen campaign metric mismatch: {row["evaluation_id"]}')
        groups[row["condition"]].append(row)
        groups[f'{row["condition"]}/{row["family"]}'].append(row)
        groups[f'{row["condition"]}/{row["family"]}/{row["variant"]}'].append(row)
    summary = {name: summarize(group, models) for name, group in sorted(groups.items())}
    t2 = groups["T2"]
    summary["conversions"] = len(models)
    summary["T2_equal_digest_weight"] = summarize(list({row["model"]: row for row in t2}.values()), models)
    if behavior:
        summary["trace_checks"] = dict(Counter(item["behavior"] for item in models.values()))
    if args.split_probe_dir:
        summary["split_probe"] = split_probe(args.split_probe_dir)
    for min_activities in (1, 2, 3, 4, 5):
        eligible = [row for row in t2 if row["activities"] >= min_activities]

        def under_size_caps(row, stage):
            metrics = models[row["model"]][stage]["metrics"]
            return metrics["nodes"] <= 50 and metrics["mgd"] <= 5

        within_caps = [row for row in eligible if under_size_caps(row, "before")]
        rejected = [row for row in within_caps if models[row["model"]]["before"]["metrics"]["mixed_gateways"] > 0]
        summary[f"mixed_gate_exclusion_min_activities_{min_activities}"] = {
            "copies": len(rejected), "by_family": dict(Counter(row["family"] for row in rejected)),
            "mixed_rejections_passing_normalized_caps": sum(under_size_caps(row, "after") for row in rejected),
            "all_passing_size_caps": [len(within_caps), sum(under_size_caps(row, "after") for row in eligible)],
            "median_fitness": median(row["quality"]["fitness"] for row in rejected) if rejected else None,
            "median_precision": median(row["quality"]["precision"] for row in rejected) if rejected else None,
        }
    args.output.write_text(json.dumps(summary, indent=2, sort_keys=True) + "\n")


if __name__ == "__main__":
    main()
