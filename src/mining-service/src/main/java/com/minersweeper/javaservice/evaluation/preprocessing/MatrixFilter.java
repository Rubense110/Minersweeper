package com.minersweeper.javaservice.evaluation.preprocessing;

import com.minersweeper.javaservice.evaluation.ExecutionChecks;
import com.minersweeper.javaservice.evaluation.io.PackedLogAccess;
import com.minersweeper.javaservice.evaluation.io.PackedLogSubsetView;
import gnu.trove.map.hash.TIntObjectHashMap;
import org.deckfour.xes.classification.XEventClassifier;
import org.deckfour.xes.extension.XExtension;
import org.deckfour.xes.factory.XFactory;
import org.deckfour.xes.factory.XFactoryRegistry;
import org.deckfour.xes.model.XLog;
import org.processmining.logfiltering.parameters.MatrixFilterParameter;

/**
 * Indexed, variant-grouped implementation of LogFiltering's FilterBasedOnRelationMatrixK
 * for the default Minersweeper parameter profile (FilterLevel.TRACE, FilterSelection.REMOVE,
 * AdjustingType.None, ProbabilityType.DIRECT).
 *
 * Eliminates the unused InputLog deep clone, repeated XLog scans, O(A) ActivityList.indexOf,
 * Math.pow inside inner loops, and Integer.toString/parseInt map lookups while preserving
 * exact output and floating-point comparisons.
 */
final class MatrixFilter {
    private MatrixFilter() {}

    static XLog apply(XLog inputLog, MatrixFilterParameter parameters) {
        return apply(inputLog, parameters, "");
    }

    static XLog apply(XLog inputLog, MatrixFilterParameter parameters, String experiment) {
        XEventClassifier eventCol = parameters.getEventClassifier();
        String attrKey = eventCol.getDefiningAttributeKeys()[0];
        int kLength = parameters.getSubsequenceLength();
        double probOfRemoval = parameters.getProbabilityOfRemoval();
        float adjustedThreshold = (float) probOfRemoval;

        IndexedActivityLog indexed = IndexedActivityLog.forLog(inputLog, attrKey, experiment);
        int activitiesSize = indexed.activitiesSize;
        int logSize = indexed.logSize;
        double[] powA = IndexedActivityLog.powers(activitiesSize, kLength);

        int[] startCounts = new int[activitiesSize];
        for (int v = 0; v < indexed.variantSequences.length; v++) {
            ExecutionChecks.check();
            int[] seq = indexed.variantSequences[v];
            int mult = indexed.variantCounts[v];
            startCounts[seq[0]] += mult;
        }

        // Map chCount -> frequency row [0..A-1 next counts, A start count, A+1 end count, A+2 len, A+3 total]
        TIntObjectHashMap<int[]> rows = new TIntObjectHashMap<int[]>();
        for (int len = 1; len <= kLength; len++) {
            for (int v = 0; v < indexed.variantSequences.length; v++) {
                ExecutionChecks.check();
                int[] seq = indexed.variantSequences[v];
                int limit = seq.length - len - 1;
                if (limit <= 0) {
                    continue;
                }
                int mult = indexed.variantCounts[v];
                for (int i = 0; i < limit; i++) {
                    int ch = IndexedActivityLog.chCount(seq, i, len, powA);
                    int[] row = rows.get(ch);
                    if (row == null) {
                        row = new int[activitiesSize + 4];
                        row[activitiesSize + 2] = len;
                        rows.put(ch, row);
                    }
                    // limit = seq.length - len - 1 guarantees i + len < seq.length - 1
                    row[seq[i + len]] += mult;
                    if (i == 0) {
                        row[activitiesSize] += mult;
                    }
                    row[activitiesSize + 3] += mult;
                }
            }
        }

        float[] startProb = new float[activitiesSize];
        for (int a = 0; a < activitiesSize; a++) {
            startProb[a] = (float) ((startCounts[a] * 1.0) / logSize);
        }

        boolean[] keepVariant = new boolean[indexed.variantSequences.length];
        for (int v = 0; v < indexed.variantSequences.length; v++) {
            ExecutionChecks.check();
            int[] seq = indexed.variantSequences[v];
            if (startProb[seq[0]] < probOfRemoval) {
                keepVariant[v] = false;
                continue;
            }
            boolean keep = true;
            lengthLoop:
            for (int len = 1; len <= kLength; len++) {
                if (seq.length < len) {
                    break;
                }
                int limit = seq.length - len - 1;
                for (int i = 0; i < limit; i++) {
                    int ch = IndexedActivityLog.chCount(seq, i, len, powA);
                    int[] row = rows.get(ch);
                    float normalizer = row[activitiesSize + 3];
                    float pNext = (float) ((row[seq[i + len]] * 1.0) / normalizer);
                    if (pNext < adjustedThreshold) {
                        keep = false;
                        break lengthLoop;
                    }
                    if (i == 0) {
                        float pStart = (float) ((row[activitiesSize] * 1.0) / normalizer);
                        if (pStart != 0.0f && pStart < adjustedThreshold) {
                            keep = false;
                            break lengthLoop;
                        }
                    }
                }
            }
            keepVariant[v] = keep;
        }

        XFactory factory = XFactoryRegistry.instance().currentDefault();
        XLog outputLog = factory.createLog();
        for (XExtension extension : inputLog.getExtensions()) {
            outputLog.getExtensions().add(extension);
        }
        outputLog.setAttributes(inputLog.getAttributes());
        if (inputLog instanceof PackedLogAccess) {
            int kept = 0;
            for (int v = 0; v < keepVariant.length; v++) {
                if (keepVariant[v]) kept += indexed.variantCounts[v];
            }
            int[] traceIndices = new int[kept];
            int outPos = 0;
            for (int t = 0; t < logSize; t++) {
                ExecutionChecks.check();
                if (keepVariant[indexed.traceVariants[t]]) {
                    traceIndices[outPos++] = t;
                }
            }
            return new PackedLogSubsetView(inputLog, traceIndices, outputLog);
        }
        for (int t = 0; t < logSize; t++) {
            ExecutionChecks.check();
            if (keepVariant[indexed.traceVariants[t]]) {
                outputLog.add(inputLog.get(t));
            }
        }
        return outputLog;
    }
}
