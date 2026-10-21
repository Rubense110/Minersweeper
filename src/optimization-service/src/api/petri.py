"""HTTP rendering adapter; data helpers remain available as compatibility imports."""
from typing import Any, Tuple

from petri import (
    _local_xml_name, _xml_node_label, _xml_bool_descendant,
    _xml_marking_tokens, _marking_entry, _arc_weight,
    _is_invisible_transition, _petri_from_pnml, _petri_structure_from_pnml,
    _validate_v2_marking, _petri_from_v2_artifact, _ensure_pm4py_loaded,
    _extract_node_id, _normalize_transition_label, _build_petri_net_from_payload,
    _marking_from_payload, _final_marking_payload,
)


def _render_petri_image_bytes(
    places_payload: Any,
    transitions_payload: Any,
    arcs_payload: Any,
    initial_marking_payload: Any,
    final_marking_payload: Any,
    output_format: str,
    final_markings_payload: Any = None,
) -> Tuple[bytes, str]:
    _ensure_pm4py_loaded()
    from pm4py.visualization.petri_net import visualizer as pn_visualizer

    normalized_format = str(output_format or "svg").strip().lower()
    if normalized_format not in {"svg", "png"}:
        raise ValueError("format must be 'svg' or 'png'")

    net, place_nodes = _build_petri_net_from_payload(places_payload, transitions_payload, arcs_payload)
    initial_marking = _marking_from_payload(initial_marking_payload, place_nodes)
    final_marking = _marking_from_payload(
        _final_marking_payload(final_marking_payload, final_markings_payload),
        place_nodes,
    )

    variant = pn_visualizer.Variants.WO_DECORATION
    parameters = {variant.value.Parameters.FORMAT: normalized_format}
    rankdir_parameter = getattr(variant.value.Parameters, "RANKDIR", None)
    if rankdir_parameter is not None:
        parameters[rankdir_parameter] = "LR"
    else:
        parameters["rankdir"] = "LR"
    graph = pn_visualizer.apply(net, initial_marking, final_marking, parameters=parameters, variant=variant)
    if hasattr(graph, "graph_attr"):
        graph.graph_attr["rankdir"] = "LR"
    rendered = graph.pipe(format=normalized_format)
    if isinstance(rendered, str):
        rendered = rendered.encode("utf-8")

    mimetype = "image/svg+xml" if normalized_format == "svg" else "image/png"
    return rendered, mimetype
