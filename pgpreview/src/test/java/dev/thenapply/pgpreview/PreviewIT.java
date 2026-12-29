package dev.thenapply.pgpreview;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thenapply.pgpreview.PreviewReport.Blocks;
import dev.thenapply.pgpreview.PreviewReport.DiffKind;
import dev.thenapply.pgpreview.PreviewReport.Operation;
import dev.thenapply.pgpreview.PreviewReport.SchemaAction;
import dev.thenapply.pgpreview.PreviewReport.UndoStatus;
import dev.thenapply.pgpreview.report.Json;
import dev.thenapply.pgpreview.report.Markdown;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** The whole thing against a real PostgreSQL. */
class PreviewIT {
  static final String COURSES = """
      CREATE TABLE course (id int PRIMARY KEY, topics text NOT NULL, settings jsonb);
      CREATE TABLE student (id int PRIMARY KEY, email text, active boolean);
      CREATE TABLE enrolment (student_id int REFERENCES student ON DELETE CASCADE, course_id int REFERENCES course, PRIMARY KEY (student_id, course_id));
      INSERT INTO course VALUES
        (12, 'Git, Docker, Continuous integration, Testing, Java, SQL, Linux', '{"limits": {"seats": 30}}'),
        (15, 'HTML, CSS, JavaScript', '{"limits": {"seats": 30}}');
      INSERT INTO student VALUES (4, 'ana@example.com', false), (5, 'luis@example.com', true);
      INSERT INTO enrolment VALUES (4, 12), (5, 12);
      """;

  @Test
  void showsTheItemThatDisappearsFromAList() {
    var r = Project.with(COURSES).add("""
        -- Adds a topic to the course.
        UPDATE course SET topics = 'Git, Docker, Testing, Java, SQL, Linux, Containers' WHERE id = 12;

        UPDATE course SET settings = '{"limits": {"seats": 25}}' WHERE id = 15;
        DELETE FROM student WHERE id = 4;
        ALTER TABLE course ADD COLUMN level int DEFAULT 1;
        """).run();
    assertNull(r.failure());
    var course = r.table("course").orElseThrow();
    assertEquals(2, course.updated());
    assertEquals(0, course.deleted());
    var list = course.rows().stream().filter(x -> x.key().get("id").equals("12")).findFirst().orElseThrow();
    var topics = list.cell("topics").orElseThrow().diff();
    assertEquals(DiffKind.LIST, topics.kind());
    assertEquals(List.of("Continuous integration"), topics.removed());
    assertEquals(List.of("Containers"), topics.added());
    assertEquals(6, topics.same());
    assertEquals(List.of(1), list.statements());
    assertEquals(2, r.statements().get(0).line());
    var json = course.rows().stream().filter(x -> x.key().get("id").equals("15")).findFirst().orElseThrow().cell("settings").orElseThrow();
    assertEquals(new PreviewReport.PathChange("/limits/seats", "30", "25"), json.diff().paths().get(0));
    assertEquals(1, r.table("student").orElseThrow().deleted());
    assertEquals("student", r.table("enrolment").orElseThrow().rows().get(0).via());
    assertTrue(r.schema().stream().anyMatch(c -> c.action() == SchemaAction.ADDED && c.name().equals("course.level")), r.schema()::toString);
    assertTrue(r.statements().get(3).locks().stream().anyMatch(l -> l.table().equals("course") && l.blocks() == Blocks.READS_AND_WRITES), r.statements()::toString);
    assertEquals(List.of(), r.statements().get(3).rewrites());
    assertEquals(UndoStatus.VERIFIED, r.undo().status(), r.undo()::toString);
    assertTrue(r.check().observed());
    assertEquals(r.check().changes(), r.check().explained());
    assertFalse(r.inconclusive());

    var safe = Redaction.standard().apply(r);
    String comment = Markdown.render(safe, "es", 60_000);
    assertFalse(Json.write(safe).contains("ana@example.com"));
    assertFalse(comment.contains("ana"));
    assertTrue(comment.contains("Continuous integration"));
    assertEquals(safe, Json.read(Json.write(safe), PreviewReport.class));
    System.out.println("=== sample comment\n" + comment + "=== end");
  }

  static Arguments c(String name, String main, String added) {
    return Arguments.of(name, main, added);
  }

