package com.aiplatform.generation.distributed.polling;

import com.aiplatform.entitlement.service.impl.EntitlementSettlementServiceImpl;
import com.aiplatform.generation.GenerationPollingScheduler;
import com.aiplatform.generation.config.GenerationProperties;
import com.aiplatform.generation.config.HttpProviderProperties;
import com.aiplatform.generation.config.ResultDeliveryProperties;
import com.aiplatform.generation.mapper.GenerationCancelMapper;
import com.aiplatform.generation.mapper.GenerationHandoffMapper;
import com.aiplatform.generation.mapper.GenerationQuotaMapper;
import com.aiplatform.generation.mapper.GenerationResultMapper;
import com.aiplatform.generation.mapper.GenerationTaskMapper;
import com.aiplatform.generation.mapper.ProviderAttemptMapper;
import com.aiplatform.generation.mapper.ProviderChannelMapper;
import com.aiplatform.generation.provider.HttpImageProviderAdapter;
import com.aiplatform.generation.provider.ProviderAdapterRouter;
import com.aiplatform.generation.service.AttemptClaim;
import com.aiplatform.generation.service.GenerationAdaptiveConcurrency;
import com.aiplatform.generation.service.GenerationDispatchService;
import com.aiplatform.generation.service.GenerationFactApplier;
import com.aiplatform.generation.service.GenerationResultTransactions;
import com.aiplatform.generation.service.GenerationSettlementTransactions;
import com.aiplatform.generation.service.GenerationUpstreamTransactions;
import com.baomidou.mybatisplus.spring.MybatisSqlSessionFactoryBean;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.aopalliance.intercept.MethodInterceptor;
import org.apache.ibatis.session.SqlSessionFactory;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import tools.jackson.databind.ObjectMapper;

@EnableTransactionManagement(proxyTargetClass = true)
@MapperScan({"com.aiplatform.generation.mapper", "com.aiplatform.entitlement.mapper"})
public class Worker extends Fixture {
  static String scenario;
  static String name;
  static String base;
  static boolean first;
  static final ThreadLocal<Integer> affected = new ThreadLocal<>();
  static final ThreadLocal<Long> start = new ThreadLocal<>();
  static int calls;
  static final Map<Long, Long> leases = new ConcurrentHashMap<>();
  static final GenerationProperties props = new GenerationProperties();

  @Bean
  DataSourceTransactionManager tx() {
    return new DataSourceTransactionManager(pool);
  }

  @Bean
  SqlSessionFactory sqlSessionFactory() throws Exception {
    var factory = new MybatisSqlSessionFactoryBean();
    factory.setDataSource(pool);
    var resolver = new PathMatchingResourcePatternResolver();
    factory.setMapperLocations(resolver.getResources("classpath*:mapper/**/*.xml"));
    return factory.getObject();
  }

  @Bean
  HttpProviderProperties http() {
    var h = new HttpProviderProperties();
    h.setEnabled(true);
    if (scenario != null && scenario.startsWith("M4")) {
      h.setRequestTimeoutMs(4000);
      h.setQueryTimeoutMs(4000);
    }
    h.setAllowInsecureHttp(true);
    h.setRealCallLimit(10000);
    h.setModel("fixture");
    h.setBaseUrl(base);
    h.setAuthScheme(name);
    h.setApiKey(java.util.UUID.randomUUID().toString());
    return h;
  }

  @Bean
  ProviderAdapterRouter router(HttpProviderProperties h, ProviderChannelMapper channels) {
    var adapter = new HttpImageProviderAdapter(h, props, null, new ObjectMapper());
    return new ProviderAdapterRouter(null, adapter, null, h, channels, props);
  }

