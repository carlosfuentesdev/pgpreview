package dev.thenapply.pgpreview.internal;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/**
 * The rows of one table while the migration runs, each one remembering what it was and who touched it.
 *
 * <p>Changes arrive from the journal. When the journal cannot tell (a rewritten table, a table
 * without a key, an unlogged one), the table is read again and compared with what was known.
 */
final class Lineage {
  static final class Row {
    /** Value before the migration, or null for a new row. */
    final Map<Integer, String> original;
    Map<Integer, String> now;
    final Set<Integer> authors = new LinkedHashSet<>();
    String via;

    Row(Map<Integer, String> original, Map<Integer, String> now) {
      this.original = original;
      this.now = now;
    }
  }

  private final Set<Row> live = new LinkedHashSet<>();
  private final List<Row> gone = new ArrayList<>();
  private List<Integer> indexed;
  private Map<String, Deque<Row>> index;
  /** Set when a change could not be followed; the next full reading clears it. */
  boolean lost;

  static Lineage of(List<Map<Integer, String>> rows) {
    Lineage l = new Lineage();
    for (var r : rows) l.live.add(new Row(new TreeMap<>(r), new TreeMap<>(r)));
    return l;
  }

  List<Row> rows() {
    List<Row> all = new ArrayList<>(live);
    all.addAll(gone);
    return all;
  }

  List<Map<Integer, String>> values() {
    return live.stream().map(r -> r.now).toList();
  }

  void apply(TestDecoding d, Tables.Table t, int statement, String via) {
    Map<String, Integer> num = t.numbers();
    switch (d.op) {
      case "TRUNCATE" -> {
        for (Row r : List.copyOf(live)) remove(r, statement, via);
      }
      case "INSERT" -> insert(numbered(d.now, num), statement, via);
      default -> {
        Row r = d.noData ? null : find(d, t, num);
        if (r == null) {
          lost = true;
          return;
        }
        if (d.op.equals("DELETE")) {
          remove(r, statement, via);
          return;
        }
        Map<Integer, String> next = numbered(d.now, num);
        for (String u : d.unchanged) next.put(num.get(u), r.now.get(num.get(u)));
        replace(r, next, statement, via);
      }
    }
  }

  /** Takes a full reading as the truth, keeping each row's history when it can be recognised. */
  void reread(List<Map<Integer, String>> rows, List<Integer> key, boolean sameOrder, int statement, String via) {
    lost = false;
    List<Row> old = new ArrayList<>(live);
    boolean keyed = !key.isEmpty() && old.stream().allMatch(r -> r.now.keySet().containsAll(key));
    List<Row> matched = new ArrayList<>(rows.size());
    if (sameOrder && old.size() == rows.size()) {
      matched.addAll(paired(old, rows, key));
    } else {
      Map<String, Deque<Row>> by = new HashMap<>();
      for (Row r : old) by.computeIfAbsent(keyed ? text(r.now, key) : r.now.toString(), k -> new ArrayDeque<>()).add(r);
      for (var row : rows) {
        var q = by.get(keyed ? text(row, key) : row.toString());
        matched.add(q == null || q.isEmpty() ? null : q.poll());
      }
      if (!keyed) pairLeftovers(old, matched);
    }
    live.clear();
    index = null;
    for (int i = 0; i < rows.size(); i++) {
      Row r = matched.get(i);
      var value = new TreeMap<>(rows.get(i));
      if (r == null) {
        insert(value, statement, via);
      } else {
        if (sharedEqual(r.now, value)) r.now = value; // A new or lost column does not make its author the author of the row.
        else replace(r, value, statement, via);
        live.add(r);
      }
    }
    Set<Row> kept = new LinkedHashSet<>(live);
    for (Row r : old) if (!kept.contains(r)) bury(r, statement, via);
  }

  /**
   * The same rows after their table was rewritten. The key tells which is which; if the rewrite
   * changed it, the columns that kept their values do, and the physical order breaks the ties.
   */
  private static List<Row> paired(List<Row> old, List<Map<Integer, String>> rows, List<Integer> key) {
    List<Integer> by = key;
    if (by.isEmpty() || !sameValues(old, rows, by)) {
      Set<Integer> shared = new java.util.TreeSet<>(old.isEmpty() ? Set.of() : old.get(0).now.keySet());
      shared.removeIf(c -> !sameValues(old, rows, List.of(c)));
      by = List.copyOf(shared);
      if (!sameValues(old, rows, by)) return old;
    }
    Map<String, Deque<Row>> known = new HashMap<>();
    for (Row r : old) known.computeIfAbsent(text(r.now, by), k -> new ArrayDeque<>()).add(r);
    List<Row> out = new ArrayList<>(rows.size());
    for (var row : rows) out.add(known.get(text(row, by)).poll());
    return out;
  }