  static Stream<Arguments> cases() {
    String t = "CREATE TABLE t (id int PRIMARY KEY, v text); INSERT INTO t VALUES (1, 'a'), (2, 'b');";
    return Stream.of(
        c("same row twice", t, "UPDATE t SET v = 'x'; UPDATE t SET v = 'y';"),
        c("born and gone", t, "INSERT INTO t VALUES (3, 'c'); DELETE FROM t WHERE id = 3;"),
        c("key changes", t, "UPDATE t SET id = id + 10; UPDATE t SET v = 'x' WHERE id = 11;"),
        c("no key, duplicates", "CREATE TABLE t (v text); INSERT INTO t VALUES ('a'), ('a'), (NULL);", "DELETE FROM t WHERE ctid = (SELECT min(ctid) FROM t WHERE v = 'a'); UPDATE t SET v = 'z' WHERE v IS NULL;"),
        c("no key, made and fixed inside", t, "CREATE TABLE n (v text, k int); INSERT INTO n VALUES ('a', 1), ('b', 2); UPDATE n SET k = 9 WHERE v = 'a'; DELETE FROM n WHERE v = 'b';"),
        c("truncate cascade", t + "CREATE TABLE u (id int PRIMARY KEY, t int REFERENCES t); INSERT INTO u VALUES (1, 1);", "TRUNCATE t CASCADE; INSERT INTO t VALUES (9, 'n');"),
        c("trigger", t + "CREATE TABLE log (id serial PRIMARY KEY, m text); CREATE FUNCTION f() RETURNS trigger LANGUAGE plpgsql AS $$BEGIN INSERT INTO log (m) VALUES (NEW.v); RETURN NEW; END$$; CREATE TRIGGER g BEFORE UPDATE ON t FOR EACH ROW EXECUTE FUNCTION f();", "UPDATE t SET v = 'x' WHERE id = 1;"),
        c("moves partition", "CREATE TABLE p (id int, k int, v text, PRIMARY KEY (id, k)) PARTITION BY LIST (k); CREATE TABLE p1 PARTITION OF p FOR VALUES IN (1); CREATE TABLE p2 PARTITION OF p FOR VALUES IN (2); INSERT INTO p VALUES (1, 1, 'a'), (2, 2, 'b');", "UPDATE p SET k = 2 WHERE id = 1;"),
        c("large value", "CREATE TABLE t (id int PRIMARY KEY, big text, n int); ALTER TABLE t ALTER big SET STORAGE EXTERNAL; INSERT INTO t VALUES (1, repeat('0123456789', 2000), 1);", "UPDATE t SET n = 2;"),
        c("type change loses decimals", "CREATE TABLE t (id int PRIMARY KEY, p numeric); INSERT INTO t VALUES (1, 1.75), (2, 2);", "UPDATE t SET p = 3.5 WHERE id = 1; ALTER TABLE t ALTER p TYPE int USING trunc(p)::int; UPDATE t SET p = p + 1;"),
        c("drop column", t, "ALTER TABLE t DROP COLUMN v; ALTER TABLE t ADD n int DEFAULT 7; UPDATE t SET n = 8 WHERE id = 1;"),
        c("drop table", t + "CREATE INDEX t_v ON t (v); COMMENT ON TABLE t IS 'it''s'; COMMENT ON COLUMN t.v IS 'c';", "DROP TABLE t;"),
        c("renames", t, "UPDATE t SET v = 'x'; ALTER TABLE t RENAME TO t2; ALTER TABLE t2 RENAME v TO w; UPDATE t2 SET w = 'y' WHERE id = 2;"),
        c("swapped names", t + "CREATE TABLE u (id int PRIMARY KEY, v text); INSERT INTO u VALUES (1, 'u');", "ALTER TABLE t RENAME TO x; ALTER TABLE u RENAME TO t; ALTER TABLE x RENAME TO u; UPDATE t SET v = 'was u';"),
        c("replaced table", t + "CREATE INDEX i ON t (v);", "CREATE TABLE n (id int PRIMARY KEY, v text); INSERT INTO n SELECT id, CASE id WHEN 1 THEN 'z' ELSE v END FROM t; DROP TABLE t; ALTER TABLE n RENAME TO t; ALTER INDEX n_pkey RENAME TO t_pkey; CREATE INDEX i ON t (v);"),
        c("swapped columns", "CREATE TABLE t (id int PRIMARY KEY, a text, b text); INSERT INTO t VALUES (1, 'a', 'b');", "ALTER TABLE t RENAME a TO x; ALTER TABLE t RENAME b TO a; ALTER TABLE t RENAME x TO b;"),
        c("rewritten without a key", "CREATE TABLE t (v text, n numeric); INSERT INTO t VALUES ('a', 1.5), ('b', 2.5), ('b', 2.5);", "UPDATE t SET n = 9.5 WHERE v = 'a'; ALTER TABLE t ALTER n TYPE int USING trunc(n)::int;"),
        c("unlogged", "CREATE UNLOGGED TABLE t (id int PRIMARY KEY, v text); INSERT INTO t VALUES (1, 'a');", "UPDATE t SET v = 'b';"),
        c("unlogged, emptied after a rewrite", "CREATE UNLOGGED TABLE t (id int PRIMARY KEY, n numeric); INSERT INTO t VALUES (1, 1.25), (2, 2);", "ALTER TABLE t ALTER n TYPE numeric(20, 1); TRUNCATE t;"),
        c("alike without a key, with another text type", "CREATE TABLE t (id int, v text); INSERT INTO t SELECT g % 4, 'v' || g % 4 FROM generate_series(1, 40) g;", "ALTER TABLE t ALTER v TYPE varchar(90); UPDATE t SET v = v || '!';"),
        c("alike without a key, after rounding", "CREATE TABLE t (id int, n numeric); INSERT INTO t VALUES (1, 1.5), (1, 1.25), (1, 1.35), (1, 1.25), (1, 2), (1, 2.5), (2, 3);", "ALTER TABLE t ALTER n TYPE numeric(20, 1); UPDATE t SET n = n + 1 WHERE n < 1.5; INSERT INTO t VALUES (1, 7);"),
        c("alike without a key, after losing a column", "CREATE TABLE t (id int, v text); INSERT INTO t VALUES (1, 'a'), (1, 'b'), (1, NULL), (2, 'c');", "ALTER TABLE t DROP v;"),
        c("a row that looks like another once restored", "CREATE TABLE t (id int, n numeric); INSERT INTO t VALUES (3, 1.11), (2, 1.22), (1, 1.33);", "ALTER TABLE t ALTER n TYPE numeric(20, 1); UPDATE t SET id = id + 1;"),
        c("wider key", t, "ALTER TABLE t ALTER id TYPE bigint; UPDATE t SET v = 'x' WHERE id = 2;"),
        c("materialized view", t + "CREATE MATERIALIZED VIEW m AS SELECT v FROM t;", "INSERT INTO t VALUES (3, 'c'); REFRESH MATERIALIZED VIEW m;"),
        c("commit trigger", t + "CREATE TABLE log (id serial PRIMARY KEY, m text); CREATE FUNCTION f() RETURNS trigger LANGUAGE plpgsql AS $$BEGIN INSERT INTO log (m) VALUES (NEW.v); RETURN NULL; END$$; CREATE CONSTRAINT TRIGGER g AFTER INSERT ON t DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION f();", "INSERT INTO t VALUES (3, 'c');"),
        c("rolled back inside", t, "DO $$BEGIN BEGIN UPDATE t SET v = 'lost'; RAISE EXCEPTION 'x'; EXCEPTION WHEN raise_exception THEN NULL; END; UPDATE t SET v = v || '!'; END$$;"),
        c("odd names and text", "CREATE TYPE \"my type\" AS ENUM ('x', 'y'); CREATE TABLE \"Od\"\"d, t: [1]\" (\"i d\" int PRIMARY KEY, tags text[], e \"my type\", b bit(3), f float8, q text); INSERT INTO \"Od\"\"d, t: [1]\" VALUES (1, '{a,\"b c\"}', 'x', B'101', 'NaN', E'it''s\\\\n new-tuple: x');", "UPDATE \"Od\"\"d, t: [1]\" SET e = 'y', q = q || ' old-key: null';"),
        c("generated columns", "CREATE TABLE t (id int PRIMARY KEY, a int, g int GENERATED ALWAYS AS (a * 2) STORED, i int GENERATED ALWAYS AS IDENTITY); INSERT INTO t (id, a) VALUES (1, 1), (2, 2);", "UPDATE t SET a = 5 WHERE id = 1; DELETE FROM t WHERE id = 2; INSERT INTO t (id, a) VALUES (3, 3);"),
        c("objects", t, "CREATE VIEW w AS SELECT v FROM t; CREATE INDEX i ON t (v); CREATE TABLE n (id bigserial PRIMARY KEY, t int REFERENCES t); INSERT INTO n (t) VALUES (1); CREATE FUNCTION f() RETURNS int LANGUAGE sql AS 'SELECT 1'; ALTER TABLE t ADD CONSTRAINT short CHECK (length(v) < 9);"),
        c("changed objects", t + "CREATE VIEW w AS SELECT v FROM t; CREATE FUNCTION f() RETURNS int LANGUAGE sql AS 'SELECT 1'; CREATE INDEX i ON t (v);", "CREATE OR REPLACE VIEW w AS SELECT v, id FROM t; CREATE OR REPLACE FUNCTION f() RETURNS int LANGUAGE sql AS 'SELECT 2'; DROP INDEX i; ALTER TABLE t ALTER v SET DEFAULT 'q'; ALTER TABLE t ALTER v SET NOT NULL;"),
        c("enum with one more value", "CREATE TYPE s AS ENUM ('on', 'off'); CREATE TABLE t (id int PRIMARY KEY, e s NOT NULL DEFAULT 'on', l s[], CHECK (e <> 'off' OR id > 0)); INSERT INTO t VALUES (1, 'on', '{on,off}'), (2, 'off', NULL); CREATE INDEX i ON t (id) WHERE e = 'on'; CREATE VIEW w AS SELECT id FROM t WHERE e = 'off';", "ALTER TYPE s ADD VALUE 'idle' BEFORE 'off'; UPDATE t SET l = NULL WHERE id = 1;"),
        c("text becomes an enum", t, "CREATE TYPE s AS ENUM ('a', 'b', 'c'); ALTER TABLE t ALTER v TYPE s USING v::s; ALTER TABLE t ALTER v SET DEFAULT 'c';"),
        c("views on views", t + "CREATE VIEW z AS SELECT id, v FROM t; CREATE VIEW a AS SELECT v FROM z; CREATE MATERIALIZED VIEW m AS SELECT v FROM a; CREATE UNIQUE INDEX mi ON m (v); COMMENT ON VIEW a IS 'x'; GRANT SELECT ON a TO PUBLIC;", "DROP MATERIALIZED VIEW m; DROP VIEW a; DROP VIEW z; ALTER TABLE t ALTER v TYPE varchar(20); CREATE VIEW z AS SELECT v, id FROM t; CREATE VIEW a WITH (security_barrier=true) AS SELECT upper(v) AS v FROM z; CREATE MATERIALIZED VIEW m AS SELECT v FROM a; CREATE INDEX mi ON m (v);"),
        c("view that stays", t + "CREATE VIEW w AS SELECT v FROM t;", "DROP VIEW w; ALTER TABLE t ALTER v TYPE varchar(20); CREATE VIEW w AS SELECT v FROM t;"),
        c("materialized view without data", t + "CREATE MATERIALIZED VIEW m AS SELECT v FROM t WITH NO DATA;", "UPDATE t SET v = 'x' WHERE id = 1; REFRESH MATERIALIZED VIEW m;"),
        c("index made again", t + "CREATE INDEX i ON t (v);", "DROP INDEX i; CREATE UNIQUE INDEX i ON t (v, id);"),
        c("check with a list", "CREATE TABLE t (id int PRIMARY KEY, s varchar(9), CONSTRAINT k CHECK (s IN ('a', 'b'))); INSERT INTO t VALUES (1, 'a');", "ALTER TABLE t DROP CONSTRAINT k; ALTER TABLE t ADD CONSTRAINT k CHECK (s IN ('a', 'b', 'c')); UPDATE t SET s = 'c';"),
        c("privileges and comments", t + "GRANT SELECT ON t TO PUBLIC;", "CREATE TABLE n (id serial PRIMARY KEY); GRANT USAGE ON SEQUENCE n_id_seq TO PUBLIC; GRANT INSERT ON n, t TO PUBLIC; ALTER TABLE t ADD c int; COMMENT ON COLUMN t.c IS 'new'; COMMENT ON TABLE t IS 'old';"),
        c("one takes the name of another", t + "CREATE TABLE u (id int PRIMARY KEY, v text); INSERT INTO u VALUES (7, 'u');", "ALTER TABLE t RENAME TO archive; ALTER TABLE u RENAME TO t; INSERT INTO archive SELECT * FROM t;"),
        c("function used by a default", t, "CREATE FUNCTION f() RETURNS text LANGUAGE sql AS 'SELECT ''q''::text'; CREATE SEQUENCE q; ALTER TABLE t ALTER v SET DEFAULT f(); ALTER TABLE t ADD n int DEFAULT nextval('q');"),
        c("identity that goes and comes", "CREATE TABLE t (id bigint GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, n bigint NOT NULL); INSERT INTO t (n) VALUES (5), (6);", "ALTER TABLE t ALTER id DROP IDENTITY; ALTER TABLE t ALTER n ADD GENERATED ALWAYS AS IDENTITY; INSERT INTO t (id) VALUES (9);"),
        c("identity in a renamed table", "CREATE TABLE t (id bigint GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, v text); INSERT INTO t (v) VALUES ('a');", "ALTER TABLE t RENAME TO u; ALTER SEQUENCE t_id_seq RENAME TO u_id_seq; INSERT INTO u (v) VALUES ('b');"),
        c("commits by itself", t, "CREATE INDEX CONCURRENTLY i ON t (v);"),
        c("own settings", t, "SET LOCAL lock_timeout = '2s'; SET ROLE NONE; UPDATE t SET v = 'x';"),
        c("other output settings", "CREATE TABLE t (id int PRIMARY KEY, d date, z timestamptz, i interval, b bytea); INSERT INTO t VALUES (1, '2026-02-01', '2026-02-01 10:00+00', '1 day', '\\x01');", "SET timezone = 'America/Lima'; SET bytea_output = 'escape'; ALTER TABLE t ADD n int DEFAULT 1; UPDATE t SET d = '2026-04-03', b = '\\x02';"),
        c("copies rows", "CREATE TABLE t (id int PRIMARY KEY, v text); INSERT INTO t SELECT g, 'v' || g FROM generate_series(1, 500) g;", "CREATE TABLE u AS SELECT * FROM t WHERE id % 2 = 0; DELETE FROM t WHERE id % 2 = 0; ALTER TABLE u ADD PRIMARY KEY (id); UPDATE u SET v = upper(v) WHERE id < 100;"));
  }

