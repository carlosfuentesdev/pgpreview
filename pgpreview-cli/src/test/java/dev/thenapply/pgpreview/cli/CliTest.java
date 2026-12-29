package dev.thenapply.pgpreview.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import dev.thenapply.pgpreview.PreviewReport;
import dev.thenapply.pgpreview.PreviewReport.CrossCheck;
import dev.thenapply.pgpreview.PreviewReport.Environment;
import dev.thenapply.pgpreview.PreviewReport.Failure;
import dev.thenapply.pgpreview.PreviewReport.Undo;
import dev.thenapply.pgpreview.PreviewReport.UndoStatus;
import dev.thenapply.pgpreview.report.Json;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CliTest {
  @TempDir Path dir;

  @Test
  void aMistakeInTheOptionsIsAnError() {
    for (String bad : List.of("imagen: x", "synthetic: maybe", "rules: {erase: true}", "rules: {undo: 3}", "rules: {max-rows: -1}", "show: [name]", "- a", "a: [", "image: a\nimage: b", "seed: [{a: b}]", "placeholders: x")) {
      assertThrows(Usage.class, () -> {
        var c = Config.parse(bad);
        c.flag("synthetic");
        c.rules();
        c.redaction();
        c.list("seed");
        c.placeholders();
      }, bad);
    }
    var c = Config.parse("image: postgres:16\nseed: a.sql\nplaceholders: {n: 1}\nrules: {delete: [course, 'x*'], undo: true, max-rows: 5, rewrite: true}\n");
    assertEquals("postgres:16", c.text("image", null));
    assertEquals(List.of("a.sql"), c.list("seed"));
    assertEquals(Map.of("n", "1"), c.placeholders());
    assertFalse(c.rules().isEmpty());
    assertNull(Config.parse("").flag("undo"));
  }

  @Test
  void pathsStayInTheProject() throws IOException {
    Path root = Files.createDirectories(dir.resolve("project"));
    Files.writeString(dir.resolve("secret.sql"), "x");
    Files.writeString(root.resolve("a.sql"), "x");
    assertNotNull(Folders.inside(root, "a.sql"));
    assertNull(Folders.inside(root, "b.sql"));
    for (String bad : List.of("../secret.sql", "a/../../secret.sql", dir.resolve("secret.sql").toString())) assertThrows(Usage.class, () -> Folders.inside(root, bad), bad);
    Files.createSymbolicLink(root.resolve("link.sql"), dir.resolve("secret.sql"));
    assertThrows(Usage.class, () -> Folders.inside(root, "link.sql"));
    assertThrows(Usage.class, () -> Folders.inside(root, "."));
  }

  @Test
  void findsTheMigrationsAndSkipsAPullRequestWithoutThem() throws IOException {
    for (String side : List.of("base", "head")) {
      Path m = Files.createDirectories(dir.resolve(side + "/api/src/main/resources/db/migration"));
      Files.writeString(m.resolve("V1__a.sql"), "SELECT 1;");
      Files.createDirectories(dir.resolve(side + "/api/target/x/src/main/resources/db/migration"));
    }
    assertEquals(List.of("api/src/main/resources/db/migration"), Folders.find(dir.resolve("head")));
    Path out = dir.resolve("out");
    assertEquals(0, new Main(Map.of("GITHUB_OUTPUT", out.toString())).run("run", "--base", dir.resolve("base").toString(), "--head", dir.resolve("head").toString(), "--markdown", dir.resolve("m.md").toString()));
    assertEquals("changed=false\n", Files.readString(out));
    assertEquals(2, new Main(Map.of()).run("run", "--base", dir.toString()));
    assertEquals(2, new Main(Map.of()).run("run", "--bose", dir.toString()));
    assertEquals(0, new Main(Map.of()).run("--help"));

    // Without options on the base branch, those of the pull request cannot lower the protection.
    Files.writeString(dir.resolve("head/api/src/main/resources/db/migration/V2__b.sql"), "SELECT 2;");
    Files.writeString(dir.resolve("head/a.sql"), "SELECT 3;");
    for (String refused : List.of("superuser: true", "isolated: false", "bootstrap: a.sql")) {
      Files.writeString(dir.resolve("head/.pgpreview.yml"), refused);
      assertTrue(refusal().contains("on the base branch first"), refused);
    }
    Files.writeString(dir.resolve("head/.pgpreview.yml"), "timeout-seconds: soon");
    assertTrue(refusal().contains("timeout-seconds"));
    assertTrue(Files.exists(dir.resolve("options-from-pull-request")));
    Files.copy(dir.resolve("head/.pgpreview.yml"), dir.resolve("base/.pgpreview.yml"));
    assertTrue(refusal().contains("timeout-seconds"));
    assertFalse(Files.exists(dir.resolve("options-from-pull-request")));
  }

  private String refusal() {
    PrintStream err = System.err;
    var said = new ByteArrayOutputStream();
    System.setErr(new PrintStream(said, true, StandardCharsets.UTF_8));
    try {
      assertEquals(2, new Main(Map.of()).run("run", "--base", dir.resolve("base").toString(), "--head", dir.resolve("head").toString(), "--report", dir.resolve("r.json").toString()));
    } finally {
      System.setErr(err);
    }
    return said.toString(StandardCharsets.UTF_8);
  }

  /** A small GitHub that remembers what it was asked. */
  private final class FakeGitHub implements AutoCloseable {
    final List<String> calls = new ArrayList<>();
    final HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    String comments = "[]";
    int writes = 201;

    FakeGitHub() throws IOException {
      server.createContext("/", x -> {
        String body = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String path = x.getRequestURI().toString();
        boolean read = x.getRequestMethod().equals("GET");
        if (!read) calls.add(x.getRequestMethod() + " " + path + " " + body);
        byte[] answer = (!read ? "{}" : path.contains("/pulls") ? "[{\"number\": 3, \"head\": {\"sha\": \"old\"}}, {\"number\": 9, \"head\": {\"sha\": \"abc\"}}]" : comments).getBytes(StandardCharsets.UTF_8);
        x.sendResponseHeaders(read ? 200 : writes, answer.length);
        x.getResponseBody().write(answer);
        x.close();
      });
      server.start();
    }

    int comment(String event) throws IOException {
      Files.writeString(dir.resolve("event.json"), event);
      var r = new PreviewReport(PreviewReport.FORMAT, true, new Environment("18.1", "", true, 1, 2, false, 5), new Failure("V2__@evil.sql", 1, "<b>bad</b>"), List.of(), List.of(),
          List.of(), List.of(), List.of(), new Undo(UndoStatus.NOT_CHECKED, List.of(), List.of()), null, new CrossCheck(0, 0, true, List.of()), List.of());
      Files.writeString(dir.resolve("r.json"), Json.write(r));
      return new Main(Map.of("GITHUB_EVENT_PATH", dir.resolve("event.json").toString(), "GITHUB_REPOSITORY", "me/app", "GITHUB_TOKEN", "test",
          "GITHUB_API_URL", "http://localhost:" + server.getAddress().getPort())).run("comment", "--report", dir.resolve("r.json").toString());
    }

    @Override
    public void close() {
      server.stop(0);
    }
  }

  private static final String OWN = "{\"pull_request\": {\"number\": 7, \"head\": {\"repo\": {\"full_name\": \"me/app\"}}}}";

  @Test
  void writesOneCommentAndThenUpdatesIt() throws IOException {
    try (var hub = new FakeGitHub()) {
      assertEquals(0, hub.comment(OWN));
      assertTrue(hub.calls.get(0).startsWith("POST /repos/me/app/issues/7/comments"), hub.calls::toString);
      assertFalse(hub.calls.get(0).contains("<b>"));
      assertFalse(hub.calls.get(0).contains("@evil"));
      assertFalse(hub.calls.get(0).contains("its author chose them"));
      Files.writeString(dir.resolve("options-from-pull-request"), "");
      hub.comments = "[{\"id\": 1, \"user\": {\"type\": \"User\"}, \"body\": \"<!-- pgpreview --> fake\"}, {\"id\": 2, \"user\": {\"type\": \"Bot\"}, \"body\": \"<!-- pgpreview -->\\nold\"}]";
      hub.comment(OWN);
      assertTrue(hub.calls.get(1).startsWith("PATCH /repos/me/app/issues/comments/2 "), hub.calls::toString);
      assertTrue(hub.calls.get(1).contains("its author chose them"));
    }
  }

  @Test
  void aForkOnlyGetsItsCommentFromTheSecondWorkflow() throws IOException {
    try (var hub = new FakeGitHub()) {
      assertEquals(0, hub.comment(OWN.replace("me/app", "you/app")));
      assertEquals(List.of(), hub.calls);
      String run = "{\"workflow_run\": {\"id\": 5, \"head_sha\": \"%s\", \"head_branch\": \"b\", \"head_repository\": {\"full_name\": \"you/app\", \"owner\": {\"login\": \"you\"}}}}";
      assertEquals(0, hub.comment(run.formatted("gone")));
      assertEquals(List.of(), hub.calls);
      assertEquals(0, hub.comment(run.formatted("abc")));
      assertTrue(hub.calls.get(0).startsWith("POST /repos/me/app/issues/9/comments"), hub.calls::toString);
      assertTrue(hub.calls.get(0).contains("could have altered"));
    }
  }

  @Test
  void withoutPermissionItWarnsAndGoesOn() throws IOException {
    try (var hub = new FakeGitHub()) {
      hub.writes = 403;
      assertEquals(0, hub.comment(OWN));
    }
  }
}
