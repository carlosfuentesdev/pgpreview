package dev.thenapply.pgpreview.junit;

import static dev.thenapply.pgpreview.junit.PreviewAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thenapply.pgpreview.PreviewReport;
import dev.thenapply.pgpreview.PreviewReport.Operation;
import org.opentest4j.AssertionFailedError;

/** Also the example of the documentation. */
@PgPreviewConfig(image = "postgres:18", javaMigrations = "javamigrations")
class CourseMigrationsIT {
  @PgPreviewTest(migration = "2")
  void onlyChangesTheTopics(PreviewReport report) {
    assertThat(report).onlyChanges("course").conclusive().noRewrites().neverBlocksWrites().undoVerified();
    var course = assertThat(report).table("course").inserted(0).updated(2).deleted(0);
    course.row(12).is(Operation.UPDATED).onlyChanges("topics").column("topics").removed("Continuous integration").added("Containers");
    course.row(15).column("settings").path("/seats", "30", "25").from("{\"seats\": 30}").to("{\"seats\": 25}");
    assertThat(report).table("teacher").unchanged();
  }

  /** Shares the run with the test above, and shows what a wrong expectation says. */
  @PgPreviewTest(migration = "2")
  void explainsWhatIsWrong(PreviewReport report) {
    var e = assertThrows(AssertionFailedError.class, () -> assertThat(report).table("course").row(12).column("topics").removed());
    assertEquals("[Continuous integration]", e.getActual().getStringRepresentation());
    assertTrue(assertThrows(AssertionFailedError.class, () -> assertThat(report).table("course").row(1)).getMessage().contains("[12], [15]"));
    assertThrows(AssertionFailedError.class, () -> PreviewAssert.assertFails(report, "x"));
  }

  @PgPreviewTest(migration = "3")
  void javaMigrationsWorkToo(PreviewReport report) {
    assertThat(report).onlyChanges("course").table("course").updated(1).row(15).column("topics").removed("HTML").added();
    assertEquals("JAVA", report.migrations().get(0).type());
  }

  @PgPreviewConfig(javaMigrations = "javamigrations", seed = "teachers.sql")
  @PgPreviewTest(migration = "4")
  void rowsOfTheProject(PreviewReport report) {
    assertThat(report).conclusive().table("teacher").updated(1).row(1).column("name").from("Sample").to("SAMPLE");
    var e = assertThrows(AssertionFailedError.class, () -> assertThat(report).noRewrites());
    assertTrue(e.getMessage().contains("V4__teachers.sql, line 2"), e.getMessage());
    assertThrows(AssertionFailedError.class, () -> assertThat(report).neverBlocksReads());
  }

  @PgPreviewTest(migration = "4")
  void silenceIsNotAnAnswer(PreviewReport report) {
    var e = assertThrows(AssertionFailedError.class, () -> assertThat(report).conclusive());
    assertTrue(e.getMessage().contains("UPDATE teacher"), e.getMessage());
  }
}
