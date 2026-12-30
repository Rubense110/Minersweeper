package com.minersweeper.javaservice.evaluation.isolation;

import com.minersweeper.javaservice.api.dto.*;
import com.minersweeper.javaservice.artifacts.ArtifactStore;
import java.io.*;
import java.nio.file.*;
import java.util.*;

/** Actual subprocess, including an uncooperative thread and an OS descendant. */
public final class IsolatedWorkerFixture {
    public static void main(String[] args) throws Exception {
        Path home=Paths.get(args[0]);
        if (Files.exists(home.getParent().resolve("fail-next-start"))) Runtime.getRuntime().halt(18);
        ArtifactStore store=new ArtifactStore(home.resolve("artifacts").toString());
        WorkerProtocol.JSON.readValue("{\"operation\":\"evaluate\"}", WorkerProtocol.Command.class);
        WorkerProtocol.JSON.writeValueAsBytes(new WorkerProtocol.Reply());
        Files.write(home.resolve("ready"),new byte[]{1});
        BufferedReader input=new BufferedReader(new InputStreamReader(System.in,"UTF-8"));
        String name;
        while ((name=input.readLine())!=null) {
            WorkerProtocol.Command c=WorkerProtocol.JSON.readValue(home.resolve(name).toFile(),WorkerProtocol.Command.class);
            WorkerProtocol.Reply r=new WorkerProtocol.Reply();
            if ("cleanup".equals(c.operation)) {
                Files.write(home.resolve("cleanup-" + c.experiment), new byte[]{1});
                store.cleanupExperiment(c.experiment);
            } else {
                if ("exit".equals(c.request.log_path)) Runtime.getRuntime().halt(17);
                if ("hang-and-break-replacement".equals(c.request.log_path)) Files.write(home.getParent().resolve("fail-next-start"),new byte[]{1});
                if ("gated".equals(c.request.log_path)) {
                    Files.write(home.resolve("started-" + c.request.request_id), new byte[]{1});
                    long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
                    while (!Files.exists(home.getParent().resolve("release-" + c.request.request_id))) {
                        if (System.nanoTime() >= deadline) throw new IOException("test worker was not released");
                        Thread.sleep(1);
                    }
                }
                Map<String,Double> metrics=new LinkedHashMap<String,Double>(); metrics.put("fitness",.8);
                r.result=store.store(c.request,metrics,"<pnml>original-τ</pnml>","fixed",3,1,true,Collections.emptyList(),
                    Arrays.asList(new ArtifactBulkResponse.MarkingEntry("p0",2)),
                    Arrays.asList(new ArtifactBulkResponse.MarkingEntry("pf",3)),
                    Arrays.asList(Arrays.asList(new ArtifactBulkResponse.MarkingEntry("pf",3)),Collections.emptyList()),
                    Arrays.asList(new ArtifactBulkResponse.TransitionEntry("t","route",true)));
                r.result.discovery_metadata = Collections.singletonMap("worker_generation", home.getFileName().toString());
                if (c.request.log_path.startsWith("hang")) {
                    new ProcessBuilder("sleep","300").start();
                    Files.write(home.resolve("hanging"),new byte[]{1});
                    for (;;) { try { Thread.sleep(100); } catch (InterruptedException ignored) {} }
                }
                if ("slow".equals(c.request.log_path)) Thread.sleep(400);
            }
            WorkerProtocol.publish(home.resolve(name+".reply"),r);
        }
    }
}
