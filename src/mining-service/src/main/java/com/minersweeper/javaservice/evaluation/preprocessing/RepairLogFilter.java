package com.minersweeper.javaservice.evaluation.preprocessing;

import com.minersweeper.javaservice.evaluation.ExecutionChecks;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.deckfour.xes.classification.XEventClassifier;
import org.deckfour.xes.extension.XExtension;
import org.deckfour.xes.extension.std.XConceptExtension;
import org.deckfour.xes.factory.XFactory;
import org.deckfour.xes.factory.XFactoryRegistry;
import org.deckfour.xes.model.XAttribute;
import org.deckfour.xes.model.XAttributeMap;
import org.deckfour.xes.model.XEvent;
import org.deckfour.xes.model.XLog;
import org.deckfour.xes.model.XTrace;
import org.processmining.logfiltering.parameters.MatrixFilterParameter;
import org.processmining.logfiltering.plugins.RepairLog;

/**
 * Sparse, variant-grouped implementation of LogFiltering's RepairBasedOnWindows
 * for AdjustingType.None (the Minersweeper parameter profile).
 *
 * Replaces the dense int[(A+1)^K + 2][(A+1)^2 + 4] matrix (which allocates hundreds of MB to
 * multi-GB arrays and scans them column-major twice) with sparse per-context counts, precomputed
 * O(1) best-replacement tables, variant-level repair planning, and copy-on-write trace editing.
 */
final class RepairLogFilter {
    private RepairLogFilter() {}

    static XLog apply(XLog inputLog, MatrixFilterParameter parameters) {
        return apply(inputLog, parameters, "");
    }

