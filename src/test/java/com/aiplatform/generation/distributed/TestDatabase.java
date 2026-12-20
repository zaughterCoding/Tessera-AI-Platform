package com.aiplatform.generation.distributed;

import com.zaxxer.hikari.HikariConfig;

public final class TestDatabase {
  private TestDatabase() {
  }

  public static HikariConfig config() {
    String url = System.getenv("TESSERA_IT_MYSQL_URL");
    if (url == null || !url.matches("jdbc:mysql://127[.]0[.]0[.]1:[0-9]+/tessera_p0_t7")) {
      throw new IllegalArgumentException("Use a dedicated local tessera_p0_t7 schema");
    }
    var config = new HikariConfig();
    config.setJdbcUrl(url + "?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC");
    config.setUsername(System.getenv("TESSERA_IT_MYSQL_USER"));
    config.setPassword(System.getenv("TESSERA_IT_MYSQL_PASSWORD"));
    return config;
  }
}
