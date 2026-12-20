package com.aiplatform.generation.distributed.polling;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;

public class Run extends Fixture {
  static final java.util.concurrent.atomic.AtomicInteger arrivals =
      new java.util.concurrent.atomic.AtomicInteger();
  static final Path http = Path.of("http.csv");
  static final Path events = Path.of("events.csv");
  static final Path summary = Path.of("task_summary.csv");
  static final List<Process> children = new ArrayList<>();

  static synchronized void append(Path file, String line) throws IOException {
    Files.writeString(file, line + "\n", StandardOpenOption.APPEND);
  }

  static void respond(HttpExchange x, String s, int delay) throws IOException {
    try (x) {
      long arrival = now();
      if (s.startsWith("M3") && arrivals.incrementAndGet() == 4) {
        Files.createFile(Path.of(s + ".full"));
      }
      var headers = x.getRequestHeaders();
      String worker = headers.getFirst("Authorization").split(" ")[0];
      check(List.of("worker-A", "worker-B").contains(worker));
      check(x.getRequestMethod().equals("GET"));
      String path = x.getRequestURI().getPath();
      int id = Integer.parseInt(path.substring(path.lastIndexOf('-') + 1));
      String status = "succeeded";
      String json = """
          {"status":"succeeded","outputs":[{"url":"http://127.0.0.1:%d/result/%d/%s",
          "sha256":"%s"}]}
          """.formatted(x.getLocalAddress().getPort(), id, worker, "a".repeat(64));
      if (s.startsWith("M4")) {
        status = worker.equals("worker-A") ? "running" : "failed";
        json = "{\"status\":\"" + status + "\",\"failureCode\":\"B_FAILED\"}";
      }
      System.out.println(arrival + " GET " + path + " " + worker);
      try {
        Thread.sleep(delay);
      } catch (InterruptedException e) {
        throw new IOException(e);
      }
      byte[] body = json.getBytes(java.nio.charset.StandardCharsets.UTF_8);
      x.getResponseHeaders().set("Content-Type", "application/json");
      x.sendResponseHeaders(200, body.length);
      x.getResponseBody().write(body);
      x.getResponseBody().close();
      append(http, String.join(",", s, "" + id, worker, "" + arrival, "" + now(), "GET",
          path, headers.getFirst("User-Agent"), headers.getFirst("Accept"), status));
    }
  }

  static Path log(String s, String worker) {
    return Path.of(s + "-" + worker + ".log");
  }

  static void spawn(String s, String worker, int port) throws IOException {
    var pb = new ProcessBuilder(System.getProperty("java.home") + "/bin/java",
        "@java.args", Worker.class.getName(), s, worker, "" + port);
    pb.redirectErrorStream(true).redirectOutput(log(s, worker).toFile());
    Process p = pb.start();
    children.add(p);
    System.out.println(now() + " pid=" + p.pid() + " " + pb.command());
  }

  static void run(String s) throws Exception {
    int n = s.startsWith("M4") ? 1 : s.startsWith("M3") ? 10 : 20;
    int delay = s.startsWith("M4") ? 50 : 2000;
    arrivals.set(0);
    System.out.println(s + " delay_ms=" + delay);
    reset(n);
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/v1/images/jobs/", x -> respond(x, s, delay));
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    server.start();
    boolean dual = s.startsWith("M2") || s.startsWith("M4");
    var workers = List.of("worker-A", "worker-B").subList(0, dual ? 2 : 1);
    try {
      for (String worker : workers) {
        spawn(s, worker, server.getAddress().getPort());
      }
      while (children.stream().anyMatch(Process::isAlive)) {
        for (Process p : children) {
          check(p.isAlive() || p.exitValue() == 0);
        }
        Thread.sleep(100);
      }
      for (Process p : children) {
        System.out.println(now() + " pid=" + p.pid() + " exit=" + p.exitValue());
        check(p.exitValue() == 0);
      }
    } finally {
      children.forEach(Process::destroyForcibly);
      children.clear();
      server.stop(0);
    }
    for (String w : workers) {
      for (String line : Files.readAllLines(log(s, w))) {
        if (line.startsWith("EVENT ")) {
          append(events, line.substring(6));
        }
      }
    }
    System.out.println(now() + " " + balance());
    System.out.println(db.queryForList("select id,task_id,kind,units,release_target,ledger_id"
        + " from generation_settlement where grant_id=910000"));
    System.out.println(db.queryForList("select id,operation_key,delta_available,delta_frozen,"
        + "available_after,frozen_after from entitlement_ledger where grant_id=910000"));
    for (int i = 1; i <= n; i++) {
      summarize(s, 910000 + i);
    }
  }

