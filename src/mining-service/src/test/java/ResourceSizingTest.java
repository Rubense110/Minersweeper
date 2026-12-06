import com.minersweeper.javaservice.evaluation.isolation.ResourceSizing;
import org.junit.Test;

import static org.junit.Assert.*;

public class ResourceSizingTest {
    @Test
    public void autoChoiceUsesContainerLimitsAndKeepsPerProcessMargins() {
        ResourceSizing.Limits limits = new ResourceSizing.Limits(8, 6L * ResourceSizing.GIB, "test quota", "test cgroup");
        ResourceSizing.Choice choice = ResourceSizing.choose(limits, 0, null,
            256L * ResourceSizing.MIB, 512L * ResourceSizing.MIB, 512L * ResourceSizing.MIB,
            0, 4);
        assertEquals(1, choice.workers);
        assertTrue(choice.heapBytes >= 256L * ResourceSizing.MIB);
        assertEquals(4608L * ResourceSizing.MIB, choice.heapBytes);
        assertTrue(choice.reason.contains("test quota"));
        assertTrue(choice.reason.contains("test cgroup"));
    }

    @Test
    public void manualWorkerCountAndHeapAreRespectedWhenTheyFit() {
        ResourceSizing.Limits limits = new ResourceSizing.Limits(2, 10L * ResourceSizing.GIB, "test", "test");
        ResourceSizing.Choice choice = ResourceSizing.choose(limits, 3, 2L * ResourceSizing.GIB,
            256L * ResourceSizing.MIB, 512L * ResourceSizing.MIB, 512L * ResourceSizing.MIB,
            0, 4);
        assertEquals(3, choice.workers);
        assertEquals(2L * ResourceSizing.GIB, choice.heapBytes);
        assertTrue(choice.reason.contains("manual override"));
    }

    @Test
    public void manualOverrideFailsClearlyWhenItExceedsContainerBudget() {
        ResourceSizing.Limits limits = new ResourceSizing.Limits(4, 3L * ResourceSizing.GIB, "test", "test container");
        try {
            ResourceSizing.choose(limits, 2, 1L * ResourceSizing.GIB,
                256L * ResourceSizing.MIB, ResourceSizing.GIB, 512L * ResourceSizing.MIB,
                0, 4);
            fail("expected memory budget failure");
        } catch (IllegalArgumentException error) {
            assertTrue(error.getMessage().contains("effective memory limit"));
        }
    }

    @Test
    public void automaticWorkerCountReducesBeforeTheMinimumHeapFails() {
        ResourceSizing.Limits limits = new ResourceSizing.Limits(8, 2L * ResourceSizing.GIB, "test", "test cgroup");
        ResourceSizing.Choice choice = ResourceSizing.choose(limits, 0, null,
            256L * ResourceSizing.MIB, 256L * ResourceSizing.MIB, 256L * ResourceSizing.MIB,
            0, 4);
        assertTrue(choice.workers < 4);
        assertTrue(choice.heapBytes >= 256L * ResourceSizing.MIB);
    }

    @Test
    public void sharedHostReserveReducesAutoCapacity() {
        ResourceSizing.Limits limits = new ResourceSizing.Limits(8, 8L * ResourceSizing.GIB, "test", "host RAM");
        ResourceSizing.Choice withoutOtherServices = ResourceSizing.choose(limits, 0, null,
            256L * ResourceSizing.MIB, ResourceSizing.GIB, 512L * ResourceSizing.MIB, 0, 4);
        ResourceSizing.Choice withOtherServices = ResourceSizing.choose(limits, 0, null,
            256L * ResourceSizing.MIB, ResourceSizing.GIB, 512L * ResourceSizing.MIB,
            2L * ResourceSizing.GIB, 4);
        assertTrue(withOtherServices.workers <= withoutOtherServices.workers);
        assertTrue(withOtherServices.reason.contains("other services=2048 MiB"));
    }
}
