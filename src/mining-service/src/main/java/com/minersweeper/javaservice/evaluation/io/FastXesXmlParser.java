package com.minersweeper.javaservice.evaluation.io;

import java.io.InputStream;
import java.io.BufferedInputStream;
import java.util.List;
import java.util.Collections;
import javax.xml.XMLConstants;
import javax.xml.parsers.SAXParser;
import javax.xml.parsers.SAXParserFactory;
import org.xml.sax.SAXException;
import org.xml.sax.Attributes;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.net.URI;
import java.util.Map;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import org.deckfour.xes.model.*;
import org.deckfour.xes.extension.XExtension;
import org.deckfour.xes.extension.XExtensionManager;
import org.deckfour.xes.classification.XEventAttributeClassifier;
import org.deckfour.xes.id.XID;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.Date;
import org.deckfour.xes.in.XesXmlParser;
import org.deckfour.xes.util.XsDateTimeConversionJava7;

/** Streaming UTF-8 compiler and OpenXES fallback with a shared timestamp conversion. */
final class FastXesXmlParser extends XesXmlParser {
    @Override public List<XLog> parse(InputStream input) throws Exception {
        if (!streaming) return super.parse(input);
        SAXParserFactory parsers = SAXParserFactory.newInstance();
        parsers.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        SAXParser parser = parsers.newSAXParser();
        // An external DTD or entity would make the log depend on bytes outside the source hash.
        parser.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        XesXmlHandler handler = new XesXmlHandler() {
            @Override public void startElement(String uri, String local, String name, Attributes attrs) throws SAXException {
                if (!attributeStack.isEmpty() && attributeStack.peek() != null && !attributeStack.peek().hasAttributes()) {
                    attributeStack.peek().setAttributes(new PackedXes.AttributesCopy());
                }
                super.startElement(uri, local, name, attrs);
            }

            @Override public void endElement(String uri, String local, String name) throws SAXException {
                // OpenXES otherwise promotes nested global children to separate global defaults.
                if (globals != null && attributeStack.size() > 1) {
                    List<XAttribute> scope = globals;
                    globals = null;
                    try { super.endElement(uri, local, name); }
                    finally { globals = scope; }
                } else {
                    super.endElement(uri, local, name);
                }
            }
        };
        try (InputStream buffered = new BufferedInputStream(input)) {
            parser.parse(buffered, handler);
        }
        return Collections.singletonList(handler.getLog());
    }

    static final class UnsupportedXml extends Exception {}

    /** Compile canonical OpenXES UTF-8 directly, without retaining events or traces.
     * Unsupported syntax restarts the build with the full XML parser. */
    XLog compile(InputStream input, PackedXes.TraceEncoder index) throws IOException, UnsupportedXml {
        try {
            return new Compiler(input, index).parse();
        } catch (IllegalArgumentException invalid) {
            throw new UnsupportedXml();
        }
    }

    private final class Compiler {
        private final InputStream input;
        private final PackedXes.TraceEncoder index;
        private final byte[] buffer = new byte[65536];
        private final byte[] token = new byte[65536];
        private final Map<String, XExtension> prefixes = new HashMap<>();
        private final Map<String, PackedXes.Field> eventFields = new HashMap<>();
        private final List<PackedXes.Field> schema = new ArrayList<>();
        private long[] values = new long[16];
        private final Map<String, String> fields = new HashMap<>();
        private final XLog log = factory.createLog(new PackedXes.AttributesCopy());
        private int pos, limit;
        private String tag;
        private boolean empty;

        Compiler(InputStream input, PackedXes.TraceEncoder index) {
            this.input = input;
            this.index = index;
        }

        private int next() throws IOException {
            if (pos == limit) {
                limit = input.read(buffer);
                pos = 0;
                if (limit < 0) return -1;
            }
            return buffer[pos++] & 255;
        }

        private int skipWhitespace() throws IOException {
            return skipWhitespace(next());
        }

        private int skipWhitespace(int b) throws IOException {
            while (b == ' ' || b == '\t' || b == '\r' || b == '\n') b = next();
            return b;
        }

