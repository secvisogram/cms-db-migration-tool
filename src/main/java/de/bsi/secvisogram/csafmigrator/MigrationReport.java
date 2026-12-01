package de.bsi.secvisogram.csafmigrator;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Tracks per-type source counts vs. inserted counts, and any docs that couldn't be classified
 * or written, so a mismatch is loud rather than a silent partial migration.
 */
public class MigrationReport {

    private final Map<String, Integer> sourceCounts = new LinkedHashMap<>();
    private final Map<String, Integer> insertedCounts = new LinkedHashMap<>();
    private final Map<String, String> errors = new LinkedHashMap<>();
    private boolean aborted;
    private boolean abortedByDuplicates;
    private boolean abortedByMalformed;

    public void recordSource(String type, int count) {
        sourceCounts.put(type, count);
    }

    public void recordInserted(String type, int count) {
        insertedCounts.merge(type, count, Integer::sum);
    }

    public void recordError(String docId, String message) {
        String key = docId;
        for (int n = 2; errors.containsKey(key); n++) {
            key = docId + " #" + n;
        }
        errors.put(key, message);
    }

    /**
     * Marks the run as stopped after the validation pass because of the recorded errors, before any document
     * was written or counted as inserted. The report then says so instead of showing every type as a mismatch.
     *
     * @param duplicateTrackingIds true if duplicate tracking IDs are among the reasons; those cannot be skipped
     * @param malformedDocuments   true if rejected documents are among the reasons; --skip-malformed leaves them out
     */
    public void markAborted(boolean duplicateTrackingIds, boolean malformedDocuments) {
        aborted = true;
        abortedByDuplicates = duplicateTrackingIds;
        abortedByMalformed = malformedDocuments;
    }

    public Map<String, Integer> sourceCounts() {
        return Collections.unmodifiableMap(sourceCounts);
    }

    public Map<String, Integer> insertedCounts() {
        return Collections.unmodifiableMap(insertedCounts);
    }

    /** The rejected documents (id, or id plus a number if repeated) with the reason. */
    public Map<String, String> errors() {
        return Collections.unmodifiableMap(errors);
    }

    public int errorCount() {
        return errors.size();
    }

    public boolean hasErrors() {
        return !errors.isEmpty();
    }

    public boolean hasMismatches() {
        for (Map.Entry<String, Integer> entry : sourceCounts.entrySet()) {
            if (!entry.getValue().equals(insertedCounts.getOrDefault(entry.getKey(), 0))) {
                return true;
            }
        }
        return !errors.isEmpty();
    }

    public void print() {
        System.out.println();
        System.out.println("=== Migration report ===");
        System.out.printf("%-20s %10s %10s%n", "Type", "Source", "Inserted");
        for (String type : sourceCounts.keySet()) {
            int source = sourceCounts.get(type);
            if (aborted) {
                System.out.printf("%-20s %10d %10s%n", type, source, "-");
                continue;
            }
            int inserted = insertedCounts.getOrDefault(type, 0);
            String flag = source == inserted ? "" : "  <-- MISMATCH";
            System.out.printf("%-20s %10d %10d%s%n", type, source, inserted, flag);
        }
        if (!errors.isEmpty()) {
            System.out.println();
            System.out.println("Errors (" + errors.size() + "):");
            errors.forEach((id, message) -> System.out.println("  " + id + ": " + message));
        }
        System.out.println();
        if (aborted) {
            System.out.println("RESULT: aborted after validation, nothing was loaded. The Inserted column is empty for that reason.");
            if (abortedByDuplicates) {
                System.out.println("Duplicate tracking IDs cannot be skipped: resolve them in CouchDB, then run again.");
            }
            if (abortedByMalformed) {
                System.out.println("Fix the documents listed above, or run again with --skip-malformed to leave them out "
                        + "(they are then not migrated). With --dry-run --skip-malformed you see what would be loaded.");
            }
            return;
        }
        System.out.println(hasMismatches()
                ? "RESULT: mismatches found -- do not trust this run, investigate before cutover."
                : "RESULT: all counts match.");
    }
}
