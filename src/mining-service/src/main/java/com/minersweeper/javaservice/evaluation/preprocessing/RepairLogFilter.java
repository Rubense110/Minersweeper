package com.minersweeper.javaservice.evaluation.preprocessing;

import com.minersweeper.javaservice.evaluation.ExecutionChecks;
import com.minersweeper.javaservice.evaluation.io.PackedDerivedLogView;
import com.minersweeper.javaservice.evaluation.io.PackedLogAccess;
import gnu.trove.iterator.TIntIntIterator;
import gnu.trove.list.array.TIntArrayList;
import gnu.trove.map.hash.TIntIntHashMap;
import gnu.trove.map.hash.TIntObjectHashMap;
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

        boolean packed = inputLog instanceof PackedLogAccess && "concept:name".equals(attrKey);
        XConceptExtension conceptExt = (XConceptExtension) (packed
            ? ((PackedLogAccess) inputLog).eventConceptExtension(1, 1)
            : inputLog.get(1).get(1).getAttributes().get(attrKey).getExtension());

        // Sparse counts: per context, map chCount -> count; plus dense summaryCount[ctx]
        int[] summaryCount = new int[numContexts];
        TIntIntHashMap[] contextCounts = new TIntIntHashMap[numContexts];
        TIntObjectHashMap<int[]> patternActivities = new TIntObjectHashMap<int[]>();
        TIntIntHashMap patternLength = new TIntIntHashMap();
        patternLength.put(0, 0);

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
                    if (!patternActivities.containsKey(ch)) {
                        int[] sub = new int[subLen];
                        System.arraycopy(seq, i, sub, 0, subLen);
                        patternActivities.put(ch, sub);
                    }
                    patternLength.put(ch, subLen);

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
            TIntIntHashMap countsMap = contextCounts[ctx];
            if (countsMap == null || countsMap.isEmpty()) {
                continue;
            }
            double ctxProbThreshold = probOfRemoval * sum;
            int[] chKeys = new int[countsMap.size()];
            int nKeys = 0;
            for (TIntIntIterator entry = countsMap.iterator(); entry.hasNext();) {
                entry.advance();
                if (entry.value() > ctxProbThreshold) {
                    chKeys[nKeys++] = entry.key();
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
                    freqArr[idx] = countsMap.get(ch);
                    lenArr[idx] = patternLength.get(ch);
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
        if (packed) {
            outputLog.setAttributes((XAttributeMap) inputLog.getAttributes().clone());
            return packedResult(inputLog, indexed, plans, conceptExt, outputLog);
        }
        outputLog.setAttributes(inputLog.getAttributes());

        for (int t = 0; t < logSize; t++) {
            ExecutionChecks.check();
            VariantPlan plan = plans[indexed.traceVariants[t]];
            XTrace sourceTrace = inputLog.get(t);
            if (plan == null) {
                outputLog.add(sourceTrace);
            } else {
                outputLog.add(applyEdits(sourceTrace, plan, factory, attrKey, indexed.activities, conceptExt));
            }
        }
        return outputLog;
    }

    private static XLog packedResult(XLog input, IndexedActivityLog indexed, VariantPlan[] plans,
                                     XConceptExtension concept, XLog metadata) {
        PackedLogAccess access = (PackedLogAccess) input;
        Map<String, Integer> ids = new HashMap<>();
        for (int id = 0; id < access.activityCount(); id++) ids.put(access.activityName(id), id);
        int[][] variants = new int[plans.length][];
        int n = input.size();
        int[] traces = new int[n];
        int[][] refs = new int[n][], templates = new int[n][], activities = new int[n][];
        for (int t = 0; t < n; t++) {
            ExecutionChecks.check();
            traces[t] = t;
            int v = indexed.traceVariants[t];
            VariantPlan plan = plans[v];
            if (plan == null) continue;
            if (plan.insertionIntoEmptyTrace) throw new ArrayIndexOutOfBoundsException(-1);
            if (variants[v] == null) {
                // Consume each plan once. A replacement of a replacement inherits all
                // attributes except the name from the original template event.
                for (int i = 0; i < plan.templates.length; i++) {
                    int r = plan.templates[i];
                    if (r < 0) plan.templates[i] = plan.templates[~r];
                    plan.replacements[i] = ids.get(indexed.activities[plan.replacements[i]]);
                }
                TIntArrayList expanded = new TIntArrayList(access.eventCount(t));
                for (int i = 0; i < plan.output.length; i++) {
                    int r = plan.output[i];
                    if (r < 0) expanded.add(r);
                    else {
                        int end = plan.output[++i];
                        for (; r < end; r++) expanded.add(r);
                    }
                }
                variants[v] = expanded.toArray();
            }
            refs[t] = variants[v];
            templates[t] = plan.templates;
            activities[t] = plan.replacements;
        }
        return new PackedDerivedLogView(input,
            new PackedDerivedLogView.Selection(traces, refs, templates, activities, concept), metadata);
    }

    private static void addContextCount(TIntIntHashMap[] contextCounts, int ctx, int ch, int delta) {
        TIntIntHashMap counts = contextCounts[ctx];
        if (counts == null) {
            counts = new TIntIntHashMap(8);
            contextCounts[ctx] = counts;
        }
        counts.adjustOrPutValue(ch, delta, delta);
    }

    private static int getContextCount(TIntIntHashMap[] contextCounts, int ctx, int ch) {
        TIntIntHashMap counts = contextCounts[ctx];
        return counts == null ? 0 : counts.get(ch);
    }

    private static VariantPlan planVariant(
        int[] initialSeq,
        int kLength,
        int activitiesSize,
        int stride,
        double probOfRemoval,
        double[] powA,
        int[] summaryCount,
        TIntIntHashMap[] contextCounts,
        int[][] bestReplacement,
        TIntObjectHashMap<int[]> patternActivities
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
                    int[] similarSub = patternActivities.get(bestIndex);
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
                            return VariantPlan.compile(initialSeq.length, edits);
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
        return VariantPlan.compile(initialSeq.length, edits);
    }

    private static XTrace applyEdits(
        XTrace sourceTrace,
        VariantPlan plan,
        XFactory factory,
        String attrKey,
        String[] activities,
        XConceptExtension conceptExt
    ) {
        XTrace tempTrace = factory.createTrace((XAttributeMap) sourceTrace.getAttributes().clone());
        XEvent[] created = new XEvent[plan.replacements.length];
        for (int i = 0; i < created.length; i++) {
            ExecutionChecks.check();
            XEvent template = eventAt(plan.templates[i], sourceTrace, created);
            created[i] = cloneWithActivity(template, factory, attrKey, activities[plan.replacements[i]], conceptExt);
        }
        for (int i = 0; i < plan.output.length; i++) {
            ExecutionChecks.check();
            int reference = plan.output[i];
            if (reference < 0) {
                tempTrace.add(created[~reference]);
            } else {
                int end = plan.output[++i];
                for (int j = reference; j < end; j++) {
                    ExecutionChecks.check();
                    tempTrace.add(sourceTrace.get(j));
                }
            }
        }
        if (plan.insertionIntoEmptyTrace) {
            // The original operator reads the last event as the insertion template.
            tempTrace.get(-1);
        }
        return tempTrace;
    }

    private static XEvent eventAt(int reference, XTrace source, XEvent[] created) {
        return reference >= 0 ? source.get(reference) : created[~reference];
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
        final int[] output;
        final int[] templates;
        final int[] replacements;
        final boolean insertionIntoEmptyTrace;

        private VariantPlan(TIntArrayList output, TIntArrayList templates, TIntArrayList replacements,
                            boolean insertionIntoEmptyTrace) {
            // Keep untouched stretches as a start/end pair. Sparse repairs
            // should not retain a second full sequence for every variant.
            TIntArrayList spans = new TIntArrayList();
            for (int i = 0; i < output.size();) {
                ExecutionChecks.check();
                int ref = output.get(i++);
                spans.add(ref);
                if (ref < 0) continue;
                int end = ref + 1;
                while (i < output.size() && output.get(i) == end) {
                    ExecutionChecks.check();
                    i++;
                    end++;
                }
                spans.add(end);
            }
            this.output = spans.toArray();
            this.templates = templates.toArray();
            this.replacements = replacements.toArray();
            this.insertionIntoEmptyTrace = insertionIntoEmptyTrace;
        }

        // Compile positional edits once per variant. A slot names an original event
        // (its index) or a previously created event (the complement of its index).
        static VariantPlan compile(int initialSize, List<EditOp> edits) {
            if (edits == null || edits.isEmpty()) return null;
            TIntArrayList output = new TIntArrayList(initialSize);
            TIntArrayList templates = new TIntArrayList();
            TIntArrayList replacements = new TIntArrayList();
            for (int i = 0; i < initialSize; i++) output.add(i);
            for (EditOp edit : edits) {
                ExecutionChecks.check();
                if (edit.replacement == null) {
                    if (edit.anomalLen > 0) output.remove(edit.pos, edit.anomalLen);
                    continue;
                }
                if (edit.replacement.length > edit.anomalLen && output.isEmpty()) {
                    return new VariantPlan(output, templates, replacements, true);
                }
                if (edit.replacement.length == edit.anomalLen) {
                    for (int i = 0; i < edit.replacement.length; i++) {
                        int ref = ~templates.size();
                        templates.add(output.get(edit.pos + i));
                        replacements.add(edit.replacement[i]);
                        output.set(edit.pos + i, ref);
                    }
                } else {
                    // At end-of-trace, the expansion uses the previous last event.
                    int template = output.get(Math.min(edit.pos, output.size() - 1));
                    int[] refs = new int[edit.replacement.length];
                    for (int i = 0; i < refs.length; i++) {
                        refs[i] = ~templates.size();
                        templates.add(template);
                        replacements.add(edit.replacement[i]);
                    }
                    if (edit.anomalLen > 0) output.remove(edit.pos, edit.anomalLen);
                    output.insert(edit.pos, refs);
                }
            }
            return new VariantPlan(output, templates, replacements, false);
        }
    }
}
