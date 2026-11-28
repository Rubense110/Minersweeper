package com.minersweeper.javaservice.evaluation.reproducibility;

import com.minersweeper.javaservice.evaluation.ExecutionChecks;
import com.minersweeper.javaservice.evaluation.ReproducibilityException;
import java.util.*;
import org.processmining.models.graphbased.directed.petrinet.*;
import org.processmining.models.graphbased.directed.petrinet.elements.*;
import org.processmining.models.semantics.petrinet.Marking;

/** Exact colored directed-graph labeling; UUID and non-observable names are ignored.
 * Refinement is an optimization, never an equivalence proof. Residual cells are
 * individualized and searched; only verified automorphisms prune branches.
 * Search/allocations are bounded: failure is explicit, never a UUID fallback.
 * No net/marking is modified and no dense N*N adjacency matrix is allocated.
 */
public final class CanonicalNetOrder {
    public static final String VERSION = "canonical-net-v1";
    public static final int MAX_VERTICES = 10_000;
    private final List<PetrinetNode> nodes = new ArrayList<PetrinetNode>();
    private final Map<PetrinetNode,Integer> original = new HashMap<PetrinetNode,Integer>();
    private final Map<PetrinetNode,Integer> ranks = new HashMap<PetrinetNode,Integer>();
    private final List<String> labels = new ArrayList<String>();
    private final List<List<Edge>> outgoing = new ArrayList<List<Edge>>();
    private final List<List<Edge>> incoming = new ArrayList<List<Edge>>();
    private long work, allocated;
    private int visits;
    private final long maxWork;
    private String best;
    private int[] bestOrder;
    private Refinement refinement;
    private SwapSearch swapSearch;

    public CanonicalNetOrder(Petrinet net, Marking initial, List<Marking> finals) {
        this(net, initial, finals, 4_000_000L);
    }
    public CanonicalNetOrder(Petrinet net, Marking initial, List<Marking> finals, long maxWork) {
        this.maxWork = maxWork;
        for (Place p : net.getPlaces()) add(p, "P:" + (initial == null ? 0 : initial.occurrences(p).intValue()));
        for (Transition t : net.getTransitions()) {
            String label = t.getLabel() == null ? "" : t.getLabel();
            add(t, t.isInvisible() ? "T:tau" : "T:visible:" + label.length() + ":" + label);
        }
        for (PetrinetEdge<? extends PetrinetNode,? extends PetrinetNode> e : net.getEdges()) {
            if (!(e instanceof Arc)) throw new ReproducibilityException("REPRODUCIBILITY_UNSUPPORTED_ARC");
            edge(require(e.getSource()), require(e.getTarget()), ((Arc)e).getWeight());
        }
        // Final markings are unordered auxiliary vertices: preserves correlations
        // between tokens across places, even with alternative accepting markings.
        if (finals != null) for (Marking m : finals) {
            if (m == null) throw new IllegalArgumentException("Final marking is required");
            int f = add(null, "F");
            for (Place p : m.baseSet()) edge(f, require(p), m.occurrences(p).intValue());
        }
        if (initial != null) for (Place p : initial.baseSet()) require(p);
        int[] colors = compress(labels.toArray(new String[0]));
        refinement = new Refinement();
        search(colors, 0);
        refinement = null;
        swapSearch = null;
        for (int i=0;i<bestOrder.length;i++) {
            PetrinetNode n = nodes.get(bestOrder[i]);
            if (n != null) ranks.put(n, i);
        }
    }
    private void check() {
        ExecutionChecks.check();
        if (++work > maxWork) throw new ReproducibilityException("REPRODUCIBILITY_ORDER_LIMIT");
    }
    private void reserve(long bytes) {
        check(); allocated += bytes;
        if (allocated > 64L*1024L*1024L) throw new ReproducibilityException("REPRODUCIBILITY_ORDER_LIMIT");
    }
    private int add(PetrinetNode n, String label) {
        reserve(160L + 2L*label.length());
        if (nodes.size() >= MAX_VERTICES) throw new ReproducibilityException("REPRODUCIBILITY_ORDER_LIMIT");
        int i=nodes.size(); nodes.add(n); labels.add(label);
        outgoing.add(new ArrayList<Edge>()); incoming.add(new ArrayList<Edge>());
        if (n != null) original.put(n,i);
        return i;
    }
    private int require(PetrinetNode n) {
        Integer i=original.get(n);
        if(i==null) throw new IllegalArgumentException("Marking/arc contains a foreign node");
        return i;
    }
    private void edge(int from, int to, int weight) {
        reserve(64L); outgoing.get(from).add(new Edge(to,weight)); incoming.get(to).add(new Edge(from,weight));
    }
    private static final class Edge {
        final int to, weight;
        int weightRank;
        Edge(int to,int weight) {this.to=to;this.weight=weight;}
    }
    private int[] compress(String[] signatures) {
        TreeMap<String,Integer> keys=new TreeMap<String,Integer>();
        for(String s:signatures) {check();keys.put(s,0);}
        int color=0; for(String s:keys.keySet()) {check();keys.put(s,color++);}
        reserve(32L+4L*signatures.length);
        int[] colors=new int[signatures.length];
        for(int i=0;i<colors.length;i++) {check();colors[i]=keys.get(signatures[i]);}
        return colors;
    }
    private int count(int[] colors) {
        int max=-1;for(int c:colors) {check();max=Math.max(max,c);}return max+1;
    }
    private final class Refinement {
        private final int[] colorOrder, colorRank, head, next, refined;
        private final Integer[] vertices, cell;
        private final long[][] inKeys, outKeys;
        private final String[] weights;
        private final Comparator<Integer> bySignature = this::compareSignatures;

