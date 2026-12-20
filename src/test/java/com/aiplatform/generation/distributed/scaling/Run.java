package com.aiplatform.generation.distributed.scaling;

import com.aiplatform.generation.config.ResultDeliveryProperties;
import com.aiplatform.generation.provider.SimulatedResultFiles;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

public class Run extends Fixture {
  static String token = UUID.randomUUID().toString();
  static Map<String, Long> jobs = new ConcurrentHashMap<>();
  static java.util.Set<String> activeJobs = ConcurrentHashMap.newKeySet();
  static int peak;
  static int activePeak;
  static int posts;
  static int port;
  static Path backup = Path.of("restore.bin");
  static String cols = "max_in_flight,queue_capacity,effective_in_flight,adaptive_window_at,"
      + "dispatch_paused_until,supports_idempotent_submit,supports_query_by_attempt,"
      + "in_flight,queued,updated_at";
  static String budget = "provider_call_budget where channel_code='http-image'";
  static String active = " and state not in ('FAILED','SUCCEEDED','CANCELLED')";
  static List<String> tables = List.of("business_outbox","media_asset","media_quota",
      "generation_task","generation_request","generation_user_quota","entitlement_ledger",
      "entitlement_grant","purchase_order","purchase_request");

  static synchronized void accept(String id) {
    posts++;
    long t = System.nanoTime();
    jobs.putIfAbsent(id, t + (cap() == 4 ? 500 : 400) * 1000000L);
    activeJobs.add(id);
    int n = (int) jobs.values().stream().filter(v -> v > t).count();
    peak = Math.max(n, peak);
    int activeNow = activeJobs.size();
    activePeak = Math.max(activeNow, activePeak);
    event("post", id + "," + n + "," + activeNow);
  }

