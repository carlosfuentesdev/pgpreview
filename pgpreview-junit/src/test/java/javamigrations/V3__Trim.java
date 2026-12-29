package javamigrations;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V3__Trim extends BaseJavaMigration {
  @Override
  public void migrate(Context context) throws Exception {
    try (var s = context.getConnection().createStatement()) {
      s.executeUpdate("UPDATE course SET topics = replace(topics, 'HTML, ', '')");
    }
  }
}