  /** The two readings must agree, and undoing must give the same database back. */
  @ParameterizedTest(name = "{0}")
  @MethodSource("cases")
  void bothReadingsAgreeAndItCanBeUndone(String name, String main, String added) {
    var r = Project.with(main).add(added).run();
    assertNull(r.failure(), () -> r.failure().toString());
    assertTrue(r.check().observed(), "watching changed the result");
    assertTrue(r.tables().stream().allMatch(PreviewReport.TableChange::explained), r.tables()::toString);
    assertEquals(UndoStatus.VERIFIED, r.undo().status(), () -> r.undo().reasons() + "\n" + String.join(";\n", r.undo().script()));
    Oracle.check(Project.IMAGE, main, added, r);
  }

  @Test
  void saysWhenSomethingCannotBeUndone() {
    var r = Project.with("CREATE TYPE mood AS (a int);").add("ALTER TYPE mood ADD ATTRIBUTE b int;").run();
    assertNull(r.failure());
    assertEquals(UndoStatus.NOT_POSSIBLE, r.undo().status());
    assertEquals(List.of("type mood is different"), r.undo().reasons());
  }

  @Test
  void emptyTablesAreNotSilence() {
    var r = Project.with("CREATE TABLE book (id int PRIMARY KEY, status text NOT NULL CHECK (status IN ('free', 'lent')), note text);")
        .add("UPDATE book SET note = 'gone' WHERE status = 'lent'; ALTER TABLE book ALTER note SET NOT NULL;").run();
    assertNull(r.failure());
    assertTrue(r.tables().isEmpty());
    assertTrue(r.inconclusive());
    assertNotNull(r.synthetic());
    assertEquals(1, r.synthetic().filled());
    assertNotNull(r.synthetic().failure(), "a row without a note should break SET NOT NULL");
    var y = Project.with("CREATE TABLE book (id int PRIMARY KEY, status text NOT NULL CHECK (status IN ('free', 'lent')));").add("UPDATE book SET status = 'free' WHERE status = 'lent';").run();
    assertEquals(2, y.synthetic().tables().get(0).updated());
    assertTrue(Markdown.render(Redaction.standard().apply(y), "en", 60_000).contains("synthetic"));
  }

