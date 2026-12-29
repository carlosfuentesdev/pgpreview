package dev.thenapply.pgpreview.junit;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * A test about one migration. It runs with everything before that version already applied, and the
 * method receives the {@link dev.thenapply.pgpreview.PreviewReport}. Needs Docker.
 */
@Documented
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Test
@ExtendWith(PgPreviewExtension.class)
public @interface PgPreviewTest {
  /** Version of the migration, as in its file name: "8" or "2026.12.29". */
  String migration();
}
