package dev.thenapply.pgpreview.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SqlTest {
  @Test
  void whatAStatementIs() {
    assertEquals("ALTER TABLE", Sql.kind("/* a /* b */ */ alter table t add x int"));
    assertTrue(Sql.worksOnRows("-- x\nupdate t set a = 1"));
    assertTrue(Sql.worksOnRows("do $$ begin delete from t; end $$"));
    assertTrue(Sql.worksOnRows("with x as (delete from t returning *) insert into u select * from x"));
    assertTrue(Sql.worksOnRows("create table t as select 1"));
    assertFalse(Sql.worksOnRows("create function f() returns void language sql as $$ delete from t $$"));
    assertFalse(Sql.worksOnRows("create table t (updated text, x int)"));
    assertFalse(Sql.worksOnRows("select 1"));
    assertTrue(Sql.needsRows("alter table t alter column a type int using a::int"));
    assertFalse(Sql.needsRows("alter table t add column a int"));
    assertEquals("Od d", Sql.withoutValues("UPDATE ONLY public.\"Od d\" SET a = 1"));
    assertEquals("t", Sql.withoutValues("DELETE FROM app.T WHERE a = 1"));
    assertNull(Sql.withoutValues("ALTER TABLE t ADD x int"));
    assertEquals("SELECT '-- no' , 1", Sql.brief("SELECT '-- no' /* yes */, 1;", 100));
  }

  @Test
  void constantsByColumn() {
    assertEquals(Map.of("status", List.of("a", "it's"), "kind", List.of("k")), Sql.literals("WHERE status IN ('a', 'it''s') AND \"kind\" = 'k'"));
    assertEquals(List.of("free", "lent"), Sql.literals("CHECK ((status = ANY (ARRAY['free'::text, 'lent'::text])))").get("status"));
    Sql.literals("a = '" + "x''".repeat(200_000) + "'");
    // The undo script carries rows, and its messages must not.
    assertEquals("UPDATE public.t", Sql.withoutValues("UPDATE public.t SET name = 'Juan' WHERE id = 1"));
    assertEquals("DELETE FROM public.t", Sql.withoutValues("DELETE FROM public.t WHERE name = 'Juan'"));
    assertEquals("INSERT INTO public.t (id, name)", Sql.withoutValues("INSERT INTO public.t (id, name) OVERRIDING SYSTEM VALUE VALUES\n  (1, 'Juan')"));
  }

  @Test
  void linesInOrder() {
    var l = new Sql.Lines("-- a\nSELECT 1;\n\nSELECT 1;\r\n/* b */ UPDATE t\nSET a = ${x};");
    assertEquals(2, l.next("SELECT 1;"));
    assertEquals(4, l.next("SELECT 1;"));
    assertEquals(5, l.next("/* b */ UPDATE t\nSET a = 3;"));
    assertEquals(0, l.next("DROP TABLE x"));
  }

  @Test
  void journalLines() {
    var d = TestDecoding.parse("table public.\"Od\"\"d, t\": UPDATE: old-key: id[integer]:1 new-tuple: id[integer]:2 \"a b\"[text[]]:'{a,''b''}' big[text]:unchanged-toast-datum e[\"my ]type\"]:'x' n[numeric]:null b[bit]:B'101' f[boolean]:true");
    assertEquals(List.of(List.of("public", "Od\"d, t")), d.tables);
    assertEquals(Map.of("id", "1"), d.old);
    assertEquals("{a,'b'}", d.now.get("a b"));
    assertEquals("101", d.now.get("b"));
    assertTrue(d.unchanged.contains("big"));
    assertNull(d.now.get("n"));
    assertEquals(2, TestDecoding.parse("table a.b, a.\"C d\": TRUNCATE: cascade").tables.size());
    assertTrue(TestDecoding.parse("table a.b: DELETE: (no-tuple-data)").noData);
    assertNull(TestDecoding.parse("COMMIT"));
  }
}
