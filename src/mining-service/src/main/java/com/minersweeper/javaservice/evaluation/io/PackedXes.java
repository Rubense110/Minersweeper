package com.minersweeper.javaservice.evaluation.io;

import com.minersweeper.javaservice.evaluation.ReproducibilityException;
import java.io.*;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReferenceArray;
import org.deckfour.xes.classification.XEventClassifier;
import org.deckfour.xes.extension.XExtension;
import org.deckfour.xes.extension.XExtensionManager;
import org.deckfour.xes.factory.XFactory;
import org.deckfour.xes.factory.XFactoryNaiveImpl;
import org.deckfour.xes.id.XID;
import org.deckfour.xes.info.XLogInfo;
import org.deckfour.xes.model.*;
import org.deckfour.xes.classification.XEventAttributeClassifier;
import org.deckfour.xes.extension.std.XLifecycleExtension.StandardModel;
import java.nio.MappedByteBuffer;
import java.util.zip.CheckedOutputStream;
import java.util.zip.CRC32;
import java.security.DigestInputStream;

/** Immutable file layout: header, trace index, event index, rows, UTF-8 pool, CRC32 and its complement. */
public final class PackedXes {
    private static final int MAGIC = 0x4d535834;
    private static final Object[] LOCKS = new Object[64];
    static { Arrays.setAll(LOCKS, i -> new Object()); }

    private PackedXes() {}

    static XLog open(Path source, String expected) throws Exception {
        String dir = System.getenv("PROM_PACKED_XES_CACHE_DIR");
        return open(source, expected, dir == null || dir.trim().isEmpty()
            ? Paths.get(System.getProperty("java.io.tmpdir"), "minersweeper-xes-" + System.getProperty("user.name"))
            : Paths.get(dir));
    }

