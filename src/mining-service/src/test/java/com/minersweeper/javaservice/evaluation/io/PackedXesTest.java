package com.minersweeper.javaservice.evaluation.io;

import com.minersweeper.javaservice.evaluation.ReproducibilityException;
import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import org.deckfour.xes.extension.std.XLifecycleExtension.StandardModel;
import org.deckfour.xes.model.*;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class PackedXesTest {
    @Rule public TemporaryFolder folder = new TemporaryFolder();

    private Path source(String xml) throws IOException {
        return Files.write(folder.newFile("log.xes").toPath(), xml.getBytes(StandardCharsets.UTF_8));
    }

    private XLog open(Path file) throws Exception {
        return PackedXes.open(file, null, file.getParent());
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
}
