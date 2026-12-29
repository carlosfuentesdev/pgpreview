package dev.thenapply.pgpreview.report;

import dev.thenapply.pgpreview.PreviewReport;
import dev.thenapply.pgpreview.PreviewReport.Blocks;
import dev.thenapply.pgpreview.PreviewReport.CellChange;
import dev.thenapply.pgpreview.PreviewReport.DiffKind;
import dev.thenapply.pgpreview.PreviewReport.Operation;
import dev.thenapply.pgpreview.PreviewReport.RowChange;
import dev.thenapply.pgpreview.PreviewReport.RuleResult;
import dev.thenapply.pgpreview.PreviewReport.SchemaAction;
import dev.thenapply.pgpreview.PreviewReport.SchemaChange;
import dev.thenapply.pgpreview.PreviewReport.StatementInfo;
import dev.thenapply.pgpreview.PreviewReport.TableChange;
import dev.thenapply.pgpreview.PreviewReport.UndoStatus;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * Writes the report as GitHub Markdown.
 *
 * <p>Everything that comes from the database or the migrations goes through {@link Escape}: the
 * author of a pull request chooses those texts. What breaks a rule or loses data goes first.
 */
public final class Markdown {
  private static final int VALUE = 160;
  private static final int CARDS = 8;
  private static final int CELLS = 6;
  private static final int LISTED = 20;

  private final PreviewReport r;
  private final Texts t;
  private final int limit;

  private Markdown(PreviewReport r, Texts t, int limit) {
    this.r = r;
    this.t = t;
    this.limit = limit;
  }

  /**
   * @param limit most characters to return; sections that do not fit are replaced by a note
   * @throws IllegalArgumentException when the report has not been redacted
   */
  public static String render(PreviewReport report, String language, int limit) {
    if (!report.redacted()) throw new IllegalArgumentException("Redact the report before writing it");
    return new Markdown(report, Texts.of(language), limit).write();
  }

  private String write() {
    StringBuilder out = new StringBuilder();
    out.append("### pgpreview · ").append(t.f("migrations", r.migrations().size() + (r.failure() != null && !ran(r.failure().migration()) ? 1 : 0))).append(warnings()).append("\n\n");
    String foot = footer();
    List<String> parts = new ArrayList<>();
    if (r.failure() != null) {
      parts.add(failure());
    } else {
      parts.add(summary());
    }
    parts.add(rules());
    if (r.failure() == null) {
      parts.add(losses());
      parts.addAll(cards());
      parts.add(silence());
      parts.add(deleted());
      parts.add(inserted());
      parts.add(schemaAndLocks());
      parts.add(undo());
    }
    boolean cut = false;
    for (String p : parts) {
      if (p.isEmpty()) continue;
      if (out.length() + p.length() + foot.length() + 200 > limit) {
        cut = true;
        continue;
      }
      out.append(p).append("\n\n");
    }
    if (cut) out.append(t.s("cut")).append("\n\n");
    return out.append(foot).append('\n').toString();
  }

  private boolean ran(String script) {
    return r.migrations().stream().anyMatch(m -> Objects.equals(m.script(), script));
  }

  private String warnings() {
    int n = r.violations().size() + (int) r.tables().stream().filter(this::loses).count()
        + (int) r.schema().stream().filter(c -> c.action() == SchemaAction.REMOVED && c.values() > 0).count();
    return n == 0 || r.failure() != null ? "" : " · " + t.f("warnings", n);
  }

  private boolean loses(TableChange c) {
    return c.deleted() > 0 || c.rows().stream().anyMatch(x -> !lost(x).isEmpty());
  }

  // ---- sections --------------------------------------------------------------------------------

  private String failure() {
    var f = r.failure();
    return "**⛔ " + t.f("failed", f.migration() == null ? t.s("migration") : Escape.code(f.migration())) + "**" + at(f.line()) + "\n\n> " + Escape.text(cap(f.message(), 400))
        + "\n\n" + t.s("failedNote");
  }

