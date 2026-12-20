package com.aiplatform.generation.distributed.scaling;

import com.aiplatform.entitlement.service.impl.EntitlementReservationServiceImpl;
import com.aiplatform.entitlement.service.impl.EntitlementSettlementServiceImpl;
import com.aiplatform.generation.GenerationDispatchScheduler;
import com.aiplatform.generation.GenerationPollingScheduler;
import com.aiplatform.generation.config.GenerationLeaseGuard;
import com.aiplatform.generation.config.GenerationProperties;
import com.aiplatform.generation.config.HttpProviderProperties;
import com.aiplatform.generation.config.ResultDeliveryProperties;
import com.aiplatform.generation.dto.GenerationTaskForm;
import com.aiplatform.generation.mapper.GenerationCancelMapper;
import com.aiplatform.generation.mapper.GenerationHandoffMapper;
import com.aiplatform.generation.mapper.GenerationQuotaMapper;
import com.aiplatform.generation.mapper.GenerationResultMapper;
import com.aiplatform.generation.mapper.GenerationTaskMapper;
import com.aiplatform.generation.mapper.ProviderAttemptMapper;
import com.aiplatform.generation.mapper.ProviderChannelMapper;
import com.aiplatform.generation.provider.HttpImageProviderAdapter;
import com.aiplatform.generation.provider.ProviderAdapterRouter;
import com.aiplatform.generation.provider.ProviderQueryResult;
import com.aiplatform.generation.provider.ProviderSubmitCommand;
import com.aiplatform.generation.provider.SimulatedProviderAdapter;
import com.aiplatform.generation.provider.SimulatedProviderCallbackSender;
import com.aiplatform.generation.provider.SimulatedProviderStore;
import com.aiplatform.generation.provider.SimulatedResultFiles;
import com.aiplatform.generation.result.HttpResultFetcher;
import com.aiplatform.generation.service.AttemptClaim;
import com.aiplatform.generation.service.GenerationAdaptiveConcurrency;
import com.aiplatform.generation.service.GenerationCancelTransactions;
import com.aiplatform.generation.service.GenerationDispatchService;
import com.aiplatform.generation.service.GenerationFactApplier;
import com.aiplatform.generation.service.GenerationResultService;
import com.aiplatform.generation.service.GenerationResultTransactions;
import com.aiplatform.generation.service.GenerationSettlementTransactions;
import com.aiplatform.generation.service.GenerationUpstreamTransactions;
import com.aiplatform.generation.service.JdbcProviderCallBudget;
import com.aiplatform.generation.service.ResultClaim;
import com.aiplatform.generation.service.impl.GenerationTaskServiceImpl;
import com.aiplatform.media.MediaConfig;
import com.aiplatform.media.MediaStorage;
import com.aiplatform.media.service.IMediaService;
import com.aiplatform.media.service.impl.MediaServiceImpl;
import com.aiplatform.messaging.OutboxRelayTrigger;
import com.aiplatform.messaging.service.impl.BusinessOutboxServiceImpl;
import com.baomidou.mybatisplus.spring.MybatisSqlSessionFactoryBean;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.aopalliance.intercept.MethodInterceptor;
import org.apache.ibatis.session.SqlSessionFactory;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

@EnableTransactionManagement(proxyTargetClass = true)
@MapperScan({"com.aiplatform.generation.mapper", "com.aiplatform.entitlement.mapper",
    "com.aiplatform.media.mapper", "com.aiplatform.catalog.mapper",
    "com.aiplatform.messaging.mapper"})