        private String token(int first, int delimiter) throws IOException, UnsupportedXml {
            int n = 0;
            for (int b = first; b != delimiter; b = next()) {
                if (n == token.length || b < 32 || b == '<' || b == '&') throw new UnsupportedXml();
                token[n++] = (byte) b;
            }
            String text = new String(token, 0, n, StandardCharsets.UTF_8);
            if (text.indexOf('\ufffd') >= 0 || text.indexOf('\uffff') >= 0 || text.indexOf('\ufffe') >= 0)
                throw new UnsupportedXml();
            return text;
        }

        private void advance() throws IOException, UnsupportedXml {
            if (skipWhitespace() != '<') throw new UnsupportedXml();
            String body = token(next(), '>');
            fields.clear();
            empty = body.endsWith("/");
            int end = body.length() - (empty ? 1 : 0);
            int i = body.indexOf(' ');
            if (i < 0) i = end;
            tag = body.substring(0, i);
            if (tag.startsWith("/") && (empty || i != end)) throw new UnsupportedXml();
            while (i < end) {
                if (body.charAt(i++) != ' ') throw new UnsupportedXml();
                if (i == end || body.charAt(i) == ' ') continue;
                int eq = body.indexOf('=', i);
                if (eq <= i || eq + 1 >= end) throw new UnsupportedXml();
                String key = body.substring(i, eq);
                if (!key.equals("key") && !key.equals("value") && !key.matches("[a-zA-Z_][a-zA-Z0-9._-]*"))
                    throw new UnsupportedXml();
                char quote = body.charAt(eq + 1);
                if (quote != '"' && quote != 39) throw new UnsupportedXml();
                int close = body.indexOf(quote, eq + 2);
                if (close < 0 || close >= end || fields.put(key, body.substring(eq+2, close)) != null)
                    throw new UnsupportedXml();
                i = close + 1;
            }
        }

        private String require(String name) throws UnsupportedXml {
            String result = fields.get(name);
            if (result == null) throw new UnsupportedXml();
            return result;
        }

        XLog parse() throws IOException, UnsupportedXml {
            // Only a narrow XML declaration and plain comments are accepted here.
            boolean startOfFile = true;
            while (true) {
                int b = next();
                boolean declarationAllowed = startOfFile && b == '<';
                startOfFile = false;
                b = skipWhitespace(b);
                if (b != '<') throw new UnsupportedXml();
                int c = next();
                if (c != '?' && c != '!') {
                    // Replay the two bytes, including when '<' straddled a buffer boundary.
                    if (pos < 2) throw new UnsupportedXml();
                    pos -= 2;
                    break;
                }
                String line = token(c, '>');
                if (line.startsWith("!--") && line.endsWith("--") && line.length() >= 5
                    && !line.substring(3, line.length()-2).contains("--")) {
                    continue;
                }
                if (!declarationAllowed || !line.matches(
                        "[?]xml +version=(?:\"1[.]0\"|'1[.]0')(?: +encoding=(?i:\"UTF-8\"|'UTF-8'))? *[?]"))
                    throw new UnsupportedXml();
            }
            advance();
            if (!tag.equals("log") || empty) throw new UnsupportedXml();
            advance();
            while (!tag.equals("trace") && !tag.equals("/log")) {
                if (tag.equals("extension")) {
                    String uri = fields.get("uri");
                    XExtension ext = uri == null ? null : XExtensionManager.instance().getByUri(URI.create(uri));
                    if (ext == null) {
                        String prefix = fields.get("prefix");
                        if (prefix != null) ext = XExtensionManager.instance().getByPrefix(prefix);
                    }
                    if (ext != null) log.getExtensions().add(ext);
                    if (!empty) {
                        advance();
                        if (!tag.equals("/extension")) throw new UnsupportedXml();
                    }
                    advance();
                } else if (tag.equals("classifier")) {
                    String keys = require("keys");
                    if (!keys.matches("[a-zA-Z0-9:_.-]+( [a-zA-Z0-9:_.-]+)*") || require("name").isEmpty())
                        throw new UnsupportedXml();
                    for (XAttribute global : log.getGlobalEventAttributes())
                        if (global.getKey().contains(" ")) throw new UnsupportedXml();
                    log.getClassifiers().add(new XEventAttributeClassifier(require("name"), keys.split(" ")));
                    if (!empty) {
                        advance();
                        if (!tag.equals("/classifier")) throw new UnsupportedXml();
                    }
                    advance();
                } else if (tag.equals("global") && !empty) {
                    String scope = require("scope");
                    if (!scope.equals("trace") && !scope.equals("event")) throw new UnsupportedXml();
                    advance();
                    while (!tag.equals("/global")) {
                        String childTag = tag;
                        boolean childEmpty = empty;
                        XAttribute child = flatAttribute();
                        if (!childEmpty) {
                            advance();
                            if (!tag.equals("/" + childTag)) throw new UnsupportedXml();
                        }
                        if (scope.equals("trace")) {
                            log.getGlobalTraceAttributes().add(child);
                        } else {
                            if (!log.getClassifiers().isEmpty() && child.getKey().indexOf(' ') >= 0) {
                                throw new UnsupportedXml();
                            }
                            log.getGlobalEventAttributes().add(child);
                        }
                        advance();
                    }
                    advance();
                } else {
                    XAttribute attr = attribute(0);
                    log.getAttributes().put(attr.getKey(), attr);
                }
            }
            XAttributeMap trace = new PackedXes.AttributesCopy();
            while (tag.equals("trace")) {
                trace.clear();
                boolean blank = empty;
                advance();
                if (!blank) attributes(trace, "/trace");
                index.trace(trace);
                if (blank) continue;
                while (tag.equals("event")) {
                    event();
                }
                if (!tag.equals("/trace")) throw new UnsupportedXml();
                advance();
            }
            if (!tag.equals("/log") || skipWhitespace() != -1) throw new UnsupportedXml();
            return log;
        }

