package dev.thenapply.pgpreview.diff;

import dev.thenapply.pgpreview.PreviewReport.CellDiff;
import dev.thenapply.pgpreview.PreviewReport.DiffKind;
import dev.thenapply.pgpreview.PreviewReport.PathChange;
import dev.thenapply.pgpreview.report.Json;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/** Says what changed inside a value: which list item is gone, which JSON path, which words. */
public final class CellDiffer {
  private static final List<String> SEPARATORS = List.of(", ", ",", "; ", ";", " | ", "|", "\n");
  private static final int LONG_ITEM = 60;
  private static final int LONG_TEXT = 40;
  private static final int MAX_PATHS = 100;
  private static final long MAX_CELLS = 4_000_000;
  private static final Pattern WORDS = Pattern.compile("(?<=\\s)(?=\\S)");

  private CellDiffer() {}

  public static CellDiff diff(String type, String before, String after) {
    CellDiff plain = new CellDiff(DiffKind.PLAIN, List.of(), List.of(), 0, false, List.of());
    if (before == null || after == null) return plain;
    if (type.startsWith("json")) return json(before, after, plain);
    if (type.endsWith("[]")) {
      List<String> a = array(before);
      List<String> b = array(after);
      return a == null || b == null ? plain : list(a, b);
    }
    if (!type.startsWith("text") && !type.startsWith("character") && !type.equals("citext")) return plain;
    for (String s : SEPARATORS) {
      List<String> a = split(before, s);
      List<String> b = split(after, s);
      if (looksLikeList(a, b)) return list(a, b);
    }
    return before.length() > LONG_TEXT || after.length() > LONG_TEXT ? words(before, after, plain) : plain;
  }

  private static List<String> split(String s, String separator) {
    return s.isEmpty() ? List.of() : Arrays.asList(s.split(Pattern.quote(separator), -1));
  }

  /** Short items, at least three on one side, and something in common; otherwise it is prose with commas. */
  static boolean looksLikeList(List<String> a, List<String> b) {
    if (Math.max(a.size(), b.size()) < 3 || Math.min(a.size(), b.size()) < 1) return false;
    for (List<String> l : List.of(a, b)) for (String x : l) if (x.length() > LONG_ITEM || x.isBlank() || x.endsWith(".")) return false;
    List<String> common = new ArrayList<>(a);
    common.retainAll(b);
    double average = (words(a) + words(b)) / (double) (a.size() + b.size());
    return !common.isEmpty() && average <= 4;
  }

  private static long words(List<String> items) {
    return items.stream().mapToLong(x -> x.strip().split("\\s+").length).sum();
  }

  private static CellDiff list(List<String> a, List<String> b) {
    List<String> removed = new ArrayList<>(a);
    for (String x : b) removed.remove(x);
    List<String> added = new ArrayList<>(b);
    for (String x : a) added.remove(x);
    List<String> left = new ArrayList<>(a);
    for (String x : removed) left.remove(left.lastIndexOf(x));
    List<String> right = new ArrayList<>(b);
    for (String x : added) right.remove(right.lastIndexOf(x));
    return new CellDiff(DiffKind.LIST, List.copyOf(removed), List.copyOf(added), a.size() - removed.size(), !left.equals(right), List.of());
  }

  /** Elements of a one-dimensional PostgreSQL array; null when it is something else. */
  static List<String> array(String s) {
    if (s.length() < 2 || s.charAt(0) != '{' || s.charAt(s.length() - 1) != '}') return null;
    List<String> out = new ArrayList<>();
    int i = 1;
    int end = s.length() - 1;
    if (i == end) return out;
    while (i <= end) {
      StringBuilder b = new StringBuilder();
      if (s.charAt(i) == '{') return null;
      if (s.charAt(i) == '"') {
        for (i++; i < end && s.charAt(i) != '"'; i++) {
          if (s.charAt(i) == '\\') i++;
          b.append(s.charAt(i));
        }
        i++;
      } else {
        while (i < end && s.charAt(i) != ',') b.append(s.charAt(i++));
      }
      out.add(b.toString());
      if (i < end && s.charAt(i) != ',') return null;
      i++;
      if (i > end) break;
    }
    return out;
  }

