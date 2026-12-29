package dev.thenapply.pgpreview.internal;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Every object of the database with its definition, and the differences between two readings. */
final class Schema {
  enum Kind {
    SCHEMA, EXTENSION, TYPE, SEQUENCE, TABLE, COLUMN, FUNCTION, CONSTRAINT, INDEX, VIEW, MATERIALIZED_VIEW, TRIGGER, POLICY, COMMENT, GRANT;

    String text() {
      return name().toLowerCase(java.util.Locale.ROOT).replace('_', ' ');
    }
  }

  /**
   * @param oid identity that survives a rename
   * @param sub column number, or 0
   * @param parent quoted name of the table it belongs to, or ""
   * @param name quoted name, as SQL would write it
   * @param definition everything else; for indexes and triggers, "~" stands for the table
   */
  record Item(Kind kind, long oid, int sub, String parent, String name, String definition) {
    String id() {
      return kind + ":" + oid + ":" + sub;
    }

    String path() {
      return kind + ":" + parent + ":" + name;
    }

    String display() {
      String full = parent.isEmpty() || kind == Kind.INDEX ? name : parent + "." + name;
      return full.replaceFirst("^public\\.", "");
    }
  }

  /** Either side is null when the object was added or removed. */
  record Change(Item before, Item after) {
    Kind kind() {
      return (before != null ? before : after).kind();
    }

    boolean renamed() {
      return before != null && after != null && !(before.name().equals(after.name()));
    }

    boolean altered() {
      return before != null && after != null && !before.definition().equals(after.definition());
    }
  }

  private static final String USER_SCHEMA = "n.nspname !~ '^pg_' AND n.nspname <> 'information_schema'";

  private static String notFromExtension(String catalog, String oid) {
    return " AND NOT EXISTS (SELECT 1 FROM pg_depend d WHERE d.classid = '" + catalog + "'::regclass AND d.objid = " + oid + " AND d.deptype = 'e')";
  }

  private Schema() {}

