package de.bsi.secvisogram.csafmigrator;

import com.fasterxml.jackson.databind.JsonNode;
import de.bsi.secvisogram.csafmigrator.mapping.FieldMappings;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Plain-JDBC writer for the V1__initial_schema.sql tables. No JPA/Hibernate: this tool runs once
 * and exits, so entity-manager machinery buys nothing but startup time and another dependency to
 * keep in sync with the main app's entity classes.
 *
 * <p>Insert order matters for foreign keys: advisories first, then everything that references
 * advisories, then comments' self-referential answer_to (a second pass, since a comment can
 * reference another comment inserted later in the same batch), then audit_trail_comments last.
 */
public class PostgresWriter {

    private final Connection connection;

    public PostgresWriter(Connection connection) {
        this.connection = connection;
    }

    /** Wipes every target table. Safe because this tool is meant to run against an empty or
     *  scratch Postgres database and reload it fully each time -- see README for why that's
     *  preferable to upsert/ON CONFLICT logic for a one-shot migration. */
    public void truncateAll() throws SQLException {
        try (Statement stmt = connection.createStatement()) {
            stmt.execute("""
                    TRUNCATE TABLE audit_trail_comments,
                                   audit_trail_documents,
                                   audit_trail_workflows,
                                   advisory_versions,
                                   comments,
                                   advisories,
                                   counters
                    CASCADE
                    """);
        }
    }

