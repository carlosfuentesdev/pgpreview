package dev.thenapply.pgpreview.internal;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.TreeMap;

/** The relations that hold data. Oids and column numbers identify them, so a rename is only a rename. */
final class Tables {
  record Column(int num, String name, String type, boolean key, boolean generated) {}

  /** @param identity relreplident: d(efault), f(ull), n(othing) or i(ndex) */
  record Table(long oid, String schema, String name, char kind, char persistence, char identity, long file, List<Column> columns) {
    String display() {
      return schema.equals("public") ? name : schema + "." + name;
    }

    String sql() {
      return Db.id(schema) + "." + Db.id(name);
    }

    List<Integer> key() {
      return columns.stream().filter(Column::key).map(Column::num).toList();
    }

    List<String> shape() {
      return columns.stream().map(c -> c.num() + " " + c.type()).toList();
    }

    Map<Integer, Column> byNumber() {
      Map<Integer, Column> m = new LinkedHashMap<>();
      columns.forEach(c -> m.put(c.num(), c));
      return m;
    }

    Map<String, Integer> numbers() {
      Map<String, Integer> m = new HashMap<>();
      columns.forEach(c -> m.put(c.name(), c.num()));
      return m;
    }

    /** Whether the journal carries everything needed to follow a row of this table. */
    boolean followed() {
      return kind == 'r' && persistence == 'p' && (identity == 'f' || (identity == 'd' && !key().isEmpty()));
    }
  }

  private Tables() {}

  static Map<Long, Table> read(Connection c, String history) throws SQLException {
    Map<Long, Table> out = new TreeMap<>();
    String sql = """
        SELECT c.oid, n.nspname, c.relname, c.relkind, c.relpersistence, c.relreplident, c.relfilenode,
               a.attnum, a.attname, pg_catalog.format_type(a.atttypid, a.atttypmod),
               COALESCE(a.attnum = ANY (i.indkey), false), a.attgenerated <> ''
        FROM pg_catalog.pg_class c
        JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
        LEFT JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid AND a.attnum > 0 AND NOT a.attisdropped
        LEFT JOIN pg_catalog.pg_index i ON i.indrelid = c.oid AND i.indisprimary
        WHERE (c.relkind = 'r' OR (c.relkind = 'm' AND c.relispopulated)) AND n.nspname !~ '^pg_' AND n.nspname <> 'information_schema'
          AND c.relname <> %s
          AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_depend d WHERE d.objid = c.oid
                          AND d.classid = 'pg_catalog.pg_class'::pg_catalog.regclass AND d.deptype = 'e')
        ORDER BY c.oid, a.attnum""".formatted(Db.literal(history));
    try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(sql)) {
      while (r.next()) {
        long oid = r.getLong(1);
        Table t = out.get(oid);
        if (t == null) {
          t = new Table(oid, r.getString(2), r.getString(3), r.getString(4).charAt(0), r.getString(5).charAt(0),
              r.getString(6).charAt(0), r.getLong(7), new ArrayList<>());
          out.put(oid, t);
        }
        int num = r.getInt(8);
        if (!r.wasNull()) t.columns().add(new Column(num, r.getString(9), r.getString(10), r.getBoolean(11), r.getBoolean(12)));
      }
    }
    return out;
  }

  /** Every row, as text by column number, in physical order. */
  static List<Map<Integer, String>> rows(Connection c, Table t) throws SQLException {
    List<Map<Integer, String>> out = new ArrayList<>();
    if (t.columns().isEmpty()) return out;
    StringJoiner list = new StringJoiner(", ");
    t.columns().forEach(col -> list.add(Db.id(col.name()) + "::pg_catalog.text"));
    try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("SELECT " + list + " FROM ONLY " + t.sql())) {
      while (r.next()) {
        Map<Integer, String> row = new TreeMap<>();
        for (int i = 0; i < t.columns().size(); i++) row.put(t.columns().get(i).num(), r.getString(i + 1));
        out.add(row);
      }
    }
    return out;
  }

  /** Row count and an order-independent sum of row hashes, over columns sorted by name. */
  static String fingerprint(Connection c, Table t) throws SQLException {
    StringJoiner list = new StringJoiner(", ");
    t.columns().stream().map(Column::name).sorted().forEach(n -> list.add(Db.id(n) + "::pg_catalog.text"));
    if (t.columns().isEmpty()) return Db.one(c, "SELECT pg_catalog.count(*) FROM ONLY " + t.sql());
    return Db.one(c, "SELECT pg_catalog.count(*) || ':' || COALESCE(pg_catalog.sum(('x' || pg_catalog.substr("
        + "pg_catalog.md5(ROW(" + list + ")::pg_catalog.text), 1, 16))::pg_catalog.bit(64)::pg_catalog.int8), 0) FROM ONLY " + t.sql());
  }

  static long count(Connection c, Table t) throws SQLException {
    return Long.parseLong(Db.one(c, "SELECT pg_catalog.count(*) FROM ONLY " + t.sql()));
  }
}