        Refinement() {
            int n = nodes.size();
            reserve(272L + 52L * n);
            // Individualizing a whole true-twin cell leaves its old color empty.
            colorOrder = new int[n + 1];
            colorRank = new int[n + 1];
            head = new int[n + 1];
            next = new int[n];
            refined = new int[n];
            vertices = new Integer[n];
            cell = new Integer[n];
            inKeys = new long[n][];
            outKeys = new long[n][];

            // Lexicographic order of the legacy decimal color followed by '|'
            // (or ':' in an arc key). The delimiter sorts after every digit.
            int rank = addColorPrefix(0, 0);
            for (int digit = 1; digit <= 9; digit++) rank = addColorPrefix(digit, rank);
            for (int i = 0; i < n; i++) {
                check();
                vertices[i] = i;
            }

            TreeMap<String, Integer> weightRanks = new TreeMap<>();
            Map<Integer, String> weightText = new HashMap<>();
            for (List<Edge> edges : outgoing) {
                for (Edge edge : edges) {
                    check();
                    if (!weightText.containsKey(edge.weight)) {
                        reserve(208L);
                        String text = Integer.toString(edge.weight);
                        weightText.put(edge.weight, text);
                        weightRanks.put(text, 0);
                    }
                }
            }
            reserve(16L + 8L * weightRanks.size());
            weights = weightRanks.keySet().toArray(new String[0]);
            for (int i = 0; i < weights.length; i++) {
                check();
                weightRanks.put(weights[i], i);
            }
            for (List<List<Edge>> adjacency : Arrays.asList(incoming, outgoing)) {
                for (List<Edge> edges : adjacency) {
                    for (Edge edge : edges) {
                        check();
                        edge.weightRank = weightRanks.get(weightText.get(edge.weight));
                    }
                }
            }
        }

        private int addColorPrefix(int prefix, int rank) {
            if (prefix >= colorOrder.length) return rank;
            check();
            if (prefix != 0) {
                for (int digit = 0; digit <= 9 && 10 * prefix + digit < colorOrder.length; digit++) {
                    rank = addColorPrefix(10 * prefix + digit, rank);
                }
            }
            colorOrder[rank] = prefix;
            colorRank[prefix] = rank;
            return rank + 1;
        }

