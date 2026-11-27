package com.minersweeper.javaservice.evaluation;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.List;
import org.junit.Test;

public class MinerExclusionTest {
    @Test
    public void excludesFamilyAndSpecificVariants() {
        List<String> excluded = Arrays.asList("ilp", "hybrid_ilp", "alpha:plus_plus");
        assertTrue(PromPipelineEvaluator.isExcluded(excluded, "ilp", "ILP"));
        assertTrue(PromPipelineEvaluator.isExcluded(excluded, "hybrid_ilp", "Hybrid ILP"));
        assertTrue(PromPipelineEvaluator.isExcluded(excluded, "alpha", "Alpha++"));
        assertTrue(PromPipelineEvaluator.isExcluded(excluded, "alpha", "plus_plus"));
        assertFalse(PromPipelineEvaluator.isExcluded(excluded, "alpha", "Alpha"));
        assertFalse(PromPipelineEvaluator.isExcluded(excluded, "alpha", "Alpha+"));
        assertFalse(PromPipelineEvaluator.isExcluded(excluded, "alpha", "AlphaR"));
        assertFalse(PromPipelineEvaluator.isExcluded(excluded, "inductive", "IMf"));
    }

    @Test
    public void supportsDoubleColonVariantSyntax() {
        List<String> excluded = Arrays.asList("alpha::plus_plus");
        assertTrue(PromPipelineEvaluator.isExcluded(excluded, "alpha", "Alpha++"));
        assertFalse(PromPipelineEvaluator.isExcluded(excluded, "alpha", "Alpha+"));
    }
}
