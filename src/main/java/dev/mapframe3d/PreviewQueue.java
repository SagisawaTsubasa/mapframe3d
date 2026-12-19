package dev.mapframe3d;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.BiConsumer;

/** Server tick only. Hold a single copy per source while viewers check their
 * disks. Slow, absent or failed replies default to an ordinary full push. */
final class PreviewQueue<T> {
    private record Batch<T>(Terrain frame, long ticket, long due, Set<T> recipients) {}
    private final LinkedHashMap<Terrain.Key, Batch<T>> waiting = new LinkedHashMap<>();
    private long nextTicket;
    private int bytes;

    boolean hasRoom() {
        return waiting.size() < 64 && bytes <= (8 << 20) - Terrain.LIMIT;
    }

    boolean contains(Terrain.Key key) { return waiting.containsKey(key); }

    long defer(Terrain frame, long now, T viewer) {
        var batch = waiting.computeIfAbsent(frame.key(), key -> {
            bytes += frame.data().length;
            return new Batch<>(frame, ++nextTicket, now + 12, new LinkedHashSet<>());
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
        while (budget-- > 0 && !waiting.isEmpty()) {
            var batch = waiting.firstEntry().getValue();
            if (now < batch.due) break;
            T viewer = batch.recipients.iterator().next();
            send.accept(viewer, batch.frame);
            remove(batch.frame.key(), viewer);
        }
    }
}
