package dev.mapframe3d;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.BiConsumer;

/** Server tick only. Hold a single copy per source while viewers check their
 * disks. Slow, absent or failed replies default to an ordinary full push. */
final class PreviewQueue<T> {
    private record Batch<T>(Terrain frame, long ticket, long due, boolean motion, Set<T> recipients) {}
    private final LinkedHashMap<Terrain.Key, Batch<T>> waiting = new LinkedHashMap<>();
    private long nextTicket;
    private int bytes;

    boolean hasRoom() {
        return waiting.size() < 64 && bytes <= (8 << 20) - Terrain.LIMIT;
    }

    boolean contains(Terrain.Key key) { return waiting.containsKey(key); }

    long defer(Terrain frame, long now, T viewer) {
        return defer(frame, now, viewer, false);
    }

    long defer(Terrain frame, long now, T viewer, boolean motion) {
        var batch = waiting.computeIfAbsent(frame.key(), key -> {
            bytes += frame.data().length;
            // A moving board keeps displaying its old view until the full
            // strip arrives. Allow a shorter round trip for its cache checks.
            return new Batch<>(frame, ++nextTicket, now + (motion ? 4 : 12), motion, new LinkedHashSet<>());
        });
        batch.recipients.add(viewer);
        return batch.ticket;
    }

    void cached(T viewer, TerrainPreview.Cached ack) {
        var batch = waiting.get(ack.key());
        if (batch != null && batch.ticket == ack.ticket()) remove(ack.key(), viewer);
    }

    void remove(Terrain.Key key, T viewer) {
        var batch = waiting.get(key);
        if (batch == null || !batch.recipients.remove(viewer) || !batch.recipients.isEmpty()) return;
        waiting.remove(key);
        bytes -= batch.frame.data().length;
    }

    void drain(long now, int budget, BiConsumer<T,Terrain> send) {
        // Match the motion capture rate for small payloads. The byte ceiling
        // still applies across all recipients in the dimension.
        int extra = 16, extraBytes = 1 << 20;
        // Up to 64 entries. Deadlines can differ, so an earlier ordinary
        // preview must not block a due movement or vice versa.
        for (var batches = waiting.values().iterator(); batches.hasNext();) {
            var batch = batches.next();
            if (now < batch.due) continue;
            int length = batch.frame.data().length;
            for (var viewers = batch.recipients.iterator(); viewers.hasNext();) {
                if (batch.motion) {
                    if (extra == 0 || length > extraBytes) break;
                    extra--;
                    extraBytes -= length;
                } else {
                    if (budget == 0) break;
                    budget--;
                }
                send.accept(viewers.next(),batch.frame);
                viewers.remove();
            }
            if (batch.recipients.isEmpty()) {
                batches.remove();
                bytes -= length;
            }
        }
    }
}
