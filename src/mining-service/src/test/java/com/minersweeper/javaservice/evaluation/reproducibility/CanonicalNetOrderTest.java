package com.minersweeper.javaservice.evaluation.reproducibility;

import static org.junit.Assert.*;
import java.util.*;
import org.junit.Test;
import com.minersweeper.javaservice.evaluation.*;
import com.minersweeper.javaservice.evaluation.conformance.*;
import com.minersweeper.javaservice.evaluation.quality.ModelQualityAnalyzer;
import org.deckfour.xes.extension.std.XConceptExtension;
import org.deckfour.xes.factory.XFactoryNaiveImpl;
import org.deckfour.xes.model.*;
import org.processmining.models.graphbased.directed.petrinet.*;
import org.processmining.models.graphbased.directed.petrinet.elements.*;
import org.processmining.models.graphbased.directed.petrinet.impl.PetrinetFactory;
import org.processmining.models.semantics.petrinet.Marking;

public class CanonicalNetOrderTest {
    private static final int[][] SILENT_CHAINS = {{0, 2}, {2, 3}, {3, 4}, {4, 1}};
    private static final int[][] PARALLEL_DIAMONDS = {{0, 2}, {2, 3}, {2, 5}, {3, 4}, {5, 4}, {4, 1}};
    private static final int[][] DISCONNECTED_CHAINS = {{3, 2}, {2, 5}, {5, 4}};