  private static CellDiff json(String before, String after, CellDiff plain) {
    List<PathChange> paths = new ArrayList<>();
    try {
      compare("", Json.parse(before), Json.parse(after), paths);
    } catch (IllegalArgumentException e) {
      return plain;
    }
    return new CellDiff(DiffKind.JSON, List.of(), List.of(), 0, false, List.copyOf(paths));
  }

  private static void compare(String at, Object a, Object b, List<PathChange> out) {
    if (Objects.equals(a, b) || out.size() >= MAX_PATHS) return;
    Map<String, Object> x = children(a);
    Map<String, Object> y = children(b);
    if (x == null || y == null || (a instanceof List) != (b instanceof List)) {
      out.add(new PathChange(at.isEmpty() ? "/" : at, Json.write(a), Json.write(b)));
      return;
    }
    if (a instanceof List<?> l && b instanceof List<?> m && l.size() != m.size()) {
      // Items moved along: positions say nothing, so name what left and what came.
      List<Object> gone = new ArrayList<>(l);
      for (Object o : m) gone.remove(o);
      List<Object> come = new ArrayList<>(m);
      for (Object o : l) come.remove(o);
      gone.forEach(o -> out.add(new PathChange(at + "/-", Json.write(o), null)));
      come.forEach(o -> out.add(new PathChange(at + "/-", null, Json.write(o))));
      return;
    }
    for (var e : x.entrySet()) {
      String p = at + "/" + e.getKey().replace("~", "~0").replace("/", "~1");
      if (y.containsKey(e.getKey())) compare(p, e.getValue(), y.get(e.getKey()), out);
      else out.add(new PathChange(p, Json.write(e.getValue()), null));
    }
    for (var e : y.entrySet()) {
      if (!x.containsKey(e.getKey())) out.add(new PathChange(at + "/" + e.getKey().replace("~", "~0").replace("/", "~1"), null, Json.write(e.getValue())));
    }
  }

  private static Map<String, Object> children(Object v) {
    Map<String, Object> out = new LinkedHashMap<>();
    if (v instanceof Map<?, ?> m) {
      m.forEach((k, x) -> out.put((String) k, x));
      return out;
    }
    if (v instanceof List<?> l) {
      for (int i = 0; i < l.size(); i++) out.put(String.valueOf(i), l.get(i));
      return out;
    }
    return null;
  }

  /** Longest common subsequence of words, joined into runs. */
  private static CellDiff words(String before, String after, CellDiff plain) {
    String[] a = WORDS.split(before);
    String[] b = WORDS.split(after);
    if ((long) a.length * b.length > MAX_CELLS) return plain;
    int[][] best = new int[a.length + 1][b.length + 1];
    for (int i = a.length - 1; i >= 0; i--) {
      for (int j = b.length - 1; j >= 0; j--) {
        best[i][j] = a[i].strip().equals(b[j].strip()) ? best[i + 1][j + 1] + 1 : Math.max(best[i + 1][j], best[i][j + 1]);
      }
    }
    int same = best[0][0];
    if (same * 3 < Math.max(a.length, b.length)) return plain;
    List<String> removed = new ArrayList<>();
    List<String> added = new ArrayList<>();
    StringBuilder out = new StringBuilder();
    StringBuilder in = new StringBuilder();
    int i = 0;
    int j = 0;
    while (i < a.length || j < b.length) {
      if (i < a.length && j < b.length && a[i].strip().equals(b[j].strip())) {
        flush(out, removed);
        flush(in, added);
        i++;
        j++;
      } else if (j >= b.length || (i < a.length && best[i + 1][j] >= best[i][j + 1])) {
        out.append(a[i++]);
      } else {
        in.append(b[j++]);
      }
    }
    flush(out, removed);
    flush(in, added);
    // Only spaces changed: the words cannot tell, so show both sides.
    if (removed.isEmpty() && added.isEmpty()) return plain;
    return new CellDiff(DiffKind.TEXT, List.copyOf(removed), List.copyOf(added), same, false, List.of());
  }

  private static void flush(StringBuilder b, List<String> to) {
    if (!b.toString().isBlank()) to.add(b.toString().strip());
    b.setLength(0);
  }
}
