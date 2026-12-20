package com.aiplatform.generation.distributed;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.aiplatform.generation.config.GenerationProperties;
import com.aiplatform.generation.distributed.scaling.Run;
import com.aiplatform.generation.mapper.ProviderChannelMapper;
import com.aiplatform.generation.service.GenerationAdaptiveConcurrency;
import com.baomidou.mybatisplus.spring.MybatisSqlSessionFactoryBean;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;

@Execution(ExecutionMode.SAME_THREAD)
@EnabledIfEnvironmentVariable(named = "TESSERA_IT_MYSQL_URL", matches = ".+")
class DistributedSchedulingIntegrationTest {
  private static HikariDataSource pool;
  private static JdbcTemplate db;
  private static final String CHANNEL = " where code='http-image'";

  @BeforeAll
  static void migrate() {
    pool = new HikariDataSource(TestDatabase.config());
    db = new JdbcTemplate(pool);
    assertEquals("tessera_p0_t7", db.queryForObject("select database()", String.class));
    assertEquals("8.0.46", db.queryForObject("select version()", String.class));
    Flyway.configure().dataSource(pool).load().migrate();
  }

  @AfterAll
  static void close() {
    if (pool != null) {
      pool.close();
    }
  }

  @Test
  void boundedPollingAndFencing() throws Exception {
    db.update("update provider_channel set status='DISABLED'" + CHANNEL);
    launch(com.aiplatform.generation.distributed.polling.Run.class, "M1", "M2", "M3", "M4");
  }

  @Test
  void recoveryAndConcurrentSettlement() throws Exception {
    enableHttp();
    launch(com.aiplatform.generation.distributed.recovery.Run.class,
        "F1a", "F1b", "F2a", "F2b", "F3", "F4a", "F4b");
  }

  @Test
  void saturatedResetGuard() throws Exception {
    enableHttp();
    var factory = new MybatisSqlSessionFactoryBean();
    factory.setDataSource(pool);
    factory.setTransactionFactory(new org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory());
    factory.setMapperLocations(
        new ClassPathResource("mapper/generation/ProviderChannelMapper.xml"));
    var sessions = factory.getObject();
    String window = "select adaptive_window_at from provider_channel" + CHANNEL;
    db.update("update provider_channel set max_in_flight=8, effective_in_flight=4,"
        + " in_flight=3, queued=2, adaptive_window_at=now(3)-interval 5 second" + CHANNEL);
    var metrics = new SimpleMeterRegistry();
    try (var loser = sessions.openSession(false);
        var winner = sessions.openSession(true)) {
      loser.getConnection().setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
      var mapper = loser.getMapper(ProviderChannelMapper.class);
      var stale = mapper.selectByCode("http-image");
      var other = winner.getMapper(ProviderChannelMapper.class);
      // The second transaction fills the last slot after the first read.
      assertEquals(1, other.occupyInFlight(stale.getId(), true));
      var props = new GenerationProperties();
      props.setAdaptiveConcurrencyEnabled(true);
      props.setAdaptiveWindowSeconds(60);
      var aimd = new GenerationAdaptiveConcurrency(mapper, props, metrics);
      var before = db.queryForObject(window, String.class);
      aimd.afterClaim(stale, 1, 0);
      assertEquals(0, mapper.resetAdaptiveWindow(stale.getId()));
      loser.commit();
      assertEquals(before, db.queryForObject(window, String.class));
      db.update("update provider_channel set queued=0" + CHANNEL);
      assertEquals(1, mapper.resetAdaptiveWindow(stale.getId()));
      loser.commit();
      assertEquals(1, other.halveEffectiveInFlight(stale.getId(), 30));
      assertEquals(0, mapper.halveEffectiveInFlight(stale.getId(), 30));
      assertEquals(2, db.queryForObject("select effective_in_flight from provider_channel"
          + CHANNEL, Integer.class));
    } finally {
      metrics.close();
      db.update("update provider_channel set max_in_flight=2, effective_in_flight=null,"
          + " in_flight=0, queued=0, adaptive_window_at=null, dispatch_paused_until=null"
          + CHANNEL);
    }
  }

  @Test
  void fairness() throws Exception {
    enableHttp();
    launch(Run.class, "B1", "2");
    launch(Run.class, "B2", "2");
  }

  @Test
  void scaling() throws Exception {
    enableHttp();
    String group = System.getProperty("experiment.group", "S");
    String workers = System.getProperty("experiment.workers", "2");
    assertTrue(group.matches("[ST]") && workers.matches("[124]"));
    launch(Run.class, group + workers, workers);
  }

  private void enableHttp() {
    db.update("update provider_channel set status='ENABLED'" + CHANNEL);
  }

  private void launch(Class<?> coordinator, String... args) throws Exception {
    var output = Path.of("experiments/distributed-scheduling/runs");
    Files.createDirectories(output);
    var dir = Files.createTempDirectory(output, args[0] + "-").toAbsolutePath();
    System.out.println("Experiment directory " + dir);
    String cp =
        System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
    var file = dir.resolve("java.args");
    Files.writeString(file, "-cp \"" + cp.replace('\\', '/') + "\"");
    var command = new ArrayList<>(List.of(System.getProperty("java.home") + "/bin/java",
        "@java.args", coordinator.getName()));
    command.addAll(List.of(args));
    var log = dir.resolve("coordinator.log");
    var process = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true)
        .redirectOutput(log.toFile()).start();
    try {
      assertTrue(process.waitFor(10, TimeUnit.MINUTES), "Timeout in " + log);
      assertEquals(0, process.exitValue(), "See " + log);
    } finally {
      process.descendants().forEach(ProcessHandle::destroyForcibly);
      process.destroyForcibly();
      Files.deleteIfExists(file);
    }
  }
}
