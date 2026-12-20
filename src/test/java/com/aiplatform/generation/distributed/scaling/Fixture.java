package com.aiplatform.generation.distributed.scaling;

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
    config.setMaximumPoolSize(8);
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
      throw new IllegalStateException("Invalid T5 observation");
    }
  }

  static String s;
  static String role = "C";
  static final String tasks =
      "select id from generation_task where user_id in (950001,950002,950003,950004)";
  static final String own = " where task_id in (" + tasks + ")";

  static int cap() {
    return !s.startsWith("S") ? 4 : 16;
  }

  static String channel() {
    return "http-image";
  }

  static int count(String table) {
    return db.queryForObject("select count(*) from " + table, Integer.class);
  }

  static void event(String action, Object detail) {
    at(System.currentTimeMillis(), action, detail);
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

  static String where=" where code='http-image'";
  static String users=" in (950001,950002,950003,950004)";
  static void seed(int u,int n){
    db.update("insert into creator_user(id,phone,nick_name) values(" + u + ",'10000" + u + "',"
        + "'T5-r01')");
    db.update("insert into generation_user_quota(user_id,active_tasks,active_limit)"
        + " values(" + u + ",0," + 100 + ")");
    db.update("insert into purchase_request(id,user_id,request_key,request_digest,order_id)"
        + " values(" + u + "," + u + ",'T5',repeat('a',64)," + u + ")");
    db.update("""
        insert into purchase_order(id,user_id,request_id,product_id,application_id,
        application_name,application_version,product_title,output_count,credits,valid_days,
        sale_mode,unit_price,amount,status,funding,paid_at)
        values(?,?,?,101,1,'T5',1,'T5',1,?,1,0,0,0,'PAID','FREE',now(3))
        """, u,u,u,n);
    db.update("""
        insert into entitlement_grant(id,user_id,order_id,item_key,product_id,application_id,
        application_name,application_version,output_count,credits,valid_days,source_funding,
        source_paid_at,total_credits,available_credits,frozen_credits,effective_from,
        expires_at,status) values(?,?,?,'credits',101,1,'T5',1,1,?,1,'FREE',
        now(3),?,?,0,now(3),now(3)+interval 1 day,'ACTIVE')
        """, u,u,u,n, n, n);
  }
}
