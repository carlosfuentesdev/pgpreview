package dev.thenapply.pgpreview;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