        void refine(int[] colors) {
            int before = count(colors);
            while (true) {
                Arrays.fill(head, 0, before, -1);
                for (int v = 0; v < colors.length; v++) {
                    check();
                    int color = colors[v];
                    next[v] = head[color];
                    head[color] = v;
                }
                int after = 0;
                for (int color : colorOrder) {
                    check();
                    if (color >= before) continue;
                    int first = head[color];
                    if (first < 0) continue;
                    if (next[first] < 0) {
                        refined[first] = after++;
                        continue;
                    }
                    int size = 0;
                    for (int v = first; v >= 0; v = next[v]) {
                        check();
                        makeKeys(inKeys, incoming.get(v), v, colors);
                        makeKeys(outKeys, outgoing.get(v), v, colors);
                        cell[size++] = vertices[v];
                    }
                    if (size >= 32) reserve(256L + 4L * size);
                    Arrays.sort(cell, 0, size, bySignature);
                    refined[cell[0]] = after++;
                    for (int i = 1; i < size; i++) {
                        if (compareSignatures(cell[i-1], cell[i]) != 0) after++;
                        refined[cell[i]] = after - 1;
                    }
                }
                System.arraycopy(refined, 0, colors, 0, colors.length);
                if (after == before) return;
                before = after;
            }
        }

        private void makeKeys(long[][] keys, List<Edge> edges, int v, int[] colors) {
            if (keys[v] == null) {
                reserve(16L + 8L * edges.size());
                keys[v] = new long[edges.size()];
            }
            long[] signature = keys[v];
            for (int i = 0; i < signature.length; i++) {
                check();
                Edge edge = edges.get(i);
                signature[i] = ((long) colorRank[colors[edge.to]] << 32) | edge.weightRank;
            }
            Arrays.sort(signature);
        }

        private int compareSignatures(int a, int b) {
            check();
            int incomingOrder = compareKeys(inKeys[a], inKeys[b]);
            return incomingOrder != 0 ? incomingOrder : compareKeys(outKeys[a], outKeys[b]);
        }

        private int compareKeys(long[] left, long[] right) {
            int shared = Math.min(left.length, right.length);
            for (int i = 0; i < shared; i++) {
                check();
                long a = left[i], b = right[i];
                if (a == b) continue;
                if ((a >>> 32) == (b >>> 32)) {
                    // A weight can be a prefix of another weight. Its next
                    // character in List.toString() is ',' or ']', not a digit.
                    String wa = weights[(int) a], wb = weights[(int) b];
                    if (i == left.length - 1 && wb.startsWith(wa)) return 1;
                    if (i == right.length - 1 && wa.startsWith(wb)) return -1;
                }
                return Long.compare(a, b);
            }
            // If one list is a prefix, its closing ']' sorts after the other
            // list's comma (or first digit if the shorter list is empty).
            return Integer.compare(right.length, left.length);
        }
    }

