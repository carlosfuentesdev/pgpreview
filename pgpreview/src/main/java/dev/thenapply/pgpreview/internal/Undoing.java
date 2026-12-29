package dev.thenapply.pgpreview.internal;

import dev.thenapply.pgpreview.internal.Schema.Change;
import dev.thenapply.pgpreview.internal.Schema.Item;
import dev.thenapply.pgpreview.internal.Schema.Kind;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;

/**
 * Writes the SQL that takes the database back.
 *
 * <p>It does not need to be right in every case: the result is applied to a copy and compared with
 * the original state, and anything that does not come back identical is reported as not possible.
 */
final class Undoing {
  /** @param rows statement that must change exactly this many rows, or -1 */
  record Step(String sql, int rows) {}

  /** @param before table as it was, null when it is new; @param after as it is, null when dropped */
  record TableRows(Tables.Table before, Tables.Table after, Collection<Lineage.Row> rows) {}

  private static final int BATCH = 200;

  private final List<Step> steps = new ArrayList<>();
  private final List<Item> original;
  private final List<Change> changes;

  Undoing(List<Item> original, List<Change> changes) {
    this.original = original;
    this.changes = changes;
  }

  List<Step> write(List<TableRows> data, Map<String, String[]> sequences, Map<String, String> renamedIdentities) {
    Set<String> addedTables = names(Kind.TABLE, false);
    Set<String> removedTables = names(Kind.TABLE, true);

    Set<String> triggers = new LinkedHashSet<>();
    for (Item i : original) if (i.kind() == Kind.TRIGGER && !removedTables.contains(i.parent())) triggers.add(i.parent());

    // 0. Privileges and comments first, while everything still has the name that the migration left.
    for (Change c : of(Kind.GRANT)) if (keepsParent(c.after(), addedTables)) step("REVOKE ALL ON " + c.after().parent() + " FROM " + c.after().name());
    for (Change c : of(Kind.COMMENT)) if (c.before() == null && keepsParent(c.after(), addedTables)) comment(c.after(), null);

    // 1. Remove what is new, from the outside in.
    List<Change> enums = of(Kind.TYPE).stream().filter(c -> c.altered() && c.before().definition().startsWith("ENUM (") && c.after().definition().startsWith("ENUM (")).toList();
    List<Item> viewsNow = views(true, enums, addedTables, removedTables);
    List<Item> viewsThen = views(false, enums, addedTables, removedTables);
    for (Item v : reversed(dependenciesFirst(viewsNow))) step("DROP " + v.kind().text().toUpperCase(java.util.Locale.ROOT) + " " + v.name());
    // What belongs to those views goes away with them, and comes back with them.
    Set<String> gone = new HashSet<>(addedTables);
    viewsNow.forEach(v -> gone.add(v.name()));
    Set<String> back = new HashSet<>();
    viewsThen.forEach(v -> back.add(v.name()));
    for (Change c : of(Kind.TRIGGER)) if (keepsParent(c.after(), gone)) step("DROP TRIGGER " + c.after().name() + " ON " + c.after().parent());
    for (Change c : of(Kind.POLICY)) if (keepsParent(c.after(), addedTables)) step("DROP POLICY " + c.after().name() + " ON " + c.after().parent());
    for (Change c : of(Kind.CONSTRAINT)) {
      if (keepsParent(c.after(), addedTables) && c.after().definition().startsWith("FOREIGN KEY") && !onlyRenamed(c)) dropConstraint(c.after());
    }
    for (Change c : of(Kind.CONSTRAINT)) {
      if (keepsParent(c.after(), addedTables) && !c.after().definition().startsWith("FOREIGN KEY") && !onlyRenamed(c)) dropConstraint(c.after());
    }
    for (Change c : of(Kind.INDEX)) if (keepsParent(c.after(), gone) && !onlyRenamed(c)) step("DROP INDEX " + c.after().name());
    // PostgreSQL cannot take a value out of an enum: the type is made again, without what depends on it.
    List<Item> onEnums = original.stream().filter(i -> (i.kind() == Kind.CONSTRAINT || i.kind() == Kind.INDEX) && !removedTables.contains(i.parent()) && !back.contains(i.parent()))
        .filter(i -> enums.stream().anyMatch(e -> Sql.mentions(i.definition(), e.before().name()))).filter(i -> changes.stream().noneMatch(c -> i.equals(c.before()))).toList();
    for (Item i : onEnums) {
      if (i.kind() == Kind.CONSTRAINT) dropConstraint(i);
      else step("DROP INDEX " + i.name());
    }
    for (Change c : of(Kind.COLUMN)) {
      if (c.before() == null && !addedTables.contains(c.after().parent())) step("ALTER TABLE " + c.after().parent() + " DROP COLUMN " + c.after().name());
    }
    List<Change> newTables = of(Kind.TABLE).stream().filter(c -> c.before() == null).toList();
    if (!newTables.isEmpty()) {
      StringJoiner j = new StringJoiner(", ");
      newTables.forEach(c -> j.add(c.after().name()));
      step("DROP TABLE " + j);
    }

    // 2. Give back the names. Children keep their own rename for later, under the old table name.
    // Two tables that swapped names need a step aside first.
    Map<Change, String> aside = new LinkedHashMap<>();
    Set<String> taken = new HashSet<>();
    for (Change c : changes) if (c.renamed() && c.kind() == Kind.TABLE) taken.add(c.after().name());
    for (Change c : changes) {
      if (!c.renamed() || c.kind() != Kind.TABLE || !taken.contains(c.before().name())) continue;
      String name = "pgpreview_aside_" + aside.size();
      step("ALTER TABLE " + c.after().name() + " RENAME TO " + name);
      aside.put(c, schema(c.after().name()) + "." + name);
    }
    for (Change c : changes) {
      if (!c.renamed() || aside.containsKey(c)) continue;
      String to = last(c.before().name());
      switch (c.kind()) {
        case SCHEMA -> step("ALTER SCHEMA " + c.after().name() + " RENAME TO " + to);
        case TABLE -> rename("TABLE", c, c.after().name(), to);
        case SEQUENCE -> rename("SEQUENCE", c, c.after().name(), to);
        case TYPE -> rename("TYPE", c, c.after().name(), to);
        case INDEX -> { if (onlyRenamed(c)) step("ALTER INDEX " + c.after().name() + " RENAME TO " + to); }
        default -> { }
      }
    }
    aside.forEach((c, from) -> rename("TABLE", c, from, last(c.before().name())));
    Set<String> columnsTaken = new HashSet<>();
    for (Change c : of(Kind.COLUMN)) if (c.renamed()) columnsTaken.add(c.before().parent() + "." + c.after().name());
    List<String> last = new ArrayList<>();
    for (Change c : of(Kind.COLUMN)) {
      if (!c.renamed()) continue;
      String at = "ALTER TABLE " + c.before().parent() + " RENAME COLUMN ";
      if (columnsTaken.contains(c.before().parent() + "." + c.before().name())) {
        step(at + c.after().name() + " TO pgpreview_aside_" + last.size());
        last.add(at + "pgpreview_aside_" + last.size() + " TO " + c.before().name());
      } else {
        step(at + c.after().name() + " TO " + c.before().name());
      }
    }
    last.forEach(this::step);
    for (Change c : changes) {
      if (!c.renamed()) continue;
      if (c.kind() == Kind.CONSTRAINT && onlyRenamed(c)) step("ALTER TABLE " + c.before().parent() + " RENAME CONSTRAINT " + c.after().name() + " TO " + c.before().name());
    }

    // 3. Bring back containers.
    for (Change c : of(Kind.SCHEMA)) if (c.after() == null) step("CREATE SCHEMA " + c.before().name());
    for (Change c : of(Kind.EXTENSION)) if (c.after() == null) step("CREATE EXTENSION " + c.before().name());
    for (Change c : of(Kind.TYPE)) if (c.after() == null) step(createType(c.before()));
    for (Change c : of(Kind.SEQUENCE)) {
      String options = c.before() == null ? "" : c.before().definition().replaceFirst(" OWNED BY .*$", "");
      if (c.before() == null) continue;
      if (c.after() == null) step("CREATE SEQUENCE IF NOT EXISTS " + c.before().name() + " " + options);
      else if (c.altered()) step("ALTER SEQUENCE " + c.before().name() + " " + options);
    }
    List<Item> columns = original.stream().filter(i -> i.kind() == Kind.COLUMN).toList();
    for (Change c : of(Kind.TABLE)) if (c.after() == null) createTable(c.before(), columns);
    List<Item> tighten = new ArrayList<>();
    List<Item> identities = new ArrayList<>();
    for (Change c : of(Kind.COLUMN)) {
      Item b = c.before();
      if (b == null || removedTables.contains(b.parent())) continue;
      if (c.after() == null) {
        boolean computed = b.definition().contains(" GENERATED ");
        step("ALTER TABLE " + b.parent() + " ADD COLUMN " + b.name() + " " + (computed ? b.definition() : type(b.definition())));
        if (!computed) tighten.add(b);
      } else if (c.altered()) {
        boolean counted = b.definition().contains(" AS IDENTITY");
        boolean counts = c.after().definition().contains(" AS IDENTITY");
        if (counts && !counted) step("ALTER TABLE " + b.parent() + " ALTER COLUMN " + b.name() + " DROP IDENTITY");
        if (counted && !counts) identities.add(b);
        String was = type(b.definition());
        if (!was.equals(type(c.after().definition()))) {
          if (c.after().definition().contains(" DEFAULT ")) step("ALTER TABLE " + b.parent() + " ALTER COLUMN " + b.name() + " DROP DEFAULT");
          step("ALTER TABLE " + b.parent() + " ALTER COLUMN " + b.name() + " TYPE " + was + " USING " + b.name() + "::text::" + bare(was));
        }
        if (c.after().definition().endsWith(" NOT NULL") && !b.definition().endsWith(" NOT NULL")) step("ALTER TABLE " + b.parent() + " ALTER COLUMN " + b.name() + " DROP NOT NULL");
        tighten.add(b);
      }
    }

    // 4. Rows: children leave first, parents come back first.
    Set<String> touched = new LinkedHashSet<>();
    Set<String> plainTriggers = new HashSet<>();
    triggers.forEach(t -> plainTriggers.add(t.replace("\"", "")));
    List<TableRows> ordered = parentsFirst(data.stream().filter(d -> d.before() != null && d.before().kind() == 'r').toList());
    for (TableRows d : ordered) {
      if (plainTriggers.contains(name(d)) && d.rows().stream().anyMatch(r -> !r.authors.isEmpty())) touched.add(d.before().sql());
    }
    touched.forEach(t -> step("ALTER TABLE " + t + " DISABLE TRIGGER USER"));
    for (int i = ordered.size() - 1; i >= 0; i--) deleteNew(ordered.get(i));
    for (TableRows d : ordered) {
      restoreValues(d);
      insertGone(d);
    }
    touched.forEach(t -> step("ALTER TABLE " + t + " ENABLE TRIGGER USER"));

    Set<String> parts = new HashSet<>();
    for (Item i : original) if (i.kind() == Kind.TABLE && i.definition().contains(" PARTITION OF ")) parts.add(i.name());
    for (Change c : enums) {
      String name = c.before().name();
      String old = "pgpreview_aside_type";
      step("ALTER TYPE " + name + " RENAME TO " + old);
      step(createType(c.before()));
      for (Item i : columns) {
        String type = type(i.definition());
        if (!(type.equals(name) || type.equals(name + "[]")) || parts.contains(i.parent())) continue;
        String at = "ALTER TABLE " + i.parent() + " ALTER COLUMN " + i.name();
        if (i.definition().contains(" DEFAULT ")) {
          step(at + " DROP DEFAULT");
          tighten.add(i);
        }
        step(at + " TYPE " + type + " USING " + i.name() + "::text::" + type);
      }
      step("DROP TYPE " + schema(name) + "." + old);
    }

    // 5. Everything that depends on the rows being there.
    for (Change c : of(Kind.SEQUENCE)) {
      if (c.before() == null || !(c.after() == null || c.altered())) continue;
      int own = c.before().definition().indexOf(" OWNED BY ");
      if (own >= 0) step("ALTER SEQUENCE " + c.before().name() + c.before().definition().substring(own));
    }
    for (Item b : tighten) {
      String rest = b.definition().substring(type(b.definition()).length());
      String at = "ALTER TABLE " + b.parent() + " ALTER COLUMN " + b.name();
      boolean notNull = rest.endsWith(" NOT NULL");
      String value = notNull ? rest.substring(0, rest.length() - 9) : rest;
      if (value.startsWith(" DEFAULT ")) step(at + " SET" + value);
      else if (value.isEmpty()) step(at + " DROP DEFAULT");
      if (notNull) step(at + " SET NOT NULL");
      if (identities.contains(b)) step(at + " ADD" + value);
    }
    for (Change c : of(Kind.FUNCTION)) if (c.before() != null) step(c.before().definition());
    List<Item> constraints = new ArrayList<>();
    for (Change c : of(Kind.CONSTRAINT)) if (c.before() != null && !onlyRenamed(c)) constraints.add(c.before());
    for (Item i : onEnums) if (i.kind() == Kind.CONSTRAINT) constraints.add(i);
    constraints.sort(Comparator.comparing(i -> i.definition().startsWith("FOREIGN KEY") ? 1 : 0));
    for (Item i : constraints) step("ALTER TABLE " + i.parent() + " ADD CONSTRAINT " + i.name() + " " + i.definition());
    for (Change c : of(Kind.INDEX)) if (c.before() != null && !onlyRenamed(c) && !back.contains(c.before().parent())) onParent(c.before());
    for (Item i : onEnums) if (i.kind() == Kind.INDEX) onParent(i);
    for (Item v : dependenciesFirst(viewsThen)) createView(v);
    for (Item i : original) if ((i.kind() == Kind.INDEX || i.kind() == Kind.TRIGGER) && back.contains(i.parent())) onParent(i);
    for (Change c : of(Kind.TRIGGER)) if (c.before() != null && !back.contains(c.before().parent())) onParent(c.before());
    for (Change c : of(Kind.POLICY)) if (c.before() != null) step("CREATE POLICY " + c.before().name() + " ON " + c.before().parent() + " " + c.before().definition());
    for (Change c : of(Kind.COMMENT)) if (c.before() != null && !back.contains(c.before().parent())) comment(c.before(), c.before().definition());
    for (Change c : of(Kind.GRANT)) if (c.before() != null && !back.contains(c.before().parent())) grant(c.before());
    for (Item i : original) {
      if (!back.contains(i.parent())) continue;
      if (i.kind() == Kind.COMMENT) comment(i, i.definition());
      if (i.kind() == Kind.GRANT) grant(i);
    }
    // New types and routines go last: until here, a column or a default could still use them.
    for (Change c : of(Kind.FUNCTION)) if (c.before() == null) step("DROP ROUTINE " + c.after().name());
    for (Change c : of(Kind.SEQUENCE)) if (c.before() == null) step("DROP SEQUENCE IF EXISTS " + c.after().name());
    for (Change c : of(Kind.TYPE)) if (c.before() == null) step("DROP TYPE " + c.after().name());
    for (Change c : of(Kind.EXTENSION)) if (c.before() == null) step("DROP EXTENSION " + c.after().name());
    for (TableRows d : data) {
      if (d.before() != null && d.after() != null && d.before().kind() == 'm') step("REFRESH MATERIALIZED VIEW " + d.before().sql());
    }
    // The table has already gone back to its schema, and its sequence with it.
    renamedIdentities.forEach((now, was) -> {
      if (!last(now).equals(last(was))) step("ALTER SEQUENCE " + schema(was) + "." + last(now) + " RENAME TO " + last(was));
    });
    sequences.forEach((n, v) -> step("SELECT pg_catalog.setval(" + Db.literal(n) + ", " + v[0] + ", " + v[1] + ")"));
    return steps;
  }

