package com.aiplatform.generation.distributed.recovery;

import com.aiplatform.generation.config.ResultDeliveryProperties;
import com.aiplatform.generation.provider.SimulatedResultFiles;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

public class Run extends Fixture {
  static final Path audit = Path.of("ledger_audit.csv");
  static final String secret = UUID.randomUUID().toString();
  static int posts;
  static SimulatedResultFiles files;

  static HttpServer server() throws Exception {
    var config = new ResultDeliveryProperties();
    config.setDownloadSecret(secret);
    files = new SimulatedResultFiles(config);
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", x -> {
      try (x) {
        String path = x.getRequestURI().getPath();
        byte[] body;
        if (x.getRequestMethod().equals("POST") && path.equals("/v1/images/jobs")) {
          check(x.getRequestBody().readAllBytes().length > 0);
          event("acceptedPOST", ++posts);
          body = "{\"status\":\"accepted\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
          x.getResponseHeaders().set("Content-Type", "application/json");
        } else {
          check(path.startsWith("/internal/simulated/results/"));
          String[] parts = path.split("/");
          String id = parts[4];
          int pos = Integer.parseInt(parts[5]);
          check(x.getRequestURI().getQuery().equals("token=" + files.token(id, pos)));
          body = files.png(id, pos);
          event("png", id + "/" + files.digest(body));
          x.getResponseHeaders().set("Content-Type", "image/png");
        }
        x.sendResponseHeaders(200, body.length);
        x.getResponseBody().write(body);
      }
    });
    server.start();
    return server;
  }

  static Process spawn(String worker, int port) throws Exception {
    var pb = new ProcessBuilder(System.getProperty("java.home") + "/bin/java",
        "@java.args", Worker.class.getName(), s, worker, "" + port);
    pb.environment().put("T3_TOKEN", secret);
    pb.redirectErrorStream(true).redirectOutput(Path.of(s + "-" + worker + ".log").toFile());
    var p = pb.start();
    event("spawn" + worker, p.pid());
    return p;
  }

  static void finish(Process p, String worker, boolean killed) throws Exception {
    check(p.waitFor(110, TimeUnit.SECONDS));
    event("exit" + worker, p.exitValue());
    check(killed ? p.exitValue() != 0 : p.exitValue() == 0);
  }

  static void execute(int port) throws Exception {
    var a = spawn("A", port);
    var b = spawn("B", port);
    try {
      long deadline = System.nanoTime() + 100000000000L;
      while (!Files.exists(Path.of(s + ".paused"))) {
        check((a.isAlive() || a.exitValue() == 0) && b.isAlive() && System.nanoTime() < deadline);
        Thread.sleep(5);
      }
      boolean kill = s.startsWith("F1");
      if (kill || s.equals("F3")) {
        check(count("provider_attempt" + own + " and generation=0 and state='SUBMITTING'"
            + " and owner is not null and lease_until>now(3)") == 1);
        check(count("generation_task_handoff" + own + " and state='CLAIMED'") == 1);
        event("claimed", str("select attempt_key from provider_attempt" + own));
      }
      if (kill) {
        check(posts == 0 && count("simulated_provider_job") == 0 && a.isAlive());
        long time = now();
        a.destroyForcibly();
        at(time, "kill_at", a.pid());
        finish(a, "A", true);
      }
      snapshot("fault");
      signal("start");
      if (s.equals("F4b")) {
        for (int i = 0; i < 4; i++) {
          await("A" + i);
          await("B" + i);
        }
        event("barrier", 8);
        signal("go");
      }
      finish(b, "B", false);
      if (s.equals("F3") || s.equals("F4a")) {
        snapshot("before_resume");
        check(count("generation_settlement" + own) == 1);
        signal("release");
      }
      if (!kill) {
        finish(a, "A", false);
      }
    } finally {
      for (var child : List.of(a, b)) {
        if (child.isAlive()) {
          child.destroyForcibly().waitFor();
        }
      }
    }
  }

  static void snapshot(String phase) throws Exception {
    String row = str("""
        select concat_ws(',',total_credits,available_credits,frozen_credits,consumed_credits,
        expired_credits,in_flight,queued,active_tasks,
        (select count(*) from entitlement_ledger where grant_id=g.id),
        (select count(*) from entitlement_ledger where grant_id=g.id and
        operation_type='FREEZE'),
        (select count(*) from entitlement_ledger where grant_id=g.id and
        operation_type='CONSUME'),
        (select count(*) from entitlement_ledger where grant_id=g.id and
        operation_type='RELEASE'),
        (select count(*) from generation_settlement where grant_id=g.id and kind='CONSUME'),
        (select count(*) from generation_settlement where grant_id=g.id and kind='RELEASE'),
        (select count(*) from media_asset where user_id=g.user_id and state='ACTIVE'),
        (select count(*) from media_asset where user_id=g.user_id and state='DELETING'),
        (select count(*) from business_outbox where user_id=g.user_id and kind='MEDIA_DELETE'),
        (select count(*) from business_outbox where user_id=g.user_id and
        kind='GENERATION_DISPATCH'),
        (select count(*) from simulated_provider_job),
        (select coalesce(sum(calls_used),0) from provider_call_budget
        where channel_code='http-image'),
        coalesce((select group_concat(distinct concat(state,'/',accounting_state) separator '|')
        from generation_task where user_id=g.user_id),'-'),
        coalesce((select group_concat(distinct state separator '|') from provider_attempt
        where task_id in (select id from generation_task where user_id=g.user_id)),'-'),
        (select count(*) from generation_result where state='SAVED' and task_id in
        (select id from generation_task where user_id=g.user_id)))
        from entitlement_grant g join generation_user_quota q on q.user_id=g.user_id
        join provider_channel c on c.code=? where g.id=930000
        """, channel());
    String line = s + "," + phase + "," + now() + "," + row + "," + posts;
    Files.writeString(audit, line + "\n", StandardOpenOption.APPEND);
    System.out.println(line);
  }

  static void validate(int n) throws Exception {
    boolean review = channel().equals("http-image");
    boolean failed = s.equals("F3");
    int consumed = review || failed ? 0 : n;
    int released = failed ? 1 : 0;
    int frozen = review ? 1 : 0;
    int orphan = s.equals("F4a") ? 1 : 0;
    String state = review ? "REVIEW/FROZEN" : failed ? "FAILED/RELEASED" : "SUCCEEDED/CONSUMED";
    System.out.println(db.queryForList("select id,task_id,kind,units,ledger_id,release_target"
        + " from generation_settlement" + own));
    System.out.println(db.queryForList("select id,reference_id,operation_type,delta_available,"
        + "delta_frozen,delta_consumed,total_after,available_after,frozen_after,consumed_after,"
        + "expired_after from entitlement_ledger where grant_id=930000 order by id"));
    System.out.println(db.queryForList("select task_id,state,generation,attempt_key,"
        + "provider_task_id,failure_code from provider_attempt" + own));
    System.out.println(db.queryForList("select id,kind,aggregate_id,state from business_outbox"
        + " where user_id=930000"));
    check(count("generation_task where user_id=930000 and concat(state,'/',accounting_state)='"
        + state + "'") == n);
    check(count("entitlement_grant where id=930000 and total_credits=" + n
        + " and frozen_credits=" + frozen + " and consumed_credits=" + consumed
        + " and available_credits=" + released + " and expired_credits=0") == 1);
    check(count("generation_user_quota where user_id=930000 and active_tasks=" + frozen) == 1);
    check(count("provider_channel where code='" + channel() + "' and queued=0 and in_flight="
        + frozen) == 1);
    check(count("generation_settlement" + own) == n - frozen);
    check(count("entitlement_ledger where grant_id=930000") == 2 * n - frozen);
    check(count("generation_task t join entitlement_ledger l on l.reference_id=t.id"
        + " where t.user_id=930000 and l.grant_id=t.grant_id and l.operation_type='FREEZE'"
        + " and l.delta_available=-1 and l.delta_frozen=1") == n);
    check(count("generation_settlement x join entitlement_ledger l on l.id=x.ledger_id"
        + " and l.reference_id=x.task_id and l.operation_type=x.kind and x.grant_id=l.grant_id"
        + " where x.grant_id=930000 and x.units=1 and l.delta_frozen=-1 and l.delta_available="
        + released + " and l.delta_consumed=" + (failed ? 0 : 1) + " and x.kind='"
        + (failed ? "RELEASE" : "CONSUME") + "'") == n - frozen);
    check(count("provider_attempt" + own) == n);
    check(count("simulated_provider_job") == (review ? 0 : n));
    check(count("simulated_provider_job j join provider_attempt p on j.attempt_key=p.attempt_key"
        + " where p.task_id in (" + tasks + ") and j.state='" + (failed ? "FAILED" : "SUCCEEDED")
        + "' and j.fault_mode='" + (failed ? "FAIL" : s.equals("F2a") ? "LOSE_SUBMIT_RESPONSE"
        : "NONE") + "'") == (review ? 0 : n));
    check(posts == (s.equals("F2b") ? 1 : 0));
    check(count("media_asset where user_id=930000") == consumed + orphan);
    check(count("generation_result" + own) == consumed);
    for (var m : db.queryForList("select id,path,state from media_asset where user_id=930000")) {
      long id = ((Number) m.get("id")).longValue();
      byte[] data = Files.readAllBytes(Path.of("media", m.get("path").toString()));
      check(HexFormat.of().formatHex(data, 0, 8).equals("89504e470d0a1a0a"));
      String digest = files.digest(data);
      if ("ACTIVE".equals(m.get("state"))) {
        check(count("generation_result" + own + " and media_id=" + id
            + " and state='DELIVERED' and expected_digest=content_digest and content_digest='"
            + digest + "'") == 1);
      } else {
        check(orphan == 1 && "DELETING".equals(m.get("state")));
        check(count("business_outbox where kind='MEDIA_DELETE' and aggregate_id=" + id
            + " and user_id=930000") == 1);
      }
      event("media", id + "/" + m.get("state") + "/" + digest + "/" + m.get("path"));
    }
  }

  public static void main(String[] args) throws Exception {
    open();
    try (var lock = pool.getConnection()) {
      var rs = lock.createStatement().executeQuery("select get_lock('tessera_p0_t7',0)");
      check(rs.next() && rs.getInt(1) == 1);
      if (args.length == 1 && args[0].equals("cleanup")) {
        clean();
        return;
      }
      var flyway = Flyway.configure().dataSource(pool).locations("classpath:db/migration").load();
      flyway.migrate();
      flyway.validate();
      check(count("flyway_schema_history where success=1 and version between 1 and 19") == 19);
      System.out.println("Flyway V1-V19 OK");
      Files.writeString(audit, "scenario,phase,db_ms,total,available,frozen,consumed,expired,"
          + "in_flight,queued,active_tasks,ledger,freezes,charges,refunds,consume,release,"
          + "active_media,deleting,delete_events,dispatch_events,jobs,budget,task,attempt,"
          + "saved,posts\n", StandardOpenOption.CREATE_NEW);
      for (String scenario : args) {
        s = scenario;
        int n = s.equals("F4b") ? 10 : 1;
        posts = 0;
        check(count("simulated_provider_job") == 0);
        new TransactionTemplate(new DataSourceTransactionManager(pool))
            .executeWithoutResult(tx -> seed(n));
        snapshot("before");
        var http = server();
        try {
          execute(http.getAddress().getPort());
        } finally {
          http.stop(0);
          snapshot("after");
        }
        validate(n);
        event("validated", n);
        clean();
      }
    } finally {
      pool.close();
    }
  }
}
