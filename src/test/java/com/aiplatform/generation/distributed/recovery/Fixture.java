package com.aiplatform.generation.distributed.recovery;

import com.aiplatform.generation.distributed.TestDatabase;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class Fixture {
  static HikariDataSource pool;
  static JdbcTemplate db;

  static void open() {
    var config = TestDatabase.config();
    config.setMaximumPoolSize(10);
    config.setConnectionTimeout(4000);
    pool = new HikariDataSource(config);
    db = new JdbcTemplate(pool);
    System.out.println(db.queryForMap("select version(),@@time_zone,now(3),database()"));
    check("8.0.46".equals(str("select version()")));
  }

  static String str(String sql, Object... args) {
    return db.queryForObject(sql, String.class, args);
  }

  static long now() {
    return db.queryForObject("select cast(unix_timestamp(now(3))*1000 as signed)", Long.class);
  }

  static void check(boolean ok) {
    if (!ok) {
      throw new IllegalStateException("Invalid T3 observation");
    }
  }

  static String s;
  static String role = "C";
  static final String tasks = "select id from generation_task where user_id=930000";
  static final String own = " where task_id in (" + tasks + ")";

  static String channel() {
    return s.equals("F1b") || s.equals("F2b") ? "http-image" : "simulated-primary";
  }

  static int count(String table) {
    return db.queryForObject("select count(*) from " + table, Integer.class);
  }

  static void event(String action, Object detail) {
    at(now(), action, detail);
  }

  static synchronized void at(long time, String action, Object detail) {
    System.out.printf("EV %s,%d,%s,%d,%s,%s%n", s, time, role, ProcessHandle.current().pid(),
        action, detail);
    System.out.flush();
  }

  static void signal(String key) throws Exception {
    Files.createFile(Path.of(s + "." + key));
  }

  static void await(String key) throws Exception {
    long limit = System.nanoTime() + 120000000000L;
    while (!Files.exists(Path.of(s + "." + key))) {
      check(System.nanoTime() < limit);
      Thread.sleep(5);
    }
  }

  static void clean() {
    new TransactionTemplate(new DataSourceTransactionManager(pool)).executeWithoutResult(tx -> {
      if (count("creator_user where id=930000 and phone='10000930000'"
          + " and nick_name='T3-r01'") == 0) {
        return;
      }
      check(count("generation_task where user_id=930000 and request_key not like 'T3-%'") == 0);
      check(count("generation_task where user_id<>930000 and state not in"
          + " ('FAILED','SUCCEEDED','CANCELLED')") == 0);
      db.update("delete from simulated_provider_fault where match_user_id=930000");
      db.update("delete from simulated_provider_job where attempt_key in"
          + " (select attempt_key from provider_attempt" + own + ")");
      db.update("update provider_channel set in_flight=0,queued=0 where code in"
          + " ('simulated-primary','http-image') and (in_flight>0 or queued>0)");
      db.update("delete from provider_call_budget where channel_code='http-image'"
          + " and calls_used=1 and exists (select 1 from generation_task"
          + " where user_id=930000 and request_key like 'T3-F2b-%')");
      for (String table : new String[]{"generation_settlement", "generation_result",
          "provider_attempt", "generation_task_handoff"}) {
        db.update("delete from " + table + own);
      }
      for (String table : new String[]{"business_outbox", "media_asset", "media_quota",
          "generation_task", "generation_request", "generation_user_quota",
          "entitlement_ledger", "entitlement_grant", "purchase_order", "purchase_request"}) {
        db.update("delete from " + table + " where user_id=930000");
      }
      db.update("delete from creator_user where id=930000");
    });
  }

  static void seed(int n) {
    check(count("generation_task where state not in ('FAILED','SUCCEEDED','CANCELLED')") == 0);
    check(count("provider_channel where in_flight<>0 or queued<>0") == 0);
    check(count("provider_channel where code='" + channel() + "' and status='ENABLED'") == 1);
    check(count("provider_call_budget where channel_code='http-image'") == 0);
    check(count("simulated_provider_fault") == 0);
    db.update("insert into creator_user(id,phone,nick_name) values(930000,'10000930000',"
        + "'T3-r01')");
    db.update("insert into generation_user_quota(user_id,active_tasks,active_limit)"
        + " values(930000,0,20)");
    db.update("insert into purchase_request(id,user_id,request_key,request_digest,order_id)"
        + " values(930000,930000,'T3',repeat('a',64),930000)");
    db.update("""
        insert into purchase_order(id,user_id,request_id,product_id,application_id,
        application_name,application_version,product_title,output_count,credits,valid_days,
        sale_mode,unit_price,amount,status,funding,paid_at)
        values(930000,930000,930000,101,1,'T3',1,'T3',1,?,1,0,0,0,'PAID','FREE',now(3))
        """, n);
    db.update("""
        insert into entitlement_grant(id,user_id,order_id,item_key,product_id,application_id,
        application_name,application_version,output_count,credits,valid_days,source_funding,
        source_paid_at,total_credits,available_credits,frozen_credits,effective_from,
        expires_at,status) values(930000,930000,930000,'credits',101,1,'T3',1,1,?,1,'FREE',
        now(3),?,?,0,now(3),now(3)+interval 1 day,'ACTIVE')
        """, n, n, n);
    if (s.equals("F2a") || s.equals("F3")) {
      db.update("insert into simulated_provider_fault(match_user_id,mode) values(930000,?)",
          s.equals("F3") ? "FAIL" : "LOSE_SUBMIT_RESPONSE");
    }
  }
}