  private void step(String sql) {
    String s = sql.strip();
    steps.add(new Step(s.endsWith(";") ? s.substring(0, s.length() - 1) : s, -1));
  }

  /**
   * Views to drop, as they are now, or to create, as they were: the ones that changed, and the ones
   * that would not let a table, a type or another view under them change back.
   */
  private List<Item> views(boolean now, List<Change> enums, Set<String> addedTables, Set<String> removedTables) {
    Map<String, Item> all = new LinkedHashMap<>();
    for (Item i : original) if (i.kind() == Kind.VIEW || i.kind() == Kind.MATERIALIZED_VIEW) all.put(i.id(), i);
    Set<String> moved = new HashSet<>(addedTables);
    moved.addAll(removedTables);
    for (Change c : changes) {
      if (c.kind() == Kind.VIEW || c.kind() == Kind.MATERIALIZED_VIEW) {
        for (Item i : new Item[] {c.before(), c.after()}) if (i != null) moved.add(i.name());
        if (now && c.before() != null) all.remove(c.before().id());
        if (now && c.after() != null) all.put(c.after().id(), c.after());
      } else if (c.kind() == Kind.COLUMN && c.altered() && !type(c.before().definition()).equals(type(c.after().definition()))) {
        moved.add(c.before().parent());
        moved.add(c.after().parent());
      }
    }
    for (Item i : original) if (i.kind() == Kind.COLUMN && enums.stream().anyMatch(e -> type(i.definition()).startsWith(e.before().name()))) moved.add(i.parent());
    boolean more = true;
    while (more) {
      more = false;
      for (Item v : all.values()) if (!moved.contains(v.name()) && moved.stream().anyMatch(n -> Sql.mentions(v.definition(), n))) more |= moved.add(v.name());
    }
    return all.values().stream().filter(v -> moved.contains(v.name())).toList();
  }

