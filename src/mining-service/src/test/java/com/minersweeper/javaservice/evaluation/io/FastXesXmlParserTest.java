package com.minersweeper.javaservice.evaluation.io;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import org.deckfour.xes.in.XesXmlParser;
import org.deckfour.xes.model.XAttributeLiteral;
import org.deckfour.xes.model.XAttributeTimestamp;
import org.deckfour.xes.model.XEvent;
import org.deckfour.xes.model.XLog;
import org.deckfour.xes.out.XesXmlSerializer;
import org.deckfour.xes.util.XsDateTimeConversionJava7;
import org.junit.Assume;
import org.junit.Test;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotSame;

public class FastXesXmlParserTest {
    @Test
    public void preservesTypedAttributesOrderingAndMutability() throws Exception {
        Assume.assumeTrue("OpenXES date parsing requires a Java 8 runtime here",
            XsDateTimeConversionJava7.SUPPORTS_JAVA7_DATE_FORMAT);
        String[] timestamps = {
            "1970-01-01T00:00:00Z",
            "1969-12-31T23:59:59.999Z",
            "2000-02-29T00:00:00.009+05:45",
            "1900-03-01T00:00:00-03:30",
            "1600-01-01T00:00:00+23:59",
            "9999-12-31T23:59:59.999-23:59",
            "1582-10-04T00:00:00Z",
            "1900-02-29T24:00:00.000Z",
            "2024-02-29T23:59:60Z",
            "2024-02-29T23:59:59.7Z",
            "2024-02-29T23:59:59.123456Z",
            "2024-02-29T23:59:59.123Zignored"
        };
        StringBuilder xml = new StringBuilder("<log>"
            + "<extension name='Concept' prefix='concept' uri='http://www.xes-standard.org/concept.xesext'/>"
            + "<global scope='event'><string key='concept:name' value='default'/></global>"
            + "<classifier name='Activity' keys='concept:name'/>"
            + "<string key='concept:name' value='log'/>"
            + "<trace><string key='concept:name' value='trace'/>");
        for (String timestamp : timestamps) {
            xml.append("<event><string key='concept:name' value='activity'/>"
                + "<int key='sequence' value='4'/><float key='cost' value='1.5'/>"
                + "<boolean key='flag' value='true'/><date key='time:timestamp' value='")
                .append(timestamp)
                .append("'><string key='meta' value='nested'/></date></event>");
        }
        xml.append("</trace><trace/></log>");
        byte[] input = xml.toString().getBytes(StandardCharsets.UTF_8);

        XLog expected = new XesXmlParser().parse(new ByteArrayInputStream(input)).get(0);
        XLog actual = new FastXesXmlParser().parse(new ByteArrayInputStream(input)).get(0);
        assertArrayEquals(serialize(expected), serialize(actual));
        assertEquals(timestamps.length, actual.get(0).size());
        for (int i = 0; i < timestamps.length; i++) {
            XAttributeTimestamp first = (XAttributeTimestamp) expected.get(0).get(i).getAttributes().get("time:timestamp");
            XAttributeTimestamp second = (XAttributeTimestamp) actual.get(0).get(i).getAttributes().get("time:timestamp");
            assertEquals(timestamps[i], first.getValueMillis(), second.getValueMillis());
        }
        XEvent event = actual.get(0).get(0);
        XEvent next = actual.get(0).get(1);
        XEvent clone = (XEvent) event.clone();
        XAttributeLiteral name = (XAttributeLiteral) event.getAttributes().get("concept:name");
        assertNotSame(name, next.getAttributes().get("concept:name"));
        name.setValue("updated");
        ((XAttributeTimestamp) event.getAttributes().get("time:timestamp")).setValueMillis(42);
        assertEquals("updated", event.getAttributes().get("concept:name").toString());
        assertEquals("activity", next.getAttributes().get("concept:name").toString());
        assertEquals("activity", clone.getAttributes().get("concept:name").toString());
        assertEquals(42L, ((XAttributeTimestamp) event.getAttributes().get("time:timestamp")).getValueMillis());
        assertEquals(0L, ((XAttributeTimestamp) clone.getAttributes().get("time:timestamp")).getValueMillis());
    }

    private static byte[] serialize(XLog log) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        new XesXmlSerializer().serialize(log, output);
        return output.toByteArray();
    }
}
