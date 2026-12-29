package dev.thenapply.pgpreview.internal;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.StringJoiner;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Invents a few rows for the empty tables, so that a migration with nothing to work on shows what
 * it would do. They respect types, keys and checks, and reuse the constants that the migration
 * looks for. PostgreSQL has the last word: a row that it rejects is tried in another way or left out.
 */
final class Filler {
  private static final int ROWS = 5;
  private static final int ROUNDS = 8;

  private record Column(String name, String type, String base, boolean isEnum, boolean notNull, boolean hasDefault, boolean key, int length) {}

  private record ForeignKey(List<String> columns, List<List<String>> parents) {}

  private static final Pattern REJECTED = Pattern.compile("invalid input (?:syntax for type|value for enum) ([^:]+): \"sample (.+) \\d+\"");

  private final String history;
  private final String migration;
  private final Map<String, List<String>> wanted;
  /** Type that the migration expects inside a text column, by lower-case column name. */
  private final Map<String, String> looks = new HashMap<>();

  Filler(String history, String migration) {
    this.history = history;
    this.migration = migration;
    this.wanted = Sql.literals(migration);
  }

  /** Learns from an error what a text column should hold. Returns whether it is worth trying again. */
  boolean learn(String error) {
    Matcher m = REJECTED.matcher(error);
    return m.find() && looks.put(m.group(2).toLowerCase(Locale.ROOT), m.group(1).strip()) == null;
  }

  /** Returns how many tables were filled. */
  int fill(Connection c) throws SQLException {
    List<Tables.Table> empty = new ArrayList<>();
    for (var t : Tables.read(c, history).values()) if (t.kind() == 'r' && !t.columns().isEmpty() && Tables.count(c, t) == 0) empty.add(t);
    int filled = 0;
    boolean moved = true;
    // Parents first: each round fills the tables whose parents were filled in an earlier one.
    for (int round = 0; round < ROUNDS && moved && !empty.isEmpty(); round++) {
      moved = false;
      for (var it = empty.iterator(); it.hasNext(); ) {
        if (fill(c, it.next())) {
          it.remove();
          filled++;
          moved = true;
        }
      }
    }
    return filled;
  }

  private boolean fill(Connection c, Tables.Table t) throws SQLException {
    List<Column> columns = new ArrayList<>();
    for (var m : Db.query(c, "SELECT a.attname n, pg_catalog.format_type(a.atttypid, a.atttypmod) t, b.typname b, b.typtype = 'e' e, a.attnotnull nn, a.atthasdef d,"
        + " EXISTS (SELECT 1 FROM pg_catalog.pg_index i WHERE i.indrelid = a.attrelid AND i.indisunique AND a.attnum = ANY (i.indkey)) k,"
        + " CASE WHEN a.atttypmod > 4 AND b.typname IN ('varchar', 'bpchar') THEN a.atttypmod - 4 ELSE 0 END l"
        + " FROM pg_catalog.pg_attribute a JOIN pg_catalog.pg_type t ON t.oid = a.atttypid JOIN pg_catalog.pg_type b ON b.oid = CASE WHEN t.typtype = 'd' THEN t.typbasetype ELSE t.oid END"
        + " WHERE a.attrelid = " + t.oid() + " AND a.attnum > 0 AND NOT a.attisdropped AND a.attgenerated = '' AND a.attidentity = ''"
        // Sequences fill their own columns, so the migration's inserts do not meet the invented rows.
        + " AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_attrdef f WHERE f.adrelid = a.attrelid AND f.adnum = a.attnum AND pg_catalog.pg_get_expr(f.adbin, f.adrelid) LIKE 'nextval(%') ORDER BY a.attnum")) {
      columns.add(new Column(m.get("n"), m.get("t"), m.get("b"), "t".equals(m.get("e")), "t".equals(m.get("nn")), "t".equals(m.get("d")), "t".equals(m.get("k")), Integer.parseInt(m.get("l"))));
    }
    Map<String, List<String>> allowed = new HashMap<>();
    for (var m : Db.query(c, "SELECT pg_catalog.pg_get_constraintdef(oid) d FROM pg_catalog.pg_constraint WHERE conrelid = " + t.oid() + " AND contype = 'c'")) {
      Sql.literals(m.get("d")).forEach((k, v) -> allowed.computeIfAbsent(k, x -> new ArrayList<>()).addAll(v));
    }
    List<ForeignKey> keys = foreignKeys(c, t);
    int done = 0;
    for (int i = 1; i <= ROWS; i++) {
      // The last row leaves out what is optional; a rejected one is retried with defaults, then with nulls.
      for (int attempt = 0; attempt < 3; attempt++) {
        boolean sparse = attempt == 2 || (i == ROWS && attempt == 0);
        Map<String, String> v = new LinkedHashMap<>();
        for (Column k : columns) {
          if (sparse && !k.notNull()) v.put(k.name(), null);
          else if (attempt != 1 || !k.hasDefault()) v.put(k.name(), pick(c, k, i, allowed));
        }
        for (ForeignKey f : keys) {
          for (int j = 0; j < f.columns().size(); j++) {
            if (v.containsKey(f.columns().get(j))) v.put(f.columns().get(j), f.parents().isEmpty() ? null : f.parents().get((i - 1) % f.parents().size()).get(j));
          }
        }
        if (insert(c, t, columns, v)) {
          done++;
          break;
        }
      }
    }
    return done > 0;
  }