  /** The first try fails because "sample code 1" is not a uuid; the error says what it should be. */
  @Test
  void inventedTextsLearnTheirFormat() {
    var r = Project.with("CREATE TABLE a (id int PRIMARY KEY, code text NOT NULL, kind text NOT NULL, day text NOT NULL);")
        .add("CREATE TYPE sort AS ENUM ('big', 'small'); ALTER TABLE a ALTER code TYPE uuid USING code::uuid; ALTER TABLE a ALTER kind TYPE sort USING kind::sort; ALTER TABLE a ALTER day TYPE date USING day::date;").run();
    assertNull(r.failure());
    assertNotNull(r.synthetic());
    assertNull(r.synthetic().failure(), () -> r.synthetic().failure().message());
  }

  @Test
  void aFailingMigrationIsAReport() {
    var r = Project.with("CREATE TABLE t (id int PRIMARY KEY); INSERT INTO t VALUES (1);").add("INSERT INTO t VALUES (2);\n\nINSERT INTO t VALUES (1);").run();
    assertNotNull(r.failure());
    assertEquals("V2__new.sql", r.failure().migration());
    assertEquals(3, r.failure().line());
    assertTrue(r.failure().message().contains("duplicate key"), r.failure()::toString);
    assertTrue(Markdown.render(Redaction.standard().apply(r), "en", 60_000).contains("fails"));
  }