    static XLog apply(XLog inputLog, MatrixFilterParameter parameters, String experiment) {
        if (inputLog.size() < 2 || inputLog.get(1).size() < 2) {
            return RepairLog.run(null, inputLog, parameters);
        }

        XEventClassifier eventCol = parameters.getEventClassifier();
        String attrKey = eventCol.getDefiningAttributeKeys()[0];
        int kLength = parameters.getSubsequenceLength();
        double probOfRemoval = parameters.getProbabilityOfRemoval();

        IndexedActivityLog indexed = IndexedActivityLog.forLog(inputLog, attrKey, experiment);
        int activitiesSize = indexed.activitiesSize;
        if (Math.pow(activitiesSize + 1, kLength) + 2.0 > Integer.MAX_VALUE) {
            return RepairLog.run(null, inputLog, parameters);
        }

        int stride = activitiesSize + 1;
        int numContexts = stride * stride;
        int logSize = indexed.logSize;
        double[] powA = IndexedActivityLog.powers(activitiesSize, kLength);

        XConceptExtension conceptExt =
            (XConceptExtension) inputLog.get(1).get(1).getAttributes().get(attrKey).getExtension();

        // Sparse counts: per context, map chCount -> count; plus dense summaryCount[ctx]
        int[] summaryCount = new int[numContexts];
        @SuppressWarnings("unchecked")
        Map<Integer, Integer>[] contextCounts = new HashMap[numContexts];
        Map<Integer, int[]> patternActivities = new HashMap<Integer, int[]>();
        Map<Integer, Integer> patternLength = new HashMap<Integer, Integer>();
        patternLength.put(Integer.valueOf(0), Integer.valueOf(0));

        // Len = 0 (null pattern, chCount = 0)
        for (int v = 0; v < indexed.variantSequences.length; v++) {
            ExecutionChecks.check();
            int[] seq = indexed.variantSequences[v];
            int mult = indexed.variantCounts[v];
            int len = seq.length;
            for (int i = 0; i <= len; i++) {
                int wA = (i == 0) ? activitiesSize : seq[i - 1];
                int wB = (i >= len) ? activitiesSize : seq[i];
                int ctx = wB + stride * wA;
                summaryCount[ctx] += mult;
                addContextCount(contextCounts, ctx, 0, mult);
            }
        }

        // Len = 1 .. KLength
        for (int subLen = 1; subLen <= kLength; subLen++) {
            for (int v = 0; v < indexed.variantSequences.length; v++) {
                ExecutionChecks.check();
                int[] seq = indexed.variantSequences[v];
                if (seq.length < subLen) {
                    continue;
                }
                int mult = indexed.variantCounts[v];
                int limit = seq.length - subLen;
                for (int i = 0; i <= limit; i++) {
                    int ch = IndexedActivityLog.chCount(seq, i, subLen, powA);
                    Integer chKey = Integer.valueOf(ch);
                    if (!patternActivities.containsKey(chKey)) {
                        int[] sub = new int[subLen];
                        System.arraycopy(seq, i, sub, 0, subLen);
                        patternActivities.put(chKey, sub);
                    }
                    patternLength.put(chKey, Integer.valueOf(subLen));

                    int wB = (seq.length - 1 >= i + subLen) ? seq[i + subLen] : activitiesSize;
                    int wA = (i == 0) ? activitiesSize : seq[i - 1];
                    int ctx = wB + stride * wA;
                    summaryCount[ctx] += mult;
                    addContextCount(contextCounts, ctx, ch, mult);
                }
            }
        }

        // Precompute best replacement chCount for each frequent context and anomaly length 0..kLength.
        // Matches RepairBasedOnWindows lines 238-262 and 304-328 identically (ascending chCount order
        // and exact tie-breaking).
        double frequentWindowThreshold = logSize * probOfRemoval;
        int[][] bestReplacement = new int[numContexts][];
        for (int ctx = 0; ctx < numContexts; ctx++) {
            ExecutionChecks.check();
            int sum = summaryCount[ctx];
            if (sum <= frequentWindowThreshold) {
                continue;
            }
            Map<Integer, Integer> countsMap = contextCounts[ctx];
            if (countsMap == null || countsMap.isEmpty()) {
                continue;
            }
            double ctxProbThreshold = probOfRemoval * sum;
            int[] chKeys = new int[countsMap.size()];
            int nKeys = 0;
            for (Map.Entry<Integer, Integer> entry : countsMap.entrySet()) {
                if (entry.getValue().intValue() > ctxProbThreshold) {
                    chKeys[nKeys++] = entry.getKey().intValue();
                }
            }
            int[] bestForLen = new int[kLength + 1];
            Arrays.fill(bestForLen, -1);
            if (nKeys > 0) {
                Arrays.sort(chKeys, 0, nKeys);
                int[] freqArr = new int[nKeys];
                int[] lenArr = new int[nKeys];
                for (int idx = 0; idx < nKeys; idx++) {
                    int ch = chKeys[idx];
                    Integer key = Integer.valueOf(ch);
                    freqArr[idx] = countsMap.get(key).intValue();
                    lenArr[idx] = patternLength.get(key).intValue();
                }
                for (int anomalLen = 0; anomalLen <= kLength; anomalLen++) {
                    int tempMax = 0;
                    int tempDistance = 1_000_000;
                    int tempIndex = -1;
                    for (int j = 0; j < nKeys; j++) {
                        int diff = lenArr[j] - anomalLen;
                        int absDiff = Math.abs(diff);
                        if (absDiff < tempDistance) {
                            tempDistance = absDiff;
                            tempMax = freqArr[j];
                            tempIndex = chKeys[j];
                        } else if (diff == tempDistance && freqArr[j] > tempMax) {
                            // Preserve exact original tie condition without Math.abs on diff.
                            tempMax = freqArr[j];
                            tempIndex = chKeys[j];
                        }
                    }
                    bestForLen[anomalLen] = tempIndex;
                }
            }
            bestReplacement[ctx] = bestForLen;
        }

        // Simulate repairs once per unique variant, recording the exact edit sequence.
        VariantPlan[] plans = new VariantPlan[indexed.variantSequences.length];
        for (int v = 0; v < indexed.variantSequences.length; v++) {
            ExecutionChecks.check();
            plans[v] = planVariant(
                indexed.variantSequences[v],
                kLength,
                activitiesSize,
                stride,
                probOfRemoval,
                powA,
                summaryCount,
                contextCounts,
                bestReplacement,
                patternActivities
            );
        }

        XFactory factory = XFactoryRegistry.instance().currentDefault();
        XLog outputLog = factory.createLog();
        for (XExtension extension : inputLog.getExtensions()) {
            outputLog.getExtensions().add(extension);
        }
        outputLog.setAttributes(inputLog.getAttributes());

        for (int t = 0; t < logSize; t++) {
            ExecutionChecks.check();
            VariantPlan plan = plans[indexed.traceVariants[t]];
            XTrace sourceTrace = inputLog.get(t);
            if (plan.edits == null || plan.edits.isEmpty()) {
                outputLog.add(sourceTrace);
            } else {
                outputLog.add(applyEdits(sourceTrace, plan.edits, factory, attrKey, indexed.activities, conceptExt));
            }
        }
        return outputLog;
    }

