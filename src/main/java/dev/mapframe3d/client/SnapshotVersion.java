package dev.mapframe3d.client;

import java.io.DataInput;
import java.io.DataOutput;
import java.io.IOException;
import java.util.Properties;

/** All cache families carry their producer and the last incompatible release.
 * Invalidations are lazy: a reader rejects the header before inflating the body,
 * and only that entry will be replaced after a successful rebuild. */
record SnapshotVersion(String writer, String epoch) {
    static final SnapshotVersion CURRENT = current();

    private static SnapshotVersion current() {
        var metadata = new Properties();
        try (var in = SnapshotVersion.class.getResourceAsStream("/mapframe3d-cache.properties")) {
            metadata.load(in);
            return new SnapshotVersion(metadata.getProperty("writer"), metadata.getProperty("epoch"));
        } catch (IOException failure) {
            throw new ExceptionInInitializerError(failure);
        }
    }

    void write(DataOutput out, int format) throws IOException {
        out.writeInt(format);
        out.writeUTF(writer);
        out.writeUTF(epoch);
    }

    boolean accepts(DataInput in, int format) throws IOException {
        return in.readInt() == format && !in.readUTF().isBlank() && epoch.equals(in.readUTF());
    }
}