  @Bean
  GenerationUpstreamTransactions upstream(ProviderAttemptMapper attempts,
      GenerationHandoffMapper handoffs, GenerationTaskMapper tasks, GenerationFactApplier facts,
      GenerationResultTransactions results, ProviderChannelMapper channels,
      GenerationCancelMapper cancels) {
    var proxy = new ProxyFactory(attempts);
    proxy.addAdvice((MethodInterceptor) call -> {
      Object rows = call.proceed();
      String method = call.getMethod().getName();
      if (method.equals("applyActive") || method.equals("applyTerminalWithLease")) {
        affected.set((Integer) rows);
        System.out.println(now() + " SQL " + method + " id=" + call.getArguments()[0]
            + " owner=" + call.getArguments()[1] + " gen=" + call.getArguments()[2]
            + " rows=" + affected);
      }
      return rows;
    });
    return new GenerationUpstreamTransactions((ProviderAttemptMapper) proxy.getProxy(),
        handoffs, tasks, facts, results, props, channels, cancels);
  }

  @Bean
  GenerationDispatchService dispatch(GenerationHandoffMapper handoffs,
      ProviderAttemptMapper attempts, ProviderChannelMapper channels, GenerationTaskMapper tasks,
      GenerationQuotaMapper quotas, ProviderAdapterRouter router,
      GenerationUpstreamTransactions upstream, GenerationSettlementTransactions settlements,
      GenerationResultMapper results, GenerationAdaptiveConcurrency adaptive) {
    var proxy = new ProxyFactory(upstream);
    proxy.setProxyTargetClass(true);
    proxy.addAdvice((MethodInterceptor) call -> {
      var claim = (AttemptClaim) call.getArguments()[0];
      long end = now();
      System.out.println(end + " response " + claim.taskId() + " " + call.getMethod().getName());
      if (first && scenario.startsWith("M4")) {
        signal("paused");
        await("committed");
        System.out.println(now() + " RELEASE A");
      }
      affected.set(-1);
      long before = now();
      Object result = call.proceed();
      long done = now();
      long lease = leases.get(claim.attemptId());
      String state = str("select concat(state,'/',generation,'/',ifnull(failure_code,'-'))"
          + " from provider_attempt where id=?", claim.attemptId());
      System.out.printf("EVENT %s,%d,%d,%s,%s,%d,%d,%d,%d,%d,%d,%d,%s,%d,%d,%b,%d%n",
          scenario, claim.taskId(), claim.attemptId(), name, claim.owner(), claim.generation(),
          lease - props.getLeaseSeconds() * 1000L, lease, start.get(), end, done, affected.get(),
          state,
          before, start.get() - lease + props.getLeaseSeconds() * 1000L, start.get() >= lease,
          ProcessHandle.current().pid());
      if (!first && scenario.startsWith("M4") && affected.get() == 1
          && state.startsWith("FAILED/2")) {
        Thread.sleep(20);
        signal("committed");
      }
      return result;
    });
    return new GenerationDispatchService(handoffs, attempts, channels, tasks, quotas, router,
        (GenerationUpstreamTransactions) proxy.getProxy(), settlements, results, props, adaptive);
  }

  static void signal(String key) throws Exception {
    Files.createFile(Path.of(scenario + "." + key));
  }

  static void await(String key) throws Exception {
    long limit = System.nanoTime() + 60000000000L;
    while (!Files.exists(Path.of(scenario + "." + key))) {
      check(System.nanoTime() < limit);
      Thread.sleep(5);
    }
  }