  private static List<Item> dependenciesFirst(List<Item> views) {
    List<Item> left = new ArrayList<>(views);
    List<Item> out = new ArrayList<>();
    while (!left.isEmpty()) {
      Item next = left.stream().filter(v -> left.stream().noneMatch(o -> o != v && Sql.mentions(v.definition(), o.name()))).findFirst().orElse(left.get(0));
      left.remove(next);
      out.add(next);
    }
    return out;
  }

  /** The options of the view come after its query in {@link Schema}. */
  private void createView(Item v) {
    int end = v.definition().lastIndexOf(';');
    String options = v.definition().substring(end + 1);
    boolean empty = options.endsWith(" WITH NO DATA");
    if (empty) options = options.substring(0, options.length() - 13);
    step("CREATE " + v.kind().text().toUpperCase(java.util.Locale.ROOT) + " " + v.name() + options + " AS " + v.definition().substring(0, end) + (empty ? " WITH NO DATA" : ""));
  }

  /** Indexes and triggers. */
  private void onParent(Item i) {
    step(i.definition().replace(" ON ~ ", " ON " + i.parent() + " "));
  }

  private void dropConstraint(Item i) {
    step("ALTER TABLE " + i.parent() + " DROP CONSTRAINT " + i.name());
  }

  private List<Change> of(Kind k) {
    return changes.stream().filter(c -> c.kind() == k).toList();
  }