    private void search(int[] input,int depth) {
        check();if(++visits>10000 || depth>256) throw new ReproducibilityException("REPRODUCIBILITY_ORDER_LIMIT");
        refinement.refine(input);
        int[] colors=input;
        TreeMap<Integer,List<Integer>> cells=new TreeMap<Integer,List<Integer>>();
        for(int i=0;i<colors.length;i++) {
            check();List<Integer> cell=cells.get(colors[i]);
            if(cell==null){cell=new ArrayList<Integer>();cells.put(colors[i],cell);}cell.add(i);
        }
        List<Integer> split=null;
        for(List<Integer> cell:cells.values()) if(cell.size()>1 && (split==null || cell.size()<split.size())) split=cell;
        if(split==null) {
            int[] order=new int[colors.length];for(int i=0;i<colors.length;i++) order[colors[i]]=i;
            String encoding=encode(order);
            if(best==null || encoding.compareTo(best)<0) {best=encoding;bestOrder=order;}
            return;
        }
        int newColor=count(colors);
        boolean twins=true;
        for(int k=1;k<split.size();k++) if(!twins(split.get(0),split.get(k))) {twins=false;break;}
        if(twins) {
            reserve(32L+4L*colors.length);int[] next=colors.clone();
            for(int v:split) next[v]=newColor++;
            search(next,depth+1);return;
        }
        if (swapSearch == null) swapSearch = new SwapSearch();
        reserve(16L + 4L * split.size());
        int[] representatives = new int[split.size()];
        int retained = 0;
        for(int v:split) {
            boolean equivalent = false;
            for (int i = 0; i < retained && !equivalent; i++) {
                equivalent = swapSearch.equivalent(representatives[i], v, colors);
            }
            if (equivalent) continue;
            representatives[retained++] = v;
            reserve(32L+4L*colors.length);int[] next=colors.clone();next[v]=newColor;
            search(next,depth+1);
        }
    }

    /**
     * Try to extend a candidate pair to a color-preserving involution.
     * A swap can carry an entire branch along with its root. Greedy neighbor
     * matching can miss a swap, so a failed probe leaves the branch in the search.
     */
    private final class SwapSearch {
        private final long[][] forward, backward;
        private final int[] image, moved;
        private final long[] mappedEdges;
        private int size;

        SwapSearch() {
            int n = nodes.size();
            reserve(96L + 24L * n);
            forward = sortedEdges(outgoing);
            backward = sortedEdges(incoming);
            image = new int[n];
            Arrays.fill(image, -1);
            moved = new int[n];
            int maxDegree = 0;
            for (int i = 0; i < n; i++) {
                check();
                maxDegree = Math.max(maxDegree, Math.max(forward[i].length, backward[i].length));
            }
            reserve(16L + 8L * maxDegree);
            mappedEdges = new long[maxDegree];
        }

        private long[][] sortedEdges(List<List<Edge>> adjacency) {
            long[][] result = new long[nodes.size()][];
            for (int i = 0; i < result.length; i++) {
                List<Edge> edges = adjacency.get(i);
                reserve(16L + 8L * edges.size());
                long[] keys = new long[edges.size()];
                for (int j = 0; j < keys.length; j++) {
                    check();
                    Edge edge = edges.get(j);
                    keys[j] = edgeKey(edge.to, edge.weight);
                }
                Arrays.sort(keys);
                result[i] = keys;
            }
            return result;
        }

        private void pair(int a, int b) {
            image[a] = b;
            image[b] = a;
            moved[size++] = a;
            moved[size++] = b;
        }

        boolean equivalent(int a, int b, int[] colors) {
            check();
            pair(a, b);
            try {
                for (int i = 0; i < size; i += 2) {
                    int from = moved[i], to = moved[i + 1];
                    if (!extend(forward[from], forward[to], colors)
                            || !extend(backward[from], backward[to], colors)) return false;
                }
                // Both directions of incidence matter: an arc between a fixed
                // vertex and a moved vertex must also survive the permutation.
                // Arcs between fixed vertices are unchanged.
                for (int i = 0; i < size; i++) {
                    int from = moved[i], to = image[from];
                    if (!matches(forward[from], forward[to]) || !matches(backward[from], backward[to])) {
                        return false;
                    }
                }
                return true;
            } finally {
                while (size > 0) image[moved[--size]] = -1;
            }
        }

        private boolean extend(long[] left, long[] right, int[] colors) {
            if (left.length != right.length) return false;
            for (long edge : left) {
                check();
                int a = endpoint(edge);
                int weight = (int) edge;
                if (Arrays.binarySearch(right, edgeKey(mapped(a), weight)) >= 0) continue;
                if (image[a] >= 0) return false;
                int partner = -1;
                for (long candidate : right) {
                    check();
                    int b = endpoint(candidate);
                    if ((int) candidate == weight && colors[a] == colors[b] && image[b] < 0
                            && Arrays.binarySearch(left, candidate) < 0) {
                        partner = b;
                        break;
                    }
                }
                if (partner < 0) return false;
                pair(a, partner);
            }
            return true;
        }

