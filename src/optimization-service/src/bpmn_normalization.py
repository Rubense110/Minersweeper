"""Routing normalization and structural metrics for flat Petri-derived BPMN."""
from __future__ import annotations

from collections import Counter


STRUCTURAL_METRICS = (
    "nodes",
    "tasks",
    "flows",
    "gateways",
    "mixed_gateways",
    "mgd",
    "agd",
    "gm",
    "cnc",
    "cfc_cardoso",
    "split_join_violations",
)

BPMN_METRIC_KEYS = frozenset(
    f"bpmn_{name}" for name in ("elc", "cfc", "cfc_yinyang", "t", *STRUCTURAL_METRICS)
)


def reject_silent_routing_cycles(net, initial, final):
    """PM4Py's XOR reducer loops indefinitely on an isolated 1-in/1-out silent ring."""
    linear = {
        place for place in net.places
        if place not in initial and place not in final
        and len(place.in_arcs) == 1 and len(place.out_arcs) == 1
    }
    linear.update(
        transition for transition in net.transitions
        if transition.label is None
        and len(transition.in_arcs) == 1 and len(transition.out_arcs) == 1
    )
    while linear:
        node = linear.pop()
        path = {node}
        while node.out_arcs:
            node = next(iter(node.out_arcs)).target
            if node in path:
                raise ValueError("PM4Py cannot reduce an isolated silent routing cycle")
            if node not in linear:
                break
            linear.remove(node)
            path.add(node)


def normalize_converted_bpmn(graph):
    """Rewrite a fresh PM4Py Petri-derived BPMN graph in place, preserving flow multiplicity.

    Splits mixed XOR/AND gateways (in > 1 and out > 1) into a CONVERGING join followed
    by a DIVERGING split of the same gateway class, contracts unconditional 1-in/1-out
    gateways (except closed self-loops), and assigns consistent gateway directions.
    """
    from pm4py.objects.bpmn.obj import BPMN

    gateways = sorted(
        (node for node in graph.get_nodes() if isinstance(node, BPMN.Gateway)),
        key=lambda node: node.get_id(),
    )
    if any(type(node) not in (BPMN.ExclusiveGateway, BPMN.ParallelGateway) for node in gateways):
        raise ValueError("Normalization requires Petri-derived XOR and AND gateways")
    if any(type(flow) is not BPMN.SequenceFlow for flow in graph.get_flows()):
        raise ValueError("Normalization requires sequence flows")

    direction = BPMN.Gateway.Direction
    process = graph.get_process_id()
    mixed = 0
    removed = 0
    for node in gateways:
        incoming, outgoing = list(node.get_in_arcs()), list(node.get_out_arcs())
        if len(incoming) == 1 and len(outgoing) == 1:
            before, after = incoming[0], outgoing[0]
            if before is after:
                node.set_gateway_direction(direction.UNSPECIFIED)
                continue  # Retain a closed routing cycle.
            source, target = before.get_source(), after.get_target()
            graph.remove_flow(before)
            graph.remove_flow(after)
            graph.remove_node(node)
            graph.add_flow(BPMN.SequenceFlow(source, target, id=before.get_id(), process=process))
            removed += 1
        elif len(incoming) > 1 and len(outgoing) > 1:
            # Keep incoming edges on the join. A self-loop moves from the new split back to the join.
            split = type(node)(
                id=f"{node.get_id()}-split",
                process=process,
                gateway_direction=direction.DIVERGING,
            )
            graph.add_node(split)
            for flow in outgoing:
                graph.remove_flow(flow)
            for flow in outgoing:
                graph.add_flow(
                    BPMN.SequenceFlow(
                        split,
                        flow.get_target(),
                        id=flow.get_id(),
                        name=flow.get_name(),
                        process=process,
                    )
                )
            graph.add_flow(BPMN.SequenceFlow(node, split, id=f"{node.get_id()}-bridge", process=process))
            node.set_gateway_direction(direction.CONVERGING)
            mixed += 1
        elif len(incoming) > 1 and len(outgoing) == 1:
            node.set_gateway_direction(direction.CONVERGING)
        elif len(incoming) == 1 and len(outgoing) > 1:
            node.set_gateway_direction(direction.DIVERGING)
        else:
            node.set_gateway_direction(direction.UNSPECIFIED)
    return {"mixed_gateways_split": mixed, "trivial_gateways_removed": removed}


def sequence_graph(graph):
    """Measure the BPMN sequence-flow multigraph, including start/end events."""
    from pm4py.objects.bpmn.obj import BPMN

    nodes = list(graph.get_nodes())
    ids = {node: i for i, node in enumerate(nodes)}
    edges = [
        (ids[flow.get_source()], ids[flow.get_target()])
        for flow in graph.get_flows()
        if isinstance(flow, BPMN.SequenceFlow)
    ]
    incoming = Counter(target for _, target in edges)
    outgoing = Counter(source for source, _ in edges)
    gateways = [node for node in nodes if isinstance(node, BPMN.Gateway)]
    return nodes, ids, edges, incoming, outgoing, gateways


def structural_bpmn_metrics(graph):
    return structural_metrics_from_sequence(*sequence_graph(graph))


def structural_metrics_from_sequence(nodes, ids, edges, incoming, outgoing, gateways):
    from pm4py.objects.bpmn.obj import BPMN

    tasks = sum(1 for node in nodes if isinstance(node, BPMN.Task))
    degrees = []
    balance = Counter()
    mixed = violations = cardoso = 0
    for node in gateways:
        ni, no = incoming[ids[node]], outgoing[ids[node]]
        degrees.append(ni + no)
        balance[type(node)] += ni - no
        if ni > 1 and no > 1:
            mixed += 1
        if not ((ni == 1 and no > 1) or (ni > 1 and no == 1)):
            violations += 1
        if no > 1:
            if isinstance(node, BPMN.ExclusiveGateway):
                cardoso += no
            elif isinstance(node, BPMN.ParallelGateway):
                cardoso += 1
            elif isinstance(node, BPMN.InclusiveGateway):
                cardoso += 2**no - 1
            else:
                raise ValueError("Unsupported gateway type for Cardoso CFC")
    return {
        "nodes": len(nodes),
        "tasks": tasks,
        "flows": len(edges),
        "gateways": len(gateways),
        "mixed_gateways": mixed,
        "mgd": max(degrees, default=0),
        "agd": sum(degrees) / len(degrees) if degrees else 0.0,
        "gm": sum(map(abs, balance.values())),
        "cnc": len(edges) / len(nodes) if nodes else 0.0,
        "cfc_cardoso": cardoso,
        "split_join_violations": violations,
    }