  /** Read with an empty search path, so every name comes qualified. */
  static List<Item> read(Connection c, String history) throws SQLException {
    String skip = " AND c.relname <> " + Db.literal(history);
    List<Item> out = new ArrayList<>();
    add(out, c, Kind.SCHEMA, "SELECT n.oid, 0 s, '' p, quote_ident(n.nspname) n, '' d FROM pg_namespace n WHERE " + USER_SCHEMA + notFromExtension("pg_namespace", "n.oid"));
    add(out, c, Kind.EXTENSION, "SELECT e.oid, 0 s, '' p, quote_ident(e.extname) n, e.extversion || ' in ' || n.nspname d FROM pg_extension e JOIN pg_namespace n ON n.oid = e.extnamespace WHERE e.extname <> 'plpgsql'");
    add(out, c, Kind.TYPE, "SELECT t.oid, 0 s, '' p, format_type(t.oid, NULL) n, CASE t.typtype"
        + " WHEN 'e' THEN 'ENUM (' || (SELECT string_agg(quote_literal(enumlabel), ', ' ORDER BY enumsortorder) FROM pg_enum WHERE enumtypid = t.oid) || ')'"
        + " WHEN 'd' THEN 'DOMAIN ' || format_type(t.typbasetype, t.typtypmod) || COALESCE(' DEFAULT ' || t.typdefault, '') || CASE WHEN t.typnotnull THEN ' NOT NULL' ELSE '' END"
        + " || COALESCE((SELECT string_agg(' CONSTRAINT ' || quote_ident(conname) || ' ' || pg_get_constraintdef(oid), '' ORDER BY conname) FROM pg_constraint WHERE contypid = t.oid AND contype = 'c'), '')"
        + " WHEN 'c' THEN '(' || (SELECT string_agg(quote_ident(attname) || ' ' || format_type(atttypid, atttypmod), ', ' ORDER BY attnum) FROM pg_attribute WHERE attrelid = t.typrelid AND attnum > 0 AND NOT attisdropped) || ')'"
        + " ELSE t.typtype::text END d FROM pg_type t JOIN pg_namespace n ON n.oid = t.typnamespace LEFT JOIN pg_class c ON c.oid = t.typrelid"
        + " WHERE " + USER_SCHEMA + " AND (t.typtype IN ('e', 'd', 'r') OR (t.typtype = 'c' AND c.relkind = 'c'))" + notFromExtension("pg_type", "t.oid"));
    add(out, c, Kind.SEQUENCE, "SELECT c.oid, 0 s, '' p, c.oid::regclass::text n, 'AS ' || format_type(q.seqtypid, NULL) || ' INCREMENT BY ' || q.seqincrement || ' MINVALUE ' || q.seqmin || ' MAXVALUE ' || q.seqmax"
        + " || ' START WITH ' || q.seqstart || ' CACHE ' || q.seqcache || CASE WHEN q.seqcycle THEN ' CYCLE' ELSE ' NO CYCLE' END || COALESCE((SELECT ' OWNED BY ' || d.refobjid::regclass || '.' || quote_ident(a.attname) FROM pg_depend d JOIN pg_attribute a ON a.attrelid = d.refobjid AND a.attnum = d.refobjsubid WHERE d.classid = 'pg_class'::regclass AND d.objid = c.oid AND d.deptype = 'a' AND d.refobjsubid > 0), '') d FROM pg_class c JOIN pg_sequence q ON q.seqrelid = c.oid JOIN pg_namespace n ON n.oid = c.relnamespace"
        + " WHERE " + USER_SCHEMA + " AND NOT EXISTS (SELECT 1 FROM pg_depend d WHERE d.objid = c.oid AND d.classid = 'pg_class'::regclass AND d.deptype IN ('i', 'e'))");
    add(out, c, Kind.TABLE, "SELECT c.oid, 0 s, '' p, c.oid::regclass::text n, CASE c.relpersistence WHEN 'u' THEN 'UNLOGGED' ELSE '' END || COALESCE(' PARTITION BY ' || pg_get_partkeydef(c.oid), '')"
        + " || COALESCE(' PARTITION OF ' || (SELECT string_agg(inhparent::regclass::text, ', ') FROM pg_inherits WHERE inhrelid = c.oid) || ' ' || COALESCE(pg_get_expr(c.relpartbound, c.oid), '(inherits)'), '')"
        + " || COALESCE(' WITH (' || array_to_string(c.reloptions, ', ') || ')', '') || CASE WHEN c.relrowsecurity THEN ' ROW LEVEL SECURITY' ELSE '' END || CASE WHEN c.relforcerowsecurity THEN ' FORCED' ELSE '' END d"
        + " FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace WHERE c.relkind IN ('r', 'p', 'f') AND " + USER_SCHEMA + skip + notFromExtension("pg_class", "c.oid"));
    add(out, c, Kind.COLUMN, "SELECT c.oid, a.attnum s, c.oid::regclass::text p, quote_ident(a.attname) n, format_type(a.atttypid, a.atttypmod)"
        + " || CASE WHEN a.attcollation <> t.typcollation THEN ' COLLATE ' || (SELECT quote_ident(collname) FROM pg_collation WHERE oid = a.attcollation) ELSE '' END"
        + " || CASE WHEN a.attgenerated = 's' THEN ' GENERATED ALWAYS AS (' || pg_get_expr(f.adbin, f.adrelid) || ') STORED' WHEN a.attgenerated = 'v' THEN ' GENERATED ALWAYS AS (' || pg_get_expr(f.adbin, f.adrelid) || ') VIRTUAL'"
        + " WHEN f.adbin IS NOT NULL THEN ' DEFAULT ' || pg_get_expr(f.adbin, f.adrelid) ELSE '' END"
        + " || CASE a.attidentity WHEN 'a' THEN ' GENERATED ALWAYS AS IDENTITY' WHEN 'd' THEN ' GENERATED BY DEFAULT AS IDENTITY' ELSE '' END || CASE WHEN a.attnotnull THEN ' NOT NULL' ELSE '' END d"
        + " FROM pg_attribute a JOIN pg_class c ON c.oid = a.attrelid JOIN pg_namespace n ON n.oid = c.relnamespace JOIN pg_type t ON t.oid = a.atttypid LEFT JOIN pg_attrdef f ON f.adrelid = c.oid AND f.adnum = a.attnum"
        + " WHERE c.relkind IN ('r', 'p', 'f') AND a.attnum > 0 AND NOT a.attisdropped AND " + USER_SCHEMA + skip + notFromExtension("pg_class", "c.oid") + " ORDER BY c.oid, a.attnum");
    add(out, c, Kind.CONSTRAINT, "SELECT k.oid, 0 s, k.conrelid::regclass::text p, quote_ident(k.conname) n, pg_get_constraintdef(k.oid) d FROM pg_constraint k JOIN pg_class c ON c.oid = k.conrelid JOIN pg_namespace n ON n.oid = c.relnamespace"
        + " WHERE k.contype IN ('p', 'u', 'f', 'c', 'x') AND k.conparentid = 0 AND k.conislocal AND " + USER_SCHEMA + skip + notFromExtension("pg_class", "c.oid"));
    add(out, c, Kind.INDEX, "SELECT i.indexrelid oid, 0 s, i.indrelid::regclass::text p, i.indexrelid::regclass::text n, replace(replace(pg_get_indexdef(i.indexrelid), ' ON ONLY ', ' ON '), ' ON ' || i.indrelid::regclass || ' ', ' ON ~ ') || CASE WHEN i.indisvalid THEN '' ELSE ' INVALID' END d"
        + " FROM pg_index i JOIN pg_class c ON c.oid = i.indrelid JOIN pg_namespace n ON n.oid = c.relnamespace WHERE NOT EXISTS (SELECT 1 FROM pg_constraint k WHERE k.conindid = i.indexrelid AND k.contype IN ('p', 'u', 'x'))"
        + " AND NOT EXISTS (SELECT 1 FROM pg_inherits h WHERE h.inhrelid = i.indexrelid) AND " + USER_SCHEMA + skip + notFromExtension("pg_class", "c.oid"));
    add(out, c, Kind.VIEW, viewSql("v"));
    add(out, c, Kind.MATERIALIZED_VIEW, viewSql("m"));
    add(out, c, Kind.FUNCTION, "SELECT f.oid, 0 s, '' p, f.oid::regprocedure::text n, CASE WHEN f.prokind IN ('f', 'p', 'w') THEN pg_get_functiondef(f.oid) ELSE 'aggregate' END d FROM pg_proc f JOIN pg_namespace n ON n.oid = f.pronamespace WHERE " + USER_SCHEMA + notFromExtension("pg_proc", "f.oid"));
    add(out, c, Kind.TRIGGER, "SELECT g.oid, 0 s, g.tgrelid::regclass::text p, quote_ident(g.tgname) n, replace(pg_get_triggerdef(g.oid), ' ON ' || g.tgrelid::regclass || ' ', ' ON ~ ') || CASE g.tgenabled WHEN 'O' THEN '' ELSE ' [' || g.tgenabled::text || ']' END d"
        + " FROM pg_trigger g JOIN pg_class c ON c.oid = g.tgrelid JOIN pg_namespace n ON n.oid = c.relnamespace WHERE NOT g.tgisinternal AND g.tgparentid = 0 AND " + USER_SCHEMA + skip);
    add(out, c, Kind.POLICY, "SELECT o.oid, 0 s, o.polrelid::regclass::text p, quote_ident(o.polname) n, CASE WHEN o.polpermissive THEN 'AS PERMISSIVE' ELSE 'AS RESTRICTIVE' END || ' FOR ' || CASE o.polcmd WHEN 'r' THEN 'SELECT' WHEN 'a' THEN 'INSERT' WHEN 'w' THEN 'UPDATE' WHEN 'd' THEN 'DELETE' ELSE 'ALL' END"
        + " || ' TO ' || COALESCE((SELECT string_agg(quote_ident(rolname), ', ' ORDER BY rolname) FROM pg_roles WHERE oid = ANY (o.polroles)), 'PUBLIC') || COALESCE(' USING (' || pg_get_expr(o.polqual, o.polrelid) || ')', '') || COALESCE(' WITH CHECK (' || pg_get_expr(o.polwithcheck, o.polrelid) || ')', '') d"
        + " FROM pg_policy o JOIN pg_class c ON c.oid = o.polrelid JOIN pg_namespace n ON n.oid = c.relnamespace WHERE " + USER_SCHEMA);
    add(out, c, Kind.COMMENT, "SELECT e.objoid oid, e.objsubid s, c.oid::regclass::text p, CASE WHEN e.objsubid = 0 THEN CASE c.relkind WHEN 'v' THEN 'VIEW' WHEN 'm' THEN 'MATERIALIZED VIEW' WHEN 'S' THEN 'SEQUENCE' WHEN 'i' THEN 'INDEX' ELSE 'TABLE' END ELSE (SELECT quote_ident(attname) FROM pg_attribute WHERE attrelid = c.oid AND attnum = e.objsubid) END n, e.description d"
        + " FROM pg_description e JOIN pg_class c ON c.oid = e.objoid JOIN pg_namespace n ON n.oid = c.relnamespace WHERE e.classoid = 'pg_class'::regclass AND " + USER_SCHEMA + skip + notFromExtension("pg_class", "c.oid"));
    add(out, c, Kind.GRANT, "SELECT c.oid, 0 s, c.oid::regclass::text p, CASE WHEN x.grantee = 0 THEN 'PUBLIC' ELSE quote_ident(pg_get_userbyid(x.grantee)) END n, string_agg(x.privilege_type || CASE WHEN x.is_grantable THEN ' (grantable)' ELSE '' END, ', ' ORDER BY x.privilege_type) d"
        + " FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace, aclexplode(c.relacl) x WHERE c.relkind IN ('r', 'p', 'v', 'm', 'S', 'f') AND x.grantee <> c.relowner AND " + USER_SCHEMA + skip + notFromExtension("pg_class", "c.oid") + " GROUP BY c.oid, x.grantee");
    return out;
  }