    /**
     * @param createdAtById earliest audit time per advisory id, see {@link DocumentValidator#advisoryCreatedAt()};
     *                      an advisory without an entry gets the column default (the import time)
     * @param updatedAtById latest audit time per advisory id, see {@link DocumentValidator#advisoryUpdatedAt()};
     *                      an advisory without an entry gets the column default (the import time)
     * @param updatedByById user of that newest audit row, see {@link DocumentValidator#advisoryUpdatedBy()};
     *                      an advisory without an entry gets its owner, as the column is NOT NULL
     */
    public int insertAdvisories(List<JsonNode> docs, Map<String, Instant> createdAtById,
                                Map<String, Instant> updatedAtById, Map<String, String> updatedByById)
            throws SQLException {
        String sql = """
                INSERT INTO advisories
                    (id, workflow_state, owner, csaf, versioning_type, last_major_version, tmp_tracking_id,
                     created_at, updated_at, updated_by)
                VALUES (?, ?, ?, ?, ?, ?, ?, COALESCE(?::timestamptz, now()), COALESCE(?::timestamptz, now()), ?)
                """;
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            int count = 0;
            for (JsonNode doc : docs) {
                ps.setObject(1, uuid(doc));
                ps.setString(2, text(doc, FieldMappings.Advisory.WORKFLOW_STATE));
                String owner = text(doc, FieldMappings.Advisory.OWNER);
                ps.setString(3, owner);
                ps.setString(4, csafText(doc));
                ps.setString(5, text(doc, FieldMappings.Advisory.VERSIONING_TYPE));
                ps.setString(6, text(doc, FieldMappings.Advisory.LAST_MAJOR_VERSION));
                ps.setString(7, text(doc, FieldMappings.Advisory.TMP_TRACKING_ID));
                String id = doc.path(FieldMappings.ID).asText();
                ps.setTimestamp(8, timestampOrNull(createdAtById.get(id)));
                ps.setTimestamp(9, timestampOrNull(updatedAtById.get(id)));
                ps.setString(10, updatedByById.getOrDefault(id, owner));
                ps.addBatch();
                count++;
            }
            ps.executeBatch();
            return count;
        }
    }

    public int insertAdvisoryVersions(List<JsonNode> docs, Map<String, Instant> publishedAt) throws SQLException {
        String sql = """
                INSERT INTO advisory_versions
                    (id, advisory_id, workflow_state, owner, csaf, versioning_type, last_major_version, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, COALESCE(?::timestamptz, now()))
                """;
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            int count = 0;
            for (JsonNode doc : docs) {
                ps.setObject(1, uuid(doc));
                ps.setObject(2, uuidOrNull(text(doc, FieldMappings.Advisory.ADVISORY_REFERENCE)));
                ps.setString(3, text(doc, FieldMappings.Advisory.WORKFLOW_STATE));
                ps.setString(4, text(doc, FieldMappings.Advisory.OWNER));
                ps.setString(5, csafText(doc));
                ps.setString(6, text(doc, FieldMappings.Advisory.VERSIONING_TYPE));
                ps.setString(7, text(doc, FieldMappings.Advisory.LAST_MAJOR_VERSION));
                ps.setTimestamp(8, timestampOrNull(publicationTime(doc, publishedAt)));
                ps.addBatch();
                count++;
            }
            ps.executeBatch();
            return count;
        }
    }

    /**
     * When a version was published, for advisory_versions.created_at. The CouchDB version document has no time
     * of its own, so: the time of the workflow audit row that published this advisory at this tracking version;
     * else the version's own current_release_date; else null (the column then gets the time of the migration).
     */
    private static Instant publicationTime(JsonNode doc, Map<String, Instant> publishedAt) {
        JsonNode tracking = doc.path(FieldMappings.Advisory.CSAF).path("document").path("tracking");
        String advisoryId = text(doc, FieldMappings.Advisory.ADVISORY_REFERENCE);
        Instant audited = publishedAt.get(DocumentValidator.publicationKey(advisoryId, tracking.path("version").asText(null)));
        if (audited != null) {
            return audited;
        }
        String release = tracking.path("current_release_date").asText(null);
        try {
            return release == null || release.isBlank() ? null : Instant.parse(release);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /** Pass 1: insert every comment with answer_to left NULL (a comment may reference another
     *  comment that hasn't been inserted yet). Call {@link #linkCommentAnswers} afterwards. */
    public int insertComments(List<JsonNode> docs, Map<String, Instant> createdAtById) throws SQLException {
        String sql = """
                INSERT INTO comments
                    (id, advisory_id, owner, comment_text, csaf_node_id, field_name, answer_to, created_at)
                VALUES (?, ?, ?, ?, ?, ?, NULL, COALESCE(?::timestamptz, now()))
                """;
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            int count = 0;
            for (JsonNode doc : docs) {
                ps.setObject(1, uuid(doc));
                ps.setObject(2, uuid(doc, FieldMappings.Comment.ADVISORY_ID));
                ps.setString(3, text(doc, FieldMappings.Comment.OWNER));
                ps.setString(4, text(doc, FieldMappings.Comment.TEXT));
                ps.setString(5, text(doc, FieldMappings.Comment.CSAF_NODE_ID));
                ps.setString(6, text(doc, FieldMappings.Comment.FIELD_NAME));
                ps.setTimestamp(7, timestampOrNull(createdAtById.get(doc.path(FieldMappings.ID).asText())));
                ps.addBatch();
                count++;
            }
            ps.executeBatch();
            return count;
        }
    }

    /** Pass 2: wire up answer_to now that every comment row exists. */
    public int linkCommentAnswers(Map<String, String> answerToByCommentId) throws SQLException {
        if (answerToByCommentId.isEmpty()) {
            return 0;
        }
        String sql = "UPDATE comments SET answer_to = ? WHERE id = ?";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            for (Map.Entry<String, String> entry : answerToByCommentId.entrySet()) {
                ps.setObject(1, UUID.fromString(entry.getValue()));
                ps.setObject(2, UUID.fromString(entry.getKey()));
                ps.addBatch();
            }
            ps.executeBatch();
            return answerToByCommentId.size();
        }
    }

    public int insertAuditTrailDocuments(List<JsonNode> docs) throws SQLException {
        String sql = """
                INSERT INTO audit_trail_documents
                    (id, advisory_id, created_at, "user", change_type, diff, old_doc_version, doc_version)
                VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, ?)
                """;
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            int count = 0;
            for (JsonNode doc : docs) {
                ps.setObject(1, uuid(doc));
                ps.setObject(2, uuid(doc, FieldMappings.AdvisoryAuditTrail.ADVISORY_ID));
                ps.setTimestamp(3, timestamp(doc, FieldMappings.AuditTrailCommon.CREATED_AT));
                ps.setString(4, text(doc, FieldMappings.AuditTrailCommon.USER));
                ps.setString(5, text(doc, FieldMappings.AuditTrailCommon.CHANGE_TYPE));
                JsonNode diff = doc.path(FieldMappings.AdvisoryAuditTrail.DIFF);
                ps.setString(6, diff.isMissingNode() || diff.isNull() ? "null" : diff.toString());
                ps.setString(7, text(doc, FieldMappings.AdvisoryAuditTrail.OLD_DOC_VERSION));
                ps.setString(8, text(doc, FieldMappings.AdvisoryAuditTrail.DOC_VERSION));
                ps.addBatch();
                count++;
            }
            ps.executeBatch();
            return count;
        }
    }

    public int insertAuditTrailWorkflows(List<JsonNode> docs) throws SQLException {
        String sql = """
                INSERT INTO audit_trail_workflows
                    (id, advisory_id, created_at, "user", change_type, old_state, new_state, old_doc_version, doc_version)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            int count = 0;
            for (JsonNode doc : docs) {
                ps.setObject(1, uuid(doc));
                ps.setObject(2, uuid(doc, FieldMappings.AdvisoryAuditTrail.ADVISORY_ID));
                ps.setTimestamp(3, timestamp(doc, FieldMappings.AuditTrailCommon.CREATED_AT));
                ps.setString(4, text(doc, FieldMappings.AuditTrailCommon.USER));
                ps.setString(5, text(doc, FieldMappings.AuditTrailCommon.CHANGE_TYPE));
                ps.setString(6, text(doc, FieldMappings.AdvisoryAuditTrail.OLD_WORKFLOW_STATE));
                ps.setString(7, text(doc, FieldMappings.AdvisoryAuditTrail.NEW_WORKFLOW_STATE));
                ps.setString(8, text(doc, FieldMappings.AdvisoryAuditTrail.OLD_DOC_VERSION));
                ps.setString(9, text(doc, FieldMappings.AdvisoryAuditTrail.DOC_VERSION));
                ps.addBatch();
                count++;
            }
            ps.executeBatch();
            return count;
        }
    }

    public int insertAuditTrailComments(List<JsonNode> docs) throws SQLException {
        String sql = """
                INSERT INTO audit_trail_comments
                    (id, comment_id, created_at, "user", change_type, comment_text)
                VALUES (?, ?, ?, ?, ?, ?)
                """;
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            int count = 0;
            for (JsonNode doc : docs) {
                ps.setObject(1, uuid(doc));
                ps.setObject(2, uuid(doc, FieldMappings.CommentAuditTrail.COMMENT_ID));
                ps.setTimestamp(3, timestamp(doc, FieldMappings.AuditTrailCommon.CREATED_AT));
                ps.setString(4, text(doc, FieldMappings.AuditTrailCommon.USER));
                ps.setString(5, text(doc, FieldMappings.AuditTrailCommon.CHANGE_TYPE));
                ps.setString(6, text(doc, FieldMappings.CommentAuditTrail.COMMENT_TEXT));
                ps.addBatch();
                count++;
            }
            ps.executeBatch();
            return count;
        }
    }

    /** Counter docs are the one exception to "_id is a UUID" -- see FieldMappings.Counter. */
    public int insertCounters(List<JsonNode> docs) throws SQLException {
        String sql = "INSERT INTO counters (id, count) VALUES (?, ?)";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            int count = 0;
            for (JsonNode doc : docs) {
                ps.setString(1, doc.path(FieldMappings.ID).asText());
                ps.setLong(2, doc.path(FieldMappings.Counter.COUNT).asLong(0));
                ps.addBatch();
                count++;
            }
            ps.executeBatch();
            return count;
        }
    }

    /**
     * The CSAF document as JSON text, for the {@code csaf} column, the only document column the backend
     * writes. The database sets {@code csaf_jsonb} from it with a trigger and generates tracking_id,
     * document_title, current_release_date and the other list and search columns from that, so none of them
     * is inserted. The key order of the document is kept.
     */
    private static String csafText(JsonNode doc) {
        return doc.path(FieldMappings.Advisory.CSAF).toString();
    }

    // -- field-extraction helpers --------------------------------------------------------------

    private static UUID uuid(JsonNode doc) {
        return UUID.fromString(doc.path(FieldMappings.ID).asText());
    }

    private static UUID uuid(JsonNode doc, String field) {
        return UUID.fromString(text(doc, field));
    }

    private static UUID uuidOrNull(String value) {
        return value == null ? null : UUID.fromString(value);
    }

    private static String text(JsonNode doc, String field) {
        JsonNode value = doc.path(field);
        return value.isMissingNode() || value.isNull() ? null : value.asText();
    }

    private static Timestamp timestampOrNull(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }

    private static Timestamp timestamp(JsonNode doc, String field) {
        String value = text(doc, field);
        return value == null ? null : Timestamp.from(Instant.parse(value));
    }
}