public class Worker extends Fixture {
  static boolean first;
  static String base;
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
    h.setRequestTimeoutMs(4000);
    h.setQueryTimeoutMs(4000);
    h.setAllowInsecureHttp(true);
    h.setRealCallLimit(1000);
    h.setIdempotentSubmit(true);
    h.setQueryByAttempt(true);
    h.setModel("fixture");
    h.setBaseUrl(base);
    h.setApiKey(java.util.UUID.randomUUID().toString());
    return h;
  }

  @Bean
  TransactionTemplate template(DataSourceTransactionManager manager) {
    return new TransactionTemplate(manager);
  }

  @Bean
  ResultDeliveryProperties delivery() {
    var r = new ResultDeliveryProperties();
    r.setLeaseSeconds(30);
    r.setBatch(4);
    r.setScanIntervalMs(200);
    r.setReadTimeoutMs(3500);
    r.setTotalTimeoutMs(4000);
    r.setAllowPrivateHosts(true);
    r.setAllowedHosts(List.of("127.0.0.1"));
    r.setSimulatorResultBaseUrl(base);
    r.setDownloadSecret(System.getenv("T5_TOKEN"));
    return r;
  }

  static <T> T watch(Class<T> type, T bean, MethodInterceptor interceptor) {
    var proxy = new ProxyFactory(bean);
    proxy.setProxyTargetClass(!type.isInterface());
    proxy.addAdvice(interceptor);
    return type.cast(proxy.getProxy());
  }

  @Bean
  ProviderAdapterRouter router(HttpProviderProperties h, ProviderChannelMapper channels,
      SimulatedProviderAdapter sim, ObjectMapper json) {
    var adapter = new HttpImageProviderAdapter(h, props, new JdbcProviderCallBudget(db), json);
    var router = new ProviderAdapterRouter(sim, adapter, null, h, channels, props);
    return router;
  }

  @Bean
  GenerationUpstreamTransactions upstream(ProviderAttemptMapper attempts,
      GenerationHandoffMapper handoffs, GenerationTaskMapper tasks, GenerationFactApplier facts,
      GenerationResultTransactions results, ProviderChannelMapper channels,
      GenerationCancelMapper cancels) {
    var observed = watch(ProviderAttemptMapper.class, attempts, call -> {
      Object value = call.proceed();
      if (Integer.valueOf(0).equals(value)) {
        event("stale", call.getMethod().getName());
      }
      return value;
    });
    return new GenerationUpstreamTransactions(observed, handoffs, tasks, facts, results,
        props, channels, cancels);
  }

  @Bean
  GenerationDispatchService dispatch(GenerationHandoffMapper handoffs,
      ProviderAttemptMapper attempts, ProviderChannelMapper channels, GenerationTaskMapper tasks,
      GenerationQuotaMapper quotas, ProviderAdapterRouter router,
      GenerationUpstreamTransactions upstream, GenerationSettlementTransactions settlements,
      GenerationResultMapper results, GenerationAdaptiveConcurrency adaptive) {
    var timed = watch(ProviderAttemptMapper.class, attempts, call -> {
      Object value = call.proceed();
      if (call.getMethod().getName().equals("selectDueForPoll")) {
        for (Object item : (List<?>) value) {
          var row = (com.aiplatform.generation.entity.ProviderAttempt) item;
          long due = row.getNextAttemptAt().toInstant(java.time.ZoneOffset.UTC).toEpochMilli();
          at(due, "due", row.getTaskId());
        }
      }
      return value;
    });
    return new GenerationDispatchService(handoffs, timed, channels, tasks, quotas, router,
        upstream, settlements, results, props, adaptive);
  }

  @Bean
  GenerationResultService results(GenerationResultTransactions tx,
      GenerationSettlementTransactions settlement, GenerationResultMapper results,
      GenerationTaskMapper tasks, HttpResultFetcher fetcher, IMediaService media,
      ResultDeliveryProperties config) {
    var result = watch(GenerationResultTransactions.class, tx, call -> {
      Object v = call.proceed();
      if (call.getMethod().getName().equals("claimDue")) {
        for (Object row : (List<?>) v) {
          event("result", ((ResultClaim) row).taskId());
        }
      }
      if (Boolean.FALSE.equals(v) && call.getMethod().getName().equals("markSaved")) {
        event("stale", "save");
      }
      return v;
    });
    var ledger = watch(GenerationSettlementTransactions.class, settlement, call -> {
      Object v = call.proceed();
      if (v instanceof GenerationSettlementTransactions.SettlementOutcome o && o.settled()) {
        event("consume", call.getArguments()[0] + "," + o.ledgerId());
      }
      return v;
    });
    return new GenerationResultService(result, ledger, results, tasks, fetcher, media, config);
  }

  @Bean
  GenerationAdaptiveConcurrency adaptive(ProviderChannelMapper channels,
      SimpleMeterRegistry metrics) {
    return new GenerationAdaptiveConcurrency(channels, props, metrics);
  }

  static void submit(GenerationTaskServiceImpl api, int u, int i, long target) {
    var f = new GenerationTaskForm();
    f.setApplicationId(1L);
    f.setApplicationVersion(1);
    f.setOutputCount(1);
    String key = "T5-" + s + "-" + u + "-" + i;
    f.setRequestKey(key);
    f.setPrompt("fixture");
    while (System.currentTimeMillis() < target) {
      java.util.concurrent.locks.LockSupport.parkNanos(500000);
    }
    event("arrival", key);
    api.submit(u, f);
    event("queued", key);
  }

  static void run(AnnotationConfigApplicationContext ctx) throws Exception {
    var service = watch(GenerationDispatchService.class,
        ctx.getBean(GenerationDispatchService.class), call -> {
          String m = call.getMethod().getName();
          long start = System.nanoTime();
          Object value = call.proceed();
          long end = System.currentTimeMillis();
          if (m.startsWith("claimDue")) {
            at(end, "tx", m + "," + (System.nanoTime() - start));
            for (Object row : (List<?>) value) {
              var c = (AttemptClaim) row;
              at(end, m, c.taskId() + "," + c.attemptKey());
            }
          }
          return value;
        });
    var dispatch = new GenerationDispatchScheduler(service, props);
    var poll = new GenerationPollingScheduler(service, props);
    var results = ctx.getBean(GenerationResultService.class);
    var api = ctx.getBean(GenerationTaskServiceImpl.class);
    var scans = new java.util.concurrent.ScheduledThreadPoolExecutor(3);
    var arrivals = Executors.newVirtualThreadPerTaskExecutor();
    try {
      scans.prestartAllCoreThreads();
      event("ready", pool.getMaximumPoolSize());
      signal(role + "ready");
      await("go");
      long t = Long.parseLong(java.nio.file.Files.readString(Path.of(s + ".time")));
      if (first) {
        arrivals.submit(() -> {
          for (int i = 0; i < 24; i++) {
            submit(api, 950001, i, t);
          }
        });
        for (int i = 24; i < 36; i++) {
          int index = i;
          int user = 950002 + (i - 24) % 3;
          long offset = 400L + ((i - 24) / 3) * 800L;
          arrivals.submit(() -> submit(api, user, index, t + offset));
        }
      }
      for (Runnable scan : List.<Runnable>of(dispatch::scan, poll::scan, results::processBatch)) {
        scans.scheduleWithFixedDelay(scan, t - System.currentTimeMillis(), 200,
            java.util.concurrent.TimeUnit.MILLISECONDS);
      }
      event("armed", t);
      await("end");
    } finally {
      scans.shutdown();
      scans.close();
      arrivals.close();
      dispatch.shutdown();
      poll.shutdown();
    }
  }

  public static void main(String[] args) throws Exception {
    s = args[0];
    role = args[1];
    first = role.equals("W1");
    base = "http://127.0.0.1:" + Integer.parseInt(args[2]);
    props.setChannelCode(channel());
    props.setSubmitEnabled(true);
    props.setLeaseSeconds(30);
    props.setChannelMaxInFlight(cap());
    props.setUserActiveLimit(100);
    props.setAdaptiveConcurrencyEnabled(false);
    props.setFairSchedulingEnabled(!s.equals("B1"));
    props.setPollConcurrency(4);
    props.setDispatchBatch(20);
    props.setPollBatch(20);
    props.setDispatchIntervalMs(200);
    props.setPollScanIntervalMs(200);
    props.setPollIntervalSeconds(1);
    System.setProperty("app.media.root", Path.of("media").toAbsolutePath().toString());
    System.setProperty("app.messaging.wakeup-enabled", "false");
    open();
    try (var ctx = new AnnotationConfigApplicationContext()) {
      ctx.getEnvironment().setActiveProfiles("test");
      ctx.registerBean(GenerationProperties.class, () -> props);
      ctx.register(Worker.class, SimpleMeterRegistry.class,
          GenerationResultTransactions.class, EntitlementSettlementServiceImpl.class,
          GenerationSettlementTransactions.class, GenerationFactApplier.class,
          GenerationTaskServiceImpl.class, GenerationCancelTransactions.class,
          EntitlementReservationServiceImpl.class, MediaConfig.class, MediaStorage.class,
          MediaServiceImpl.class, BusinessOutboxServiceImpl.class, OutboxRelayTrigger.class,
          SimulatedProviderAdapter.class, SimulatedProviderCallbackSender.class,
          SimulatedProviderStore.class, SimulatedResultFiles.class, HttpResultFetcher.class,
          GenerationLeaseGuard.class, ObjectMapper.class);
      ctx.refresh();
      var h = ctx.getBean(HttpProviderProperties.class);
      var r = ctx.getBean(ResultDeliveryProperties.class);
      event("config", channel() + "/" + props.getLeaseSeconds() + "/" + r.getLeaseSeconds()
          + "/" + h.getRequestTimeoutMs() + "/" + h.getQueryTimeoutMs() + "/"
          + r.getTotalTimeoutMs() + "/" + ctx.getBean(ProviderAdapterRouter.class)
          .capabilities().idempotentSubmit() + "/" + ctx.getBean(ProviderAdapterRouter.class)
          .capabilities().queryByAttempt());
      run(ctx);
    } finally {
      pool.close();
    }
  }
}
