package de.bsi.secvisogram.csafmigrator;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class MigrationReportTest {

    private static String printed(MigrationReport report) {
        PrintStream original = System.out;
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        System.setOut(new PrintStream(bytes, true, StandardCharsets.UTF_8));
        try {
            report.print();
        } finally {
            System.setOut(original);
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }

    @Test
    void abortedByMalformedDocumentsExplainsAndHintsAtSkipMalformed() {
        MigrationReport report = new MigrationReport();
        report.recordSource("Advisory", 3);
        report.recordError("a1", "something is wrong");
        report.markAborted(false, true);

        String out = printed(report);
        assertFalse(out.contains("MISMATCH"));
        assertTrue(out.contains("aborted after validation, nothing was loaded"));
        assertTrue(out.contains("--skip-malformed"));
        assertFalse(out.contains("Duplicate tracking IDs"));
    }

    @Test
    void abortedByDuplicatesOnlyDoesNotSuggestSkipMalformed() {
        MigrationReport report = new MigrationReport();
        report.recordSource("Advisory", 2);
        report.recordError("a1", "duplicate tracking id 'X'");
        report.markAborted(true, false);

        String out = printed(report);
        assertTrue(out.contains("Duplicate tracking IDs cannot be skipped"));
        assertFalse(out.contains("--skip-malformed"));
    }

    @Test
    void finishedRunStillFlagsMismatches() {
        MigrationReport report = new MigrationReport();
        report.recordSource("Advisory", 3);
        report.recordInserted("Advisory", 2);

        String out = printed(report);
        assertTrue(out.contains("<-- MISMATCH"));
        assertTrue(out.contains("mismatches found"));
    }
}
