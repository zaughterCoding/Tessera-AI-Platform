package com.aiplatform.generation.distributed.polling;

import com.aiplatform.generation.distributed.TestDatabase;
import com.zaxxer.hikari.HikariDataSource;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class Fixture {
  static HikariDataSource pool;
  static JdbcTemplate db;

  static void open() {
    var config = TestDatabase.config();
    config.setMaximumPoolSize(4);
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
      throw new IllegalStateException("Invalid T2 observation");
    }
  }

  static void reset(int n) {
    new TransactionTemplate(new DataSourceTransactionManager(pool)).executeWithoutResult(tx -> {
      if ("1".equals(str("select count(*) from creator_user where id=910000"
          + " and phone='10000910000' and nick_name='T1-r01'"))) {
        for (String table : new String[]{"generation_settlement", "generation_result",
            "provider_attempt"}) {
          db.update("delete from " + table + " where task_id in (select id from generation_task"
              + " where user_id=910000 and request_key like 'T1-%')");
        }
        for (String table : new String[]{"generation_task", "generation_request",
            "generation_user_quota", "entitlement_ledger", "entitlement_grant",
            "purchase_order", "purchase_request"}) {
          db.update("delete from " + table + " where user_id=910000");
        }
        db.update("delete from creator_user where id=910000");
        db.update("update provider_channel set status='DISABLED',max_in_flight=2,"
            + "in_flight=0 where code='http-image'");
      }
      if (n > 0) {
        seed(n);
      }
    });
  }

  static void seed(int n) {
    check("0".equals(str("select count(*) from provider_attempt")));
    check(db.update("update provider_channel set status='ENABLED',max_in_flight=20,"
        + "in_flight=? where code='http-image' and status='DISABLED' and in_flight=0"
        + " and max_in_flight=2 and kind='HTTP'", n) == 1);
    db.update("insert into creator_user(id,phone,nick_name) values(910000,'10000910000',"
        + "'T1-r01')");
    db.update("insert into generation_user_quota(user_id,active_tasks,active_limit)"
        + " values(910000,?,20)", n);
    db.update("insert into purchase_request(id,user_id,request_key,request_digest,order_id)"
        + " values(910000,910000,'T1',repeat('a',64),910000)");
    db.update("""
        insert into purchase_order(id,user_id,request_id,product_id,application_id,
        application_name,application_version,product_title,output_count,credits,valid_days,
        sale_mode,unit_price,amount,status,funding,paid_at)
        values(910000,910000,910000,101,1,'T1',1,'T1',1,?,1,0,0,0,'PAID','FREE',now(3))
        """, n);
    db.update("""
        insert into entitlement_grant(id,user_id,order_id,item_key,product_id,application_id,
        application_name,application_version,output_count,credits,valid_days,source_funding,
        source_paid_at,total_credits,available_credits,frozen_credits,effective_from,
        expires_at,status) values(910000,910000,910000,'credits',101,1,'T1',1,1,?,1,'FREE',
        now(3),?,0,?,now(3),now(3)+interval 1 day,'ACTIVE')
        """, n, n, n);
    for (int i = 1; i <= n; i++) {
      int id = 910000 + i;
      String key = "T1-" + id;
      db.update("insert into generation_request(id,user_id,request_key,request_digest,task_id)"
          + " values(?,910000,?,sha2(?,256),?)", id, key, key, id);
      db.update("""
          insert into generation_task(id,user_id,request_id,request_key,request_digest,
          application_id,application_name,application_version,output_count,prompt,grant_id,
          frozen_units,state,accounting_state)
          values(?,910000,?,?,sha2(?,256),1,'T1',1,1,'T1',910000,1,'RUNNING','FROZEN')
          """, id, id, key, key);
      db.update("""
          insert into entitlement_ledger(grant_id,user_id,order_id,item_key,operation_key,
          operation_type,delta_total,delta_available,delta_frozen,delta_consumed,delta_expired,
          total_after,available_after,frozen_after,consumed_after,expired_after,
          reference_type,reference_id) values(910000,910000,910000,'credits',?,
          'FREEZE',0,-1,1,0,0,?,?,?,0,0,'TASK',?)
          """, "FREEZE:task:" + id + ":credits", n, n - i, i, id);
      db.update("""
          insert into provider_attempt(id,task_id,channel_id,attempt_key,state,
          provider_task_id,submitted_at) select ?,?,id,?,'RUNNING',?,now(3)
          from provider_channel where code='http-image'
          """, id, id, new UUID(1, id).toString(), key);
    }
    System.out.println(now() + " seed n=" + n + " " + balance());
  }

  static String balance() {
    return db.queryForMap("""
        select available_credits,frozen_credits,consumed_credits,expired_credits,
        (select in_flight from provider_channel where code='http-image') in_flight,
        (select active_tasks from generation_user_quota where user_id=910000) active_tasks
        from entitlement_grant where id=910000
        """).toString();
  }
}