  private static <T> List<T> reversed(Collection<T> l) {
    List<T> r = new ArrayList<>(l);
    java.util.Collections.reverse(r);
    return r;
  }

  private Set<String> names(Kind k, boolean removed) {
    Set<String> s = new HashSet<>();
    for (Change c : of(k)) {
      if (removed && c.after() == null) s.add(c.before().name());
      if (!removed && c.before() == null) s.add(c.after().name());
    }
    return s;
  }

  private static boolean keepsParent(Item after, Set<String> added) {
    return after != null && !added.contains(after.parent());
  }

  private static boolean onlyRenamed(Change c) {
    if (c.before() == null || c.after() == null) return false;
    // An index that is still the same one reads differently when a column under it has another name.
    return c.kind() == Kind.INDEX ? c.before().oid() == c.after().oid() : !c.altered();
  }

  private void rename(String what, Change c, String from, String to) {
    String oldSchema = schema(c.before().name());
    if (!oldSchema.equals(schema(from))) {
      step("ALTER " + what + " " + from + " SET SCHEMA " + oldSchema);
      from = oldSchema + "." + last(from);
    }
    if (!last(from).equals(to)) step("ALTER " + what + " " + from + " RENAME TO " + to);
  }

  private static String schema(String qualified) {
    return qualified.substring(0, qualified.length() - last(qualified).length() - 1);
  }