        // The common case writes primitive slots directly. A nested event or an
        // unusual classifier value needs OpenXES's full attribute semantics.
        private void event() throws IOException, UnsupportedXml {
            boolean blank = empty;
            advance();
            schema.clear();
            String name = null, transition = null;
            while (!blank && !tag.equals("/event")) {
                String attrTag = tag;
                boolean attrEmpty = empty;
                String key = require("key"), value = require("value");
                int kind, i = schema.size();
                if (i == values.length) values = Arrays.copyOf(values, i * 2);
                switch (attrTag) {
                    case "string": kind = 0; values[i] = index.encoder.string(value); break;
                    case "date":
                        kind = 1;
                        Date date = xsDateTimeConversion.parseXsDateTime(value);
                        if (date == null) throw new UnsupportedXml();
                        values[i] = date.getTime();
                        break;
                    case "int": kind = 2; values[i] = Long.parseLong(value); break;
                    case "float": kind = 3; values[i] = Double.doubleToRawLongBits(Double.parseDouble(value)); break;
                    case "boolean": kind = 4; values[i] = Boolean.parseBoolean(value) ? 1 : 0; break;
                    case "id": kind = 5; values[i] = index.encoder.string(XID.parse(value).toString()); break;
                    default: throw new UnsupportedXml();
                }
                if (!attrEmpty) {
                    advance();
                    if (!tag.equals("/" + attrTag)) throw new UnsupportedXml();
                }
                if (key.equals("concept:name") || key.equals("lifecycle:transition")) {
                    if (kind != 0) throw new UnsupportedXml();
                    if (key.equals("concept:name")) name = value;
                    else transition = value;
                }
                PackedXes.Field field = eventFields.get(key);
                if (field == null || field.kind != kind) {
                    XExtension ext = extension(key);
                    field = new PackedXes.Field(key, ext == null ? "" : ext.getUri().toString(), kind);
                    eventFields.put(key, field);
                }
                for (PackedXes.Field prev : schema) if (prev.key.equals(key)) throw new UnsupportedXml();
                schema.add(field);
                advance();
            }
            if (!blank) advance();
            index.event(index.encoder.row(schema, values), name, transition);
        }

        private XExtension extension(String key) {
            int colon = key.indexOf(':');
            return colon > 0 && colon < key.length()-1
                ? prefixes.computeIfAbsent(key.substring(0, colon), p -> XExtensionManager.instance().getByPrefix(p)) : null;
        }

        private void attributes(XAttributeMap map, String end) throws IOException, UnsupportedXml {
            while (!tag.equals(end) && !(end.equals("/trace") && tag.equals("event"))) {
                XAttribute attr = attribute(0);
                map.put(attr.getKey(), attr);
            }
        }