    static final class Model {
        final Petrinet net=PetrinetFactory.newPetrinet("ignored");
        final Marking initial=new Marking(),fin=new Marking();
    }
    private static Model choice(int seed, boolean hidden) {
        Model m=new Model();Random rng=new Random(seed);
        List<Integer> creation=new ArrayList<Integer>(Arrays.asList(0,1,2,3,4,5));Collections.shuffle(creation,rng);
        Place[] p=new Place[6];for(int i:creation)p[i]=m.net.addPlace("generated-"+rng.nextInt());
        List<String> labels=new ArrayList<String>(Arrays.asList("A","A","B","B","C"));
        List<Integer> ti=new ArrayList<Integer>(Arrays.asList(0,1,2,3,4));Collections.shuffle(ti,rng);
        Transition[] t=new Transition[5];for(int i:ti)t[i]=m.net.addTransition(labels.get(i));
        m.net.addArc(p[0],t[0]);m.net.addArc(t[0],p[1]);m.net.addArc(p[0],t[1]);m.net.addArc(t[1],p[2]);
        m.net.addArc(p[1],t[2]);m.net.addArc(t[2],p[5]);
        if(hidden){Transition tau=m.net.addTransition("random-tau-"+rng.nextInt());tau.setInvisible(true);
            m.net.addArc(p[2],tau);m.net.addArc(tau,p[3]);m.net.addArc(p[3],t[4]);}
        else m.net.addArc(p[2],t[4]);
        m.net.addArc(t[4],p[4]);m.net.addArc(p[4],t[3]);m.net.addArc(t[3],p[5]);
        // Remove the unused place so both variants have one connected component.
        if(!hidden)m.net.removePlace(p[3]);
        m.initial.add(p[0]);m.fin.add(p[5]);return m;
    }
    @Test public void duplicateLabelsReplayAndQualityAreStableUnderFreshIdsAndConstructionOrders() throws Exception {
        for(boolean hidden:new boolean[]{false,true}) {
            String expected = hidden ? "f62802997a1c1b0e83640651abaf7ef14a049495af1fdd88d88590256dfc96bd"
                : "27dd87857e83061f60707bf293527d60ec345b4603ac48652ec2d53409d93cb3";
            Double fitness=null;Map<String,Double> expectedMetrics=null;
            for(int seed=0;seed<40;seed++) {
                Model m=choice(seed,hidden);
                CanonicalNetOrder order=new CanonicalNetOrder(m.net,m.initial,Arrays.asList(m.fin));
                assertEquals(expected,order.semanticHash());
                ModelQualityAnalyzer.Result q=new ModelQualityAnalyzer().analyze(m.net,m.initial,Arrays.asList(m.fin));
                assertTrue(q.violations().toString(),q.violations().isEmpty());assertEquals(expected,q.modelSemanticHash);
                TokenReplayResult r=ConformanceComputation.withFinalMarkings(null,log("A","B"),m.net,m.initial,
                    Arrays.asList(m.fin),ConformanceMode.REPLAY_TOKEN,null).getTokenReplayResult();
                if(fitness==null)fitness=r.fitness();assertEquals(fitness.doubleValue(),r.fitness(),0.0);
                Map<String,Double> metrics=new ConformanceMetricsCalculator().compute(null,log("A","B"),m.net,
                    m.initial,Arrays.asList(m.fin),Arrays.asList("fitness","precision","simplicity","generalisation","elc"),
                    ConformanceMode.REPLAY_TOKEN,null,null,"probe","probe");
                if(expectedMetrics==null)expectedMetrics=metrics;assertEquals(expectedMetrics,metrics);
            }
        }
    }
    @Test public void refinementTiesDoNotConflateNonIsomorphicRegularGraphs() {
        assertNotEquals(cycles(4).signature(),cycles(2,2).signature());
        assertEquals(cycles(4).signature(),cycles(4).signature());
    }
    @Test public void generatedWeightedGraphsAndCorrelatedMarkingsIgnoreAllConstructionOrders() {
        // Generate one graph specification, then instantiate it with fresh UUIDs,
        // permuted vertices/arcs/accepting markings and arbitrary internal names.
        for(int specification=0;specification<40;specification++) {
            Random shape=new Random(specification);
            int places=5,transitions=4;
            int[][] before=new int[places][transitions],after=new int[places][transitions];
            for(int p=0;p<places;p++)for(int t=0;t<transitions;t++) {
                if(shape.nextBoolean())before[p][t]=1+shape.nextInt(3);
                if(shape.nextBoolean())after[p][t]=1+shape.nextInt(3);
            }
            String expected=null;
            for(int permutation=0;permutation<16;permutation++) {
                Random construction=new Random(permutation);Model model=new Model();
                List<Integer> pi=new ArrayList<>(Arrays.asList(0,1,2,3,4));
                List<Integer> ti=new ArrayList<>(Arrays.asList(0,1,2,3));
                Collections.shuffle(pi,construction);Collections.shuffle(ti,construction);
                Place[] p=new Place[places];Transition[] t=new Transition[transitions];
                for(int index:pi)p[index]=model.net.addPlace("internal-"+construction.nextInt());
                for(int index:ti) {
                    t[index]=model.net.addTransition(index==0?"tau-"+construction.nextInt():"visible-"+(index%2));
                    t[index].setInvisible(index==0);
                }
                for(int i:pi)for(int j:ti) {
                    if(before[i][j]>0)model.net.addArc(p[i],t[j],before[i][j]);
                    if(after[i][j]>0)model.net.addArc(t[j],p[i],after[i][j]);
                }
                model.initial.add(p[0],2);model.fin.add(p[4],2);model.fin.add(p[1]);
                Marking other=new Marking();other.add(p[2],3);other.add(p[3]);
                List<Marking> finals=new ArrayList<>(Arrays.asList(model.fin,other));
                Collections.shuffle(finals,construction);
                String actual=new CanonicalNetOrder(model.net,model.initial,finals).semanticHash();
                if(expected==null)expected=actual;
                assertEquals("graph="+specification+", permutation="+permutation,expected,actual);
            }
        }
    }
    private static CanonicalNetOrder cycles(int... sizes) {
        Petrinet n=PetrinetFactory.newPetrinet("cycle");
        for(int size:sizes) {
            Place[] p=new Place[size];Transition[] t=new Transition[size];
            for(int i=0;i<size;i++){p[i]=n.addPlace("");t[i]=n.addTransition("A");}
            for(int i=0;i<size;i++){n.addArc(p[i],t[i]);n.addArc(t[i],p[(i+1)%size]);}
        }
        return new CanonicalNetOrder(n,new Marking(),Collections.<Marking>emptyList());
    }
    @Test(timeout = 10000) public void trueTwinsArePrunedWithoutFactorialSearch() {
        Petrinet n=PetrinetFactory.newPetrinet("twins");for(int i=0;i<40;i++)n.addPlace("");
        assertEquals(new CanonicalNetOrder(n,new Marking(),Collections.<Marking>emptyList(),1_000_000L).signature(),
                     new CanonicalNetOrder(n,new Marking(),Collections.<Marking>emptyList(),1_000_000L).signature());
    }
    @Test public void symmetricBranchesStayWithinBudgetUnderPermutations() {
        for (int[][] edges : new int[][][] {SILENT_CHAINS, PARALLEL_DIAMONDS, DISCONNECTED_CHAINS}) {
            String expected = null;
            for (int seed = 0; seed < 16; seed++) {
                CanonicalNetOrder order = repeatedBranches(20, edges, seed);
                if (expected == null) expected = order.semanticHash();
                assertEquals(expected, order.semanticHash());
                assertTrue("work = " + order.work(), order.work() < 400_000L);
            }
        }
    }

