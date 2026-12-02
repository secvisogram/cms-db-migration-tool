package de.bsi.secvisogram.csafmigrator;

import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class MigrationConfigTest {

    private static final String[] DRY_RUN = {
            "--dry-run", "--couchdb-url=http://c:5984/db", "--couchdb-user=u", "--couchdb-password=p"};

    private static String[] withArg(String arg) {
        String[] argv = Arrays.copyOf(DRY_RUN, DRY_RUN.length + 1);
        argv[DRY_RUN.length] = arg;
        return argv;
    }

    @Test
    void pageSizeDefaultsTo500() {
        assertEquals(500, MigrationConfig.parse(DRY_RUN).pageSize);
    }

    @Test
    void pageSizeCanBeSet() {
        assertEquals(50, MigrationConfig.parse(withArg("--page-size=50")).pageSize);
    }

    @Test
    void anEmptyArgumentIsIgnored() {
        // An unset optional compose variable is passed on as an empty argument.
        assertEquals(500, MigrationConfig.parse(withArg("")).pageSize);
        assertEquals(true, MigrationConfig.parse(withArg("--skip-malformed")).skipMalformed);
        assertEquals(false, MigrationConfig.parse(withArg("")).skipMalformed);
    }

    @Test
    void severalOptionsInOneArgumentAreSplit() {
        // Compose passes CSAF_MIGRATOR_OPTIONS as a single argument.
        MigrationConfig config = MigrationConfig.parse(withArg("--skip-malformed --page-size=100"));
        assertEquals(true, config.skipMalformed);
        assertEquals(100, config.pageSize);
        // whitespace inside a value is kept
        String[] argv = {"--dry-run", "--couchdb-url=http://c:5984/db", "--couchdb-user=u", "--couchdb-password=a b"};
        assertEquals("a b", MigrationConfig.parse(argv).couchdbPassword);
    }

    @Test
    void progressLinesCanBeSwitchedOff() {
        assertEquals(false, MigrationConfig.parse(DRY_RUN).quiet);
        assertEquals(true, MigrationConfig.parse(withArg("--quiet")).quiet);
    }

    @Test
    void rejectsInvalidPageSize() {
        assertThrows(IllegalArgumentException.class, () -> MigrationConfig.parse(withArg("--page-size=0")));
        assertThrows(IllegalArgumentException.class, () -> MigrationConfig.parse(withArg("--page-size=-5")));
        assertThrows(IllegalArgumentException.class, () -> MigrationConfig.parse(withArg("--page-size=abc")));
    }
}