  /** Flyway already runs something before the script, so this fails with or without pgpreview. */
  @Test
  void watchingIsNotWhatMakesItFail() {
    var r = Project.with("CREATE TABLE t (id int PRIMARY KEY);").add("SET TRANSACTION ISOLATION LEVEL SERIALIZABLE; INSERT INTO t VALUES (1);").run();
    assertNotNull(r.failure());
    assertTrue(r.check().observed(), "it works when nobody watches");
  }

  @Test
  void anEditedMigrationIsAFailure() {
    var p = Project.with("CREATE TABLE t (id int PRIMARY KEY);");
    p.file("pr/V1__main.sql", "CREATE TABLE t (id bigint PRIMARY KEY);");
    var r = p.run();
    assertNotNull(r.failure());
    assertTrue(r.failure().message().toLowerCase(java.util.Locale.ROOT).contains("checksum"), r.failure()::toString);
  }

  @Test
  void leavesNoTraces() {
    var r = Project.with("CREATE TABLE t (v text); INSERT INTO t VALUES ('a');").add("SELECT 1;").run();
    assertEquals(List.of(), r.schema());
    assertEquals(List.of(), r.tables());
    assertEquals(List.of(), r.statements().get(0).locks());
    assertEquals(UndoStatus.VERIFIED, r.undo().status());
    assertTrue(r.undo().script().stream().noneMatch(s -> s.contains("REPLICA")), r.undo().script()::toString);
  }