    @Test public void refinementAndPruningPreserveLegacyHashes() {
        assertEquals("ad542b917fe4b8855a46b1c99fc524a7cc04d88c7022049effc8aa83f4dfd63b",
            weightedLists().semanticHash());
        assertEquals("f084991580af5a1d959224edd00ba8624e181c05b733781bbf01deaa6d33ecf5",
            repeatedBranches(3, SILENT_CHAINS, 0).semanticHash());
        assertEquals("9f8cdc6be99f56459408549889a6ad69bb85cf00df427c905310ebdab9a82a94",
            repeatedBranches(3, PARALLEL_DIAMONDS, 0).semanticHash());
    }

    private static CanonicalNetOrder weightedLists() {
        Model model = new Model();
        model.net.addPlace("");
        Place one = model.net.addPlace("");
        Place ten = model.net.addPlace("");
        Place both = model.net.addPlace("");
        Transition a = model.net.addTransition("A");
        Transition alsoA = model.net.addTransition("A");
        model.net.addArc(one, a, 1);
        model.net.addArc(ten, a, 10);
        model.net.addArc(both, a, 1);
        model.net.addArc(both, alsoA, 10);
        return new CanonicalNetOrder(model.net, model.initial, Arrays.asList(model.fin));
    }

    private static CanonicalNetOrder repeatedBranches(int copies, int[][] edges, int seed) {
        Model model = new Model();
        Random rng = new Random(seed);
        int branchSize = Arrays.stream(edges).flatMapToInt(Arrays::stream).max().getAsInt() - 1;
        PetrinetNode[] nodes = new PetrinetNode[2 + copies * branchSize];
        List<Integer> creation = new ArrayList<>();
        for (int i = 0; i < nodes.length; i++) creation.add(i);
        Collections.shuffle(creation, rng);
        for (int i : creation) {
            if (i < 2 || (i - 2) % branchSize % 2 == 1) {
                nodes[i] = model.net.addPlace("place-" + rng.nextInt());
            } else {
                Transition t = model.net.addTransition("silent-" + rng.nextInt());
                t.setInvisible(true);
                nodes[i] = t;
            }
        }
        List<int[]> arcs = new ArrayList<>();
        for (int branch = 0; branch < copies; branch++) {
            for (int[] arc : edges) {
                arcs.add(new int[] {arc[0] < 2 ? arc[0] : arc[0] + branch * branchSize,
                                    arc[1] < 2 ? arc[1] : arc[1] + branch * branchSize});
            }
        }
        Collections.shuffle(arcs, rng);
        for (int[] arc : arcs) {
            PetrinetNode from = nodes[arc[0]], to = nodes[arc[1]];
            if (from instanceof Place) model.net.addArc((Place) from, (Transition) to, 2);
            else model.net.addArc((Transition) from, (Place) to, 2);
        }
        model.initial.add((Place) nodes[0]);
        model.fin.add((Place) nodes[1]);
        List<Marking> finals = new ArrayList<>();
        finals.add(model.fin);
        for (int branch = 0; branch < copies; branch++) {
            Marking alternative = new Marking();
            if (edges[0][0] == 0) alternative.add((Place) nodes[1]);
            alternative.add((Place) nodes[3 + branch * branchSize], 2);
            finals.add(alternative);
        }
        Collections.shuffle(finals, rng);
        return new CanonicalNetOrder(model.net, model.initial, finals);
    }
    @Test public void weightsAndAcceptanceArePartOfTheHash() {
        Model m=choice(1,false);String hash=new CanonicalNetOrder(m.net,m.initial,Arrays.asList(m.fin)).semanticHash();
        Marking other=new Marking();assertNotEquals(hash,new CanonicalNetOrder(m.net,other,Arrays.asList(m.fin)).semanticHash());
        Arc a=(Arc)m.net.getEdges().iterator().next();a.setWeight(2);
        assertNotEquals(hash,new CanonicalNetOrder(m.net,m.initial,Arrays.asList(m.fin)).semanticHash());
    }
    @Test public void finalCollectionOrderDoesNotChangeTheHash() {
        Model m=choice(3,false);Marking another=new Marking(m.initial);
        assertEquals(new CanonicalNetOrder(m.net,m.initial,Arrays.asList(m.fin,another)).semanticHash(),
                     new CanonicalNetOrder(m.net,m.initial,Arrays.asList(another,m.fin)).semanticHash());
    }
    @Test public void exhaustedOrderingBudgetNeverFallsBackToUuid() {
        Model m=choice(0,false);
        try {new CanonicalNetOrder(m.net,m.initial,Arrays.asList(m.fin),1L);fail();}
        catch(ReproducibilityException e){assertEquals("REPRODUCIBILITY_ORDER_LIMIT",e.code);}
    }
    @Test public void timeCutoffIsNotAnAlternativeQualityResultAndScopeIsReleased() {
        Model m=choice(0,false);
        try {new ModelQualityAnalyzer(5000,10,1L).analyze(m.net,m.initial,Arrays.asList(m.fin));fail();}
        catch(ReproducibilityException e){assertEquals("REPRODUCIBILITY_TIME_LIMIT",e.code);}
        ExecutionChecks.check();
        assertTrue(new ModelQualityAnalyzer().analyze(m.net,m.initial,Arrays.asList(m.fin)).violations().isEmpty());
    }
    @Test public void workLimitAndTimeLimitAreDifferentAndScopesRestoreTheirParent() {
        try(ExecutionChecks.Work ignored=ExecutionChecks.withinWork(1L)) {
            ExecutionChecks.check();try{ExecutionChecks.check();fail();}catch(ExecutionChecks.WorkLimitExceeded expected){}
        }
        ExecutionChecks.check();
        try(ExecutionChecks.Deadline ignored=ExecutionChecks.within(1L)) {
            try{ExecutionChecks.check();fail();}catch(ExecutionChecks.DeadlineExceeded expected){}
        }
        ExecutionChecks.check();
        try (ExecutionChecks.Work parent = ExecutionChecks.withinWork(1L)) {
            ExecutionChecks.check();
            try (ExecutionChecks.Work child = ExecutionChecks.withinWork(1L)) {
                ExecutionChecks.check();
            }
            try { ExecutionChecks.check(); fail("Closing child must restore parent's exhausted budget"); }
            catch (ExecutionChecks.WorkLimitExceeded expected) { }
        }
        ExecutionChecks.check();
    }
    private static XLog log(String... activities) {
        XFactoryNaiveImpl f=new XFactoryNaiveImpl();XLog l=f.createLog();XTrace t=f.createTrace();
        for(String a:activities){XEvent e=f.createEvent();XConceptExtension.instance().assignName(e,a);t.add(e);}l.add(t);return l;
    }
}