  static String last(String qualified) {
    if (qualified.endsWith("\"")) {
      int i = qualified.length() - 2;
      while (i > 0 && !(qualified.charAt(i) == '"' && (i == 0 || qualified.charAt(i - 1) != '"') && (i == 0 || qualified.charAt(i - 1) == '.'))) i--;
      return qualified.substring(i);
    }
    return qualified.substring(qualified.lastIndexOf('.') + 1);
  }

  private static String createType(Item i) {
    return i.definition().startsWith("DOMAIN ") ? "CREATE DOMAIN " + i.name() + " AS " + i.definition().substring(7) : "CREATE TYPE " + i.name() + " AS " + i.definition();
  }

  private void createTable(Item t, List<Item> columns) {
    StringJoiner cols = new StringJoiner(", ", " (", ")");
    columns.stream().filter(c -> c.parent().equals(t.name())).forEach(c -> cols.add(c.name() + " " + c.definition()));
    String d = t.definition();
    String unlogged = d.startsWith("UNLOGGED") ? "UNLOGGED " : "";
    d = d.replaceFirst("^UNLOGGED", "");
    boolean rls = d.contains(" ROW LEVEL SECURITY");
    d = d.replace(" ROW LEVEL SECURITY", "").replace(" FORCED", "");
    if (d.startsWith(" PARTITION OF ")) step("CREATE " + unlogged + "TABLE " + t.name() + d);
    else step("CREATE " + unlogged + "TABLE " + t.name() + cols + d);
    if (rls) step("ALTER TABLE " + t.name() + " ENABLE ROW LEVEL SECURITY");
  }