  @Test
  void theProjectsOwnRowsStayHidden() {
    var p = Project.with(COURSES).add("UPDATE course SET topics = replace(topics, 'Poetry', 'Prose'); UPDATE course SET settings = '{}' WHERE id = 12;")
        .file("seed.sql", "INSERT INTO course VALUES (99, 'Poetry, Drama, Essay', NULL);");
    var r = p.preview().seed(p.path("seed.sql")).build().run();
    assertTrue(Json.write(r).contains("Prose, Drama"));
    var safe = Redaction.standard().apply(r);
    assertFalse(Json.write(safe).contains("Drama"), "a seeded row was shown");
    var shown = new Redaction(Set.of("course.topics"), Set.of()).apply(r);
    assertTrue(Json.write(shown).contains("Drama"));
  }

  /** A key made of a short number is shown to tell rows apart, unless the column itself is personal. */
  @Test
  void shortNumbersAreHiddenToo() {
    var p = Project.with("CREATE TABLE area (postcode int PRIMARY KEY, n int); CREATE TABLE box (id int PRIMARY KEY, n int); CREATE TABLE code (id int PRIMARY KEY, n int);")
        .add("UPDATE area SET n = 0; UPDATE box SET n = 0; UPDATE code SET n = 0;")
        .file("seed.sql", "INSERT INTO area VALUES (28013, 1); INSERT INTO box VALUES (31415, 27182); INSERT INTO code VALUES (16180, 1);");
    var r = p.preview().seed(p.path("seed.sql")).build().run();
    var report = new Redaction(Set.of(), Set.of("code.id")).apply(r);
    String safe = Json.write(report) + Markdown.render(report, "en", 60_000);
    assertFalse(safe.contains("28013"), "a postcode was shown");
    assertFalse(safe.contains("27182"), "a seeded value was shown");
    assertFalse(safe.contains("16180"), "a column on the hide list was shown");
    assertTrue(safe.contains("31415"), "an ordinary key should stay");
  }

