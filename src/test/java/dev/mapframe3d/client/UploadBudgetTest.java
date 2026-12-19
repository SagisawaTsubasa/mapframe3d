package dev.mapframe3d.client;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class UploadBudgetTest {
    @Test void multipleLayersAndPagesShareTheFrameLimitAndContinueAtExactOffsets() {
        try (var budget = new UploadBudget()) {
            int pitch = 3912 * 4;
            int page = 4096 * pitch;
            int layer = 1_645_000 * 4 * 52;
            int frames = 0;
            while (page > 0 || layer > 0) {
                budget.beginFrame();
                int rows = budget.take(page, pitch);
                int vertices = budget.take(layer, 1);
                assertEquals(0, rows % pitch);
                assertTrue(rows + vertices > 0 && rows + vertices <= UploadBudget.LIMIT);
                assertEquals(0, budget.take(UploadBudget.LIMIT, 1) + rows + vertices - UploadBudget.LIMIT);
                page -= rows;
                layer -= vertices;
                frames++;
            }
            assertEquals(0, page);
            assertEquals(0, layer);
            assertTrue(frames > 1);
        }
    }
}