  /** The type at the start of a column definition. */
  static String type(String definition) {
    int end = definition.length();
    for (String s : List.of(" DEFAULT ", " GENERATED ", " NOT NULL")) {
      int i = definition.indexOf(s);
      if (i >= 0) end = Math.min(end, i);
    }
    return definition.substring(0, end);
  }

  private static String bare(String type) {
    int i = type.indexOf(" COLLATE ");
    return i < 0 ? type : type.substring(0, i);
  }

  private void comment(Item i, String text) {
    String on = i.sub() == 0 ? i.name() + " " + i.parent() : "COLUMN " + i.parent() + "." + i.name();
    step("COMMENT ON " + on + " IS " + Db.literal(text));
  }

  private void grant(Item i) {
    for (String p : i.definition().split(", ")) {
      boolean option = p.endsWith(" (grantable)");
      step("GRANT " + p.replace(" (grantable)", "") + " ON " + i.parent() + " TO " + i.name() + (option ? " WITH GRANT OPTION" : ""));
    }
  }

  /** Unquoted, so that it can be compared with the catalog reading. */
  private static String name(TableRows d) {
    return d.before().schema() + "." + d.before().name();
  }

  private List<TableRows> parentsFirst(List<TableRows> data) {
    Map<String, Set<String>> parents = new HashMap<>();
    for (Item i : original) {
      if (i.kind() != Kind.CONSTRAINT || !i.definition().startsWith("FOREIGN KEY")) continue;
      int at = i.definition().indexOf(" REFERENCES ") + 12;
      String to = i.definition().substring(at, i.definition().indexOf('(', at));
      parents.computeIfAbsent(i.parent().replace("\"", ""), k -> new HashSet<>()).add(to.replace("\"", ""));
    }
    Map<String, TableRows> left = new LinkedHashMap<>();
    data.forEach(d -> left.put(name(d), d));
    List<TableRows> out = new ArrayList<>();
    while (!left.isEmpty()) {
      String next = left.keySet().stream()
          .filter(t -> parents.getOrDefault(t, Set.of()).stream().noneMatch(p -> !p.equals(t) && left.containsKey(p)))
          .findFirst().orElse(left.keySet().iterator().next());
      out.add(left.remove(next));
    }
    return out;
  }