    private static void addContextCount(Map<Integer, Integer>[] contextCounts, int ctx, int ch, int delta) {
        Map<Integer, Integer> map = contextCounts[ctx];
        if (map == null) {
            map = new HashMap<Integer, Integer>(8);
            contextCounts[ctx] = map;
        }
        Integer key = Integer.valueOf(ch);
        Integer prev = map.get(key);
        map.put(key, Integer.valueOf(prev == null ? delta : prev.intValue() + delta));
    }

    private static int getContextCount(Map<Integer, Integer>[] contextCounts, int ctx, int ch) {
        Map<Integer, Integer> map = contextCounts[ctx];
        if (map == null) {
            return 0;
        }
        Integer value = map.get(Integer.valueOf(ch));
        return value == null ? 0 : value.intValue();
    }

    private static VariantPlan planVariant(
        int[] initialSeq,
        int kLength,
        int activitiesSize,
        int stride,
        double probOfRemoval,
        double[] powA,
        int[] summaryCount,
        Map<Integer, Integer>[] contextCounts,
        int[][] bestReplacement,
        Map<Integer, int[]> patternActivities
    ) {
        int[] seq = initialSeq;
        List<EditOp> edits = null;

        for (int len = 0; len <= kLength; len++) {
            if (seq.length < len) {
                break;
            }
            for (int i = 0; i <= seq.length - len; i++) {
                ExecutionChecks.check();
                int wB = (i + len < seq.length) ? seq[i + len] : activitiesSize;
                int wA = (i > 0) ? seq[i - 1] : activitiesSize;
                int ctx = wB + stride * wA;
                int[] bestForLen = bestReplacement[ctx];
                if (bestForLen == null) {
                    continue;
                }
                int ch = IndexedActivityLog.chCount(seq, i, len, powA);
                int patternCount = getContextCount(contextCounts, ctx, ch);
                if (patternCount >= summaryCount[ctx] * probOfRemoval) {
                    continue;
                }
                int bestIndex = bestForLen[len];
                if (bestIndex == 0) {
                    // Delete len elements at i; ActionMaper.get(0) is null -> i = -1
                    if (edits == null) {
                        edits = new ArrayList<EditOp>(4);
                    }
                    edits.add(new EditOp(i, len, null));
                    int[] next = new int[seq.length - len];
                    System.arraycopy(seq, 0, next, 0, i);
                    System.arraycopy(seq, i + len, next, i, next.length - i);
                    seq = next;
                    i = -1;
                } else {
                    if (bestIndex == ch || bestIndex == -1) {
                        continue;
                    }
                    int[] similarSub = patternActivities.get(Integer.valueOf(bestIndex));
                    if (edits == null) {
                        edits = new ArrayList<EditOp>(4);
                    }
                    edits.add(new EditOp(i, len, similarSub));
                    if (similarSub.length == len) {
                        if (seq == initialSeq) {
                            seq = initialSeq.clone();
                        }
                        System.arraycopy(similarSub, 0, seq, i, len);
                    } else if (similarSub.length > len) {
                        int diff = similarSub.length - len;
                        if (seq.length == 0) {
                            // Preserve exact ArrayIndexOutOfBoundsException(-1) on tempTrace.get(tempTrace.size()-1)
                            // when applied to a trace of this variant.
                            return new VariantPlan(edits);
                        }
                        int[] next = new int[seq.length + diff];
                        System.arraycopy(seq, 0, next, 0, i);
                        System.arraycopy(similarSub, 0, next, i, similarSub.length);
                        System.arraycopy(seq, i + len, next, i + similarSub.length, seq.length - (i + len));
                        seq = next;
                    } else {
                        int diff = len - similarSub.length;
                        int[] next = new int[seq.length - diff];
                        System.arraycopy(seq, 0, next, 0, i);
                        System.arraycopy(similarSub, 0, next, i, similarSub.length);
                        System.arraycopy(seq, i + len, next, i + similarSub.length, seq.length - (i + len));
                        seq = next;
                    }
                    i = i + similarSub.length - 1;
                }
            }
        }
        return new VariantPlan(edits);
    }