  static void scan(GenerationDispatchService dispatch) throws Exception {
    var proxy = new ProxyFactory(dispatch);
    proxy.setProxyTargetClass(true);
    proxy.addAdvice((MethodInterceptor) call -> {
      if (call.getMethod().getName().equals("claimDuePolls")) {
        Object value = call.proceed();
        List<?> batch = (List<?>) value;
        System.out.println(now() + " claim commit count=" + batch.size());
        calls++;
        for (Object entry : batch) {
          var c = (AttemptClaim) entry;
          long lease = db.queryForObject("select cast(unix_timestamp(lease_until)*1000"
              + " as signed) from provider_attempt where id=? and owner=? and generation=?",
              Long.class, c.attemptId(), c.owner(), c.generation());
          leases.put(c.attemptId(), lease);
          System.out.println("CLAIM " + c.taskId() + " " + c.owner() + " g=" + c.generation()
              + " lease_until=" + lease);
        }
        return value;
      }
      start.set(now());
      return call.proceed();
    });
    var scheduler = new GenerationPollingScheduler((GenerationDispatchService) proxy.getProxy(),
        props);
    boolean fence = scenario.startsWith("M4");
    try {
      if (!first) {
        signal("ready");
        await(fence ? "paused" : "go");
        if (fence) {
          while ("0".equals(str("select lease_until<now(3) from provider_attempt"))) {
            Thread.sleep(30);
          }
        }
      } else if (scenario.startsWith("M2") || fence) {
        await("ready");
        signal("go");
      }
      for (int i = 0; i < 30; i++) {
        System.out.println(now() + " scan");
        scheduler.scan();
        if (fence) {
          check(leases.size() == 1);
          return;
        }
        if (i == 0 && scenario.startsWith("M3")) {
          await("full");
          check(leases.size() == 4);
          for (int j = 1; j <= 2; j++) {
            long begin = now();
            scheduler.scan();
            String free = str("select count(*) from provider_attempt where owner is null"
                + " and generation=0");
            System.out.println("PROBE " + j + " " + begin + " " + now() + " calls="
                + calls + " free=" + free + " claims=" + leases.size());
            check(calls == 1 && free.equals("6") && leases.size() == 4);
          }
        }
        Thread.sleep(props.getPollScanIntervalMs());
        if ("0".equals(str("select count(*) from provider_attempt where state='RUNNING'"))) {
          return;
        }
      }
      throw new IllegalStateException("scan timeout");
    } finally {
      scheduler.shutdown();
    }
  }

  static String settings(GenerationProperties p, HttpProviderProperties h) {
    return "pollConcurrency=" + p.getPollConcurrency() + " pollBatch=" + p.getPollBatch()
        + " leaseSeconds=" + p.getLeaseSeconds()
        + " requestTimeoutMs=" + h.getRequestTimeoutMs()
        + " queryTimeoutMs=" + h.getQueryTimeoutMs() + " pollScanIntervalMs="
        + p.getPollScanIntervalMs() + " pollIntervalSeconds=" + p.getPollIntervalSeconds()
        + " profile=test channel=" + p.getChannelCode() + " allow-insecure-http="
        + h.isAllowInsecureHttp() + " real-call-limit=" + h.getRealCallLimit()
        + " idempotent-submit=" + h.isIdempotentSubmit() + " query-by-attempt="
        + h.isQueryByAttempt();
  }

  public static void main(String[] args) throws Exception {
    scenario = args[0];
    name = args[1];
    base = "http://127.0.0.1:" + Integer.parseInt(args[2]);
    first = name.equals("worker-A");
    props.setChannelCode("http-image");
    props.setSimulatorEnabled(false);
    props.setSchedulingEnabled(false);
    if (scenario.startsWith("M4")) {
      props.setLeaseSeconds(5);
    }
    open();
    try (var ctx = new AnnotationConfigApplicationContext()) {
      ctx.getEnvironment().setActiveProfiles("test");
      ctx.registerBean(GenerationProperties.class, () -> props);
      ctx.register(Worker.class, GenerationAdaptiveConcurrency.class, SimpleMeterRegistry.class,
          ResultDeliveryProperties.class, GenerationResultTransactions.class,
          EntitlementSettlementServiceImpl.class, GenerationSettlementTransactions.class,
          GenerationFactApplier.class);
      ctx.refresh();
      new com.aiplatform.generation.config.GenerationLeaseGuard(props,
          ctx.getBean(HttpProviderProperties.class)).validate();
      System.out.println(scenario + " " + name + " pid=" + ProcessHandle.current().pid()
          + " " + settings(props, ctx.getBean(HttpProviderProperties.class)) + " base=" + base);
      scan(ctx.getBean(GenerationDispatchService.class));
    } finally {
      pool.close();
    }
  }
}
