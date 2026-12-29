package dev.thenapply.pgpreview;

import dev.thenapply.pgpreview.PreviewReport.Blocks;
import dev.thenapply.pgpreview.PreviewReport.RowChange;
import dev.thenapply.pgpreview.PreviewReport.RuleResult;
import dev.thenapply.pgpreview.PreviewReport.SchemaAction;
import dev.thenapply.pgpreview.PreviewReport.UndoStatus;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What a migration may not do. The set is closed on purpose: a rule that needs a language of its
 * own is easier to write as a test with the JUnit extension.
 *
 * <p>An exception is written in the migration itself, with its reason, and stays visible in the
 * report: {@code -- pgpreview: allow delete on student: duplicated by the old importer}.
 */
public final class Rules {
  public enum Rule {
    /** Rows disappear from the table. */
    DELETE,
    /** Existing rows change. */
    UPDATE,
    /** A table or a column goes away. */
    DROP,
    /** A list, an array or a document loses elements. */
    LIST_LOSS,
    /** PostgreSQL writes the whole table again. */
    REWRITE,
    /** Nobody can read the table until the migration ends. */
    BLOCK_READS,
    /** Nobody can write to the table until the migration ends. */
    BLOCK_WRITES;

    public String text() {
      return name().toLowerCase(Locale.ROOT).replace('_', '-');
    }
  }

  private static final Pattern ALLOW = Pattern.compile("(?im)^\\s*--\\s*pgpreview:\\s*allow\\s+([a-z-]+)(?:\\s+on\\s+([\\w.\"$]+))?\\s*:\\s*(\\S.*?)\\s*$");

  private final Map<Rule, List<String>> tables = new EnumMap<>(Rule.class);
  private Long maxRows;
  private boolean undo;

  private Rules() {}

  public static Rules none() {
    return new Rules();
  }

  /** Forbids something on the tables that match; {@code *} stands for any text. */
  public Rules forbid(Rule rule, String... tablePatterns) {
    tables.computeIfAbsent(rule, r -> new ArrayList<>()).addAll(List.of(tablePatterns));
    return this;
  }

  /** Limits how many rows the new migrations may add, change or delete together. */
  public Rules maxRows(long rows) {
    maxRows = rows;
    return this;
  }

  /** Demands an undo script that was tried and gave the original state back. */
  public Rules requireUndo() {
    undo = true;
    return this;
  }

  public boolean isEmpty() {
    return tables.isEmpty() && maxRows == null && !undo;
  }

  private record Allowed(String migration, String rule, String table, String reason) {}

  /** @param sources text of each new migration by script name, where exceptions are read */
  List<RuleResult> check(PreviewReport r, Map<String, String> sources) {
    List<RuleResult> found = new ArrayList<>();
    for (var t : r.tables()) {
      if (t.deleted() > 0 && covers(Rule.DELETE, t.table())) add(found, r, Rule.DELETE.text(), t.table(), rows(t.rows(), PreviewReport.Operation.DELETED), String.valueOf(t.deleted()));
      if (t.updated() > 0 && covers(Rule.UPDATE, t.table())) add(found, r, Rule.UPDATE.text(), t.table(), rows(t.rows(), PreviewReport.Operation.UPDATED), String.valueOf(t.updated()));
      if (covers(Rule.LIST_LOSS, t.table())) {
        var losing = t.rows().stream().filter(x -> x.cells().stream().anyMatch(Rules::loses)).toList();
        if (!losing.isEmpty()) add(found, r, Rule.LIST_LOSS.text(), t.table(), losing, String.valueOf(losing.size()));
      }
    }
    for (var s : r.schema()) {
      if (s.action() != SchemaAction.REMOVED || !(s.kind().equals("table") || s.kind().equals("column"))) continue;
      String table = s.kind().equals("table") ? s.name() : s.name().substring(0, s.name().lastIndexOf('.'));
      if (covers(Rule.DROP, table)) add(found, r, Rule.DROP.text(), table, List.of(), s.name());
    }
    for (var s : r.statements()) {
      for (String t : s.rewrites()) if (covers(Rule.REWRITE, t)) found.add(new RuleResult(Rule.REWRITE.text(), t, s.migration(), s.line(), s.kind(), null));
      for (var l : s.locks()) {
        if (l.blocks() == Blocks.READS_AND_WRITES && covers(Rule.BLOCK_READS, l.table())) found.add(new RuleResult(Rule.BLOCK_READS.text(), l.table(), s.migration(), s.line(), l.mode(), null));
        if (l.blocks().compareTo(Blocks.WRITES) >= 0 && covers(Rule.BLOCK_WRITES, l.table())) found.add(new RuleResult(Rule.BLOCK_WRITES.text(), l.table(), s.migration(), s.line(), l.mode(), null));
      }
    }
    long rows = r.tables().stream().mapToLong(t -> t.inserted() + t.updated() + t.deleted()).sum();
    if (maxRows != null && rows > maxRows) found.add(new RuleResult("max-rows", null, null, 0, rows + " > " + maxRows, null));
    if (undo && r.failure() == null && r.undo().status() != UndoStatus.VERIFIED) found.add(new RuleResult("undo", null, null, 0, r.undo().reasons().isEmpty() ? "" : r.undo().reasons().get(0), null));

    List<Allowed> allowed = new ArrayList<>();
    sources.forEach((m, text) -> {
      Matcher x = ALLOW.matcher(text);
      while (x.find()) allowed.add(new Allowed(m, x.group(1).toLowerCase(Locale.ROOT), x.group(2) == null ? null : x.group(2).replace("\"", "").replaceFirst("^public\\.", ""), x.group(3)));
    });
    return found.stream().map(f -> allowed.stream()
            .filter(a -> a.rule().equals(f.rule()) && Objects.equals(a.table(), f.table()) && (f.migration() == null || f.migration().equals(a.migration())))
            .findFirst().map(a -> new RuleResult(f.rule(), f.table(), f.migration(), f.line(), f.detail(), a.reason())).orElse(f))
        .distinct().toList();
  }

  private static boolean loses(PreviewReport.CellChange c) {
    return c.diff() != null && switch (c.diff().kind()) {
      case LIST -> !c.diff().removed().isEmpty();
      case JSON -> c.diff().paths().stream().anyMatch(p -> p.after() == null);
      default -> false;
    };
  }

  private static List<RowChange> rows(List<RowChange> rows, PreviewReport.Operation op) {
    return rows.stream().filter(x -> x.operation() == op).toList();
  }

  private static void add(List<RuleResult> out, PreviewReport r, String rule, String table, List<RowChange> rows, String detail) {
    var s = rows.stream().flatMap(x -> x.statements().stream()).findFirst().flatMap(id -> r.statements().stream().filter(x -> x.id() == id).findFirst());
    String only = r.migrations().size() == 1 ? r.migrations().get(0).script() : null;
    out.add(new RuleResult(rule, table, s.map(PreviewReport.StatementInfo::migration).orElse(only), s.map(PreviewReport.StatementInfo::line).orElse(0), detail, null));
  }

  private boolean covers(Rule rule, String table) {
    return tables.getOrDefault(rule, List.of()).stream().anyMatch(p -> table.matches(Pattern.quote(p).replace("*", "\\E.*\\Q")));
  }
}