  static HttpServer server() throws Exception {
    var config = new ResultDeliveryProperties();
    config.setDownloadSecret(token);
    var files = new SimulatedResultFiles(config);
    var json = new ObjectMapper();
    var h = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 128);
    port = h.getAddress().getPort();
    h.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    h.createContext("/", x -> {
      try (x) {
        String path = x.getRequestURI().getPath();
        String id = path.substring(path.lastIndexOf('/') + 1);
        byte[] b;
        String type = "application/json";
        if (path.contains("/internal/simulated/results/")) {
          id = path.split("/")[4];
          b = files.png(id, 0);
          type = "image/png";
          event("png", id);
        } else if (x.getRequestMethod().equals("POST")) {
          var body = json.readTree(x.getRequestBody().readAllBytes());
          id = x.getRequestHeaders().getFirst("Idempotency-Key");
          if (id == null) {
            id = body.path("attemptKey").asText();
          }
          check(!id.isBlank());
          accept(id);
          b = json.writeValueAsBytes(Map.of("taskId", id, "status", "accepted"));
        } else {
          event("query", id);
          Thread.sleep(cap() == 4 ? 300 : 1200);
          Long readyAt = jobs.get(id);
          if (readyAt != null && System.nanoTime() < readyAt) {
            b = json.writeValueAsBytes(Map.of("status", "running"));
            event("reply_running", id);
          } else {
            activeJobs.remove(id);
            String url = "http://127.0.0.1:" + port + "/internal/simulated/results/"
                + id + "/0?token=" + files.token(id, 0);
            var output = Map.of("url", url, "sha256", files.digest(files.png(id, 0)));
            b = json.writeValueAsBytes(Map.of("status", "succeeded", "outputs", List.of(output)));
            event("reply", id);
          }
        }
        x.getResponseHeaders().set("Content-Type", type);
        x.sendResponseHeaders(200, b.length);
        x.getResponseBody().write(b);
      } catch (Exception e) {
        event("error", e.getClass().getName());
      }
    });
    h.start();
    return h;
  }

  static void clearCheck() {
    check(count("creator_user where id" + users) == 0);
    check(count("provider_channel where in_flight<>0 or queued<>0") == 0);
    check(count(budget) == 0);
    check(count("generation_settlement where grant_id" + users) == 0);
    for (String table : tables) {
      check(count(table + " where user_id" + users) == 0);
    }
    event("residue", 0);
  }

  static void clean() throws Exception {
    if (Files.exists(backup)) {
      try (var in = new java.io.ObjectInputStream(Files.newInputStream(backup))) {
        Object[] values = (Object[]) in.readObject();
        new TransactionTemplate(new DataSourceTransactionManager(pool)).executeWithoutResult(tx -> {
          check(count("creator_user where id"+users+" and nick_name<>'T5-r01'")==0);
          check(count("generation_task where user_id"+users+" and request_key not like 'T5-%'")==0);
          check(count("generation_task where user_id not"+users+active)==0);
          for (String table : List.of("generation_settlement","generation_result",
              "provider_attempt","generation_task_handoff")) {
            db.update("delete from "+table+own);
            check(count(table+own)==0);
          }
          for (String table : tables) {
            db.update("delete from "+table+" where user_id"+users);
          }
          db.update("delete from creator_user where id"+users);
          db.update("delete from "+budget);
          db.update("update provider_channel set "+cols.replace(",","=?,")+"=?"+where,values);
          var row = db.queryForMap("select "+cols+" from provider_channel"+where);
          check(Arrays.equals(values,row.values().toArray()));
        });
      }
      Files.delete(backup);
    }
    clearCheck();
  }

  static void status() {
    for (var row : db.queryForList("show global status where Variable_name in "
        + "('Innodb_row_lock_waits','Innodb_row_lock_time','Innodb_row_lock_current_waits')")) {
      event(row.get("Variable_name").toString(), row.get("Value"));
    }
  }

  static void test(int n) throws Exception {
    clearCheck();
    check(count("generation_task where true"+active)==0);
    var original = db.queryForMap("select "+cols+" from provider_channel"+where);
    try (var out = new java.io.ObjectOutputStream(Files.newOutputStream(backup))) {
      out.writeObject(original.values().toArray());
    }
    db.update("update provider_channel set max_in_flight=?,queue_capacity=200,"
        + "effective_in_flight=null,adaptive_window_at=null,dispatch_paused_until=null,"
        + "supports_idempotent_submit=1,supports_query_by_attempt=1"+where,cap());
    for (int i=1; i<=4; i++) {
      seed(950000+i,i==1 ? 24 : 4);
    }
    var http = server();
    var ps = new ArrayList<Process>();
    try {
      for (int i=1; i<=n; i++) {
        String w = "W"+i;
        var pb = new ProcessBuilder(System.getProperty("java.home")+"/bin/java",
            "@java.args",Worker.class.getName(),s,w,""+port);
        pb.environment().put("T5_TOKEN",token);
        var p = pb.redirectErrorStream(true).redirectOutput(Path.of(s+"-"+w+".log").toFile())
            .start();
        ps.add(p);
        event("spawn",w+","+p.pid());
      }
      for (int i=1; i<=n; i++) {
        await("W"+i+"ready");
      }
      status();
      long t = System.currentTimeMillis()+700;
      Files.writeString(Path.of(s+".time"),""+t);
      signal("go");
      at(t,"open",n);
      Thread.sleep(Math.max(0,t-System.currentTimeMillis()));
      int tick = 0;
      while (true) {
        check(System.currentTimeMillis()<t+90000 && ps.stream().allMatch(Process::isAlive));
        event("flight",str("select in_flight from provider_channel"+where));
        if (tick++%5==0) {
          for (var row : db.queryForList("show global status where Variable_name in "
              + "('Threads_running','Threads_connected')")) {
            event(row.get("Variable_name").toString(),row.get("Value"));
          }
          if (count("generation_task where user_id"+users+" and state='SUCCEEDED'"
              + " and accounting_state='CONSUMED'")==36) {
            break;
          }
          check(count("generation_task where user_id"+users+" and state='FAILED'")==0);
        }
        Thread.sleep(10);
      }
      status();
      signal("end");
      for (var p : ps) {
        check(p.waitFor(15,TimeUnit.SECONDS) && p.exitValue()==0);
      }
      audit();
    } finally {
      for (var p : ps) {
        if (p.isAlive()) {
          p.destroyForcibly().waitFor();
        }
      }
      http.stop(0);
      event("states",db.queryForList("select state,accounting_state,count(*) from generation_task"
          + " where user_id"+users+" group by state,accounting_state"));
    }
  }

  static void audit() {
    event("dup",posts-jobs.size());
    event("peaks",peak+","+activePeak);
    event("review",count("generation_task where user_id"+users+" and state='REVIEW'"));
    event("frozen",str("select sum(frozen_credits) from entitlement_grant where user_id"+users));
    event("settlements",count("generation_settlement"+own));
    check(posts==36 && jobs.size()==36 && peak<=cap() && activePeak<=cap());
    check(count("entitlement_ledger where grant_id"+users)==72);
    check(count("entitlement_grant where user_id"+users+" and total_credits=consumed_credits"
        + " and frozen_credits=0 and available_credits=0 and expired_credits=0")==4);
    check(count("generation_user_quota where user_id"+users+" and active_tasks<>0")==0);
    check(count("provider_channel"+where+" and in_flight=0 and queued=0")==1);
    String sql = """
        select concat_ws(',',t.id,t.request_key,x.ledger_id,f.id) proof
        from generation_task t join generation_settlement x on t.id=x.task_id
        join entitlement_ledger l on l.id=x.ledger_id and l.reference_id=x.task_id
        and l.operation_type=x.kind and x.grant_id=l.grant_id
        join entitlement_ledger f on f.reference_id=t.id and f.grant_id=l.grant_id
        and f.delta_frozen=1 and f.delta_available=-1
        where x.units=1 and l.delta_frozen=-1 and l.delta_consumed=1
        and x.kind='CONSUME' and t.user_id=x.grant_id and t.user_id
        """;
    var rows = db.queryForList(sql+users,String.class);
    for (var row : rows) {
      event("proof",row);
    }
    check(rows.size()==36);
  }

  public static void main(String[] args) throws Exception {
    s=args[0];
    open();
    try (var lock=pool.getConnection()) {
      for (String name : List.of("tessera_p0_t7")) {
        var rs=lock.createStatement().executeQuery("select get_lock('"+name+"',10)");
        check(rs.next() && rs.getInt(1)==1);
      }
      event("host",Runtime.getRuntime().availableProcessors()+","
          + ((com.sun.management.OperatingSystemMXBean)
          java.lang.management.ManagementFactory.getOperatingSystemMXBean()).getTotalMemorySize()
          + ","+str("select @@max_connections")+","+now()+","+System.currentTimeMillis());
      if (s.equals("clean")) {
        clean();
      } else {
        check(!Files.exists(backup));
        try {
          test(Integer.parseInt(args[1]));
        } finally {
          clean();
        }
      }
    } finally {
      pool.close();
    }
  }
}
