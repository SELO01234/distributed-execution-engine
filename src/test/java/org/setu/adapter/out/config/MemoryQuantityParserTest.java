package org.setu.adapter.out.config;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class MemoryQuantityParserTest {

    @Test
    void parsesAPlainByteCount() {
        assertEquals(512L, MemoryQuantityParser.parseBytes("512"));
    }

    @Test
    void parsesKibibytes() {
        assertEquals(1024L, MemoryQuantityParser.parseBytes("1Ki"));
    }

    @Test
    void parsesMebibytes() {
        assertEquals(512L * 1024 * 1024, MemoryQuantityParser.parseBytes("512Mi"));
    }

    @Test
    void parsesGibibytes() {
        assertEquals(2L * 1024 * 1024 * 1024, MemoryQuantityParser.parseBytes("2Gi"));
    }

    @Test
    void parsesTebibytes() {
        assertEquals(1024L * 1024 * 1024 * 1024, MemoryQuantityParser.parseBytes("1Ti"));
    }

    @Test
    void rejectsNull() {
        assertThrows(WorkerCatalogException.class, () -> MemoryQuantityParser.parseBytes(null));
    }

    @Test
    void rejectsBlank() {
        assertThrows(WorkerCatalogException.class, () -> MemoryQuantityParser.parseBytes("   "));
    }

    @Test
    void rejectsNegativeQuantities() {
        assertThrows(WorkerCatalogException.class, () -> MemoryQuantityParser.parseBytes("-512Mi"));
    }

    @Test
    void rejectsGarbageInput() {
        assertThrows(WorkerCatalogException.class, () -> MemoryQuantityParser.parseBytes("banana"));
    }

    @Test
    void rejectsDecimalSuffixes() {
        // Deliberately not accepted: Kubernetes-style binary (Ki/Mi/Gi/Ti) and
        // decimal (K/M/G) units are distinct, and silently accepting decimal
        // suffixes here would invite the exact ambiguity this format avoids.
        assertThrows(WorkerCatalogException.class, () -> MemoryQuantityParser.parseBytes("512M"));
        assertThrows(WorkerCatalogException.class, () -> MemoryQuantityParser.parseBytes("1G"));
    }

    @Test
    void rejectsAMagnitudeTooLargeToFitInALong() {
        assertThrows(WorkerCatalogException.class,
                () -> MemoryQuantityParser.parseBytes("99999999999999999999"));
    }

    @Test
    void rejectsAMagnitudeThatOverflowsOnceMultipliedByAUnit() {
        assertThrows(WorkerCatalogException.class,
                () -> MemoryQuantityParser.parseBytes("99999999999999999Ti"));
    }
}
