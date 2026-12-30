import com.minersweeper.javaservice.evaluation.isolation.ResourceSizing;
import com.minersweeper.javaservice.evaluation.isolation.WorkerPoolConfig;
import com.minersweeper.javaservice.evaluation.isolation.WorkerPoolEvaluator;
import com.minersweeper.javaservice.evaluation.isolation.IsolatedWorkerFixture;
import com.minersweeper.javaservice.api.dto.PipelineRequest;
import com.minersweeper.javaservice.artifacts.ArtifactStore;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;
import org.junit.Test;

import static org.junit.Assert.*;

public class ResourceSizingTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void packedReplaySharesCacheAndPreservesLegacyCapacity() {
        for (int gib : new int[]{6, 10}) {
            long available = (gib - 1) * ResourceSizing.GIB;
            int legacy = gib == 6 ? 1 : 2;
            assertEquals(legacy * 2, ResourceSizing.packedWorkers(legacy, 8, 4, available, ResourceSizing.GIB));
            assertEquals(legacy, ResourceSizing.packedWorkers(legacy, 8, legacy, available, ResourceSizing.GIB));
            assertEquals(legacy, ResourceSizing.packedWorkers(legacy, legacy * 2, 4, available, ResourceSizing.GIB));
            assertTrue(ResourceSizing.poolBytes(legacy * 2, 0, 0, ResourceSizing.GIB) <= available);
            assertTrue(ResourceSizing.poolBytes(legacy * 2 + 1, 0, 0, ResourceSizing.GIB) > available);
        }
    }

    @Test(timeout = 30000)
    public void fullHeapReclaimsIdlePackedWorkers() throws Exception {
        Path root = temporary.newFolder().toPath();
        WorkerPoolConfig config = new WorkerPoolConfig(1, "4096m", 5000, 40, 5000, 2000, 2000,
            IsolatedWorkerFixture.class.getName(), "adaptive", "", 8, 6 * ResourceSizing.GIB,
            256 * ResourceSizing.MIB, ResourceSizing.GIB, 512 * ResourceSizing.MIB, 256 * ResourceSizing.MIB,
            0, true, 4);
        try (WorkerPoolEvaluator pool = new WorkerPoolEvaluator(new ArtifactStore(root.resolve("stable").toString()),
                root, root.resolve("workers"), config)) {
            assertEquals(2, pool.health().get("workers"));
            assertEquals(1, pool.health().get("full_heap_workers"));
            assertEquals(ResourceSizing.PACKED_XES_ENABLED, pool.health().get("packed_xes_enabled"));
            for (Integer heap : new Integer[]{256, 512, null, 256}) {
                PipelineRequest request = new PipelineRequest();
                request.experiment_id = "experiment";
                request.log_path = "ok";
                request.metrics = Arrays.asList("fitness");
                request.conformance_mode = heap == null ? "alignment" : "replay-token";
                request.worker_heap_mib = heap;
                assertNotNull(pool.evaluate(request));
            }
        }
    }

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