  private String summary() {
    StringBuilder b = new StringBuilder();
    String names = r.migrations().stream().limit(5).map(m -> Escape.code(m.script())).collect(Collectors.joining(", "));
    if (r.migrations().size() > 5) names += " " + t.f("more", r.migrations().size() - 5);
    b.append("**").append(names).append("** ");
    if (r.tables().isEmpty()) {
      b.append(r.inconclusive() ? t.s("noRowsSeen") : t.s("noRows"));
      return b.toString();
    }
    b.append(t.f("rowsChanged", total(TableChange::inserted) + total(TableChange::updated) + total(TableChange::deleted))).append("\n\n");
    b.append("| ").append(t.s("table")).append(" | ").append(t.s("added")).append(" | ").append(t.s("changed")).append(" | ").append(t.s("removed")).append(" |\n|---|---:|---:|---:|");
    for (var c : r.tables().stream().limit(LISTED).toList()) {
      String via = c.rows().stream().map(RowChange::via).filter(Objects::nonNull).findFirst().map(v -> " " + t.f("via", Escape.code(v))).orElse("");
      boolean all = !via.isEmpty() && c.rows().stream().allMatch(x -> x.via() != null);
      b.append("\n| ").append(Escape.code(c.table())).append(all ? via : "").append(" | ").append(c.inserted()).append(" | ").append(c.updated()).append(" | ").append(c.deleted()).append(" |");
    }
    if (r.tables().size() > LISTED) b.append("\n| ").append(t.f("moreTables", r.tables().size() - LISTED)).append(" | | | |");
    return b.toString();
  }

  private String rules() {
    StringBuilder b = new StringBuilder();
    for (RuleResult x : r.rules().stream().sorted(Comparator.comparing(RuleResult::allowed)).limit(LISTED).toList()) {
      if (b.length() > 0) b.append("\n\n");
      String on = x.table() == null ? "" : " " + Escape.code(x.table());
      if (x.allowed()) {
        b.append("**✓ ").append(t.s("allowed")).append(on).append(" · ").append(Escape.code(x.rule())).append("**").append(at(x.line())).append("  \n")
            .append(t.s("reason")).append(": ").append(Escape.text(cap(x.reason(), 200)));
      } else {
        b.append("**⛔ ").append(t.s("broken")).append(on).append(" · ").append(t.s("rule." + x.rule())).append("**").append(at(x.line()));
        if (!x.detail().isEmpty()) b.append(" · ").append(Escape.text(cap(t.reason(x.detail()), 100)));
        b.append("  \n").append(t.s("howToAllow")).append(" ").append(Escape.code("-- pgpreview: allow " + x.rule() + (x.table() == null ? "" : " on " + x.table()) + ": " + t.s("why")));
      }
    }
    return b.toString();
  }

  private String losses() {
    StringBuilder b = new StringBuilder();
    for (SchemaChange c : r.schema()) {
      if (c.action() != SchemaAction.REMOVED || c.values() == 0) continue;
      if (b.length() > 0) b.append("\n\n");
      b.append("**⚠ ").append(t.f(c.kind().equals("table") ? "lostTable" : "lostColumn", Escape.code(c.name()), c.values())).append("**");
    }
    for (SchemaChange c : r.schema()) {
      if (c.action() != SchemaAction.CHANGED || c.values() == 0) continue;
      if (b.length() > 0) b.append("\n\n");
      b.append("**⚠ ").append(t.f("alteredValues", Escape.code(c.name()), c.values())).append("** ").append(Escape.code(c.before())).append(" → ").append(Escape.code(c.after()));
    }
    return b.toString();
  }

  /** What disappears from inside a value, or a value that becomes null. */
  private static List<CellChange> lost(RowChange x) {
    if (x.operation() != Operation.UPDATED) return List.of();
    return x.cells().stream().filter(c -> c.before() != null && c.after() == null
        || c.diff() != null && c.diff().kind() == DiffKind.LIST && !c.diff().removed().isEmpty()
        || c.diff() != null && c.diff().kind() == DiffKind.JSON && c.diff().paths().stream().anyMatch(p -> p.after() == null)).toList();
  }

  private List<String> cards() {
    record Item(TableChange table, RowChange row, boolean loses) {}
    List<Item> all = new ArrayList<>();
    for (var c : r.tables()) for (var x : c.rows()) if (x.operation() == Operation.UPDATED) all.add(new Item(c, x, !lost(x).isEmpty()));
    all.sort(Comparator.comparing(x -> !x.loses()));
    List<String> out = new ArrayList<>();
    for (Item i : all.stream().limit(CARDS).toList()) out.add(card(i.table(), i.row(), i.loses()));
    long shown = Math.min(all.size(), CARDS);
    long left = total(TableChange::updated) - shown;
    if (left > 0) {
      StringBuilder b = new StringBuilder("<details><summary>").append(t.f("moreUpdated", left)).append("</summary>\n\n| ")
          .append(t.s("table")).append(" | ").append(t.s("key")).append(" | ").append(t.s("columns")).append(" |\n|---|---|---|");
      for (Item i : all.stream().skip(CARDS).limit(100).toList()) {
        b.append("\n| ").append(Escape.code(i.table().table())).append(" | ").append(key(i.row())).append(" | ")
            .append(i.row().cells().stream().limit(CELLS).map(c -> Escape.code(c.column()) + ": " + value(c.before(), 40) + " → " + value(c.after(), 40)).collect(Collectors.joining("<br>"))).append(" |");
      }
      if (left > 100) b.append("\n\n").append(t.f("notListed", left - 100));
      out.add(b.append("\n\n</details>").toString());
    }
    return out;
  }

