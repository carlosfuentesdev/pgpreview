package dev.thenapply.pgpreview.internal;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * One line of {@code test_decoding} output.
 *
 * <p>This plugin is used instead of {@code pgoutput} because it needs no publication: with one,
 * PostgreSQL rejects valid updates on tables without a replica identity or with virtual columns,
 * and watching must never make a migration fail.
 */
final class TestDecoding {
  String op;
  /** Schema and name; only TRUNCATE names more than one. */
  final List<List<String>> tables = new ArrayList<>();
  /** Replica identity before the change. Nulls are left out by PostgreSQL. */
  Map<String, String> old;
  Map<String, String> now;
  /** Large values that did not change, which the log does not repeat. */
  final Set<String> unchanged = new HashSet<>();
  /** The table has no replica identity: we only know that something happened. */
  boolean noData;

  private final String s;
  private int i;

  private TestDecoding(String s) { this.s = s; }

  static TestDecoding parse(String line) {
    if (!line.startsWith("table ")) return null;
    TestDecoding d = new TestDecoding(line);
    d.i = 6;
    do {
      if (d.s.startsWith(", ", d.i)) d.i += 2;
      String schema = d.ident();
      d.expect(".");
      d.tables.add(List.of(schema, d.ident()));
    } while (d.s.startsWith(", ", d.i));
    d.expect(": ");
    int colon = d.s.indexOf(':', d.i);
    d.op = d.s.substring(d.i, colon);
    d.i = colon + 1;
    if (d.op.equals("TRUNCATE")) {
      return d;
    }
    if (d.s.startsWith(" (no-tuple-data)", d.i)) { d.noData = true; return d; }
    if (d.op.equals("UPDATE") && d.s.startsWith(" old-key:", d.i)) {
      d.i += " old-key:".length();
      d.old = d.tuple();
      d.expect(" new-tuple:");
      d.now = d.tuple();
    } else if (d.op.equals("DELETE")) d.old = d.tuple();
    else d.now = d.tuple();
    return d;
  }

  private Map<String, String> tuple() {
    Map<String, String> m = new LinkedHashMap<>();
    while (i < s.length() && s.charAt(i) == ' ' && !s.startsWith(" new-tuple:", i)) {
      i++;
      String name = ident();
      expect("[");
      int depth = 1;
      while (depth > 0) {
        char c = s.charAt(i++);
        if (c == '"') { i--; ident(); }
        else if (c == '[') depth++;
        else if (c == ']') depth--;
      }
      expect(":");
      m.put(name, value(name));
    }
    return m;
  }

  private String value(String name) {
    if (s.startsWith("B'", i)) i++;
    if (s.charAt(i) == '\'') {
      StringBuilder b = new StringBuilder();
      i++;
      while (true) {
        char c = s.charAt(i++);
        if (c == '\'') {
          if (i < s.length() && s.charAt(i) == '\'') i++; else break;
        }
        b.append(c);
      }
      return b.toString();
    }
    int end = s.indexOf(' ', i);
    if (end < 0) end = s.length();
    String v = s.substring(i, end);
    i = end;
    if (v.equals("unchanged-toast-datum")) { unchanged.add(name); return null; }
    return v.equals("null") ? null : v;
  }

  private String ident() {
    StringBuilder b = new StringBuilder();
    if (s.charAt(i) == '"') {
      i++;
      while (true) {
        char c = s.charAt(i++);
        if (c == '"') {
          if (i < s.length() && s.charAt(i) == '"') i++; else break;
        }
        b.append(c);
      }
      return b.toString();
    }
    while (i < s.length() && (Character.isLetterOrDigit(s.charAt(i)) || s.charAt(i) == '_' || s.charAt(i) == '$')) b.append(s.charAt(i++));
    return b.toString();
  }

  private void expect(String t) {
    if (!s.startsWith(t, i)) throw new IllegalStateException("expected '" + t + "' at " + i + " in " + s);
    i += t.length();
  }
}
