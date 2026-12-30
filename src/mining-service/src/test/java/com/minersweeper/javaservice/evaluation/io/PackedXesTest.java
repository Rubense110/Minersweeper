package com.minersweeper.javaservice.evaluation.io;

import com.minersweeper.javaservice.evaluation.ReproducibilityException;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import org.deckfour.xes.classification.XEventAttributeClassifier;
import org.deckfour.xes.classification.XEventClassifier;
import org.deckfour.xes.classification.XEventNameClassifier;
import org.deckfour.xes.extension.XExtension;
import org.deckfour.xes.extension.std.XConceptExtension;
import org.deckfour.xes.extension.std.XLifecycleExtension;
import org.deckfour.xes.extension.std.XLifecycleExtension.StandardModel;
import org.deckfour.xes.factory.XFactoryRegistry;
import org.deckfour.xes.info.XLogInfoFactory;
import org.deckfour.xes.in.XesXmlParser;
import org.deckfour.xes.model.*;
import org.deckfour.xes.model.impl.XAttributeImpl;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class PackedXesTest {
    @Rule public TemporaryFolder folder = new TemporaryFolder();

    @Test(timeout = 5000) public void hangingDigestProcessIsKilledOnTimeoutAndInterrupt() throws Exception {
        org.junit.Assume.assumeTrue(Files.isExecutable(Paths.get("/bin/sleep")));
        for (boolean interrupt : new boolean[]{false, true}) {
            Process child = new ProcessBuilder("/bin/sleep", "30").start();
            try {
                if (interrupt) Thread.currentThread().interrupt();
                try {
                    assertNull(PackedXes.readSha256(child, interrupt ? 60_000 : 25));
                    assertFalse("Expected interruption", interrupt);
                } catch (InterruptedException expected) {
                    assertTrue(Thread.interrupted());
                    assertTrue(interrupt);
                }
                assertTrue(child.waitFor(1, TimeUnit.SECONDS));
                assertFalse(child.isAlive());
            } finally {
                child.destroyForcibly();
            }
        }
    }

    private Path source(String xml) throws IOException {
        return Files.write(folder.newFile("log.xes").toPath(), xml.getBytes(StandardCharsets.UTF_8));
    }

    private XLog open(Path file) throws Exception {
        return PackedXes.open(file, null, file.getParent());
    }

    @Test public void reclaimsAbandonedBuildBeforePublishingCache() throws Exception {
        Path file = source("<log><trace><event/></trace></log>");
        String digest = sha256Hex(file);
        for (String expected : new String[]{null, digest}) {
            Path dir = folder.newFolder().toPath();
            Path staging = Files.createDirectory(dir.resolve(digest + ".build"));
            Files.write(staging.resolve("stale.part"), new byte[]{1, 2, 3});
            assertEquals(1, PackedXes.open(file, expected, dir).get(0).size());
            assertFalse(Files.exists(staging));
            assertTrue(Files.size(dir.resolve(digest + ".pxes")) > 0);
            assertEquals(1, PackedXes.open(file, digest, dir).get(0).size());
        }
    }

    @Test public void reclaimsAbandonedBuildAfterPublishingCache() throws Exception {
        Path file = source("<log><trace><event/></trace></log>");
        String digest = sha256Hex(file);
        Path dir = folder.newFolder().toPath();
        PackedXes.open(file, null, dir);
        assertTrue(Files.size(dir.resolve(digest + ".pxes")) > 0);
        for (String expected : new String[]{null, digest}) {
            Path staging = Files.createDirectory(dir.resolve(digest + ".build"));
            Files.write(staging.resolve("stale.part"), new byte[]{1, 2, 3});
            assertEquals(1, PackedXes.open(file, expected, dir).get(0).size());
            assertFalse(Files.exists(staging));
        }
    }

    @Test public void metadataOrderTypesAndIndependentClone() throws Exception {
        Path file = source("<log><extension prefix='concept' uri='http://www.xes-standard.org/concept.xesext'/>"
            + "<global scope='trace'><int key='n' value='23'/></global>"
            + "<global scope='event'><string key='concept:name' value='none'/></global>"
            + "<classifier name='Activity' keys='concept:name lifecycle:transition'/>"
            + "<string key='title' value='α'><int key='nested' value='9'/><float value='3.052'/></string>"
            + "<trace/><trace><boolean key='tag' value='true'/><event>"
            + "<string key='concept:name' value='🧪'/><string key='lifecycle:transition' value='COMPLETE'/>"
            + "<float key='cost' value='-0.0'/><date key='when' value='1970-01-01T01:00:00+01:00'/>"
            + "<id key='id' value='4d2ec615-664e-4150-8361-c1744d21b4d2'/></event><event/></trace></log>");
        XLog log = open(file);
        PackedLogAccess access = (PackedLogAccess) log;
        assertEquals(2, access.traceCount());
        assertSame(log.get(1), log.get(1));
        assertEquals(0, access.eventCount(0));
        assertEquals(2, access.eventCount(1));
        assertEquals(1, access.activityCount());
        assertEquals("🧪", access.activityName(access.eventActivityId(1, 0)));
        assertEquals(1, access.lifecycleNameCount());
        assertEquals("COMPLETE", access.lifecycleName(access.eventLifecycleNameId(1, 0)));
        assertEquals(-1, access.eventLifecycleNameId(1, 1));
        assertEquals(StandardModel.COMPLETE.ordinal(), access.eventLifecycleOrdinal(1, 0));
        assertEquals(-1, access.eventActivityId(1, 1));
        assertEquals(-1, access.eventLifecycleOrdinal(1, 1));
        assertEquals(1, log.getExtensions().size());
        assertEquals("9", log.getAttributes().get("title").getAttributes().get("nested").toString());
        assertTrue(log.getAttributes().get("title").getAttributes().containsKey(""));
        assertEquals("23", log.getGlobalTraceAttributes().get(0).toString());
        assertTrue(((XAttributeBoolean) log.get(1).getAttributes().get("tag")).getValue());
        XAttributeMap attrs = log.get(1).get(0).getAttributes();
        assertEquals(Arrays.asList("concept:name","lifecycle:transition","cost","when","id"), new ArrayList<>(attrs.keySet()));
        assertEquals("concept", attrs.get("concept:name").getExtension().getPrefix());
        assertEquals(0L, ((XAttributeTimestamp) attrs.get("when")).getValueMillis());
        assertEquals(Long.MIN_VALUE, Double.doubleToRawLongBits(((XAttributeContinuous) attrs.get("cost")).getValue()));
        assertTrue(attrs.get("id") instanceof XAttributeID);
        assertEquals(log.get(1).get(0), log.get(1).get(0));
        XLog clone = (XLog) log.clone();
        clone.getClassifiers().get(0).setName("changed");
        ((XAttributeLiteral) clone.getGlobalEventAttributes().get(0)).setValue("changed");
        clone.getAttributes().get("title").getAttributes().clear();
        clone.get(1).get(0).getAttributes().clear();
        clone.clear();
        assertEquals("Activity", log.getClassifiers().get(0).name());
        assertEquals("none", log.getGlobalEventAttributes().get(0).toString());
        assertTrue(log.getAttributes().get("title").hasAttributes());
        assertEquals(5, log.get(1).get(0).getAttributes().size());
    }

    @Test public void fallbackPreservesCollectionsAndDuplicateKeys() throws Exception {
        Path file = source("<log><global scope='event'><string key='root' value='x'><int key='n' value='1'/></string></global><trace><event><list key='items'><values><int key='i' value='1'/>"
            + "<int key='i' value='2'/></values></list><container key='box'><string key='x' value='A &amp; B'/>"
            + "</container></event></trace></log>");
        XLog log = open(file);
        XAttributeMap attrs = log.get(0).get(0).getAttributes();
        assertEquals(1, log.getGlobalEventAttributes().size());
        assertEquals("1", log.getGlobalEventAttributes().get(0).getAttributes().get("n").toString());
        XAttributeList items = (XAttributeList) attrs.get("items");
        assertEquals("[1, 2]", items.getCollection().toString());
        assertEquals("A & B", ((XAttributeContainer) attrs.get("box")).getCollection().iterator().next().toString());
        XLog copy = (XLog) log.clone();
        ((XAttributeList) copy.get(0).get(0).getAttributes().get("items")).getCollection().clear();
        assertEquals(2, items.getCollection().size());
    }

    @Test public void utf16AndInternalDtd() throws Exception {
        String xml = "<?xml version='1.0' encoding='UTF-16'?><!DOCTYPE log [<!ENTITY a 'café'>]>"
            + "<log><trace><event><string key='concept:name' value='&a;'/></event></trace></log>";
        Path file = Files.write(folder.newFile("log.xes").toPath(), xml.getBytes(StandardCharsets.UTF_16));
        assertEquals("café", ((PackedLogAccess) open(file)).activityName(0));
    }

    @Test public void concurrentOpenAndCorruptionRecovery() throws Exception {
        Path file = source("<log><trace><event/></trace></log>");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<XLog> task = () -> open(file);
            for (Future<XLog> result : pool.invokeAll(Arrays.asList(task, task))) assertEquals(1, result.get().size());
        } finally {
            pool.shutdownNow();
        }
        File[] packed = folder.getRoot().listFiles((dir, name) -> name.matches("[0-9a-f]{64}[.]pxes"));
        assertEquals(1, packed.length);
        Path path = packed[0].toPath();
        byte[] expected = Files.readAllBytes(path);
        for (int i : new int[]{0, expected.length / 2, expected.length - 1}) {
            byte[] altered = expected.clone();
            altered[i] ^= 1;
            Files.write(path, altered);
            assertEquals(1, open(file).size());
            assertArrayEquals(expected, Files.readAllBytes(path));
        }
        Files.write(path, new byte[0]);
        assertEquals(1, open(file).size());
        Files.delete(file);
        try {
            open(file);
            fail();
        } catch (ReproducibilityException error) {
            assertEquals("REPRODUCIBILITY_XES_UNREADABLE", error.code);
        }
    }

    @Test public void unalignedReadsAcrossTwoGiB() throws Exception {
        Path file = folder.newFile().toPath();
        long offset = (1L << 31) - 3;
        try (RandomAccessFile out = new RandomAccessFile(file.toFile(), "rw")) {
            out.seek(offset);
            out.writeLong(0x1020304050607080L);
        }
        try (FileChannel channel = FileChannel.open(file)) {
            PackedXes.Mapping map = new PackedXes.Mapping(channel, channel.size(), 30);
            assertEquals(0x10203040, map.getInt(offset));
            assertEquals(0x1020304050607080L, map.getLong(offset));
        }
    }

    private static String sha256Hex(Path file) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        md.update(Files.readAllBytes(file));
        StringBuilder sb = new StringBuilder(64);
        for (byte b : md.digest()) sb.append(String.format("%02x", b & 255));
        return sb.toString();
    }

    private static byte[] withChecksum(byte[] payload) throws Exception {
        java.util.zip.CRC32 checksum = new java.util.zip.CRC32();
        checksum.update(payload);
        int crc = (int) checksum.getValue();
        return java.nio.ByteBuffer.allocate(payload.length + 8).put(payload).putInt(crc).putInt(~crc).array();
    }

    private static byte[] buildMinimalHeaderPayload(int magic, String digest, String extUri, int traces, long events, long attrSize) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(baos);
        out.writeInt(magic);
        out.writeUTF(digest);
        if (extUri == null) {
            out.writeInt(0);
        } else {
            out.writeInt(1);
            byte[] u = extUri.getBytes(StandardCharsets.UTF_8);
            out.writeInt(u.length);
            out.write(u);
        }
        out.writeInt(0); // classifiers
        out.writeLong(0); // logRow
        out.writeLong(0); // traceGlobals
        out.writeLong(0); // eventGlobals
        out.writeInt(0); // activities
        out.writeInt(0); // lifecycles
        out.writeInt(0); // schemas
        out.writeInt(traces);
        out.writeLong(events);
        out.writeLong(attrSize);
        // Ensure payload length >= 70
        while (baos.size() < 80) out.writeByte(0);
        out.flush();
        return baos.toByteArray();
    }

    @Test public void visitorExtensionsEqualsAndBounds() throws Exception {
        Path file = source("<log><extension prefix='concept' uri='http://www.xes-standard.org/concept.xesext'/>"
            + "<classifier name='Activity' keys='concept:name'/>"
            + "<string key='concept:name' value='mylog'/>"
            + "<trace><string key='concept:name' value='t1'/>"
            + "<event><string key='concept:name' value='A'/><string key='lifecycle:transition' value='complete'/></event>"
            + "<event><string key='plain' value='v'/></event></trace></log>");
        XLog log = open(file);

        // accept(XVisitor) with precondition() == false
        XVisitor skipped = new XVisitor() {
            @Override public boolean precondition() { return false; }
        };
        assertFalse(log.accept(skipped));

        // accept(XVisitor) on log, trace, event
        final List<String> visited = new ArrayList<>();
        XVisitor recorder = new XVisitor() {
            @Override public void init(XLog l) { visited.add("init"); }
            @Override public void visitLogPre(XLog l) { visited.add("logPre"); }
            @Override public void visitLogPost(XLog l) { visited.add("logPost"); }
            @Override public void visitExtensionPre(XExtension ext, XLog l) { visited.add("ext:" + ext.getPrefix()); }
            @Override public void visitClassifierPre(XEventClassifier c, XLog l) { visited.add("cls:" + c.name()); }
            @Override public void visitTracePre(XTrace t, XLog l) { visited.add("tracePre"); }
            @Override public void visitTracePost(XTrace t, XLog l) { visited.add("tracePost"); }
            @Override public void visitEventPre(XEvent e, XTrace t) { visited.add("eventPre"); }
            @Override public void visitEventPost(XEvent e, XTrace t) { visited.add("eventPost"); }
            @Override public void visitAttributePre(XAttribute a, XAttributable p) { visited.add("attr:" + a.getKey()); }
        };
        assertTrue(log.accept(recorder));
        assertTrue(visited.contains("init"));
        assertTrue(visited.contains("logPre"));
        assertTrue(visited.contains("logPost"));
        assertTrue(visited.contains("ext:concept"));
        assertTrue(visited.contains("cls:Activity"));
        assertTrue(visited.contains("tracePre"));
        assertTrue(visited.contains("tracePost"));
        assertTrue(visited.contains("eventPre"));
        assertTrue(visited.contains("eventPost"));
        assertTrue(visited.contains("attr:concept:name"));
        assertTrue(visited.contains("attr:plain"));

        // getExtensions() on trace and event
        XTrace trace = log.get(0);
        assertEquals(Collections.singleton(XConceptExtension.instance()), trace.getExtensions());
        XEvent e0 = trace.get(0);
        XEvent e1 = trace.get(1);
        assertEquals(new HashSet<>(Arrays.asList(XConceptExtension.instance(), XLifecycleExtension.instance())), e0.getExtensions());
        assertTrue(e1.getExtensions().isEmpty());

        // PackedEvent.equals / hashCode / clone / hasAttributes / setAttributes
        assertEquals(e0, e0);
        assertEquals(e0, trace.get(0));
        assertEquals(e0.hashCode(), trace.get(0).hashCode());
        assertNotEquals(e0, e1);
        assertNotEquals(e0, "not-an-event");
        XEvent clonedEvent = (XEvent) e0.clone();
        assertEquals("A", clonedEvent.getAttributes().get("concept:name").toString());
        assertTrue(e0.hasAttributes());
        assertTrue(trace.hasAttributes());
        assertTrue(log.hasAttributes());

        // setInfo / getInfo
        XEventClassifier cls = new XEventNameClassifier();
        assertNull(log.getInfo(cls));
        log.setInfo(cls, XLogInfoFactory.createLogInfo(log, cls));
        assertNotNull(log.getInfo(cls));

        // PackedAttributes containsKey / get miss / iterator exhaustion
        assertTrue(e0.getAttributes().containsKey("concept:name"));
        assertFalse(e0.getAttributes().containsKey("missing"));
        assertNull(e0.getAttributes().get("missing"));
        Iterator<Map.Entry<String, XAttribute>> it = e1.getAttributes().entrySet().iterator();
        assertTrue(it.hasNext());
        assertEquals("plain", it.next().getKey());
        assertFalse(it.hasNext());
        try { it.next(); fail(); } catch (NoSuchElementException expected) {}

        // Unsupported mutators and bounds checks
        try { log.setAttributes(null); fail(); } catch (UnsupportedOperationException expected) {}
        try { trace.setAttributes(null); fail(); } catch (UnsupportedOperationException expected) {}
        try { trace.insertOrdered(e0); fail(); } catch (UnsupportedOperationException expected) {}
        try { e0.setAttributes(null); fail(); } catch (UnsupportedOperationException expected) {}
        PackedLogAccess access = (PackedLogAccess) log;
        try { access.eventCount(-1); fail(); } catch (IndexOutOfBoundsException expected) {}
        try { access.eventCount(1); fail(); } catch (IndexOutOfBoundsException expected) {}
        try { access.eventActivityId(0, -1); fail(); } catch (IndexOutOfBoundsException expected) {}
        try { access.eventActivityId(0, 2); fail(); } catch (IndexOutOfBoundsException expected) {}
        try { trace.get(-1); fail(); } catch (IndexOutOfBoundsException expected) {}
        try { trace.get(2); fail(); } catch (IndexOutOfBoundsException expected) {}

        // Field.equals and Field.of error
        PackedXes.Field f1 = new PackedXes.Field("k", "ext", 0);
        PackedXes.Field f2 = new PackedXes.Field("k", "ext", 0);
        assertEquals(f1, f2);
        assertEquals(f1.hashCode(), f2.hashCode());
        assertNotEquals(f1, "not-a-field");
        assertNotEquals(f1, new PackedXes.Field("k", "ext", 1));
        assertNotEquals(f1, new PackedXes.Field("other", "ext", 0));
        assertNotEquals(f1, new PackedXes.Field("k", "other", 0));
        try {
            PackedXes.Field.of(new XAttributeImpl("bad", null) {});
            fail();
        } catch (IOException expected) {}
    }

    @Test public void largeSourceDigestIsVerifiedOnWarmOpen() throws Exception {
        byte[] padding = new byte[1 << 20];
        Arrays.fill(padding, (byte) ' ');
        // A backslash makes GNU sha256sum escape its output, exercising Java fallback.
        for (String name : Arrays.asList("large file.xes", "escaped\\file.xes")) {
            Path path = folder.newFile(name).toPath();
            try (OutputStream out = Files.newOutputStream(path)) {
                out.write("<log>".getBytes(StandardCharsets.UTF_8));
                out.write(padding);
                out.write("<trace/></log>".getBytes(StandardCharsets.UTF_8));
            }
            String digest = sha256Hex(path);
            Path dir = path.getParent();
            assertEquals(1, PackedXes.open(path, null, dir).size());
            assertEquals(1, PackedXes.open(path, digest, dir).size());
            Files.write(path, new byte[] {' '}, StandardOpenOption.APPEND);
            try {
                PackedXes.open(path, digest, dir);
                fail("Changed source accepted");
            } catch (ReproducibilityException expected) {
                assertEquals("REPRODUCIBILITY_XES_MISMATCH", expected.getMessage());
            }
        }
    }

    @Test public void bitFlipsInPayloadOrEitherTrailerWordTriggerRebuild() throws Exception {
        Path file = source("<log><trace><event><string key='concept:name' value='A'/></event></trace></log>");
        open(file);
        Path cache = file.resolveSibling(sha256Hex(file) + ".pxes");
        byte[] intact = Files.readAllBytes(cache);
        assertEquals(0x4d535834, ByteBuffer.wrap(intact).getInt());
        assertArrayEquals(intact, withChecksum(Arrays.copyOf(intact, intact.length - 8)));
        for (int position : new int[] {intact.length - 9, intact.length - 8, intact.length - 1}) {
            byte[] broken = intact.clone();
            broken[position] ^= 1;
            Files.write(cache, broken);
            open(file);
            assertArrayEquals(intact, Files.readAllBytes(cache));
        }
    }

    @Test public void corruptHeaderChecksTriggerRecovery() throws Exception {
        Path file = source("<log><trace><event><string key='concept:name' value='A'/></event></trace></log>");
        String digest = sha256Hex(file);
        Path cacheDir = folder.newFolder("corrupt-cache").toPath();
        Path pxes = cacheDir.resolve(digest + ".pxes");

        byte[][] corruptPayloads = new byte[][] {
            buildMinimalHeaderPayload(0x12345678, digest, null, 0, 0, 0), // bad magic
            buildMinimalHeaderPayload(0x4d535834, "0000000000000000000000000000000000000000000000000000000000000000", null, 0, 0, 0), // wrong digest in header
            buildMinimalHeaderPayload(0x4d535834, digest, "http://example.com/unknown.xesext", 0, 0, 0), // unknown ext
            buildMinimalHeaderPayload(0x4d535834, digest, null, -1, 0, 0), // negative traces
            buildMinimalHeaderPayload(0x4d535834, digest, null, 0, -1, 0), // negative events
            buildMinimalHeaderPayload(0x4d535834, digest, null, 0, 0, -1), // negative attrSize
            buildMinimalHeaderPayload(0x4d535834, digest, null, 0, 0, 100000L), // strings > data.length
        };
        for (byte[] payload : corruptPayloads) {
            Files.write(pxes, withChecksum(payload));
            XLog recovered = PackedXes.open(file, digest, cacheDir);
            assertEquals(1, recovered.size());
            assertEquals("A", ((PackedLogAccess) recovered).activityName(0));
        }
    }

    @Test public void nonLiteralLifecycleTransitionReturnsMinusOne() throws Exception {
        Path file = source("<log><trace><event>"
            + "<string key='concept:name' value='A'/>"
            + "<int key='lifecycle:transition' value='1'/>"
            + "</event><event>"
            + "<string key='concept:name' value='B'/>"
            + "<boolean key='lifecycle:transition' value='true'/>"
            + "</event></trace></log>");
        XLog log = open(file);
        PackedLogAccess access = (PackedLogAccess) log;
        assertEquals(2, access.eventCount(0));
        assertEquals(-1, access.eventLifecycleOrdinal(0, 0));
        assertEquals(-1, access.eventLifecycleOrdinal(0, 1));
        assertTrue(log.get(0).get(0).getAttributes().get("lifecycle:transition") instanceof XAttributeDiscrete);
        assertTrue(log.get(0).get(1).getAttributes().get("lifecycle:transition") instanceof XAttributeBoolean);
    }

    @Test public void extensionUnknownUriFallsBackToPrefix() throws Exception {
        String xml = "<log>"
            + "<extension name='CustomConcept' prefix='concept' uri='http://example.com/custom-concept.xesext'/>"
            + "<extension name='Unknown' prefix='no_such_prefix' uri='http://example.com/none.xesext'/>"
            + "<trace><event><string key='concept:name' value='A'/></event></trace></log>";
        Path file = source(xml);
        XLog packed = open(file);
        assertEquals(Collections.singleton(XConceptExtension.instance()), packed.getExtensions());

        // Missing uri with known prefix also resolves via prefix, matching OpenXES.
        String noUriXml = "<log><extension name='Concept' prefix='concept'/>"
            + "<trace><event><string key='concept:name' value='A'/></event></trace></log>";
        Path noUriFile = Files.write(folder.newFile("no-uri-ext.xes").toPath(), noUriXml.getBytes(StandardCharsets.UTF_8));
        XLog packedNoUri = open(noUriFile);
        XLog rawNoUri = new XesXmlParser().parse(new ByteArrayInputStream(noUriXml.getBytes(StandardCharsets.UTF_8))).get(0);
        assertEquals(rawNoUri.getExtensions(), packedNoUri.getExtensions());
        assertTrue(packedNoUri.getExtensions().contains(XConceptExtension.instance()));
    }

    @Test public void classifierBeforeGlobalEventAttributeWithSpaceMatchesOpenXes() throws Exception {
        String classifierFirst = "<log>"
            + "<classifier name='Spaced' keys='has space'/>"
            + "<global scope='event'><string key='has space' value='default'/></global>"
            + "<trace><event><string key='has space' value='v1'/><string key='concept:name' value='A'/></event></trace></log>";
        Path file1 = source(classifierFirst);
        XLog packed1 = open(file1);
        XLog raw1 = new XesXmlParser().parse(new ByteArrayInputStream(classifierFirst.getBytes(StandardCharsets.UTF_8))).get(0);
        assertEquals(raw1.getClassifiers().size(), packed1.getClassifiers().size());
        assertArrayEquals(
            raw1.getClassifiers().get(0).getDefiningAttributeKeys(),
            packed1.getClassifiers().get(0).getDefiningAttributeKeys()
        );

        String globalFirst = "<log>"
            + "<global scope='event'><string key='has space' value='default'/></global>"
            + "<classifier name='Spaced' keys='has space'/>"
            + "<trace><event><string key='has space' value='v1'/><string key='concept:name' value='A'/></event></trace></log>";
        Path file2 = Files.write(folder.newFile("global-first.xes").toPath(), globalFirst.getBytes(StandardCharsets.UTF_8));
        XLog packed2 = open(file2);
        XLog raw2 = new XesXmlParser().parse(new ByteArrayInputStream(globalFirst.getBytes(StandardCharsets.UTF_8))).get(0);
        assertArrayEquals(
            raw2.getClassifiers().get(0).getDefiningAttributeKeys(),
            packed2.getClassifiers().get(0).getDefiningAttributeKeys()
        );
        assertArrayEquals(new String[] { "has space" }, packed2.getClassifiers().get(0).getDefiningAttributeKeys());
    }

    @Test public void singlePassMismatchInvalidExpectedAndConcurrentUncachedOpen() throws Exception {
        Path cacheDir = folder.newFolder("single-pass-cache").toPath();
        String wrongHex = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

        // 1. Valid fast-compilable XML with wrong 64-hex expected -> single-pass MISMATCH
        Path validFile = Files.write(folder.newFile("valid.xes").toPath(),
            "<log><trace><event><string key='concept:name' value='A'/></event></trace></log>".getBytes(StandardCharsets.UTF_8));
        try {
            PackedXes.open(validFile, wrongHex, cacheDir);
            fail("Expected REPRODUCIBILITY_XES_MISMATCH");
        } catch (ReproducibilityException expected) {
            assertEquals("REPRODUCIBILITY_XES_MISMATCH", expected.code);
        }
        assertFalse(Files.exists(cacheDir.resolve(wrongHex + ".pxes")));

        // 2. Invalid XML with wrong 64-hex expected -> fallback single-pass MISMATCH
        Path invalidXml = Files.write(folder.newFile("invalid.xes").toPath(),
            "<not-a-valid-xes".getBytes(StandardCharsets.UTF_8));
        try {
            PackedXes.open(invalidXml, wrongHex, cacheDir);
            fail("Expected REPRODUCIBILITY_XES_MISMATCH");
        } catch (ReproducibilityException expected) {
            assertEquals("REPRODUCIBILITY_XES_MISMATCH", expected.code);
        }

        // 3. Malformed / path-traversal expected strings -> fall through to MISMATCH without touching dir.resolve(expected...)
        for (String badExpected : new String[] { "../escape", "SHORT", wrongHex.toUpperCase(Locale.ROOT), "" }) {
            try {
                PackedXes.open(validFile, badExpected, cacheDir);
                fail("Expected REPRODUCIBILITY_XES_MISMATCH for " + badExpected);
            } catch (ReproducibilityException expected) {
                assertEquals("REPRODUCIBILITY_XES_MISMATCH", expected.code);
            }
            assertFalse(Files.exists(cacheDir.resolve("escape.lock")));
        }

        // 4. Unreadable source with valid 64-hex expected -> UNREADABLE
        Path missing = cacheDir.resolve("does-not-exist.xes");
        try {
            PackedXes.open(missing, wrongHex, cacheDir);
            fail("Expected REPRODUCIBILITY_XES_UNREADABLE");
        } catch (ReproducibilityException expected) {
            assertEquals("REPRODUCIBILITY_XES_UNREADABLE", expected.code);
        }

        // 5. Unsupported extension -> IllegalArgumentException
        Path badExt = Files.write(folder.newFile("log.txt").toPath(), "hi".getBytes(StandardCharsets.UTF_8));
        try {
            PackedXes.open(badExt, null, cacheDir);
            fail("Expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {}

        // 6. Concurrent uncached open() with matching expected SHA-256
        String actualDigest = sha256Hex(validFile);
        Path concurrentCache = folder.newFolder("concurrent-expected").toPath();
        ExecutorService pool = Executors.newFixedThreadPool(4);
        CountDownLatch ready = new CountDownLatch(4);
        CountDownLatch go = new CountDownLatch(1);
        try {
            List<Future<XLog>> futures = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return PackedXes.open(validFile, actualDigest, concurrentCache);
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            go.countDown();
            for (Future<XLog> f : futures) {
                XLog loaded = f.get(15, TimeUnit.SECONDS);
                assertEquals(1, loaded.size());
                assertEquals("A", ((PackedLogAccess) loaded).activityName(0));
            }
        } finally {
            pool.shutdownNow();
        }
        // Cached hit with expected SHA-256
        assertEquals(1, PackedXes.open(validFile, actualDigest, concurrentCache).size());
    }

    @Test public void mappingStringAcrossChunkBoundariesAndEof() throws Exception {
        Path file = folder.newFile("chunks.bin").toPath();
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(baos);
        byte[] text = "0123456789abcdefghijklmnopqrstuvwxyz".getBytes(StandardCharsets.UTF_8);
        out.writeInt(text.length);
        out.write(text);
        out.flush();
        Files.write(file, baos.toByteArray());
        try (FileChannel channel = FileChannel.open(file)) {
            PackedXes.Mapping map = new PackedXes.Mapping(channel, channel.size(), 4); // 16-byte chunks
            assertEquals("0123456789abcdefghijklmnopqrstuvwxyz", map.nextString());
            assertEquals(-1, map.read());
        }
    }

    @Test public void packedLogSubsetViewFlattensClonesAndAcceptsVisitor() throws Exception {
        Path file = source("<log><extension prefix='concept' uri='http://www.xes-standard.org/concept.xesext'/>"
            + "<global scope='trace'><string key='concept:name' value='t'/></global>"
            + "<global scope='event'><string key='concept:name' value='e'/></global>"
            + "<classifier name='Activity' keys='concept:name'/>"
            + "<string key='concept:name' value='root'/>"
            + "<trace><string key='concept:name' value='t0'/><event><string key='concept:name' value='A'/></event></trace>"
            + "<trace><string key='concept:name' value='t1'/><event><string key='concept:name' value='B'/></event></trace>"
            + "<trace><string key='concept:name' value='t2'/><event><string key='concept:name' value='C'/></event></trace></log>");
        XLog packed = open(file);
        XLog meta1 = XFactoryRegistry.instance().currentDefault().createLog((XAttributeMap) packed.getAttributes().clone());
        meta1.getExtensions().addAll(packed.getExtensions());
        meta1.getClassifiers().add(new XEventNameClassifier());
        meta1.getClassifiers().add(new XEventAttributeClassifier("Custom", "concept:name"));
        meta1.getGlobalTraceAttributes().addAll(packed.getGlobalTraceAttributes());
        meta1.getGlobalEventAttributes().addAll(packed.getGlobalEventAttributes());

        PackedLogSubsetView v1 = new PackedLogSubsetView(packed, new int[] { 2, 0 }, meta1);
        assertSame(packed, v1.baseLog());
        assertArrayEquals(new int[] { 2, 0 }, v1.copyTraceIndices());
        assertEquals(2, v1.size());
        assertEquals(2, v1.traceCount());
        assertEquals("C", v1.activityName(v1.eventActivityId(0, 0)));
        assertEquals("A", v1.activityName(v1.eventActivityId(1, 0)));

        // Chained view flattens directly onto baseLog
        XLog meta2 = XFactoryRegistry.instance().currentDefault().createLog((XAttributeMap) meta1.getAttributes().clone());
        PackedLogSubsetView v2 = new PackedLogSubsetView(v1, new int[] { 1 }, meta2);
        assertSame(packed, v2.baseLog());
        assertArrayEquals(new int[] { 0 }, v2.copyTraceIndices());
        assertEquals("A", v2.activityName(v2.eventActivityId(0, 0)));

        // Clone is independent
        XLog cloned = (XLog) v1.clone();
        assertEquals(2, cloned.size());
        assertEquals("t2", cloned.get(0).getAttributes().get("concept:name").toString());
        cloned.clear();
        assertEquals(2, v1.size());

        // Visitor
        assertFalse(v1.accept(new XVisitor() { @Override public boolean precondition() { return false; } }));
        final int[] tracesSeen = { 0 };
        assertTrue(v1.accept(new XVisitor() { @Override public void visitTracePre(XTrace t, XLog l) { tracesSeen[0]++; } }));
        assertEquals(2, tracesSeen[0]);

        // Guard invalid args
        try { new PackedLogSubsetView(cloned, new int[0], meta1); fail(); } catch (IllegalArgumentException expected) {}
        try { new PackedLogSubsetView(packed, null, meta1); fail(); } catch (IllegalArgumentException expected) {}
        try { new PackedLogSubsetView(packed, new int[0], null); fail(); } catch (IllegalArgumentException expected) {}
    }
}