  private String card(TableChange table, RowChange x, boolean loses) {
    StringBuilder b = new StringBuilder("**").append(loses ? "⚠ " : "").append(Escape.code(table.table())).append(" · ").append(key(x));
    List<CellChange> cells = x.cells();
    if (cells.size() == 1) b.append(" · ").append(Escape.code(cells.get(0).column()));
    if (loses) {
      var d = lost(x).get(0).diff();
      b.append(": ").append(d != null && d.kind() == DiffKind.LIST ? t.f("itemsLost", d.removed().size()) : t.s("valueLost"));
    }
    b.append("**").append(from(x)).append("\n");
    for (CellChange c : cells.stream().limit(CELLS).toList()) {
      if (cells.size() > 1) b.append("\n").append(Escape.code(c.column())).append(":\n");
      b.append("\n").append(cell(c)).append("\n");
    }
    if (cells.size() > CELLS) b.append("\n").append(t.f("moreColumns", cells.size() - CELLS)).append("\n");
    return b.toString().stripTrailing();
  }

  private String cell(CellChange c) {
    if (c.hidden()) return t.s("hidden") + (c.after() == null ? " · " + t.s("becomesNull") : "");
    StringBuilder b = new StringBuilder();
    var d = c.diff();
    if (d != null && (d.kind() == DiffKind.LIST || d.kind() == DiffKind.TEXT)) {
      b.append("| | |\n|---|---|");
      if (!d.removed().isEmpty()) b.append("\n| ").append(t.s("gone")).append(" | ").append(items(d.removed())).append(" |");
      if (!d.added().isEmpty()) b.append("\n| ").append(t.s("new")).append(" | ").append(items(d.added())).append(" |");
      if (d.reordered()) b.append("\n| ").append(t.s("order")).append(" | ").append(t.s("reordered")).append(" |");
      b.append("\n| ").append(t.s("same")).append(" | ").append(t.f(d.kind() == DiffKind.LIST ? "items" : "words", d.same())).append(" |");
    } else if (d != null && d.kind() == DiffKind.JSON && !d.paths().isEmpty()) {
      b.append("| ").append(t.s("path")).append(" | ").append(t.s("before")).append(" | ").append(t.s("after")).append(" |\n|---|---|---|");
      for (var p : d.paths().stream().limit(LISTED).toList()) {
        b.append("\n| ").append(Escape.code(p.path())).append(" | ").append(p.before() == null ? "–" : value(p.before(), VALUE)).append(" | ").append(p.after() == null ? "–" : value(p.after(), VALUE)).append(" |");
      }
      if (d.paths().size() > LISTED) b.append("\n\n").append(t.f("notListed", d.paths().size() - LISTED));
    } else {
      b.append("| ").append(t.s("before")).append(" | ").append(t.s("after")).append(" |\n|---|---|\n| ").append(value(c.before(), VALUE)).append(" | ").append(value(c.after(), VALUE)).append(" |");
    }
    if (c.unstable()) b.append("\n\n").append(t.s("unstable"));
    return b.toString();
  }

