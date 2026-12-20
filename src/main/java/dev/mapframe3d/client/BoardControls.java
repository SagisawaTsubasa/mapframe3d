package dev.mapframe3d.client;

import dev.mapframe3d.Pan;
import dev.mapframe3d.Scroll;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

enum BoardControls {
    HEIGHT, HORIZONTAL, CENTER;

    // A short input echo is not a server acknowledgement. It cannot change
    // the published area, and expires even when the server rejects the move.
    record Pulse(Pan request, long start) {
        int offset(BlockPos target, long now) {
            long elapsed = now - start;
            if (!request.pos().equals(target) || elapsed < 0 || elapsed >= 500_000_000L) return -1;
            int travel = (int)(elapsed / 50_000_000L);
            return request.arrow() == Pan.Arrow.UP ? 9 - travel : travel;
        }
    }

    record Wheel(BoardControls mode, CustomPacketPayload packet) {
        boolean consumed() { return mode != null; }
    }

    // Keep selection and adjustment mutually exclusive. Ordinary scrolling
    // stays with the hotbar, including while aiming at a board.
    Wheel wheel(BlockPos pos, boolean up, boolean alt, boolean control) {
        if (pos == null || alt == control) return new Wheel(null, null);
        if (alt) {
            var modes = values();
            return new Wheel(modes[Math.floorMod(ordinal() + (up ? 1 : -1), modes.length)], null);
        }
        return new Wheel(this, switch (this) {
            case HEIGHT -> new Scroll(pos, up);
            case HORIZONTAL -> new Pan(pos, up ? Pan.Arrow.UP : Pan.Arrow.DOWN);
            case CENTER -> null;
        });
    }

    Pan.Center use(BlockPos pos) {
        return this == CENTER && pos != null ? new Pan.Center(pos) : null;
    }
}
