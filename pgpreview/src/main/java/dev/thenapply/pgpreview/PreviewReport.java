package dev.thenapply.pgpreview;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What a set of new migrations did to the database.
 *
 * <p>A report that comes straight from {@link PgPreview} holds real values. Call {@link
 * Redaction#apply} before it leaves the machine; the comment writer refuses any other report.
 *
 * @param format version of this structure when written as JSON
 * @param failure present when a migration did not finish
 * @param tables net effect on rows, only for tables that changed
 * @param synthetic what happens when the empty tables have invented rows; null when it was not needed
 */
public record PreviewReport(
    int format,
    boolean redacted,
    Environment environment,
    Failure failure,
    List<Migration> migrations,
    List<StatementInfo> statements,
    List<TableChange> tables,
    List<SchemaChange> schema,
    List<SequenceChange> sequences,
    Undo undo,
    Synthetic synthetic,
    CrossCheck check,
    List<RuleResult> rules) {

  public static final int FORMAT = 1;

  /** @param seeded whether the project supplied its own rows besides those in the migrations */
  public record Environment(
      String postgres, String flyway, boolean isolated, int migrationsBefore, long rowsBefore, boolean seeded, long millis) {}

  /** @param line line of the statement in its file, or 0 when unknown */
  public record Failure(String migration, int line, String message) {}

  /** @param inTransaction false for scripts that commit statement by statement */
  public record Migration(String script, String version, String type, boolean inTransaction) {}

  /**
   * @param inconclusive it works on rows, or could lose them, but found none
   * @param sampled locks were read while it ran, so a short one may be missing
   */
  public record StatementInfo(
      int id,
      String migration,
      int line,
      String sql,
      String kind,
      List<LockTaken> locks,
      List<String> rewrites,
      List<String> scans,
      boolean inconclusive,
      boolean sampled) {}

  public record LockTaken(String table, String mode, Blocks blocks) {}

  /** What other sessions cannot do while the lock is held. */
  public enum Blocks { NOTHING, SCHEMA_CHANGES, WRITES, READS_AND_WRITES }

  /**
   * @param explained the journal and the comparison of both states agree on every row
   * @param rows details, possibly fewer than the counts say
   */
  public record TableChange(
      String table, long inserted, long updated, long deleted, boolean explained, List<RowChange> rows) {}

  public enum Operation { INSERTED, UPDATED, DELETED }

  /** Where the data of a row comes from, which decides whether it may be shown. */
  public enum Origin { MIGRATION, SEED, SYNTHETIC }

  /**
   * @param key primary key before the change, or after it for new rows; empty when the table has none
   * @param statements identifiers of the statements that touched the row
   * @param via table whose change reached this one by a foreign key or a trigger; null when direct
   */
  public record RowChange(
      Operation operation, Map<String, String> key, List<CellChange> cells, List<Integer> statements, String via, Origin origin) {
    public Optional<CellChange> cell(String column) {
      return cells.stream().filter(c -> c.column().equals(column)).findFirst();
    }
  }

  /**
   * @param before null both for SQL null and for a new row
   * @param unstable running the migration twice gave two different values
   */
  public record CellChange(
      String column, String type, String before, String after, CellDiff diff, boolean hidden, boolean unstable) {}

  public enum DiffKind { PLAIN, LIST, JSON, TEXT }

  /**
   * @param removed list items or words that disappear
   * @param same how many items or words stay
   */
  public record CellDiff(DiffKind kind, List<String> removed, List<String> added, int same, boolean reordered, List<PathChange> paths) {}

  /** One change inside a JSON document. A null side means that the path did not exist there. */
  public record PathChange(String path, String before, String after) {}

  public enum SchemaAction { ADDED, REMOVED, CHANGED, RENAMED }

  /** @param values rows that lost, gained or changed a value because of this change */
  public record SchemaChange(SchemaAction action, String kind, String name, String before, String after, long values) {}

  public record SequenceChange(String sequence, String before, String after) {}

  public enum UndoStatus { VERIFIED, NOT_POSSIBLE, NOT_CHECKED }

  /** @param script SQL that undoes the migration; removed when the report is redacted */
  public record Undo(UndoStatus status, List<String> reasons, List<String> script) {}

  /** @param filled tables that were empty and got invented rows */
  public record Synthetic(int filled, List<TableChange> tables, Failure failure) {}

  /**
   * @param observed the watched run and the untouched one ended in the same state
   * @param unstable columns whose values differ between two identical runs
   */
  public record CrossCheck(int changes, int explained, boolean observed, List<String> unstable) {}

  /** @param reason text of the exception written in the migration; null when there is none */
  public record RuleResult(String rule, String table, String migration, int line, String detail, String reason) {
    public boolean allowed() {
      return reason != null;
    }
  }

  public Optional<TableChange> table(String name) {
    return tables.stream().filter(t -> t.table().equals(name)).findFirst();
  }

  /** True when some statement worked on rows and found none, so silence proves nothing. */
  public boolean inconclusive() {
    return statements.stream().anyMatch(StatementInfo::inconclusive);
  }

  public List<RuleResult> violations() {
    return rules.stream().filter(r -> !r.allowed()).toList();
  }
}
