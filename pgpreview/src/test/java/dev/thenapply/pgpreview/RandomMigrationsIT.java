package dev.thenapply.pgpreview;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thenapply.pgpreview.PreviewReport.UndoStatus;
import java.util.Random;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** Made-up migrations from a seed, checked against the oracle. A failure prints the seed and the SQL. */
class RandomMigrationsIT {
  static IntStream seeds() {
    int from = Integer.getInteger("random.from", 1);
    return IntStream.range(from, from + Integer.getInteger("random.count", 12));
  }

  @ParameterizedTest
  @MethodSource("seeds")
  void agreesWithTheOracle(int seed) {
    Random r = new Random(seed);
    StringBuilder main = new StringBuilder();
    int tables = 2 + r.nextInt(3);
    for (int t = 0; t < tables; t++) {
      boolean key = r.nextInt(4) > 0;
      main.append("CREATE ").append(r.nextInt(8) == 0 && t > 0 ? "UNLOGGED " : "").append("TABLE t").append(t).append(" (id int").append(key ? " PRIMARY KEY" : "")
          .append(", v text, n numeric, j jsonb, a text[]);\n");
      main.append("INSERT INTO t").append(t).append(" SELECT g, ").append(text(r)).append(" || (g % 4), CASE WHEN g % 5 = 0 THEN NULL ELSE g / 4.0 END, jsonb_build_object('k', g % 3), ARRAY['x', 'y' || g] FROM generate_series(1, ")
          .append(r.nextInt(60)).append(") g;\n");
      if (!key && r.nextBoolean()) main.append("INSERT INTO t").append(t).append(" SELECT * FROM t").append(t).append(" WHERE id < 5;\n");
    }
    StringBuilder added = new StringBuilder();
    int steps = 1 + r.nextInt(8);
    for (int i = 0; i < steps; i++) added.append(step(r, tables, i)).append(";\n");
    String sql = "seed " + seed + "\n" + main + "---\n" + added;

    var report = Project.with(main.toString()).add(added.toString()).run();
    assertNull(report.failure(), () -> sql + report.failure());
    assertTrue(report.check().observed(), sql);
    assertTrue(report.tables().stream().allMatch(PreviewReport.TableChange::explained), sql);
    Assertions.assertAll(sql, () -> Oracle.check(Project.IMAGE, main.toString(), added.toString(), report));
    assertEquals(UndoStatus.VERIFIED, report.undo().status(), () -> sql + report.undo().reasons());
  }

  private static String text(Random r) {
    return switch (r.nextInt(4)) {
      case 0 -> "'plain'";
      case 1 -> "'it''s, a, list, '";
      case 2 -> "E'back\\\\slash\\n'";
      default -> "' new-tuple: id[integer]:1 ñ€😀'";
    };
  }

  private static String step(Random r, int tables, int i) {
    String t = "t" + r.nextInt(tables);
    String where = switch (r.nextInt(5)) {
      case 0 -> "";
      case 1 -> " WHERE id % 3 = 0";
      case 2 -> " WHERE n IS NULL";
      case 3 -> " WHERE v LIKE '%1'";
      default -> " WHERE id BETWEEN " + r.nextInt(30) + " AND " + (20 + r.nextInt(30));
    };
    return switch (r.nextInt(18)) {
      case 0, 1 -> "UPDATE " + t + " SET v = v || " + text(r) + where;
      case 2 -> "UPDATE " + t + " SET n = NULL, j = j || '{\"z\": [1, null]}'" + where;
      case 3 -> "UPDATE " + t + " SET id = id + " + (1000 * (i + 1)) + where;
      case 4, 5 -> "DELETE FROM " + t + where;
      case 6 -> "INSERT INTO " + t + " (id, v) SELECT g, " + text(r) + " FROM generate_series(" + (100_000 * (i + 1)) + ", " + (100_000 * (i + 1) + r.nextInt(20)) + ") g";
      // The tables without a key repeat some ids, and t0 may have one. Powers of two never add up to the same.
      case 7 -> "INSERT INTO t0 (id, v, n) SELECT DISTINCT ON (id) id + " + (5_000_000 << i) + ", v, n FROM " + t + where;
      case 8 -> "TRUNCATE " + t;
      case 9 -> "CREATE TABLE made" + i + " AS SELECT * FROM " + t + where;
      case 10 -> "UPDATE " + t + " SET a = array_append(a, 'z')" + where;
      case 11 -> "DO $$ BEGIN DELETE FROM " + t + " WHERE id = 1; INSERT INTO " + t + " (id, v) SELECT 9000000 + " + i + ", 'do'; END $$";
      case 12 -> "CREATE INDEX i" + i + " ON " + t + " (v)";
      case 13 -> "ALTER TABLE " + t + " ADD c" + i + " int DEFAULT " + i;
      case 14 -> "ALTER TABLE " + t + " ALTER v TYPE varchar(900)";
      case 15 -> "ALTER TABLE " + t + " ALTER n TYPE numeric(20, 1)";
      case 16 -> "ALTER TABLE " + t + " ADD CONSTRAINT k" + i + " CHECK (id > 0)";
      default -> "WITH x AS (DELETE FROM " + t + " WHERE id % 7 = 0 RETURNING id) INSERT INTO t0 (id, v) SELECT DISTINCT id + " + (5_000_000 << i) + ", 'moved' FROM x";
    };
  }
}