  static void summarize(String s, int id) throws IOException {
    String prefix = s + "," + id + ",";
    var rows = Files.readAllLines(events).stream().filter(l -> l.startsWith(prefix))
        .map(l -> l.split(",")).toList();
    var hits = Files.readAllLines(http).stream().filter(l -> l.startsWith(prefix)).toList();
    long a = rows.stream().filter(r -> r[3].equals("worker-A")).count();
    long b = rows.size() - a;
    long rejected = rows.stream().filter(r -> r[11].equals("0")).count();
    String result = str("""
        select concat_ws(',',p.generation,p.state,t.state,t.accounting_state,
        ifnull(p.failure_code,'-'),ifnull(p.result_ref,'-'),
        (select count(*) from generation_result where task_id=t.id),
        (select count(*) from generation_settlement where task_id=t.id),
        (select count(*) from entitlement_ledger where reference_id=t.id
        and operation_type='RELEASE')) from provider_attempt p
        join generation_task t on t.id=p.task_id where p.id=?
        """, id);
    append(summary, prefix + a + "," + b + "," + hits.size() + "," + rejected + "," + result);
    check(hits.size() == rows.size());
    for (var r : rows) {
      check(hits.stream().filter(l -> l.startsWith(prefix + r[3] + ",")).count() == 1);
      check(!r[11].equals("-1"));
    }
    if (s.startsWith("M4")) {
      check(a == 1 && b == 1 && Long.parseLong(rows.get(0)[9]) < Long.parseLong(rows.get(1)[6])
          && Long.parseLong(rows.get(0)[13]) > Long.parseLong(rows.get(1)[10]));
      check(rows.get(0)[11].equals("0") && rows.get(1)[11].equals("1"));
      check(result.equals("2,FAILED,FAILED,RELEASED,B_FAILED,-,0,1,1"));
      check("1".equals(str("select count(*) from entitlement_grant where id=910000"
          + " and available_credits=1 and frozen_credits=0 and consumed_credits=0")));
      check("1".equals(str("select count(*) from generation_settlement s"
          + " join entitlement_ledger l on s.ledger_id=l.id where s.task_id=910001"
          + " and l.operation_type='RELEASE' and l.delta_available=1 and l.delta_frozen=-1")));
    } else {
      check(rows.stream().noneMatch(row -> Boolean.parseBoolean(row[15])));
      check(rows.size() == 1 && rejected == 0 && result.startsWith("1,")
          && result.endsWith(",1,0,0"));
    }
  }

  public static void main(String[] args) throws Exception {
    Thread.ofPlatform().daemon().start(() -> {
      try {
        TimeUnit.SECONDS.sleep(600);
        ProcessHandle.current().children().forEach(ProcessHandle::destroyForcibly);
        Runtime.getRuntime().halt(124);
      } catch (InterruptedException ignored) {
        Thread.currentThread().interrupt();
      }
    });
    open();
    try {
      try (var lock = pool.getConnection()) {
        var rs = lock.createStatement().executeQuery("select get_lock('tessera_p0_t7',0)");
        check(rs.next() && rs.getInt(1) == 1);
        if (args.length == 1 && args[0].equals("cleanup")) {
          reset(0);
          return;
        }
        var worker = new Worker();
        Worker.props.setChannelCode("http-image");
        String info = Worker.settings(Worker.props, worker.http())
            + " (M4 leaseSeconds=5) " + db.queryForMap("select version(),@@time_zone,now(3)");
        System.out.println(info);

        var flyway = Flyway.configure().dataSource(pool).locations("classpath:db/migration")
            .load();
        flyway.migrate();
        flyway.validate();
        check("19".equals(str("select count(*) from flyway_schema_history where success=1"
            + " and version between 1 and 19")));
        Files.writeString(http, "scenario,task_id,worker,arrival,sent,method,path,ua,accept,"
            + "status\n");
        Files.writeString(events, "scenario,task_id,attempt_id,worker_process,owner,generation,"
            + "claimed_at,lease_until,query_start_at,query_end_at,writeback_at,affected_rows,"
            + "db_state_after,write_begin,wait_ms,expired_at_start,pid\n");
        Files.writeString(summary, "scenario,task_id,A_claims,B_claims,http_queries,"
            + "stale_rejected,max_generation,attempt_state,task_state,accounting,failure_code,"
            + "result_ref,results,settlements,releases\n");
        for (String s : args) {
          run(s);
        }
      }
    } finally {
      pool.close();
    }
  }
}
