package dev.thenapply.pgpreview.junit;

import dev.thenapply.pgpreview.PreviewReport;
import dev.thenapply.pgpreview.PreviewReport.Blocks;
import dev.thenapply.pgpreview.PreviewReport.CellChange;
import dev.thenapply.pgpreview.PreviewReport.Operation;
import dev.thenapply.pgpreview.PreviewReport.RowChange;
import dev.thenapply.pgpreview.PreviewReport.StatementInfo;
import dev.thenapply.pgpreview.PreviewReport.TableChange;
import dev.thenapply.pgpreview.PreviewReport.UndoStatus;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.opentest4j.AssertionFailedError;

/**
 * Checks on a report.
 *
 * <pre>{@code
 * assertThat(report).onlyChanges("course").undoVerified();
 * assertThat(report).table("course").updated(2).row(12).column("topics").removed("Testing");
 * }</pre>
 */
public final class PreviewAssert {
  private final PreviewReport report;

  private PreviewAssert(PreviewReport report) {
    this.report = report;
  }

  /** Fails at once if the migration did not finish; to expect that, use {@link #assertFails}. */
  public static PreviewAssert assertThat(PreviewReport report) {
    if (report.failure() != null) throw new AssertionFailedError("The migration fails: " + report.failure().message() + where(report.failure().line()));
    return new PreviewAssert(report);
  }

  /** The migration must fail with a message that contains this text. */
  public static void assertFails(PreviewReport report, String text) {
    if (report.failure() == null) throw new AssertionFailedError("The migration was expected to fail, and it works");
    if (!report.failure().message().contains(text)) throw new AssertionFailedError("Another failure was expected", text, report.failure().message());
  }

  /** Rows may change in these tables and in no other. */
  public PreviewAssert onlyChanges(String... tables) {
    Set<String> extra = new TreeSet<>(report.tables().stream().map(TableChange::table).toList());
    Stream.of(tables).forEach(extra::remove);
    if (!extra.isEmpty()) throw new AssertionFailedError("Rows also change in " + String.join(", ", extra));
    return this;
  }

  /** Every statement that works on rows found some, so the other checks mean something. */
  public PreviewAssert conclusive() {
    var silent = report.statements().stream().filter(StatementInfo::inconclusive).toList();
    if (!silent.isEmpty()) {
      throw new AssertionFailedError("These statements found no rows to work on; add some with @PgPreviewConfig(seed = ...):" + list(silent));
    }
    return this;
  }

  /** The undo script was tried on a copy and gave the original state back. */
  public PreviewAssert undoVerified() {
    if (report.undo().status() != UndoStatus.VERIFIED) throw new AssertionFailedError("It could not be undone: " + String.join("; ", report.undo().reasons()));
    return this;
  }

  public PreviewAssert noRewrites() {
    var s = report.statements().stream().filter(x -> !x.rewrites().isEmpty()).toList();
    if (!s.isEmpty()) throw new AssertionFailedError("PostgreSQL rewrites " + s.stream().flatMap(x -> x.rewrites().stream()).distinct().collect(Collectors.joining(", ")) + ":" + list(s));
    return this;
  }

  /** No statement keeps other sessions from reading a table that already existed. */
  public PreviewAssert neverBlocksReads() {
    return blocksLess(Blocks.READS_AND_WRITES);
  }

  /** No statement keeps other sessions from writing to a table that already existed. */
  public PreviewAssert neverBlocksWrites() {
    return blocksLess(Blocks.WRITES);
  }

  private PreviewAssert blocksLess(Blocks limit) {
    var s = report.statements().stream().filter(x -> x.locks().stream().anyMatch(l -> l.blocks().compareTo(limit) >= 0)).toList();
    if (!s.isEmpty()) throw new AssertionFailedError("Other sessions are blocked by:" + list(s));
    return this;
  }

  /** Checks on one table. One that did not change has zero of everything. */
  public TableAssert table(String name) {
    return new TableAssert(report.table(name).orElse(new TableChange(name, 0, 0, 0, true, List.of())));
  }

