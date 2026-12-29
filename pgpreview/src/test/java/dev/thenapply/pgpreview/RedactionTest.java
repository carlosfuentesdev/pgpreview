package dev.thenapply.pgpreview;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thenapply.pgpreview.PreviewReport.CrossCheck;
import dev.thenapply.pgpreview.PreviewReport.Environment;
import dev.thenapply.pgpreview.PreviewReport.Undo;
import dev.thenapply.pgpreview.PreviewReport.UndoStatus;
import dev.thenapply.pgpreview.report.Json;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RedactionTest {
  @Test
  void columnsThatSoundPersonal() {
    for (String c : new String[] {"email", "user_email", "contactEmail", "phone_number", "password_hash", "apiKey", "first_name", "IBAN", "dni", "ip_address", "birthDate"}) assertTrue(Redaction.sensitive(c), c);
    for (String c : new String[] {"id", "topics", "name", "description", "shipped", "tokenizer", "status", "mailbox_kind", "level"}) assertFalse(Redaction.sensitive(c), c);
  }

  @Test
  void databaseMessagesDoNotRepeatRows() {
    assertEquals("invalid input syntax for type uuid: •••", Redaction.message("invalid input syntax for type uuid: \"Calle Mayor 3\"", true));
    assertEquals("duplicate key value violates unique constraint \"•••\"", Redaction.message("duplicate key value violates unique constraint \"t_pkey\"\n  Detail: Key (id)=(7) already exists.", true));
    assertEquals("column \"x\" of relation \"t\" contains null values", Redaction.message("column \"x\" of relation \"t\" contains null values", true));

    String said = "UPDATE public.t: invalid input syntax for type uuid: \"Calle Mayor 3\"";
    var r = new PreviewReport(PreviewReport.FORMAT, false, new Environment("18.1", "", true, 1, 2, true, 5), null, List.of(), List.of(), List.of(), List.of(), List.of(),
        new Undo(UndoStatus.NOT_POSSIBLE, List.of(said), List.of()), null, new CrossCheck(0, 0, true, List.of()), List.of());
    var rules = Rules.none().requireUndo().check(r, Map.of("V2__a.sql", "-- pgpreview: allow undo: ask ana@example.com"));
    r = new PreviewReport(r.format(), false, r.environment(), null, r.migrations(), r.statements(), r.tables(), r.schema(), r.sequences(), r.undo(), null, r.check(), rules);
    assertTrue(Json.write(r).contains("Calle Mayor"));
    r = Redaction.standard().apply(r);
    assertEquals("UPDATE public.t: invalid input syntax for type uuid: •••", r.rules().get(0).detail());
    assertEquals("ask •••", r.rules().get(0).reason());
    assertFalse(Json.write(r).contains("Calle Mayor"));
  }

  @Test
  void valuesThatLookPersonal() {
    assertEquals("write to •••, please", Redaction.mask("write to ana@example.com, please"));
    assertEquals("•••", Redaction.mask("4111 1111 1111 1111"));
    assertEquals("•••", Redaction.mask("ES91 2100 0418 4502 0005 1332"));
    assertEquals("•••", Redaction.mask("12345678Z"));
    assertEquals("•••", Redaction.mask("+34 600 000 000"));
    for (String same : new String[] {"1735480800001", "2026-01-10 10:00:00", "00000000-0000-4000-8000-000000000001", "Continuous integration", "1.2.3", "https://example.com/a/b"}) assertEquals(same, Redaction.mask(same));
  }
}
