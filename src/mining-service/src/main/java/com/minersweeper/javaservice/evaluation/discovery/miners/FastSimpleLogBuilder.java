package com.minersweeper.javaservice.evaluation.discovery.miners;

import com.minersweeper.javaservice.evaluation.ExecutionChecks;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import org.deckfour.xes.classification.XEventClass;
import org.deckfour.xes.classification.XEventNameClassifier;
import org.deckfour.xes.model.XLog;
import processmining.log.SimpleLog;

/** Split 1.7.1 LogParser at full coverage, with one encoding per distinct trace. */
final class FastSimpleLogBuilder {
    private FastSimpleLogBuilder() {}

    static SimpleLog build(XLog log) {
        VariantLogView view = VariantLogView.build(log, new XEventNameClassifier());
        Map<Integer, String> events = new HashMap<>();
        Map<String, Integer> reverse = new HashMap<>();
        Map<String, Integer> traces = new HashMap<>();
        events.put(0, "autogen-start");
        events.put(-1, "autogen-end");
        int size = view.eventClasses.size() + 1;
        String[] names = new String[size];
        for (XEventClass activity : view.eventClasses.getClasses()) names[activity.getIndex() + 1] = activity.getId();
        for (int i = 1; i < size; i++) {
            events.put(i, names[i]);
            reverse.put(names[i], i);
        }

        int[] exclusive = new int[size * size];
        boolean[] present = new boolean[size];
        int[] distinct = new int[size];
        int shortest = Integer.MAX_VALUE, longest = Integer.MIN_VALUE;
        long total = 0;
        for (int v = 0; v < view.variantSequences.length; v++) {
            ExecutionChecks.check();
            int[] trace = view.variantSequences[v];
            int weight = view.variantCounts[v];
            total += (long) trace.length * weight;
            shortest = Math.min(shortest, trace.length);
            longest = Math.max(longest, trace.length);
            Arrays.fill(present, false);
            int count = 0;
            StringBuilder key = new StringBuilder("::0:");
            for (int activity : trace) {
                int id = activity + 1;
                key.append(':').append(id).append(':');
                if (!present[id]) distinct[count++] = id;
                present[id] = true;
            }
            traces.put(key.append(":-1::").toString(), weight);
            // LogParser includes the absent artificial start, but excludes -1.
            for (int i = 0; i < size; i++) {
                if (present[i]) continue;
                for (int j = 0; j < count; j++) {
                    int id = distinct[j];
                    exclusive[id * size + i] += weight;
                    exclusive[i * size + id] += weight;
                }
            }
        }
        SimpleLog result = new SimpleLog(traces, events, log);
        result.setReverseMap(reverse);
        result.setExclusiveness(exclusive);
        result.setStartcode(0);
        result.setEndcode(-1);
        result.setTotalEvents(total);
        result.setShortestTrace(shortest);
        result.setLongestTrace(longest);
        return result;
    }
}
