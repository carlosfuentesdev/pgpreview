package dev.thenapply.pgpreview;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The comment is written in a job with permission to write: that code must not reach a database. */
class LayersTest {
  @Test
  void theReportKnowsNothingAboutDatabasesOrDocker() throws IOException {
    assertEquals(List.of(), importing("report", "java\\.sql|org\\.postgresql|org\\.testcontainers|org\\.flywaydb|.*pgpreview\\.internal"));
    assertEquals(List.of(), importing("diff", "java\\.sql|org\\.postgresql|org\\.testcontainers|org\\.flywaydb|.*pgpreview\\.internal"));
  }

  @Test
  void onlyOneClassSpeaksToFlywayAndOneToDocker() throws IOException {
    assertEquals(List.of("Servers.java"), importing("internal", "org\\.testcontainers|com\\.github\\.dockerjava"));
    assertEquals(List.of("Migrator.java", "Watch.java"), importing("internal", "org\\.flywaydb"));
  }

  private static List<String> importing(String part, String forbidden) throws IOException {
    try (var files = Files.walk(Path.of("src/main/java/dev/thenapply/pgpreview", part))) {
      return files.filter(f -> f.toString().endsWith(".java")).filter(f -> read(f).matches("(?s).*\\nimport (?:static )?(?:" + forbidden + ")\\..*"))
          .map(f -> f.getFileName().toString()).sorted().toList();
    }
  }

  private static String read(Path f) {
    try {
      return Files.readString(f);
    } catch (IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }
}