    private static XTrace applyEdits(
        XTrace sourceTrace,
        List<EditOp> edits,
        XFactory factory,
        String attrKey,
        String[] activities,
        XConceptExtension conceptExt
    ) {
        XTrace tempTrace = factory.createTrace((XAttributeMap) sourceTrace.getAttributes().clone());
        for (int idx = 0, n = sourceTrace.size(); idx < n; idx++) {
            tempTrace.add(sourceTrace.get(idx));
        }

        for (int e = 0, m = edits.size(); e < m; e++) {
            EditOp op = edits.get(e);
            int i = op.pos;
            int anomalLen = op.anomalLen;
            int[] similarSub = op.replacement;
            int curLen = tempTrace.size();

            if (similarSub == null) {
                int newLen = curLen - anomalLen;
                for (int j = i; j < newLen; j++) {
                    tempTrace.set(j, tempTrace.get(j + anomalLen));
                }
                for (int j = 1; j <= anomalLen; j++) {
                    tempTrace.remove(curLen - j);
                }
            } else if (similarSub.length == anomalLen) {
                for (int k = 0; k < similarSub.length; k++) {
                    XEvent replaced = cloneWithActivity(
                        tempTrace.get(i + k), factory, attrKey, activities[similarSub[k]], conceptExt
                    );
                    tempTrace.set(i + k, replaced);
                }
            } else if (similarSub.length > anomalLen) {
                int diff = similarSub.length - anomalLen;
                int newLen = curLen + diff;
                for (int j2 = 0; j2 < diff; j2++) {
                    tempTrace.add(tempTrace.get(tempTrace.size() - 1));
                }
                for (int j = newLen - 1; j >= i + similarSub.length; j--) {
                    tempTrace.set(j, tempTrace.get(j - diff));
                }
                XEvent templateEvent = tempTrace.get(i);
                for (int j = 0; j < similarSub.length; j++) {
                    XEvent replaced = cloneWithActivity(
                        templateEvent, factory, attrKey, activities[similarSub[j]], conceptExt
                    );
                    tempTrace.set(i + j, replaced);
                }
            } else {
                int diff = anomalLen - similarSub.length;
                int newLen = curLen - diff;
                for (int j = i + similarSub.length; j < newLen; j++) {
                    tempTrace.set(j, tempTrace.get(j + diff));
                }
                XEvent templateEvent = tempTrace.get(i);
                for (int j = 0; j < similarSub.length; j++) {
                    XEvent replaced = cloneWithActivity(
                        templateEvent, factory, attrKey, activities[similarSub[j]], conceptExt
                    );
                    tempTrace.set(i + j, replaced);
                }
                for (int j = 1; j <= diff; j++) {
                    tempTrace.remove(curLen - j);
                }
            }
        }
        return tempTrace;
    }

    private static XEvent cloneWithActivity(
        XEvent baseEvent,
        XFactory factory,
        String attrKey,
        String newActivity,
        XConceptExtension conceptExt
    ) {
        XAttributeMap clonedAttrs = (XAttributeMap) baseEvent.getAttributes().clone();
        clonedAttrs.remove(attrKey);
        XAttribute attr = factory.createAttributeLiteral(attrKey, newActivity, conceptExt);
        clonedAttrs.put(attrKey, attr);
        return factory.createEvent(clonedAttrs);
    }

    private static final class EditOp {
        final int pos;
        final int anomalLen;
        final int[] replacement;

        EditOp(int pos, int anomalLen, int[] replacement) {
            this.pos = pos;
            this.anomalLen = anomalLen;
            this.replacement = replacement;
        }
    }

    private static final class VariantPlan {
        final List<EditOp> edits;

        VariantPlan(List<EditOp> edits) {
            this.edits = edits;
        }
    }
}
