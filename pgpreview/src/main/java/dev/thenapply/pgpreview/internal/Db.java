package dev.thenapply.pgpreview.internal;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** The little JDBC that everything else needs. */
final class Db {
  /** Fixed output, so that the same value always reads as the same text. */
  static final List<String> PLAIN_OUTPUT = List.of(
      "datestyle = 'ISO, YMD'", "intervalstyle = 'postgres'", "timezone = 'UTC'",
      "extra_float_digits = 1", "bytea_output = 'hex'", "search_path = ''");

  private Db() {}

  static void exec(Connection c, String sql) throws SQLException {
    try (Statement s = c.createStatement()) {
      s.execute(sql);
    }
  }

  static List<Map<String, String>> query(Connection c, String sql) throws SQLException {
    try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(sql)) {
      var meta = r.getMetaData();
      List<Map<String, String>> rows = new ArrayList<>();
      while (r.next()) {
        Map<String, String> row = new HashMap<>();
        for (int i = 1; i <= meta.getColumnCount(); i++) row.put(meta.getColumnLabel(i), r.getString(i));
        rows.add(row);
      }
      return rows;
    }
  }

  static String one(Connection c, String sql) throws SQLException {
    try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(sql)) {
      return r.next() ? r.getString(1) : null;
    }
  }

  static String id(String name) {
    return '"' + name.replace("\"", "\"\"") + '"';
  }

  static String literal(String value) {
    if (value == null) return "NULL";
    String quoted = "'" + value.replace("'", "''") + "'";
    return value.indexOf('\\') < 0 ? quoted : "E" + quoted.replace("\\", "\\\\");
  }

  static void plainOutput(Connection c, boolean local) throws SQLException {
    for (String s : PLAIN_OUTPUT) exec(c, "SET " + (local ? "LOCAL " : "") + s);
  }
}
