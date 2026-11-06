import com.minersweeper.javaservice.evaluation.conformance.ConformanceMetricCatalog;
import com.minersweeper.javaservice.evaluation.conformance.ConformanceMode;
import com.minersweeper.javaservice.evaluation.conformance.ConformanceComputation;
import org.processmining.models.graphbased.directed.petrinet.Petrinet;
import org.processmining.models.graphbased.directed.petrinet.impl.PetrinetFactory;
import org.processmining.models.graphbased.directed.petrinet.elements.Transition;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

import static org.junit.Assert.*;

public class ConformanceMetricCatalogTest {
    @Test
    public void everyRegisteredMetricIsAvailableInEveryModeIncludingLegacyNull() {
        List<String> keys = new ArrayList<String>(ConformanceMetricCatalog.metricsByKey().keySet());
        assertEquals(Arrays.asList("places", "transitions", "activities", "arcs", "t_edges", "cycl_complx", "cfc",
            "elc", "ratio", "joins", "splits", "fitness", "precision", "generalisation", "simplicity"), keys);
        List<ConformanceMode> modes = new ArrayList<ConformanceMode>(Arrays.asList(ConformanceMode.values()));
        modes.add(null);
        for (ConformanceMode mode : modes) {
            assertEquals(keys, ConformanceMetricCatalog.canonicalizeRequestedMetrics(keys, mode));
        }
    }

    @Test
    public void canonicalizationTrimsAndDeduplicatesInFirstAppearanceOrder() {
        assertEquals(Arrays.asList("precision", "fitness"), ConformanceMetricCatalog.canonicalizeRequestedMetrics(
            Arrays.asList(" precision ", "fitness", "precision", " fitness "), ConformanceMode.REPLAY_TOKEN));
    }

    @Test
    public void invalidMetricsKeepTheirExistingMessages() {
        assertRejected(null, "metrics must contain at least one metric");
        assertRejected(Collections.<String>emptyList(), "metrics must contain at least one metric");
        for (String key : Arrays.asList(null, "", " ", "Fitness", "precision_alignment", "unknown")) {
            assertRejected(Arrays.asList("fitness", key), "unsupported metric: " + key);
        }
    }

    @Test
    public void registeredMetricsRemainTheEnumInstancesAndCannotBeRemoved() {
        for (ConformanceMetricCatalog entry : ConformanceMetricCatalog.values()) {
            assertSame(entry.metric(), ConformanceMetricCatalog.metricsByKey().get(entry.metric().key()));
        }
        try {
            ConformanceMetricCatalog.metricsByKey().clear();
            fail("Expected an unmodifiable catalog");
        } catch (UnsupportedOperationException expected) {
            assertEquals(15, ConformanceMetricCatalog.metricsByKey().size());
        }
    }

    @Test
    public void activitiesCountDistinctVisibleLabelsWithoutCountingRouting() throws Exception {
        Petrinet net = PetrinetFactory.newPetrinet("activity-count");
        net.addTransition("A");
        net.addTransition("A");
        net.addTransition("B");
        net.addTransition("tau"); // A visible activity whose name happens to be tau.
        Transition hidden = net.addTransition("hidden");
        hidden.setInvisible(true);
        ConformanceComputation computation = new ConformanceComputation(
            null, null, net, null, null, ConformanceMode.REPLAY_TOKEN, null);
        assertEquals(3.0, ConformanceMetricCatalog.ACTIVITIES.compute(computation), 0.0);
        assertFalse(ConformanceMetricCatalog.ACTIVITIES.boundedUnitInterval());

        Petrinet empty = PetrinetFactory.newPetrinet("empty");
        assertEquals(0.0, ConformanceMetricCatalog.ACTIVITIES.compute(new ConformanceComputation(
            null, null, empty, null, null, ConformanceMode.REPLAY_TOKEN, null)), 0.0);
    }

    private static void assertRejected(Iterable<String> keys, String message) {
        try {
            ConformanceMetricCatalog.canonicalizeRequestedMetrics(keys, ConformanceMode.ALIGNMENT);
            fail("Expected rejection: " + keys);
        } catch (IllegalArgumentException expected) {
            assertEquals(message, expected.getMessage());
        }
    }
}