  private static List<Tables.Column> writable(Tables.Table t) {
    return t.columns().stream().filter(c -> !c.generated()).toList();
  }

  private void deleteNew(TableRows d) {
    if (d.after() == null) return;
    var columns = common(d);
    for (var r : reversed(d.rows())) {
      if (r.original != null || r.now == null) continue;
      steps.add(new Step("DELETE FROM " + d.before().sql() + " WHERE " + one(d.before(), columns, r.now), 1));
    }
  }

  private void restoreValues(TableRows d) {
    if (d.after() == null) return;
    var columns = common(d);
    if (columns.size() < d.before().columns().size() && !columns.isEmpty() && !keyed(d.before(), columns)) {
      restoreTogether(d, columns);
      return;
    }
    for (var r : d.rows()) {
      if (r.original == null || r.now == null) continue;
      StringJoiner set = new StringJoiner(", ");
      for (var c : writable(d.before())) {
        String was = r.original.get(c.num());
        String is = r.now.get(c.num());
        if (!java.util.Objects.equals(was, is)) set.add(Db.id(c.name()) + " = " + Db.literal(was));
      }
      if (set.length() == 0) continue;
      steps.add(new Step("UPDATE " + d.before().sql() + " SET " + set + " WHERE " + one(d.before(), columns, r.now), 1));
    }
  }

  /**
   * Without a key, and with a column of another type or gone, nothing may tell some rows apart. They
   * all go back in one statement, which sees a single state of the table: one by one, a row could be
   * picked twice.
   */
  private void restoreTogether(TableRows d, List<Tables.Column> columns) {
    var table = d.before();
    Map<String, List<Lineage.Row>> alike = new LinkedHashMap<>();
    for (var r : d.rows()) if (r.now != null) alike.computeIfAbsent(where(columns, r.now), k -> new ArrayList<>()).add(r);
    List<List<Lineage.Row>> groups = new ArrayList<>();
    for (var all : alike.values()) {
      var rows = all.stream().filter(r -> r.original != null).toList();
      if (!rows.isEmpty() && (all.size() > 1 || !rows.get(0).original.equals(rows.get(0).now))) groups.add(rows);
    }
    if (groups.isEmpty()) return;
    var needed = writable(table).stream().filter(c -> !columns.contains(c) || groups.stream().flatMap(List::stream)
        .anyMatch(r -> !java.util.Objects.equals(r.original.get(c.num()), r.now.get(c.num())))).toList();
    if (needed.isEmpty()) return;

    StringJoiner set = new StringJoiner(", ");
    StringJoiner names = new StringJoiner(", ", "(n, ", ")");
    StringJoiner here = new StringJoiner(", ", "ROW(", ")::text");
    StringJoiner was = new StringJoiner(", ", "ROW(", ")::text");
    for (var c : columns) {
      names.add("k" + c.num());
      here.add(Db.id(c.name()) + "::text");
      was.add("was.k" + c.num());
    }
    for (var c : needed) {
      names.add("c" + c.num());
      set.add(Db.id(c.name()) + " = was.c" + c.num());
    }
    StringJoiner values = new StringJoiner(",\n  ");
    int count = 0;
    for (var rows : groups) {
      for (int i = 0; i < rows.size(); i++, count++) {
        StringJoiner v = new StringJoiner(", ", "(" + (i + 1) + ", ", ")");
        for (var c : columns) v.add(Db.literal(rows.get(i).now.get(c.num())) + "::text");
        for (var c : needed) v.add(Db.literal(rows.get(i).original.get(c.num())) + "::" + c.type());
        values.add(v.toString());
      }
    }
    steps.add(new Step("UPDATE ONLY " + table.sql() + " AS t SET " + set + " FROM (SELECT ctid AS place, " + here + " AS k, row_number() OVER (PARTITION BY " + here
        + ") AS n FROM ONLY " + table.sql() + ") AS here JOIN (VALUES\n  " + values + ") AS was " + names + " ON was.n = here.n AND " + was + " = here.k WHERE t.ctid = here.place", count));
  }