        private XAttribute flatAttribute() throws UnsupportedXml {
            String type = tag, key = fields.getOrDefault("key", ""), value = fields.getOrDefault("value", "");
            XExtension ext = extension(key);
            switch (type) {
                case "string": return factory.createAttributeLiteral(key, value, ext);
                case "date":
                    Date date = xsDateTimeConversion.parseXsDateTime(value);
                    if (date == null) throw new UnsupportedXml();
                    return factory.createAttributeTimestamp(key, date, ext);
                case "int": return factory.createAttributeDiscrete(key, Long.parseLong(value), ext);
                case "float": return factory.createAttributeContinuous(key, Double.parseDouble(value), ext);
                case "boolean": return factory.createAttributeBoolean(key, Boolean.parseBoolean(value), ext);
                case "id": return factory.createAttributeID(key, XID.parse(value), ext);
                default: throw new UnsupportedXml();
            }
        }

        private XAttribute attribute(int depth) throws IOException, UnsupportedXml {
            if (depth > 64) throw new UnsupportedXml();
            String type = tag;
            XAttribute attr = flatAttribute();
            if (!empty) {
                attr.setAttributes(new PackedXes.AttributesCopy());
                advance();
                while (!tag.equals("/" + type)) {
                    XAttribute child = attribute(depth + 1);
                    attr.getAttributes().put(child.getKey(), child);
                }
            }
            advance();
            return attr;
        }
    }

    private boolean streaming;

    FastXesXmlParser() {
        if (XsDateTimeConversionJava7.SUPPORTS_JAVA7_DATE_FORMAT) {
            xsDateTimeConversion = new TimestampConversion();
        }
    }

    FastXesXmlParser(org.deckfour.xes.factory.XFactory factory) {
        this();
        this.factory = factory;
        streaming = true;
    }

    private static final class TimestampConversion extends XsDateTimeConversionJava7 {
        @Override
        public Date parseXsDateTime(String text) {
            Date date = text == null ? null : parseFixedWidth(text);
            return date == null ? super.parseXsDateTime(text) : date;
        }

        private static Date parseFixedWidth(String text) {
            int length = text.length();
            boolean hasMillis = length == 24 || length == 29;
            if (!hasMillis && length != 20 && length != 25) {
                return null;
            }
            if (text.charAt(4) != '-' || text.charAt(7) != '-' || text.charAt(10) != 'T'
                || text.charAt(13) != ':' || text.charAt(16) != ':' || (hasMillis && text.charAt(19) != '.')) {
                return null;
            }

            int year = digits(text, 0, 4);
            int month = digits(text, 5, 2);
            int day = digits(text, 8, 2);
            int hour = digits(text, 11, 2);
            int minute = digits(text, 14, 2);
            int second = digits(text, 17, 2);
            int millis = hasMillis ? digits(text, 20, 3) : 0;
            // Leave historical calendar rules and lenient parsing to OpenXES.
            if (year < 1600 || month < 1 || day < 1 || hour < 0 || hour > 23
                || minute < 0 || minute > 59 || second < 0 || second > 59 || millis < 0) {
                return null;
            }

            int offset = 0;
            int zoneStart = hasMillis ? 23 : 19;
            char zone = text.charAt(zoneStart);
            if (length == zoneStart + 1) {
                if (zone != 'Z') {
                    return null;
                }
            } else {
                if ((zone != '+' && zone != '-') || text.charAt(zoneStart + 3) != ':') {
                    return null;
                }
                int offsetHours = digits(text, zoneStart + 1, 2);
                int offsetMinutes = digits(text, zoneStart + 4, 2);
                if (offsetHours < 0 || offsetHours > 23 || offsetMinutes < 0 || offsetMinutes > 59) {
                    return null;
                }
                offset = (offsetHours * 60 + offsetMinutes) * (zone == '-' ? -1 : 1);
            }

            try {
                long epochDay = LocalDate.of(year, month, day).toEpochDay();
                long epochSeconds = epochDay * 86400L + ((hour * 60L + minute - offset) * 60L) + second;
                return new Date(epochSeconds * 1000L + millis);
            } catch (DateTimeException invalidDate) {
                return null;
            }
        }

        private static int digits(String text, int start, int width) {
            int value = 0;
            for (int i = start; i < start + width; i++) {
                int digit = text.charAt(i) - '0';
                if (digit < 0 || digit > 9) {
                    return -1;
                }
                value = value * 10 + digit;
            }
            return value;
        }
    }
}