  private static List<ForeignKey> foreignKeys(Connection c, Tables.Table t) throws SQLException {
    List<ForeignKey> out = new ArrayList<>();
    for (var k : Db.query(c, "SELECT oid, confrelid::pg_catalog.regclass::pg_catalog.text p FROM pg_catalog.pg_constraint WHERE contype = 'f' AND conrelid = " + t.oid())) {
      List<String> child = new ArrayList<>();
      StringJoiner parent = new StringJoiner(", ");
      for (var m : Db.query(c, "SELECT a.attname x, b.attname y FROM pg_catalog.pg_constraint k, unnest(k.conkey, k.confkey) WITH ORDINALITY u(a, b, i)"
          + ", pg_catalog.pg_attribute a, pg_catalog.pg_attribute b WHERE k.oid = " + k.get("oid")
          + " AND a.attrelid = k.conrelid AND a.attnum = u.a AND b.attrelid = k.confrelid AND b.attnum = u.b ORDER BY u.i")) {
        child.add(m.get("x"));
        parent.add(Db.id(m.get("y")) + "::text");
      }
      List<List<String>> rows = new ArrayList<>();
      try (var s = c.createStatement(); var r = s.executeQuery("SELECT " + parent + " FROM " + k.get("p") + " LIMIT " + ROWS)) {
        while (r.next()) {
          List<String> row = new ArrayList<>();
          for (int i = 1; i <= child.size(); i++) row.add(r.getString(i));
          rows.add(row);
        }
      }
      out.add(new ForeignKey(child, rows));
    }
    return out;
  }

  private static boolean insert(Connection c, Tables.Table t, List<Column> columns, Map<String, String> values) {
    StringJoiner names = new StringJoiner(", ");
    StringJoiner marks = new StringJoiner(", ");
    for (Column k : columns) {
      if (!values.containsKey(k.name())) continue;
      names.add(Db.id(k.name()));
      marks.add("?::text::" + k.type());
    }
    String sql = "INSERT INTO " + t.sql() + (values.isEmpty() ? " DEFAULT VALUES" : " (" + names + ") VALUES (" + marks + ")");
    try (PreparedStatement s = c.prepareStatement(sql)) {
      int i = 1;
      for (Column k : columns) if (values.containsKey(k.name())) s.setString(i++, values.get(k.name()));
      s.executeUpdate();
      return true;
    } catch (SQLException e) {
      return false;
    }
  }

  private String pick(Connection c, Column k, int i, Map<String, List<String>> allowed) throws SQLException {
    String name = k.name().toLowerCase(Locale.ROOT);
    List<String> must = allowed.getOrDefault(name, List.of());
    if (!must.isEmpty()) return must.get((i - 1) % must.size());
    List<String> may = wanted.getOrDefault(name, List.of());
    if (!may.isEmpty() && i < ROWS - 1) return may.get((i - 1) % may.size());
    if (k.isEnum()) return label(c, k.type(), i);
    if (k.base().startsWith("_")) return "{}";
    if (!looks.containsKey(name)) return value(k, k.base(), i);
    String expected = looks.get(name);
    String label = label(c, expected, i);
    return label == null ? value(k, expected, i) : label;
  }

  /** The type may not exist yet, when the migration itself creates it. */
  private String label(Connection c, String type, int i) throws SQLException {
    var labels = Db.query(c, "SELECT e.enumlabel l FROM pg_catalog.pg_enum e WHERE e.enumtypid = pg_catalog.to_regtype(" + Db.literal(type) + ") ORDER BY e.enumsortorder").stream().map(m -> m.get("l")).toList();
    if (labels.isEmpty()) {
      String last = type.substring(type.lastIndexOf('.') + 1).replace("\"", "");
      Matcher m = Pattern.compile("(?i)create\\s+type\\s+[\\w\".]*?\"?\\b" + Pattern.quote(last) + "\"?\\s+as\\s+enum\\s*\\(([^)]*)\\)").matcher(migration);
      if (m.find()) labels = Pattern.compile("'((?:[^']|'')*)'").matcher(m.group(1)).results().map(x -> x.group(1).replace("''", "'")).toList();
    }
    return labels.isEmpty() ? null : labels.get((i - 1) % labels.size());
  }

  private static String value(Column k, String type, int i) {
    return switch (type) {
      case "int2", "int4", "int8", "oid", "smallint", "integer", "bigint" -> String.valueOf(k.key() ? 9000 + i : i);
      case "numeric", "float4", "float8", "money", "real", "double precision" -> i + ".75";
      case "bool", "boolean" -> String.valueOf(i % 2 == 1);
      case "uuid" -> "00000000-0000-4000-8000-%012d".formatted(i);
      case "date" -> "2026-01-0" + i;
      case "timestamp", "timestamptz", "timestamp with time zone" -> "2026-01-0" + i + " 10:00:00";
      case "time", "timetz", "time with time zone" -> "10:0" + i + ":00";
      case "interval" -> i + " days";
      case "json", "jsonb" -> "{\"sample\": " + i + "}";
      case "bytea" -> "\\x0" + i;
      case "inet", "cidr" -> "192.0.2." + i;
      case "tsvector" -> "sample";
      default -> {
        String s = "sample " + k.name() + " " + i;
        if (k.length() == 0 || s.length() <= k.length()) yield s;
        yield k.length() < 3 ? String.valueOf(i) : ("s" + i + s).substring(0, k.length());
      }
    };
  }
}
