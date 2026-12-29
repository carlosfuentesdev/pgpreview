package dev.thenapply.pgpreview.diff;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thenapply.pgpreview.PreviewReport.DiffKind;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

class CellDifferTest {
  @Test
  void listsArraysAndProse() {
    var d = CellDiffer.diff("text", "a, b, c, d", "a, c, d, e");
    assertEquals(DiffKind.LIST, d.kind());
    assertEquals(List.of("b"), d.removed());
    assertEquals(List.of("e"), d.added());
    assertTrue(CellDiffer.diff("text", "a, b, c", "c, b, a").reordered());
    assertEquals(DiffKind.LIST, CellDiffer.diff("text[]", "{a,\"b, c\"}", "{a}").kind());
    assertEquals(List.of("b, c"), CellDiffer.diff("text[]", "{a,\"b, c\"}", "{a}").removed());
    assertEquals(DiffKind.PLAIN, CellDiffer.diff("integer", "1", "2").kind());
    assertEquals(DiffKind.PLAIN, CellDiffer.diff("text", null, "x").kind());
    var prose = CellDiffer.diff("text", "The quick fox jumps over the lazy dog, twice, and then goes home to sleep.", "The quick fox jumps over the sleepy dog, twice, and then goes home to sleep.");
    assertEquals(DiffKind.TEXT, prose.kind());
    assertEquals(List.of("lazy"), prose.removed());
    assertEquals(List.of("sleepy"), prose.added());
  }

  @Test
  void jsonByPath() {
    var d = CellDiffer.diff("jsonb", "{\"a\": {\"b/c\": 1, \"x\": 1.10}, \"l\": [1, 2, 3]}", "{\"a\": {\"b/c\": 2, \"x\": 1.10}, \"l\": [1, 3], \"n\": null}");
    assertEquals(List.of("/a/b~1c 1 2", "/l/- 2 null", "/n null null"), d.paths().stream().map(p -> p.path() + " " + p.before() + " " + p.after()).toList());
  }

  /** Whatever the difference says, applying it to the old items gives the new ones. */
  @Test
  void theDifferenceRebuildsTheNewList() {
    Random r = new Random(7);
    for (int n = 0; n < 20_000; n++) {
      List<String> a = items(r);
      List<String> b = items(r);
      var d = CellDiffer.diff("text[]", "{" + String.join(",", a) + "}", "{" + String.join(",", b) + "}");
      List<String> x = new ArrayList<>(a);
      for (String s : d.removed()) assertTrue(x.remove(s));
      assertEquals(d.same(), x.size());
      x.addAll(d.added());
      assertEquals(b.stream().sorted().toList(), x.stream().sorted().toList());
    }
  }

  private static List<String> items(Random r) {
    return r.ints(r.nextInt(7), 0, 6).mapToObj(i -> "i" + i).toList();
  }
}