  private String silence() {
    var silent = r.statements().stream().filter(StatementInfo::inconclusive).toList();
    if (silent.isEmpty()) return "";
    StringBuilder b = new StringBuilder("**").append(t.f("inconclusive", silent.size())).append("** ").append(t.s("inconclusiveWhy"));
    for (var s : silent.stream().limit(CELLS).toList()) b.append("\n- ").append(Escape.code(cap(s.sql(), 110))).append(at(s.line()));
    if (silent.size() > CELLS) b.append("\n- ").append(t.f("more", silent.size() - CELLS));
    var y = r.synthetic();
    if (y == null) return b.toString();
    b.append("\n\n<details><summary>").append(y.failure() != null ? "⚠ " + t.s("syntheticFails") : t.f("synthetic", y.filled())).append("</summary>\n\n").append(t.s("syntheticNote")).append("\n");
    if (y.failure() != null) {
      b.append("\n> ").append(Escape.text(cap(y.failure().message(), 300))).append(at(y.failure().line())).append("\n\n")
          .append(t.s(y.failure().message().contains("invalid input") ? "syntheticFormat" : "syntheticReal")).append("\n");
    } else if (y.tables().isEmpty()) {
      b.append("\n").append(t.s("syntheticNothing")).append("\n");
    } else {
      b.append("\n| ").append(t.s("table")).append(" | ").append(t.s("added")).append(" | ").append(t.s("changed")).append(" | ").append(t.s("removed")).append(" | ").append(t.s("example")).append(" |\n|---|---:|---:|---:|---|");
      for (var c : y.tables().stream().limit(LISTED).toList()) {
        String example = c.rows().stream().filter(x -> x.operation() == Operation.UPDATED).findFirst().or(() -> c.rows().stream().findFirst())
            .map(x -> x.cells().stream().limit(2).map(e -> Escape.code(e.column()) + ": " + (x.operation() == Operation.INSERTED ? "" : value(e.before(), 40)) + (x.operation() == Operation.UPDATED ? " → " : "")
                + (x.operation() == Operation.DELETED ? "" : value(e.after(), 40))).collect(Collectors.joining("<br>"))).orElse("");
        b.append("\n| ").append(Escape.code(c.table())).append(" | ").append(c.inserted()).append(" | ").append(c.updated()).append(" | ").append(c.deleted()).append(" | ").append(example).append(" |");
      }
      b.append("\n");
    }
    return b.append("\n</details>").toString();
  }

  private String deleted() {
    return rows(Operation.DELETED, "deletedRows", total(TableChange::deleted));
  }

  private String inserted() {
    return rows(Operation.INSERTED, "insertedRows", total(TableChange::inserted));
  }

  private String rows(Operation op, String title, long count) {
    if (count == 0) return "";
    StringBuilder b = new StringBuilder("<details><summary>").append(t.f(title, count)).append("</summary>\n\n| ").append(t.s("table")).append(" | ").append(t.s("key")).append(" | ").append(t.s("values")).append(" |\n|---|---|---|");
    int listed = 0;
    for (var c : r.tables()) {
      for (var x : c.rows()) {
        if (x.operation() != op || listed >= 50) continue;
        listed++;
        String cells = x.cells().stream().filter(e -> !x.key().containsKey(e.column())).filter(e -> e.before() != null || e.after() != null).limit(CELLS)
            .map(e -> Escape.code(e.column()) + ": " + (e.hidden() ? t.s("hiddenShort") : value(op == Operation.DELETED ? e.before() : e.after(), 60))).collect(Collectors.joining(" · "));
        b.append("\n| ").append(Escape.code(c.table())).append(" | ").append(key(x)).append(" | ").append(cells).append(" |");
      }
    }
    if (count > listed) b.append("\n\n").append(t.f("notListed", count - listed));
    return b.append("\n\n</details>").toString();
  }

  private String schemaAndLocks() {
    var locks = r.statements().stream().filter(s -> !s.locks().isEmpty() || !s.rewrites().isEmpty()).toList();
    if (locks.isEmpty() && r.schema().isEmpty()) return "";
    boolean blocks = locks.stream().flatMap(s -> s.locks().stream()).anyMatch(l -> l.blocks() == Blocks.READS_AND_WRITES);
    StringBuilder b = new StringBuilder("<details><summary>").append(t.s("schemaLocks")).append(blocks ? " · " + t.s("somethingBlocks") : "").append("</summary>\n");
    if (!r.schema().isEmpty()) {
      b.append("\n| ").append(t.s("object")).append(" | ").append(t.s("change")).append(" |\n|---|---|");
      for (var c : r.schema().stream().limit(40).toList()) {
        String what = switch (c.action()) {
          case ADDED -> t.s("isNew") + (c.after() == null || c.after().isBlank() ? "" : " " + Escape.code(cap(oneLine(c.after()), 120)));
          case REMOVED -> t.s("isGone");
          case CHANGED -> Escape.code(cap(oneLine(c.before()), 120)) + " → " + Escape.code(cap(oneLine(c.after()), 120));
          case RENAMED -> t.f("renamed", Escape.code(c.before()));
        };
        b.append("\n| ").append(t.s("kind." + c.kind())).append(" ").append(Escape.code(c.name())).append(" | ").append(what).append(" |");
      }
      if (r.schema().size() > 40) b.append("\n\n").append(t.f("notListed", r.schema().size() - 40));
      b.append("\n");
    }
    if (!locks.isEmpty()) {
      b.append("\n| ").append(t.s("line")).append(" | ").append(t.s("statement")).append(" | ").append(t.s("lock")).append(" | ").append(t.s("prevents")).append(" | ").append(t.s("rewrites")).append(" | ").append(t.s("scans")).append(" |\n|---:|---|---|---|---|---|");
      for (var s : locks.stream().limit(40).toList()) {
        String held = s.locks().stream().limit(3).map(l -> l.mode() + " · " + Escape.code(l.table())).collect(Collectors.joining("<br>"));
        String prevents = s.locks().stream().map(l -> t.s("blocks." + l.blocks())).distinct().limit(1).collect(Collectors.joining());
        b.append("\n| ").append(s.line() == 0 ? "" : s.line()).append(" | ").append(Escape.code(cap(s.sql(), 90))).append(" | ").append(held).append(s.sampled() ? " " + t.s("sampled") : "").append(" | ").append(prevents)
            .append(" | ").append(s.rewrites().isEmpty() ? t.s("no") : codes(s.rewrites())).append(" | ").append(s.scans().isEmpty() ? t.s("no") : codes(s.scans())).append(" |");
      }
      if (locks.size() > 40) b.append("\n\n").append(t.f("notListed", locks.size() - 40));
      b.append("\n\n").append(t.s("locksNote")).append("\n");
    }
    return b.append("\n</details>").toString();
  }

