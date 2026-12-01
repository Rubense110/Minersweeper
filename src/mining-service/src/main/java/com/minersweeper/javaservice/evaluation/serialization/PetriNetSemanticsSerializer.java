package com.minersweeper.javaservice.evaluation.serialization;

import com.minersweeper.javaservice.evaluation.ExecutionChecks;
import com.minersweeper.javaservice.evaluation.io.PmnlExporter.ExportedPnml;

import com.minersweeper.javaservice.api.dto.ArtifactBulkResponse;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.processmining.models.graphbased.directed.petrinet.Petrinet;
import org.processmining.models.graphbased.directed.petrinet.elements.Place;
import org.processmining.models.graphbased.directed.petrinet.elements.Transition;
import org.processmining.models.semantics.petrinet.Marking;

/** Serializes markings and labels using the IDs assigned by the PNML writer. */
public final class PetriNetSemanticsSerializer {
    public int countVisibleTransitions(Petrinet net) {
        if (net == null) {
            throw new IllegalArgumentException("Petri net is required");
        }
        int visible = 0;
        for (Transition transition : net.getTransitions()) {
            ExecutionChecks.check();
            if (!transition.isInvisible()) {
                visible++;
            }
        }
        return visible;
    }

    public SerializedSemantics serializeAll(Petrinet net, ExportedPnml pnml, Marking initial, List<Marking> finals) {
        List<List<ArtifactBulkResponse.MarkingEntry>> finalPayload = new ArrayList<>();
        for (Marking marking : finals) finalPayload.add(serializeExportMarking(pnml, marking));
        List<ArtifactBulkResponse.TransitionEntry> transitions = new ArrayList<>();
        for (Transition transition : net.getTransitions()) {
            ExecutionChecks.check();
            transitions.add(new ArtifactBulkResponse.TransitionEntry(
                pnml.id(transition), transition.getLabel(), transition.isInvisible()));
        }
        transitions.sort(Comparator.comparing(entry -> entry.id));
        return new SerializedSemantics(serializeExportMarking(pnml, initial), finalPayload, transitions);
    }

    private List<ArtifactBulkResponse.MarkingEntry> serializeExportMarking(ExportedPnml pnml, Marking marking) {
        List<ArtifactBulkResponse.MarkingEntry> entries = new ArrayList<>();
        for (Place place : marking.baseSet()) {
            ExecutionChecks.check();
            entries.add(new ArtifactBulkResponse.MarkingEntry(pnml.id(place), marking.occurrences(place)));
        }
        entries.sort(Comparator.comparing(entry -> entry.place_id));
        return entries;
    }

    public static final class SerializedSemantics {
        public final List<ArtifactBulkResponse.MarkingEntry> initial;
        public final List<List<ArtifactBulkResponse.MarkingEntry>> finals;
        public final List<ArtifactBulkResponse.TransitionEntry> transitions;
        SerializedSemantics(List<ArtifactBulkResponse.MarkingEntry> initial,
            List<List<ArtifactBulkResponse.MarkingEntry>> finals, List<ArtifactBulkResponse.TransitionEntry> transitions) {
            this.initial = initial; this.finals = finals; this.transitions = transitions;
        }
    }
}
