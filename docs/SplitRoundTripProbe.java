import com.raffaeleconforti.conversion.bpmn.BPMNToPetriNetConverter;
import java.util.HashMap;
import java.util.Map;
import org.processmining.models.graphbased.directed.bpmn.BPMNDiagram;
import org.processmining.models.graphbased.directed.bpmn.BPMNDiagramImpl;
import org.processmining.models.graphbased.directed.bpmn.BPMNNode;
import org.processmining.models.graphbased.directed.bpmn.elements.Event;
import org.processmining.models.graphbased.directed.bpmn.elements.Gateway.GatewayType;
import org.processmining.models.graphbased.directed.petrinet.Petrinet;
import org.processmining.models.graphbased.directed.petrinet.elements.Place;
import org.processmining.models.graphbased.directed.petrinet.elements.Transition;
import org.processmining.models.semantics.petrinet.Marking;

/** Emit the marked net of a two-branch native BPMN motif as tab-separated rows. */
public final class SplitRoundTripProbe {
    public static void main(String[] args) {
        GatewayType type = GatewayType.valueOf(args[0]);
        BPMNDiagram graph = new BPMNDiagramImpl("two branches");
        BPMNNode start = graph.addEvent("start", Event.EventType.START,
            Event.EventTrigger.NONE, Event.EventUse.CATCH, null);
        BPMNNode end = graph.addEvent("end", Event.EventType.END,
            Event.EventTrigger.NONE, Event.EventUse.THROW, null);
        BPMNNode split = graph.addGateway("split", type);
        BPMNNode join = graph.addGateway("join", type);
        graph.addFlow(start, split, "");
        for (String label : new String[] {"A", "B"}) {
            BPMNNode task = graph.addActivity(label, false, false, false, false, false);
            graph.addFlow(split, task, "");
            graph.addFlow(task, join, "");
        }
        graph.addFlow(join, end, "");
        Object[] converted = BPMNToPetriNetConverter.convert(graph);
        Petrinet net = (Petrinet) converted[0];
        Marking initial = (Marking) converted[1];
        Marking endMarking = (Marking) converted[2];
        Map<Object, String> ids = new HashMap<>();
        for (Place place : net.getPlaces()) {
            String id = "p" + ids.size();
            ids.put(place, id);
            System.out.printf("p\t%s\t%d\t%d%n", id, initial.occurrences(place), endMarking.occurrences(place));
        }
        for (Transition transition : net.getTransitions()) {
            String id = "t" + ids.size();
            ids.put(transition, id);
            System.out.printf("t\t%s\t%s%n", id, transition.isInvisible() ? "" : transition.getLabel());
        }
        net.getEdges().forEach(edge -> System.out.printf("a\t%s\t%s%n",
            ids.get(edge.getSource()), ids.get(edge.getTarget())));
    }
}