  private static String viewSql(String kind) {
    return "SELECT c.oid, 0 s, '' p, c.oid::regclass::text n, pg_get_viewdef(c.oid) || COALESCE(' WITH (' || array_to_string(c.reloptions, ', ') || ')', '') || CASE WHEN c.relispopulated THEN '' ELSE ' WITH NO DATA' END d FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace WHERE c.relkind = '" + kind
        + "' AND " + USER_SCHEMA + notFromExtension("pg_class", "c.oid");
  }

  private static void add(List<Item> out, Connection c, Kind kind, String sql) throws SQLException {
    for (var m : Db.query(c, sql)) {
      out.add(new Item(kind, Long.parseLong(m.get("oid")), Integer.parseInt(m.get("s")), m.get("p"), m.get("n"), m.get("d") == null ? "" : m.get("d")));
    }
  }

  /** Differences by identity, so that renaming a table does not look like losing it. */
  static List<Change> diff(List<Item> before, List<Item> after) {
    Map<String, Item> left = new LinkedHashMap<>();
    after.forEach(i -> left.put(key(i), i));
    List<Item> removed = new ArrayList<>();
    List<Change> out = new ArrayList<>();
    for (Item b : before) {
      Item a = left.remove(key(b));
      if (a == null) removed.add(b);
      else if (!a.name().equals(b.name()) || !a.definition().equals(b.definition())) out.add(new Change(b, a));
    }
    // Dropped and created again under the same name: one change, not two.
    Map<String, Item> byPath = new LinkedHashMap<>();
    left.values().forEach(i -> byPath.put(i.path(), i));
    Set<String> gone = new HashSet<>();
    for (Item b : removed) if (b.kind() == Kind.TABLE) gone.add(b.name());
    for (Item b : removed) {
      Item a = b.kind() == Kind.TABLE || b.kind() == Kind.COLUMN || gone.contains(b.parent()) ? null : byPath.remove(b.path());
      if (a == null) out.add(new Change(b, null));
      else if (!a.definition().equals(b.definition())) out.add(new Change(b, a));
      if (a != null) left.remove(key(a));
    }
    left.values().forEach(i -> out.add(new Change(null, i)));
    return out;
  }

