# Petri-to-BPMN routing artifacts in T1 and T2

[Issue #23](https://github.com/Rubense110/Minersweeper/issues/23)

## What the converter changes

| Miner | Native path and findings |
|---|---|
| Inductive, including partial-trace and lifecycle variants | ProM exposes an accepting Petri net after process-tree conversion and reduction. A place that both collects and routes tokens becomes one XOR gateway. A silent transition with multiple inputs **and** multiple outputs becomes a single mixed AND gateway. PM4Py labels it converging because it checks inputs first. The frozen evaluator clears that contradictory attribute while preserving the edges. The T2 archive contains 92 such copies across 19 distinct nets. |
| Split | The miner produces BPMN and the service passes it through Conforti's BPMN-to-Petri converter. Separate routing places and silent transitions often survive as separate BPMN connectors. There are still 34 mixed-XOR T2 copies. The bundled converter assigns both data-based XOR and inclusive gateways to places. The two-branch probe below shows a loss of inclusive choice in the **first** conversion. The archive has PNML but lacks the paired native BPMN, so it cannot establish native gateway-type frequencies or native-to-round-trip node/flow inflation. |
| Heuristics and Flexible Heuristics | The service converts a HeuristicsNet through ProM and chooses accepting markings separately. T2 models averaged 9.38 invisible transitions and had zero mixed, boundary, or pass-through gateways. Invisible transitions can leave explicit separate connector roles. Nonzero aggregate gateway mismatch survived on some models. Three T1 copies had a single final marking containing several places, which standard BPMN conversion represents as flows to one normal end event. |
| Alpha, Alpha+, Alpha++, AlphaR | The service exports a Petri net directly, using the accepting result or an explicit terminal End marking for Alpha+/++. The 60 T2 copies contained zero silent transitions and zero mixed, boundary, or pass-through gateways. This sample was mostly small sequences. A general Alpha net can still create a mixed XOR via a shared place or explicit AND routing around a visible transition with multiple inputs or outputs. |

PM4Py maps each Petri place to XOR and inserts AND routing for multi-arc transitions. Linear silent transitions and activity interface XORs normally disappear through the 1-in/1-out reducer. No pass-through gateways, boundary gateways, or parallel sequence flows survived in either final archive. Synthetic tests cover these cases separately. PM4Py's reducer can loop indefinitely on an isolated all-silent linear ring by repeatedly deleting and re-adding the same self-loop. The opt-in path detects this input before conversion and reports a technical error.

Marking semantics are a separate concern. PM4Py draws one flow per marked place and uses a normal end event. It does not encode a conjunctive multi-place final marking or enforce first arrival at a marked place. In T2, 701 Inductive copies (72 digests) had a final-marked place with outgoing native arcs. Normalization preserves the existing BPMN routing around these marks. The original Petri artifact remains the authority for conformance and accepting behavior.

## Archived replay

The replay used the November 24 membership ledger and the original final exports from the November 6 campaign. It joined copies by run and solution ID and converted 1,322 distinct PNML digests under PM4Py 2.7.11.13. The result covers 6,400 feasible final Pareto copies in T1 and 6,357 in T2 across eight logs. T2 has 778 distinct digests. All 6,357 T2 copies reproduced the stored frozen ELC, CFC, T, direction-correction count and classification exactly. This is a fixed-front replay. The same net can appear under several seed or miner combinations.

T2 copy-weighted means below use nodes including start and end, sequence-flow multiplicity, total in+out gateway degree, CNC = flows/nodes and GM = sum of the absolute in-minus-out arc imbalance per gateway type. Cardoso CFC uses the outgoing split role even on a mixed gateway. It adds XOR fan-out, 1 per AND split and (2^k-1) per inclusive split. Yin Yang CFC uses the appendix's all-gateway weights. [Cardoso](https://jorge-cardoso.github.io/rd/Papers/CP-2006-037-IEEE-SCC-Process-control-flow-complexity-metric.pdf), [Mendling et al.](https://pure.tue.nl/ws/portalfiles/portal/2344603/Metis214311.pdf)

| T2 miner | Copies | Copies with mixed | Nodes | Flows (T) | MGD | AGD |
|---|---:|---:|---:|---:|---:|---:|
| Inductive | 3,950 | 2,557 → 0 | 18.412 → 20.419 | 23.865 → 25.871 | 4.859 → 4.117 | 3.427 → 2.950 |
| Split | 1,718 | 34 → 0 | 13.990 → 14.028 | 16.978 → 17.017 | 3.260 → 3.257 | 2.913 → 2.911 |
| Heuristics | 629 | 0 → 0 | 13.593 | 14.862 | 2.793 | 2.539 |
| Alpha | 60 | 0 → 0 | 3.767 | 2.800 | 0.100 | 0.100 |
| **All** | **6,357** | **2,591 → 0** | **16.602 → 17.859** | **20.914 → 22.171** | **4.177 → 3.715** | **3.169 → 2.872** |

| T2 miner | ELC | Yin Yang CFC | Cardoso CFC | GM | CNC |
|---|---:|---:|---:|---:|---:|
| Inductive | 50.973 → 67.533 | 34.068 → 36.074 | 9.497 | 0 | 1.190 → 1.162 |
| Split | 33.767 → 34.398 | 7.411 → 7.449 | 7.383 | 0 | 1.131 → 1.130 |
| Heuristics | 31.771 | 3.490 | 4.014 | 0.0159 | 1.020 |
| Alpha | 3.267 | 0.067 | 0.067 | 0 | 0.712 |
| **All** | **43.973 → 54.433** | **23.517 → 24.774** | **8.294** | **0.0016** | **1.152 → 1.135** |

- T2 mixed gateways fell from 7,992 to zero, and nodes and flows each grew by 7,992. At equal digest weight, 378/778 digests changed, MGD moved 5.587 → 4.922, and mean ELC moved 76.904 → 95.308. T1 saw 2,467/6,400 copies change, 9,728 mixed gateways removed and mean MGD 4.218 → 3.697.
- The frozen rule on normalized metrics would flip 304 T2 copies from GOOD to BAD (300 Inductive, 4 Split), including 70 distinct digests. No T2 copies move the other way. On T1 it would flip 260 GOOD to BAD and 6 BAD to GOOD. These are threshold sensitivity counts.
- The archived Inductive rates by variant were IM 361/414, IMf 208/504, IMpt 932/1,062, IMfpt 209/543, IMlc 349/426, IMflc 401/635 and IMfpta 97/366. The Ali variant is present in the archive and has a 26.5% mixed rate.
- With raw N ≤ 50 and raw MGD ≤ 5, the mixed gate alone rejects 1,462 T2 copies at a one-activity floor, 1,298 at two distinct visible activities and 1,040 at three. At the one-activity floor, 1,454 of the 1,462 are Inductive and 8 are Split. All 1,462 pass the same N/MGD caps after normalization. The reported 1,187 figure uses an unspecified activity-floor policy.
- The structural aggregates matched across repeat conversions and a separate `PYTHONHASHSEED=7` run. In the final run the finite-state checker confirmed equal complete visible trace languages on 522 of 600 edited BPMN digests. Another 74 hit exploration bounds and 4 hit a five-second timeout. The first run confirmed 513 and left 87 unresolved. The remaining 722 digests had no topology edits. Equality here concerns BPMN before and after normalization.

### Split Miner converter probe

The checked-in Java probe calls the bundled Split Miner 1.7.1 converter on three otherwise identical motifs consisting of start, split, tasks A/B, join and end. Both XOR and AND retain their original gateway types and metrics. The inclusive motif's two gateways become two XOR gateways, and the resulting Petri net admits only the one-task traces A and B. The native unguarded OR motif also permits AB and BA. Before and after, nodes = 6, flows = 6, MGD = AGD = 3, ELC = 4⅓, GM = 0 and CNC = 1. Yin Yang CFC and Cardoso CFC both fall 3 → 2. Normalization has no routing edits to apply in these probes.

## Unified v2 normalization policy and T3 use

All Petri-derived BPMN evaluations and exploration views now use the single normalized pipeline (`yinyang-bpmn-appendix-v2-normalized-pm4py-2.7.11.13`). It applies the same pinned PM4Py 2.7.11.13 Petri conversion to all four families, rejects isolated 1-in/1-out silent routing cycles before conversion, splits mixed XOR/AND gateways into a `CONVERGING` join and `DIVERGING` split of the same type, contracts unconditional 1-in/1-out XOR/AND routing except closed self-loops, and assigns consistent gateway direction attributes. The transformation operates on fresh Petri-derived graphs (both in `familiarity.py` / `bpmn_normalization.py` and in `model_exploration/bpmn.py` with full source provenance). It preserves visible task labels and occurrences, loops, gateway type and sequence-flow multiplicity. For unguarded token routing, the new bridge carries exactly the token emitted by the join, and the split consumes it with the original outgoing rule. A contracted gateway forwards one token. These are local preservation arguments for the BPMN graph. Arbitrary BPMN with conditions, events and inclusive joins needs its own transformation contract.

Production uses the same original PNML and marking validation as before. Normalized BPMN measurements use explicit `bpmn_` names in solution metrics (`bpmn_elc`, `bpmn_cfc`, `bpmn_cfc_yinyang`, `bpmn_t`, `bpmn_flows`, `bpmn_nodes`, `bpmn_tasks`, `bpmn_gateways`, `bpmn_mixed_gateways`, `bpmn_mgd`, `bpmn_agd`, `bpmn_gm`, `bpmn_cnc`, `bpmn_cfc_cardoso`, `bpmn_split_join_violations`), keeping Petri metrics (`elc`, `cfc`, `transitions`, etc.) completely separate with zero shadowing (Issue #22). Explicit `bpmn_*` constraints and observation metrics work in both `familiarity_mode: "petri"` and `familiarity_mode: "yinyang_bpmn"`, while optimization objectives remain strictly Petri metrics sent to Java. `YINYANG_RULE` evaluates directly on `bpmn_elc`, `bpmn_cfc_yinyang` and `bpmn_flows`, and ASF model selection (`model_selection.py`) handles both v2 explicit `bpmn_*` rules and historical v1 `yinyang_bpmn` archives consistently (Issue #21). The unnormalized v1 path (`yinyang-bpmn-appendix-v1-pm4py-2.7.11.13`, `normalize=False`) is retained strictly for offline historical reproduction (`validate_yinyang_study.py`).

Alternatives were preserving ProM's ProcessTree and Split Miner's native BPMN, or modifying PM4Py globally. Native artifacts would let us compare against the original model and detect inclusive routing lost before PNML. Heuristics and Alpha lack an equivalent native BPMN artifact, so direct-native comparisons would require a second provenance contract. A global override would interfere with concurrent conversions. Multi-place conjunctive final markings (`{p1: 1, p2: 1}`) are now rejected symmetrically as `MULTI_PLACE_FINAL_MARKING` in `ModelQualityAnalyzer.java` and rejected before BPMN conversion in `familiarity.py`.

For T3, calibrate normalized structural constraints (`bpmn_nodes`, `bpmn_mgd`, `bpmn_agd`, `bpmn_cfc_cardoso`, etc.) directly on the unified v2 distributions. Retire raw `mixed == 0` as an eligibility gate: on normalized output `bpmn_mixed_gateways == 0` is a rewrite invariant. If strict BEBoP guideline 18 conformity is needed, use `bpmn_split_join_violations == 0` as a check on the delivered view. Guideline 18 requires every gateway to be exactly 1→many or many→1 and also rejects boundary and pass-through shapes. Preserving Split Miner's native BPMN to audit residual inclusive OR-join conversion to XOR is tracked in [Issue #24](https://github.com/Rubense110/Minersweeper/issues/24). [Corradini et al.](https://pubblicazioni.unicam.it/bitstream/11581/404575/1/AcceptedDKE.pdf)

## Reproduce

Run from the repository root with the optimization-service dependencies installed and the read-only archive available. Python emits the family/variant aggregates and validates frozen T2 metrics.

```sh
probe_dir=$(mktemp -d)
jar=tools/prom-lite-1.4-all-platforms/packages/splitminer-1.7.1/split-miner-1.7.1-all.jar
javac -cp "$jar" -d "$probe_dir" docs/SplitRoundTripProbe.java
for kind in DATABASED PARALLEL INCLUSIVE; do
  java -cp "$jar:$probe_dir" SplitRoundTripProbe "$kind" > "$probe_dir/issue23-$kind.tsv"
done
PYTHONPATH=src/optimization-service/src python docs/audit-bpmn-conversion.py \
  /path/to/traspaso-local-20261126/docs --check-behavior --split-probe-dir "$probe_dir" \
  --output "$probe_dir/issue23-audit.json"
```