  private static boolean sharedEqual(Map<Integer, String> a, Map<Integer, String> b) {
    for (var e : a.entrySet()) if (b.containsKey(e.getKey()) && !Objects.equals(e.getValue(), b.get(e.getKey()))) return false;
    return true;
  }

  private static boolean sameValues(List<Row> old, List<Map<Integer, String>> rows, List<Integer> columns) {
    Map<String, Integer> count = new HashMap<>();
    for (Row r : old) {
      if (!r.now.keySet().containsAll(columns)) return false;
      count.merge(text(r.now, columns), 1, Integer::sum);
    }
    for (var row : rows) {
      if (!row.keySet().containsAll(columns) || count.merge(text(row, columns), -1, Integer::sum) < 0) return false;
    }
    return true;
  }

  /** Without a key, the same number of rows gone and arrived is read as rows that changed. */
  private static void pairLeftovers(List<Row> old, List<Row> matched) {
    Set<Row> used = new LinkedHashSet<>(matched);
    List<Row> free = old.stream().filter(r -> !used.contains(r)).toList();
    long holes = matched.stream().filter(Objects::isNull).count();
    if (free.isEmpty() || holes != free.size()) return;
    int n = 0;
    for (int i = 0; i < matched.size(); i++) if (matched.get(i) == null) matched.set(i, free.get(n++));
  }

  private void insert(Map<Integer, String> value, int statement, String via) {
    Row r = new Row(null, value);
    r.authors.add(statement);
    r.via = via;
    live.add(r);
    if (index != null) index.computeIfAbsent(indexKey(value), k -> new ArrayDeque<>()).add(r);
  }

  private void replace(Row r, Map<Integer, String> next, int statement, String via) {
    if (index != null) unindex(r);
    r.now = next;
    live.remove(r); // PostgreSQL writes the new version after the others, and the order matters later.
    live.add(r);
    r.authors.add(statement);
    if (via != null) r.via = via;
    if (index != null) index.computeIfAbsent(indexKey(next), k -> new ArrayDeque<>()).add(r);
  }

  private void remove(Row r, int statement, String via) {
    if (index != null) unindex(r);
    live.remove(r);
    bury(r, statement, via);
  }

  private void bury(Row r, int statement, String via) {
    if (r.original == null) return; // Born and gone inside the migration: no net effect.
    r.now = null;
    r.authors.add(statement);
    r.via = via;
    gone.add(r);
  }

  private Row find(TestDecoding d, Tables.Table t, Map<String, Integer> num) {
    Map<Integer, String> want;
    List<Integer> by;
    if (d.old == null) {
      by = t.key();
      want = numbered(d.now, num);
    } else {
      want = numbered(d.old, num);
      List<Integer> key = t.key();
      if (!key.isEmpty() && want.keySet().equals(Set.copyOf(key))) {
        by = key;
      } else if (t.identity() == 'f') {
        by = t.columns().stream().filter(c -> !c.generated()).map(Tables.Column::num).toList();
      } else {
        by = List.copyOf(want.keySet());
      }
    }
    if (by.isEmpty()) return null;
    if (index == null || !by.equals(indexed)) {
      indexed = by;
      index = new HashMap<>();
      for (Row r : live) index.computeIfAbsent(indexKey(r.now), k -> new ArrayDeque<>()).add(r);
    }
    var q = index.get(indexKey(want));
    return q == null ? null : q.peek();
  }

  private void unindex(Row r) {
    var q = index.get(indexKey(r.now));
    if (q != null) q.remove(r);
  }

  private String indexKey(Map<Integer, String> row) {
    return text(row, indexed);
  }

  private static String text(Map<Integer, String> row, List<Integer> columns) {
    Map<Integer, String> k = new LinkedHashMap<>();
    for (int c : columns) k.put(c, row.get(c));
    return k.toString();
  }

  private static Map<Integer, String> numbered(Map<String, String> values, Map<String, Integer> num) {
    Map<Integer, String> out = new TreeMap<>();
    values.forEach((k, v) -> {
      Integer n = num.get(k);
      if (n != null) out.put(n, v);
    });
    return out;
  }
}
