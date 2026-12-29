package dev.thenapply.pgpreview.report;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Random;
import org.junit.jupiter.api.Test;

/** The author of a pull request chooses names and values: they must only ever be text. */
class HostileTextTest {
  @Test
  void nothingKeepsItsMeaning() {
    String evil = "</code><img src=x onerror=1> @octocat #12 [x](http://a.b) `` ` `` | **b** <!-- --> \\ https://evil.example www.evil.example :tada: org/repo@abc a\u202Eb\u200Bc\n# title\n- [ ] x ~~s~~ $x$";
    String out = Escape.text(evil);
    for (String bad : new String[] {"<", ">", "@", "[", "]", "(", "`", "|", "*", "\\", "://", "www.", ":tada:", "\n", "\u202E", "\u200B", "~", "$", "_"}) assertFalse(out.contains(bad), bad);
    assertFalse(out.replaceAll("&#\\d+;", "").contains("#"));
    assertTrue(out.contains("⟨U+202E⟩"));
  }

  @Test
  void anyTextSurvivesAsText() {
    Random r = new Random(11);
    for (int n = 0; n < 50_000; n++) {
      StringBuilder b = new StringBuilder();
      for (int i = r.nextInt(12); i > 0; i--) b.appendCodePoint(r.nextInt(4) == 0 ? r.nextInt(0x110000) : 0x20 + r.nextInt(0x60));
      String out = Escape.text(b.toString());
      assertTrue(out.replaceAll("&#\\d+;", "").codePoints().noneMatch(c -> c < 0x80 && !Character.isLetterOrDigit(c) && " .,;%+=?".indexOf(c) < 0), out);
    }
  }

  @Test
  void jsonIsStrict() {
    for (String bad : new String[] {"", "{", "[1,]", "{\"a\":1,}", "01", "1.", "\"\\x\"", "nul", "1 2", "\"a", "[".repeat(5000)}) assertThrows(IllegalArgumentException.class, () -> Json.parse(bad), bad);
    String text = "{\"a\":[1,-2.50e3,true,null,\"\\u00e9\\n\\\"\"],\"b\":{}}";
    assertEquals("{\"a\":[1,-2.50e3,true,null,\"é\\n\\\"\"],\"b\":{}}", Json.write(Json.parse(text)));
  }

  @Test
  void bothLanguagesHaveEveryText() {
    assertEquals("1 warning", Texts.of("en").f("warnings", 1));
    assertEquals("2 avisos", Texts.of("es").f("warnings", 2));
  }
}