  private void insertGone(TableRows d) {
    List<Map<Integer, String>> back = d.rows().stream().filter(r -> r.original != null && r.now == null).map(r -> r.original).toList();
    var columns = writable(d.before());
    for (int i = 0; i < back.size(); i += BATCH) {
      StringJoiner names = new StringJoiner(", ");
      columns.forEach(c -> names.add(Db.id(c.name())));
      StringJoiner values = new StringJoiner(",\n  ");
      var part = back.subList(i, Math.min(back.size(), i + BATCH));
      for (var row : part) {
        StringJoiner v = new StringJoiner(", ", "(", ")");
        for (var c : columns) v.add(Db.literal(row.get(c.num())) + (part.size() > 1 ? "::" + c.type() : ""));
        values.add(v.toString());
      }
      steps.add(new Step("INSERT INTO " + d.before().sql() + " (" + names + ") OVERRIDING SYSTEM VALUE VALUES\n  " + values, part.size()));
    }
  }

  /** Columns present on both sides that read the same once their type is back: they prove that a row is still as left. */
  private static List<Tables.Column> common(TableRows d) {
    var now = d.after().byNumber();
    return d.before().columns().stream()
        .filter(c -> now.containsKey(c.num()) && readsTheSame(now.get(c.num()).type(), c.type())).toList();
  }

  private static boolean readsTheSame(String a, String b) {
    Set<String> whole = Set.of("smallint", "integer", "bigint");
    return a.equals(b) || (whole.contains(a) && whole.contains(b)) || (isText(a) && isText(b));
  }

  private static boolean isText(String type) {
    return type.equals("text") || type.startsWith("character varying");
  }

  private static boolean keyed(Tables.Table t, List<Tables.Column> columns) {
    return !t.key().isEmpty() && columns.stream().map(Tables.Column::num).toList().containsAll(t.key());
  }

  /** Exactly one row, and only if it still holds what the migration left. */
  private static String one(Tables.Table t, List<Tables.Column> columns, Map<Integer, String> row) {
    if (columns.isEmpty()) return "false";
    String w = where(columns, row);
    return keyed(t, columns) ? w : "ctid = (SELECT ctid FROM " + t.sql() + " WHERE " + w + " LIMIT 1)";
  }

  private static String where(List<Tables.Column> columns, Map<Integer, String> row) {
    StringJoiner w = new StringJoiner(" AND ");
    for (var c : columns) {
      String v = row.get(c.num());
      w.add(Db.id(c.name()) + (v == null ? " IS NULL" : "::text = " + Db.literal(v)));
    }
    return w.toString();
  }
}