  private static String list(List<StatementInfo> statements) {
    return statements.stream().map(s -> "\n  " + s.migration() + where(s.line()) + ": " + s.sql()).collect(Collectors.joining());
  }

  private static String where(int line) {
    return line == 0 ? "" : ", line " + line;
  }

  public static final class TableAssert {
    private final TableChange table;

    private TableAssert(TableChange table) {
      this.table = table;
    }

    public TableAssert inserted(long rows) {
      return count("added", rows, table.inserted());
    }

    public TableAssert updated(long rows) {
      return count("changed", rows, table.updated());
    }

    public TableAssert deleted(long rows) {
      return count("deleted", rows, table.deleted());
    }

    public TableAssert unchanged() {
      return inserted(0).updated(0).deleted(0);
    }

    private TableAssert count(String what, long expected, long actual) {
      if (expected != actual) throw new AssertionFailedError("Rows " + what + " in " + table.table(), expected, actual);
      return this;
    }

    /** The changed row with this primary key; for a compound one, its values in order. */
    public RowAssert row(Object... key) {
      List<String> want = Stream.of(key).map(String::valueOf).toList();
      return new RowAssert(table.table(), table.rows().stream().filter(r -> List.copyOf(r.key().values()).equals(want)).findFirst()
          .orElseThrow(() -> new AssertionFailedError("Row " + want + " of " + table.table() + " does not change. These do: "
              + table.rows().stream().limit(20).map(r -> r.key().values().toString()).collect(Collectors.joining(", ")))));
    }
  }

  public static final class RowAssert {
    private final String table;
    private final RowChange row;

    private RowAssert(String table, RowChange row) {
      this.table = table;
      this.row = row;
    }

    public RowAssert is(Operation operation) {
      if (row.operation() != operation) throw new AssertionFailedError("Row " + row.key() + " of " + table, operation, row.operation());
      return this;
    }

    /** Only these columns of the row change. */
    public RowAssert onlyChanges(String... columns) {
      Set<String> want = new TreeSet<>(List.of(columns));
      Set<String> have = new TreeSet<>(row.cells().stream().map(CellChange::column).toList());
      if (!want.equals(have)) throw new AssertionFailedError("Columns that change in row " + row.key() + " of " + table, want, have);
      return this;
    }

    public CellAssert column(String name) {
      return new CellAssert(this, table + "." + name, row.cell(name).orElseThrow(() -> new AssertionFailedError("Column " + name + " does not change in row " + row.key() + " of " + table)));
    }
  }

  public static final class CellAssert {
    private final RowAssert row;
    private final String name;
    private final CellChange cell;

    private CellAssert(RowAssert row, String name, CellChange cell) {
      this.row = row;
      this.name = name;
      this.cell = cell;
    }

    public CellAssert from(Object value) {
      return same("Value of " + name + " before", text(value), cell.before());
    }

    public CellAssert to(Object value) {
      return same("Value of " + name + " after", text(value), cell.after());
    }

    /** Exactly these items leave the list, the array or the text. */
    public CellAssert removed(String... items) {
      return same("What " + name + " loses", List.of(items), cell.diff() == null ? List.of() : cell.diff().removed());
    }

    /** Exactly these items join the list, the array or the text. */
    public CellAssert added(String... items) {
      return same("What " + name + " gains", List.of(items), cell.diff() == null ? List.of() : cell.diff().added());
    }

    /** Change at a JSON path such as "/limits/seats"; a null side means that it did not exist there. */
    public CellAssert path(String path, String before, String after) {
      var p = cell.diff() == null ? null : cell.diff().paths().stream().filter(x -> x.path().equals(path)).findFirst().orElse(null);
      if (p == null) throw new AssertionFailedError(name + " does not change at " + path);
      same("Value of " + name + path + " before", before, p.before());
      return same("Value of " + name + path + " after", after, p.after());
    }

    public CellAssert column(String other) {
      return row.column(other);
    }

    private CellAssert same(String what, Object expected, Object actual) {
      if (!Objects.equals(expected, actual)) throw new AssertionFailedError(what, expected, actual);
      return this;
    }

    private static String text(Object v) {
      return v == null ? null : v.toString();
    }
  }
}