  private static String key(Item i) {
    return i.kind() == Kind.GRANT ? i.id() + ":" + i.name() : i.id();
  }

  /** What a table takes with it needs no line of its own. */
  static List<Change> withoutParts(List<Change> all) {
    Set<Long> tables = new HashSet<>();
    Set<String> added = new HashSet<>();
    Set<String> removed = new HashSet<>();
    for (Change c : all) {
      if (c.kind() != Kind.TABLE || (c.before() != null && c.after() != null)) continue;
      (c.before() == null ? added : removed).add((c.before() == null ? c.after() : c.before()).name());
      tables.add((c.before() == null ? c.after() : c.before()).oid());
    }
    return all.stream().filter(c -> {
      if (c.kind() == Kind.TABLE || (c.before() != null && c.after() != null)) return true;
      return c.before() == null ? !added.contains(c.after().parent()) : !removed.contains(c.before().parent());
    }).toList();
  }

  /**
   * PostgreSQL does not always print a definition the way it was given, so a constraint or an index
   * created again can read differently and be the same. This does the same to the original ones, on
   * a copy, and returns how they read then.
   */
  static List<Item> asCreatedAgain(Connection c, String history, List<Item> expected, List<Item> actual) throws SQLException {
    Map<String, String> have = new LinkedHashMap<>();
    actual.forEach(i -> have.put(i.path(), i.definition()));
    List<Item> odd = expected.stream().filter(i -> i.kind() == Kind.CONSTRAINT || i.kind() == Kind.INDEX)
        .filter(i -> have.containsKey(i.path()) && !have.get(i.path()).equals(i.definition())).toList();
    if (odd.isEmpty()) return expected;
    c.setAutoCommit(false);
    try {
      for (Item i : odd) {
        if (i.kind() == Kind.CONSTRAINT) {
          Db.exec(c, "ALTER TABLE " + i.parent() + " DROP CONSTRAINT " + i.name() + ", ADD CONSTRAINT " + i.name() + " " + i.definition());
        } else {
          Db.exec(c, "DROP INDEX " + i.name());
          Db.exec(c, i.definition().replace(" ON ~ ", " ON " + i.parent() + " "));
        }
      }
      return read(c, history);
    } catch (SQLException e) {
      return expected;
    } finally {
      c.rollback();
      c.setAutoCommit(true);
    }
  }

  /** Differences by name, for checking that an undone database is the same one again. */
  static List<String> differences(List<Item> expected, List<Item> actual) {
    Map<String, String> want = new LinkedHashMap<>();
    Map<String, String> have = new LinkedHashMap<>();
    expected.forEach(i -> want.put(i.path(), i.definition()));
    actual.forEach(i -> have.put(i.path(), i.definition()));
    List<String> out = new ArrayList<>();
    for (Item i : expected) {
      String h = have.get(i.path());
      if (h == null) out.add(i.kind().text() + " " + i.display() + " is missing");
      else if (!h.equals(i.definition())) out.add(i.kind().text() + " " + i.display() + " is different");
    }
    for (Item i : actual) if (!want.containsKey(i.path())) out.add(i.kind().text() + " " + i.display() + " is left over");
    return out;
  }
}