        private boolean matches(long[] left, long[] right) {
            if (left.length != right.length) return false;
            for (int i = 0; i < left.length; i++) {
                check();
                long edge = left[i];
                mappedEdges[i] = edgeKey(mapped(endpoint(edge)), (int) edge);
            }
            Arrays.sort(mappedEdges, 0, left.length);
            for (int i = 0; i < right.length; i++) {
                check();
                if (mappedEdges[i] != right[i]) return false;
            }
            return true;
        }

        private int mapped(int v) {
            return image[v] < 0 ? v : image[v];
        }

        private int endpoint(long edge) {
            return (int) (edge >>> 32);
        }

        private long edgeKey(int endpoint, int weight) {
            return ((long) endpoint << 32) | (weight & 0xffffffffL);
        }
    }

    private int swap(int v,int a,int b) {return v==a?b:v==b?a:v;}
    private boolean twins(int a,int b) {
        if(!labels.get(a).equals(labels.get(b))) return false;
        return swappedEdges(outgoing.get(a),outgoing.get(b),a,b)
            && swappedEdges(incoming.get(a),incoming.get(b),a,b);
    }
    private boolean swappedEdges(List<Edge> left,List<Edge> right,int a,int b) {
        if(left.size()!=right.size())return false;
        List<String> l=new ArrayList<String>(),r=new ArrayList<String>();
        for(Edge e:left){check();l.add(swap(e.to,a,b)+":"+e.weight);}
        for(Edge e:right){check();r.add(e.to+":"+e.weight);}
        Collections.sort(l);Collections.sort(r);return l.equals(r);
    }
    private String encode(int[] order) {
        int[] reverse=new int[order.length];for(int i=0;i<order.length;i++)reverse[order[i]]=i;
        StringBuilder b=new StringBuilder();
        for(int v:order) {
            check();String label=labels.get(v);b.append(label.length()).append(':').append(label).append('|');
            List<String> es=new ArrayList<String>();
            for(Edge e:outgoing.get(v)) {check();es.add(reverse[e.to]+":"+e.weight);}
            Collections.sort(es);b.append(es).append(';');
        }
        reserve(64L+2L*b.length());return b.toString();
    }
    public int index(PetrinetNode node) {return ranks.get(node);}
    public <N extends PetrinetNode> Comparator<N> comparator() {
        return new Comparator<N>() {public int compare(N a,N b){return Integer.compare(index(a),index(b));}};
    }
    public List<Place> places() {
        List<Place> out=new ArrayList<Place>();for(PetrinetNode n:nodes)if(n instanceof Place)out.add((Place)n);
        Collections.sort(out,this.<Place>comparator());return out;
    }
    public List<Transition> transitions() {
        List<Transition> out=new ArrayList<Transition>();for(PetrinetNode n:nodes)if(n instanceof Transition)out.add((Transition)n);
        Collections.sort(out,this.<Transition>comparator());return out;
    }
    public String markingKey(Marking m) {
        List<String> tokens=new ArrayList<String>();
        for(Place p:m.baseSet()) {ExecutionChecks.check();tokens.add(index(p)+":"+m.occurrences(p));}
        Collections.sort(tokens);return tokens.toString();
    }
    public String signature() {return best;}
    long work() {return work;}
    public String semanticHash() {
        try {
            byte[] hash=java.security.MessageDigest.getInstance("SHA-256").digest(
                best.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder b=new StringBuilder();for(byte v:hash)b.append(String.format("%02x",v & 255));return b.toString();
        } catch(java.security.NoSuchAlgorithmException e) {throw new IllegalStateException(e);}
    }
}