  private String undo() {
    var u = r.undo();
    if (u.status() == UndoStatus.VERIFIED) return "**" + t.s("undoVerified") + "** " + t.s("undoVerifiedNote");
    if (u.status() == UndoStatus.NOT_CHECKED) return u.reasons().isEmpty() ? "" : "**" + t.s("undoNotChecked") + "** " + Escape.text(t.reason(u.reasons().get(0)));
    return "**" + t.s("undoNotPossible") + "** " + Escape.text(cap(u.reasons().stream().limit(3).map(t::reason).collect(Collectors.joining("; ")), 400));
  }

  private String footer() {
    var e = r.environment();
    List<String> l = new ArrayList<>();
    l.add("PostgreSQL " + Escape.text(e.postgres()));
    l.add(t.f("before.migrations", e.migrationsBefore()));
    l.add(t.f("before.rows", e.rowsBefore()));
    l.add(t.s(e.seeded() ? "data.seed" : "data.migrations"));
    if (r.failure() == null) {
      if (r.check().changes() > 0) l.add(t.f("explained", r.check().explained(), r.check().changes()));
      if (!r.check().observed()) l.add("⚠ " + t.s("differs"));
      if (!r.check().unstable().isEmpty()) l.add(t.f("unstableColumns", codes(r.check().unstable().stream().limit(5).toList())));
    }
    if (!e.isolated()) l.add(t.s("notIsolated"));
    return "<sub>" + String.join(" · ", l) + "</sub>";
  }

  // ---- pieces ----------------------------------------------------------------------------------

  private long total(java.util.function.ToLongFunction<TableChange> f) {
    return r.tables().stream().mapToLong(f).sum();
  }

  private String at(int line) {
    return line == 0 ? "" : " · " + t.f("atLine", line);
  }

  private String from(RowChange x) {
    return x.statements().stream().map(id -> r.statements().stream().filter(s -> s.id() == id).findFirst().map(StatementInfo::line).orElse(0))
        .filter(n -> n > 0).distinct().limit(3).map(n -> t.f("atLine", n)).reduce((a, c) -> a + ", " + c).map(s -> " · " + s).orElse("")
        + (x.via() == null ? "" : " " + t.f("via", Escape.code(x.via())));
  }

  private String key(RowChange x) {
    if (x.key().isEmpty()) return t.s("noKey");
    return x.key().entrySet().stream().map(e -> Escape.text(e.getKey()) + " " + value(e.getValue(), 50)).collect(Collectors.joining(", "));
  }

  private String items(List<String> items) {
    String s = items.stream().limit(LISTED).map(i -> value(i, VALUE)).collect(Collectors.joining(" · "));
    return items.size() > LISTED ? s + " " + t.f("more", items.size() - LISTED) : s;
  }

  private String codes(List<String> names) {
    return names.stream().limit(5).map(Escape::code).collect(Collectors.joining(", "));
  }

  private String value(String v, int max) {
    if (v == null) return "*null*";
    if (v.isEmpty()) return "*" + t.s("empty") + "*";
    return Escape.code(cap(v, max));
  }

  private static String oneLine(String s) {
    return s.replaceAll("\\s+", " ").strip();
  }

  private static String cap(String s, int max) {
    if (s.length() <= max) return s;
    int end = Character.isHighSurrogate(s.charAt(max - 2)) ? max - 2 : max - 1;
    return s.substring(0, end) + "…";
  }
}