    static XLog open(Path source, String expected, Path dir) throws Exception {
        if (!new FastXesXmlParser().canParse(source.toFile())) throw new IllegalArgumentException("Parser cannot handle this file!");
        Files.createDirectories(dir);
        // When expected SHA-256 is given and no cached .pxes exists yet, build() verifies
        // the exact parsed bytes in a single pass instead of hashing the source twice.
        if (isSha256Hex(expected)) {
            Path expectedFile = dir.resolve(expected + ".pxes");
            if (!Files.exists(expectedFile)) {
                synchronized (LOCKS[expected.hashCode() & 63]) {
                    try (FileChannel lock = FileChannel.open(dir.resolve(expected + ".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                         java.nio.channels.FileLock held = lock.lock()) {
                        if (!Files.exists(expectedFile)) {
                            return buildIntoCache(source, expected, dir, expectedFile);
                        }
                    }
                }
            }
        }
        String digest;
        try {
            digest = sha(source);
        } catch (IOException error) {
            throw unreadable(error);
        }
        if (expected != null && !digest.equals(expected)) throw new ReproducibilityException("REPRODUCIBILITY_XES_MISMATCH");
        Path file = dir.resolve(digest + ".pxes");
        if (Files.exists(file)) {
            try {
                XLog log = read(file, digest);
                reclaimAbandonedStaging(dir, digest);
                return log;
            } catch (IOException invalid) { /* Recheck under lock. */ }
        }
        // FileChannel.lock throws for overlapping locks held by this JVM.
        synchronized (LOCKS[digest.hashCode() & 63]) {
            try (FileChannel lock = FileChannel.open(dir.resolve(digest + ".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 java.nio.channels.FileLock held = lock.lock()) {
                if (Files.exists(file)) {
                    try {
                        XLog log = read(file, digest);
                        clearStagingAfterHit(dir.resolve(digest + ".build"));
                        return log;
                    } catch (IOException invalid) { /* Replace atomically. */ }
                }
                return buildIntoCache(source, digest, dir, file);
            }
        }
    }

    private static void reclaimAbandonedStaging(Path dir, String digest) {
        Path staging = dir.resolve(digest + ".build");
        if (!Files.exists(staging, LinkOption.NOFOLLOW_LINKS)) return;
        synchronized (LOCKS[digest.hashCode() & 63]) {
            if (!Files.exists(staging, LinkOption.NOFOLLOW_LINKS)) return;
            try (FileChannel lock = FileChannel.open(dir.resolve(digest + ".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 java.nio.channels.FileLock held = lock.tryLock()) {
                if (held != null) clearStagingAfterHit(staging);
            } catch (IOException | java.nio.channels.OverlappingFileLockException ignored) {
                // A later cache hit can retry cleanup.
            }
        }
    }

    private static void clearStagingAfterHit(Path staging) {
        try {
            clearStaging(staging);
        } catch (IOException | DirectoryIteratorException ignored) {
            // Cleanup failure does not invalidate the published log.
        }
    }

    // Both digest locks are held, so any previous staging files belong to a terminated builder.
    private static XLog buildIntoCache(Path source, String digest, Path dir, Path target) throws Exception {
        Path temp = dir.resolve(digest + ".build");
        clearStaging(temp);
        Files.createDirectory(temp);
        try {
            try {
                build(source, digest, temp, target, true);
            } catch (FastXesXmlParser.UnsupportedXml unsupported) {
                build(source, digest, temp, target, false);
            }
            return read(target, digest);
        } finally {
            clearStaging(temp);
        }
    }

    private static void clearStaging(Path temp) throws IOException {
        if (Files.isDirectory(temp, LinkOption.NOFOLLOW_LINKS)) {
            try (DirectoryStream<Path> files = Files.newDirectoryStream(temp)) {
                for (Path part : files) Files.deleteIfExists(part);
            }
        }
        Files.deleteIfExists(temp);
    }

    private static boolean isSha256Hex(String value) {
        if (value == null || value.length() != 64) return false;
        for (int i = 0; i < 64; i++) {
            char c = value.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
        }
        return true;
    }

    private static final class SourceReadException extends IOException {
        SourceReadException(IOException cause) { super(cause); }
    }

    private static InputStream openSource(Path source) throws ReproducibilityException {
        try {
            InputStream raw = Files.newInputStream(source);
            return new FilterInputStream(raw) {
                @Override public int read() throws IOException {
                    try { return super.read(); }
                    catch (IOException error) { throw new SourceReadException(error); }
                }
                @Override public int read(byte[] b, int off, int len) throws IOException {
                    try { return super.read(b, off, len); }
                    catch (IOException error) { throw new SourceReadException(error); }
                }
                @Override public long skip(long n) throws IOException {
                    try { return super.skip(n); }
                    catch (IOException error) { throw new SourceReadException(error); }
                }
                @Override public void close() throws IOException {
                    try { super.close(); }
                    catch (IOException error) { throw new SourceReadException(error); }
                }
            };
        } catch (IOException error) {
            throw unreadable(error);
        }
    }

    private static ReproducibilityException unreadable(IOException error) {
        ReproducibilityException failure = new ReproducibilityException("REPRODUCIBILITY_XES_UNREADABLE");
        failure.initCause(error);
        return failure;
    }

    private static void build(Path source, String digest, Path temp, Path destination, boolean fast) throws Exception {
        Path traces = temp.resolve("traces"), events = temp.resolve("events");
        Path attributes = temp.resolve("attributes"), strings = temp.resolve("strings");
        XLog log;
        TraceEncoder index;
        long logRow, traceGlobals, eventGlobals;
        try (DataOutputStream traceWriter = output(traces); DataOutputStream eventWriter = output(events);
             DataOutputStream rows = output(attributes); DataOutputStream text = output(strings)) {
            Encoder encoder = new Encoder(rows, text);
            index = new TraceEncoder(encoder, traceWriter, eventWriter);
            if (fast) {
                MessageDigest sha = MessageDigest.getInstance("SHA-256");
                try (InputStream input = new DigestInputStream(openSource(source), sha)) {
                    log = new FastXesXmlParser().compile(input, index);
                } catch (SourceReadException error) {
                    throw unreadable((IOException) error.getCause());
                }
                if (!digest.equals(hex(sha.digest()))) throw new ReproducibilityException("REPRODUCIBILITY_XES_MISMATCH");
            } else {
                log = LogLoader.loadVerifiedLog(source, digest, new FastXesXmlParser(new StreamingFactory(index)));
            }
            logRow = encoder.write(log.getAttributes().values());
            traceGlobals = encoder.write(log.getGlobalTraceAttributes());
            eventGlobals = encoder.write(log.getGlobalEventAttributes());
        }
        Path complete = temp.resolve("complete");
        CRC32 checksum = new CRC32();
        try (DataOutputStream file = output(complete);
             DataOutputStream writer = new DataOutputStream(new CheckedOutputStream(file, checksum))) {
            writer.writeInt(MAGIC);
            writer.writeUTF(digest);
            writer.writeInt(log.getExtensions().size());
            for (XExtension ext : log.getExtensions()) writeString(writer, ext.getUri().toString());
            writer.writeInt(log.getClassifiers().size());
            for (XEventClassifier classifier : log.getClassifiers()) {
                writeString(writer, classifier.name());
                String[] keys = classifier.getDefiningAttributeKeys();
                writer.writeInt(keys.length);
                for (String key : keys) writeString(writer, key);
            }
            writer.writeLong(logRow);
            writer.writeLong(traceGlobals);
            writer.writeLong(eventGlobals);
            writer.writeInt(index.activities.size());
            for (String name : index.activities.keySet()) writeString(writer, name);
            writer.writeInt(index.lifecycles.size());
            for (String name : index.lifecycles.keySet()) writeString(writer, name);
            writer.writeInt(index.encoder.schemas.size());
            for (List<Field> fields : index.encoder.schemas.keySet()) {
                writer.writeInt(fields.size());
                for (Field field : fields) {
                    writeString(writer, field.key);
                    writeString(writer, field.extension);
                    writer.writeByte(field.kind);
                }
            }
            writer.writeInt(index.traces);
            writer.writeLong(index.events);
            writer.writeLong(Files.size(attributes));
            for (Path section : Arrays.asList(traces, events, attributes, strings)) Files.copy(section, writer);
            int crc = (int) checksum.getValue();
            file.writeInt(crc);
            file.writeInt(~crc);
        }
        Files.move(complete, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    private static void writeString(DataOutputStream out, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    static final class TraceEncoder {
        final Encoder encoder;
        final DataOutputStream traceIndex;
        final DataOutputStream eventIndex;
        final Map<String, Integer> activities = new LinkedHashMap<>();
        final Map<String, Integer> lifecycles = new LinkedHashMap<>();
        long events;
        int traces;

        TraceEncoder(Encoder encoder, DataOutputStream traceIndex, DataOutputStream eventIndex) {
            this.encoder = encoder;
            this.traceIndex = traceIndex;
            this.eventIndex = eventIndex;
        }

        void trace(XAttributeMap attrs) throws IOException {
            traceIndex.writeLong(events);
            traceIndex.writeLong(encoder.write(attrs.values()));
            traces = Math.incrementExact(traces);
        }

        void event(XAttributeMap attrs) throws IOException {
            XAttribute name = attrs.get("concept:name"), transition = attrs.get("lifecycle:transition");
            event(encoder.write(attrs.values()), name == null ? null : name.toString(),
                transition == null ? null : transition.toString(), transition instanceof XAttributeLiteral);
        }

        void event(long row, String name, String transition) throws IOException {
            event(row, name, transition, true);
        }

        private void event(long row, String name, String transition, boolean literal) throws IOException {
            eventIndex.writeLong(row);
            eventIndex.writeInt(name == null ? -1 : activities.computeIfAbsent(name, k -> activities.size()));
            // Non-literals still participate in the standard classifier via toString(),
            // but have no lifecycle ordinal. Reserve -1 for a missing attribute.
            int id = transition == null ? -1 : lifecycles.computeIfAbsent(transition, k -> lifecycles.size());
            eventIndex.writeInt(literal || id < 0 ? id : -2 - id);
            events++;
        }

        void write(XTrace trace) throws IOException {
            trace(trace.getAttributes());
            for (XEvent event : trace) event(event.getAttributes());
        }
    }

    private static final class StreamingFactory extends XFactoryNaiveImpl {
        private final TraceEncoder encoder;
        private boolean firstLog = true;

        @Override public XAttributeMap createAttributeMap() { return new AttributesCopy(); }
        @Override public XTrace createTrace() { return createTrace(createAttributeMap()); }
        @Override public XEvent createEvent() { return createEvent(createAttributeMap()); }
        @Override public XAttributeContainer createAttributeContainer(String key, XExtension extension) {
            // OpenXES adds children both to the map and to the collection. Containers expose the map itself.
            return new org.deckfour.xes.model.impl.XAttributeContainerImpl(key, extension) {
                @Override public void addToCollection(XAttribute child) { getAttributes().put(child.getKey(), child); }
            };
        }

        StreamingFactory(TraceEncoder encoder) { this.encoder = encoder; }

        @Override public XLog createLog() {
            TraceEncoder target = firstLog ? encoder : null;
            firstLog = false;
            return new org.deckfour.xes.model.impl.XLogImpl(createAttributeMap()) {
                @Override public boolean add(XTrace trace) {
                    if (target != null) {
                        try {
                            target.write(trace);
                        } catch (IOException error) {
                            throw new UncheckedIOException(error);
                        }
                    }
                    return true;
                }
            };
        }
    }

    private static DataOutputStream output(Path path) throws IOException {
        return new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(path), 128 * 1024));
    }

    private static XLog read(Path file, String digest) throws Exception {
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
            long length = channel.size() - 8;
            if (length < 70) throw new IOException("Truncated packed XES");
            Mapping data = new Mapping(channel, length, 30);
            CRC32 checksum = new CRC32();
            for (ByteBuffer chunk : data.chunks) checksum.update(chunk.duplicate());
            int crc = (int) checksum.getValue();
            ByteBuffer trailer = ByteBuffer.allocate(8);
            channel.position(length);
            while (trailer.hasRemaining()) if (channel.read(trailer) < 0) throw new EOFException();
            if (trailer.getInt(0) != crc || trailer.getInt(4) != ~crc) throw new IOException("Packed XES checksum mismatch");
            return new Reader(data, digest).log;
        }
    }

    static final class Mapping extends InputStream {
        final MappedByteBuffer[] chunks;
        final int shift, mask;
        final long length;
        long position;

        Mapping(FileChannel file, long length, int shift) throws IOException {
            this.length = length;
            this.shift = shift;
            mask = (1 << shift) - 1;
            chunks = new MappedByteBuffer[Math.toIntExact((length + mask) >>> shift)];
            for (int i = 0; i < chunks.length; i++) {
                long start = (long) i << shift;
                chunks[i] = file.map(FileChannel.MapMode.READ_ONLY, start, Math.min(mask + 1, length - start));
            }
        }

        int octet(long p) { return chunks[(int) (p >>> shift)].get((int) p & mask) & 255; }
        int getInt(long p) {
            int offset = (int) p & mask;
            if (offset <= mask - 3) return chunks[(int) (p >>> shift)].getInt(offset);
            return octet(p) << 24 | octet(p+1) << 16 | octet(p+2) << 8 | octet(p+3);
        }
        long getLong(long p) {
            int offset = (int) p & mask;
            if (offset <= mask - 7) return chunks[(int) (p >>> shift)].getLong(offset);
            return ((long) getInt(p) << 32) | (getInt(p+4) & 0xffffffffL);
        }
        @Override public int read() { return position == length ? -1 : octet(position++); }
        String string(long p) {
            byte[] bytes = new byte[getInt(p)];
            p += 4;
            for (int i = 0; i < bytes.length;) {
                ByteBuffer chunk = chunks[(int) (p >>> shift)].duplicate();
                chunk.position((int) p & mask);
                int n = Math.min(chunk.remaining(), bytes.length - i);
                chunk.get(bytes, i, n);
                p += n;
                i += n;
            }
            return new String(bytes, StandardCharsets.UTF_8);
        }
        String nextString() {
            String result = string(position);
            position += 4L + getInt(position);
            return result;
        }
    }

    static String readSha256(Process process, long timeoutMs) throws IOException, InterruptedException {
        try {
            // sha256sum emits one short line. Wait interruptibly before reading its pipe.
            if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS) || process.exitValue() != 0) return null;
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    process.getInputStream(), StandardCharsets.UTF_8))) {
                String line = reader.readLine();
                if (line != null && line.length() >= 66 && isSha256Hex(line.substring(0, 64))
                        && (line.startsWith("  ", 64) || line.startsWith(" *", 64))
                        && reader.readLine() == null) {
                    return line.substring(0, 64);
                }
                return null;
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw interrupted;
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    private static String sha(Path path) throws Exception {
        if (Files.size(path) >= (1 << 20) && path.getFileSystem() == FileSystems.getDefault()) {
            try {
                Process process = new ProcessBuilder("sha256sum", "--", path.toString()).redirectErrorStream(true).start();
                String digest = readSha256(process, 60_000);
                if (digest != null) return digest;
            } catch (IOException | SecurityException unavailable) {
                // Coreutils is optional.
            }
        }
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        try (InputStream input = Files.newInputStream(path)) {
            byte[] chunk = new byte[1 << 20];
            for (int n; (n = input.read(chunk)) != -1;) sha.update(chunk, 0, n);
        }
        return hex(sha.digest());
    }

    private static String hex(byte[] value) {
        StringBuilder text = new StringBuilder(value.length * 2);
        for (byte b : value) {
            text.append(Character.forDigit((b >>> 4) & 15, 16));
            text.append(Character.forDigit(b & 15, 16));
        }
        return text.toString();
    }

    static final class Field {
        final String key;
        final String extension;
        final int kind;

        Field(String key, String extension, int kind) {
            this.key = key;
            this.extension = extension;
            this.kind = kind;
        }

        static Field of(XAttribute attr) throws IOException {

            int kind;
            if (attr instanceof XAttributeList) kind = 6;
            else if (attr instanceof XAttributeContainer) kind = 7;
            else if (attr instanceof XAttributeLiteral) kind = 0;
            else if (attr instanceof XAttributeTimestamp) kind = 1;
            else if (attr instanceof XAttributeDiscrete) kind = 2;
            else if (attr instanceof XAttributeContinuous) kind = 3;
            else if (attr instanceof XAttributeBoolean) kind = 4;
            else if (attr instanceof XAttributeID) kind = 5;
            else throw new IOException("Unsupported attribute type: " + attr.getClass());
            if (attr.hasAttributes() || attr instanceof XAttributeCollection) kind |= 8;
            return new Field(attr.getKey(), attr.getExtension() == null ? "" : attr.getExtension().getUri().toString(), kind);
        }

        @Override public int hashCode() { return (31 * key.hashCode() + extension.hashCode()) * 31 + kind; }
        @Override public boolean equals(Object obj) {
            if (!(obj instanceof Field)) return false;
            Field other = (Field) obj;
            return kind == other.kind && key.equals(other.key) && extension.equals(other.extension);
        }
    }

    static final class Encoder {
        final Map<List<Field>, Integer> schemas = new LinkedHashMap<>();
        final Map<String, Long> commonStrings = new HashMap<>();
        final DataOutputStream rows;
        final DataOutputStream text;
        long offset;
        long stringOffset;

        Encoder(DataOutputStream rows, DataOutputStream text) {
            this.rows = rows;
            this.text = text;
        }

        // A row consists of a schema id and one 64-bit slot per field. For a nested
        // field the slot points to a pair (scalar value, child row offset).
        long write(Collection<XAttribute> attributes) throws IOException {
            List<Field> schema = new ArrayList<>(attributes.size());
            long[] values = new long[attributes.size()];
            int i = 0;
            for (XAttribute attr : attributes) {
                Field field = Field.of(attr);
                schema.add(field);
                long value;
                if (attr instanceof XAttributeCollection) value = 0;
                else if (attr instanceof XAttributeLiteral) value = string(((XAttributeLiteral) attr).getValue());
                else if (attr instanceof XAttributeTimestamp) value = ((XAttributeTimestamp) attr).getValueMillis();
                else if (attr instanceof XAttributeDiscrete) value = ((XAttributeDiscrete) attr).getValue();
                else if (attr instanceof XAttributeContinuous) value = Double.doubleToRawLongBits(((XAttributeContinuous) attr).getValue());
                else if (attr instanceof XAttributeBoolean) value = ((XAttributeBoolean) attr).getValue() ? 1 : 0;
                else value = string(((XAttributeID) attr).getValue().toString());
                if ((field.kind & 8) != 0) {
                    long children = write(attr instanceof XAttributeList
                        ? ((XAttributeList) attr).getCollection() : attr.getAttributes().values());
                    rows.writeLong(value);
                    rows.writeLong(children);
                    value = offset;
                    offset += 16;
                }
                values[i++] = value;
            }
            return row(schema, values);
        }

        long row(List<Field> schema, long[] values) throws IOException {
            long start = offset;
            Integer id = schemas.get(schema);
            if (id == null) {
                id = schemas.size();
                schemas.put(new ArrayList<>(schema), id);
            }
            rows.writeInt(id);
            for (int i = 0; i < schema.size(); i++) rows.writeLong(values[i]);
            offset += 4 + 8L * schema.size();
            return start;
        }

        long string(String value) throws IOException {
            Long cached = commonStrings.get(value);
            if (cached != null) return cached;
            long index = stringOffset;
            byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
            text.writeInt(bytes.length);
            text.write(bytes);
            stringOffset += 4L + bytes.length;
            if (commonStrings.size() < 4096) commonStrings.put(value, index);
            return index;
        }
    }

    private static final class Reader {
        final Mapping data;
        final PackedLog log;
        final XFactory factory = new XFactoryNaiveImpl();
        final Field[][] schemas;
        final XExtension[][] extensions;
        final long traceIndex, eventIndex, attributes, strings, eventCount;
        final int traces;
        final long identity = UUID.randomUUID().getMostSignificantBits();
        final String[] activities, lifecycles;
        final int[] lifecycleOrdinals;

        Reader(Mapping data, String digest) throws Exception {
            this.data = data;
            DataInputStream header = new DataInputStream(data);
            if (header.readInt() != MAGIC || !digest.equals(header.readUTF())) throw new IOException("Packed XES source mismatch");
            log = new PackedLog(this);
            for (int n = header.readInt(); n > 0; n--) log.getExtensions().add(extension(data.nextString()));
            for (int n = header.readInt(); n > 0; n--) {
                String name = data.nextString();
                String[] keys = new String[header.readInt()];
                for (int i = 0; i < keys.length; i++) keys[i] = data.nextString();
                log.getClassifiers().add(new XEventAttributeClassifier(name, keys));
            }
            long logRow = header.readLong(), traceGlobals = header.readLong(), eventGlobals = header.readLong();
            activities = new String[header.readInt()];
            for (int i = 0; i < activities.length; i++) activities[i] = data.nextString();
            lifecycles = new String[header.readInt()];
            lifecycleOrdinals = new int[lifecycles.length];
            for (int i = 0; i < lifecycles.length; i++) {
                lifecycles[i] = data.nextString();
                lifecycleOrdinals[i] = StandardModel.decode(lifecycles[i]).ordinal();
            }
            schemas = new Field[header.readInt()][];
            extensions = new XExtension[schemas.length][];
            for (int i = 0; i < schemas.length; i++) {
                Field[] schema = schemas[i] = new Field[header.readInt()];
                XExtension[] resolved = extensions[i] = new XExtension[schema.length];
                for (int j = 0; j < schema.length; j++) {
                    Field field = schema[j] = new Field(data.nextString(), data.nextString(), header.readUnsignedByte());
                    if (!field.extension.isEmpty()) resolved[j] = extension(field.extension);
                }
            }
            traces = header.readInt();
            eventCount = header.readLong();
            long attributeSize = header.readLong();
            traceIndex = data.position;
            eventIndex = traceIndex + traces * 16L;
            attributes = eventIndex + eventCount * 16L;
            strings = attributes + attributeSize;
            if (traces < 0 || eventCount < 0 || attributeSize < 0 || strings > data.length) throw new IOException("Invalid sections");
            log.logRow = logRow;
            log.traceGlobals = traceGlobals;
            log.eventGlobals = eventGlobals;
            log.traceViews = new AtomicReferenceArray<>(traces);
            log.metadata(log.meta);
        }

        private XExtension extension(String uri) throws IOException {
            XExtension result = XExtensionManager.instance().getByUri(URI.create(uri));
            if (result == null) throw new IOException("Unknown extension " + uri);
            return result;
        }

        XAttribute decode(int schema, int i, long value) {
            Field field = schemas[schema][i];
            String key = field.key;
            XExtension extension = extensions[schema][i];
            long children = -1;
            if ((field.kind & 8) != 0) {
                children = data.getLong(attributes + value + 8);
                value = data.getLong(attributes + value);
            }
            XAttribute result;
            switch (field.kind & 7) {
                case 0: result = factory.createAttributeLiteral(key, data.string(strings + value), extension); break;
                case 1: result = factory.createAttributeTimestamp(key, value, extension); break;
                case 2: result = factory.createAttributeDiscrete(key, value, extension); break;
                case 3: result = factory.createAttributeContinuous(key, Double.longBitsToDouble(value), extension); break;
                case 4: result = factory.createAttributeBoolean(key, value != 0, extension); break;
                case 5: result = factory.createAttributeID(key, XID.parse(data.string(strings + value)), extension); break;
                case 6: result = factory.createAttributeList(key, extension); break;
                case 7: result = factory.createAttributeContainer(key, extension); break;
                default: throw new IllegalStateException();
            }
            if (children >= 0) {
                result.setAttributes(new AttributesCopy());
                for (XAttribute child : new PackedAttributes(this, attributes + children).values()) {
                    result.getAttributes().put(child.getKey(), child);
                    if (result instanceof XAttributeList) ((XAttributeList) result).addToCollection(child);
                }
            }
            return result;
        }
    }

    private static final class PackedLog extends AbstractList<XTrace> implements XLog, PackedLogAccess, RandomAccess {
        final Reader reader;
        final XLog meta = new org.deckfour.xes.model.impl.XLogImpl(new AttributesCopy());
        AtomicReferenceArray<XTrace> traceViews;
        long logRow, traceGlobals, eventGlobals;
        PackedLog(Reader reader) { this.reader = reader; }

        void metadata(XLog target) {
            PackedAttributes attrs = new PackedAttributes(reader, reader.attributes + logRow);
            target.setAttributes(target == meta ? attrs : (XAttributeMap) attrs.clone());
            target.getGlobalTraceAttributes().addAll(new PackedAttributes(reader, reader.attributes + traceGlobals).values());
            target.getGlobalEventAttributes().addAll(new PackedAttributes(reader, reader.attributes + eventGlobals).values());
        }
        @Override public int size() { return reader.traces; }
        @Override public int traceCount() { return size(); }
        @Override public int activityCount() { return reader.activities.length; }
        @Override public String activityName(int id) { return reader.activities[id]; }
        private long traceOffset(int t) {
            if (t < 0 || t >= size()) throw new IndexOutOfBoundsException();
            return reader.traceIndex + 16L * t;
        }
        @Override public int eventCount(int t) {
            long offset = traceOffset(t);
            long end = t + 1 == size() ? reader.eventCount : reader.data.getLong(offset + 16);
            return Math.toIntExact(end - reader.data.getLong(offset));
        }
        private long eventOffset(int t, int e) {
            if (e < 0 || e >= eventCount(t)) throw new IndexOutOfBoundsException();
            return reader.eventIndex + 16L * (reader.data.getLong(traceOffset(t)) + e);
        }
        @Override public int eventActivityId(int t, int e) { return reader.data.getInt(eventOffset(t,e) + 8); }
        @Override public XExtension eventConceptExtension(int t, int e) {
            long row = reader.attributes + reader.data.getLong(eventOffset(t, e));
            int schema = reader.data.getInt(row);
            Field[] fields = reader.schemas[schema];
            for (int i = 0; i < fields.length; i++) {
                if ("concept:name".equals(fields[i].key)) return reader.extensions[schema][i];
            }
            return null;
        }
        @Override public int lifecycleNameCount() { return reader.lifecycles.length; }
        @Override public String lifecycleName(int id) { return reader.lifecycles[id]; }
        @Override public int eventLifecycleNameId(int t, int e) {
            int id = reader.data.getInt(eventOffset(t,e) + 12);
            return id < -1 ? -2 - id : id;
        }
        @Override public int eventLifecycleOrdinal(int t, int e) {
            int id = reader.data.getInt(eventOffset(t,e) + 12);
            return id < 0 ? -1 : reader.lifecycleOrdinals[id];
        }
        @Override public XTrace get(int t) {
            long offset = traceOffset(t);
            // PreprocessedLogCache indexes the original traces by object identity.
            XTrace existing = traceViews.get(t);
            if (existing != null) return existing;
            XTrace trace = new PackedTrace(reader, reader.data.getLong(offset), eventCount(t),
                reader.attributes + reader.data.getLong(offset + 8));
            return traceViews.compareAndSet(t, null, trace) ? trace : traceViews.get(t);
        }
        @Override public XAttributeMap getAttributes() { return meta.getAttributes(); }
        @Override public void setAttributes(XAttributeMap map) { throw new UnsupportedOperationException(); }
        @Override public boolean hasAttributes() { return meta.hasAttributes(); }
        @Override public Set<XExtension> getExtensions() { return meta.getExtensions(); }
        @Override public List<XEventClassifier> getClassifiers() { return meta.getClassifiers(); }
        @Override public List<XAttribute> getGlobalTraceAttributes() { return meta.getGlobalTraceAttributes(); }
        @Override public List<XAttribute> getGlobalEventAttributes() { return meta.getGlobalEventAttributes(); }
        @Override public XLogInfo getInfo(XEventClassifier c) { return meta.getInfo(c); }
        @Override public void setInfo(XEventClassifier c, XLogInfo info) { meta.setInfo(c, info); }
        @Override public Object clone() {
            XLog copy = reader.factory.createLog();
            metadata(copy);
            copy.getExtensions().addAll(getExtensions());
            for (XEventClassifier c : getClassifiers()) {
                copy.getClassifiers().add(PackedView.cloneClassifier(c));
            }
            for (XTrace trace : this) copy.add((XTrace) trace.clone());
            return copy;
        }
        @Override public boolean accept(XVisitor visitor) {
            if (!visitor.precondition()) return false;
            visitor.init(this);
            visitor.visitLogPre(this);
            for (XExtension ext : getExtensions()) ext.accept(visitor, this);
            for (XEventClassifier c : getClassifiers()) c.accept(visitor, this);
            for (XAttribute attr : getAttributes().values()) attr.accept(visitor, this);
            for (XTrace trace : this) trace.accept(visitor, this);
            visitor.visitLogPost(this);
            return true;
        }
    }

    static final class AttributesCopy extends LinkedHashMap<String, XAttribute> implements XAttributeMap {
        @Override public Object clone() {
            AttributesCopy copy = new AttributesCopy();
            forEach((key, attr) -> copy.put(key, (XAttribute) attr.clone()));
            return copy;
        }
    }

    private static final class PackedAttributes extends AbstractMap<String, XAttribute> implements XAttributeMap {
        final Reader reader;
        final long start;
        final int schema;
        PackedAttributes(Reader reader, long start) {
            this.reader = reader;
            this.start = start;
            schema = reader.data.getInt(start);
        }
        XAttribute at(int i) {
            return reader.decode(schema, i, reader.data.getLong(start + 4 + 8L * i));
        }
        @Override public int size() { return reader.schemas[schema].length; }
        @Override public XAttribute get(Object key) {
            Field[] fields = reader.schemas[schema];
            for (int i = 0; i < fields.length; i++) {
                if (!fields[i].key.equals(key)) continue;
                return at(i);
            }
            return null;
        }
        @Override public boolean containsKey(Object key) { return get(key) != null; }
        @Override public Set<Entry<String, XAttribute>> entrySet() {
            return new AbstractSet<Entry<String, XAttribute>>() {
                @Override public int size() { return PackedAttributes.this.size(); }
                @Override public Iterator<Entry<String, XAttribute>> iterator() {
                    return new Iterator<Entry<String, XAttribute>>() {
                        int position;
                        @Override public boolean hasNext() { return position < size(); }
                        @Override public Entry<String, XAttribute> next() {
                            if (!hasNext()) throw new NoSuchElementException();
                            XAttribute attr = at(position++);
                            return new SimpleImmutableEntry<>(attr.getKey(), attr);
                        }
                    };
                }
            };
        }
        @Override public Object clone() {
            AttributesCopy map = new AttributesCopy();
            for (int i = 0; i < size(); i++) {
                XAttribute attr = at(i);
                map.put(attr.getKey(), attr);
            }
            return map;
        }
    }

    private static Set<XExtension> extensions(XAttributeMap map) {
        Set<XExtension> result = new HashSet<>();
        for (XAttribute attr : map.values()) if (attr.getExtension() != null) result.add(attr.getExtension());
        return result;
    }

    private static final class PackedEvent implements XEvent {
        final Reader reader;
        final long index;
        final XAttributeMap attributes;
        XID id;
        PackedEvent(Reader reader, long index, long offset) {
            this.reader = reader;
            this.index = index;
            attributes = new PackedAttributes(reader, offset);
        }
        @Override public XAttributeMap getAttributes() { return attributes; }
        @Override public void setAttributes(XAttributeMap ignored) { throw new UnsupportedOperationException(); }
        @Override public boolean hasAttributes() { return !attributes.isEmpty(); }
        @Override public Set<XExtension> getExtensions() { return extensions(attributes); }
        @Override public XID getID() {
            if (id == null) id = new XID(reader.identity, index);
            return id;
        }
        @Override public int hashCode() { return getID().hashCode(); }
        @Override public boolean equals(Object other) {
            return this == other || (other instanceof XEvent && getID().equals(((XEvent) other).getID()));
        }
        @Override public Object clone() { return reader.factory.createEvent((XAttributeMap) attributes.clone()); }
        @Override public void accept(XVisitor visitor, XTrace trace) {
            visitor.visitEventPre(this, trace);
            for (XAttribute attr : attributes.values()) attr.accept(visitor, this);
            visitor.visitEventPost(this, trace);
        }
    }

    private static final class PackedTrace extends AbstractList<XEvent> implements XTrace, RandomAccess {
        final Reader reader;
        final long start;
        final int count;
        final XAttributeMap attributes;
        PackedTrace(Reader reader, long start, int count, long offset) {
            this.reader = reader;
            this.start = start;
            this.count = count;
            attributes = new PackedAttributes(reader, offset);
        }
        @Override public int size() { return count; }
        @Override public XEvent get(int i) {
            if (i < 0 || i >= size()) throw new IndexOutOfBoundsException();
            long event = start + i;
            return new PackedEvent(reader, event, reader.attributes + reader.data.getLong(reader.eventIndex + 16 * event));
        }
        @Override public XAttributeMap getAttributes() { return attributes; }
        @Override public void setAttributes(XAttributeMap ignored) { throw new UnsupportedOperationException(); }
        @Override public boolean hasAttributes() { return !attributes.isEmpty(); }
        @Override public Set<XExtension> getExtensions() { return extensions(attributes); }
        @Override public int insertOrdered(XEvent ignored) { throw new UnsupportedOperationException(); }
        @Override public Object clone() {
            XTrace copy = reader.factory.createTrace((XAttributeMap) attributes.clone());
            for (XEvent event : this) copy.add((XEvent) event.clone());
            return copy;
        }
        @Override public void accept(XVisitor visitor, XLog log) {
            visitor.visitTracePre(this, log);
            for (XAttribute attr : attributes.values()) attr.accept(visitor, this);
            for (XEvent event : this) event.accept(visitor, this);
            visitor.visitTracePost(this, log);
        }
    }
}