  @Test
  void valuesThatChangeOnEveryRunAreMarked() {
    var r = Project.with("CREATE TABLE t (id int PRIMARY KEY, u uuid);  INSERT INTO t VALUES (1, NULL);").add("UPDATE t SET u = gen_random_uuid();").run();
    assertEquals(List.of("t.u"), r.check().unstable());
    assertTrue(r.check().observed());
    assertTrue(r.tables().get(0).rows().get(0).cells().get(0).unstable());
  }

  @Test
  void theMigrationCannotLeaveTheContainer() {
    var r = Project.with("SELECT 1;").add("COPY (SELECT 1) TO PROGRAM 'id';").run();
    assertTrue(r.failure().message().matches(".*(?:permission denied|must be superuser).*"), r.failure()::toString);
    if (System.getProperty("os.name").equals("Linux")) assertTrue(r.environment().isolated());
  }

  @Test
  void rulesSpeakAndExceptionsStayVisible() {
    var rules = Rules.none().forbid(Rules.Rule.DELETE, "stu*").forbid(Rules.Rule.LIST_LOSS, "*").forbid(Rules.Rule.REWRITE, "*").requireUndo();
    var r = Project.with(COURSES).add("""
        -- pgpreview: allow delete on student: left by the old importer
        DELETE FROM student WHERE id = 4;
        UPDATE course SET topics = 'HTML, CSS' WHERE id = 15;
        ALTER TABLE course ALTER id TYPE bigint;
        """).preview().rules(rules).build().run();
    assertEquals(List.of("delete", "list-loss", "rewrite"), r.rules().stream().map(PreviewReport.RuleResult::rule).sorted().toList(), r.rules()::toString);
    assertEquals(List.of("list-loss", "rewrite"), r.violations().stream().map(PreviewReport.RuleResult::rule).sorted().toList());
    assertEquals("left by the old importer", r.rules().stream().filter(PreviewReport.RuleResult::allowed).findFirst().orElseThrow().reason());
  }

  @Test
  void otherSchemasRepeatablesAndPlaceholders() {
    var p = Project.with("CREATE TABLE ${name} (id int PRIMARY KEY, v text); INSERT INTO ${name} VALUES (1, 'a');");
    p.file("main/R__view.sql", "CREATE OR REPLACE VIEW seen AS SELECT id FROM ${name};").file("pr/R__view.sql", "CREATE OR REPLACE VIEW seen AS SELECT id, v FROM ${name};");
    var r = p.add("UPDATE ${name} SET v = 'b';").preview().schemas("app").placeholder("name", "thing").historyTable("history").roles("reader").build().run();
    assertNull(r.failure());
    assertEquals(1, r.table("app.thing").orElseThrow().updated());
    assertTrue(r.schema().stream().anyMatch(c -> c.kind().equals("view") && c.name().equals("app.seen")), r.schema()::toString);
    assertEquals(1, r.schema().size(), r.schema()::toString);
    assertEquals(UndoStatus.VERIFIED, r.undo().status(), r.undo()::toString);
  }

  @Test
  void oneVersionOfASingleFolder() {
    var p = Project.with("CREATE TABLE t (id int PRIMARY KEY);", "INSERT INTO t VALUES (1);").add("DELETE FROM t;");
    var b = PgPreview.builder().image(Project.IMAGE).candidate(p.path("pr"));
    var r = b.version("2").build().run();
    assertEquals(1, r.table("t").orElseThrow().inserted());
    assertEquals(Operation.INSERTED, r.tables().get(0).rows().get(0).operation());
    assertThrows(PgPreviewException.class, () -> PgPreview.builder().image(Project.IMAGE).candidate(p.path("pr")).version("7").build().run());
  }
}
