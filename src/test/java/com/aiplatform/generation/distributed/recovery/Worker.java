package com.aiplatform.generation.distributed.recovery;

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
    h.setRealCallLimit(10);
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
    r.setLeaseSeconds(5);
    r.setReadTimeoutMs(3500);
    r.setTotalTimeoutMs(4000);
    r.setAllowPrivateHosts(true);
    r.setAllowedHosts(List.of("127.0.0.1"));
    r.setSimulatorResultBaseUrl(base);
    r.setDownloadSecret(System.getenv("T3_TOKEN"));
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
    return watch(ProviderAdapterRouter.class, router, call -> {
      String m = call.getMethod().getName();
      if (m.equals("submit")) {
        event("submit", ((ProviderSubmitCommand) call.getArguments()[0]).attemptKey());
      }
      Object value = call.proceed();
      if (m.equals("query")) {
        event("query", call.getArguments()[0] + "/" + ((ProviderQueryResult) value).status());
      }
      return value;
    });
  }

  @Bean
  GenerationUpstreamTransactions upstream(ProviderAttemptMapper attempts,
      GenerationHandoffMapper handoffs, GenerationTaskMapper tasks, GenerationFactApplier facts,
      GenerationResultTransactions results, ProviderChannelMapper channels,
      GenerationCancelMapper cancels) {
    var observed = watch(ProviderAttemptMapper.class, attempts, call -> {
      Object value = call.proceed();
      if (call.getMethod().getName().equals("confirmSubmit")) {
        event("confirmRows", value);
      }
      return value;
    });
    return new GenerationUpstreamTransactions(observed, handoffs, tasks, facts, results,
        props, channels, cancels);
  }

  static void pause() throws Exception {
    signal("paused");
    await("release");
    event("resume", role);
  }

  @Bean
  GenerationDispatchService dispatch(GenerationHandoffMapper handoffs,
      ProviderAttemptMapper attempts, ProviderChannelMapper channels, GenerationTaskMapper tasks,
      GenerationQuotaMapper quotas, ProviderAdapterRouter router,
      GenerationUpstreamTransactions upstream, GenerationSettlementTransactions settlements,
      GenerationResultMapper results, GenerationAdaptiveConcurrency adaptive) {
    var observed = watch(GenerationUpstreamTransactions.class, upstream, call -> {
      String m = call.getMethod().getName();
      if (first && s.equals("F3") && m.equals("confirmSubmit")) {
        event("beforeConfirm", ((AttemptClaim) call.getArguments()[0]).generation());
        pause();
      }
      Object value = call.proceed();
      if (call.getArguments().length > 0 && call.getArguments()[0] instanceof AttemptClaim c) {
        event(m, c.taskId() + "/" + str("select state from provider_attempt where id=?",
            c.attemptId()));
      }
      return value;
    });
    return new GenerationDispatchService(handoffs, attempts, channels, tasks, quotas, router,
        observed, settlements, results, props, adaptive);
  }

  @Bean
  GenerationResultService results(GenerationResultTransactions tx,
      GenerationSettlementTransactions settlement, GenerationResultMapper results,
      GenerationTaskMapper tasks, HttpResultFetcher fetcher, IMediaService media,
      ResultDeliveryProperties config) {
    var observed = watch(GenerationResultTransactions.class, tx, call -> {
      String m = call.getMethod().getName();
      if (m.equals("markSaved")) {
        var c = (ResultClaim) call.getArguments()[0];
        event("stored", call.getArguments()[1] + "/" + c.generation() + "/"
            + call.getArguments()[2]);
        if (first && s.equals("F4a")) {
          pause();
        }
      }
      Object value = call.proceed();
      if (m.equals("claimDue")) {
        for (Object row : (List<?>) value) {
          var c = (ResultClaim) row;
          event("resultClaim", c.taskId() + "/" + c.generation() + "/" + c.owner()
              + "/" + lease("generation_result", c.resultId()));
        }
      } else if (m.equals("markSaved")) {
        event(m, call.getArguments()[1] + "/" + value);
      } else if (m.equals("fail")) {
        event(m, call.getArguments()[1].toString().split(":")[0]);
      }
      return value;
    });
    var gate = watch(GenerationSettlementTransactions.class, settlement, call -> {
      if (s.equals("F4b") && call.getMethod().getName().equals("consume")) {
        event("defer", call.getArguments()[0]);
        throw new IllegalStateException("before settlement");
      }
      Object value = call.proceed();
      if (value instanceof GenerationSettlementTransactions.SettlementOutcome outcome) {
        event("consume", outcome.settled());
      }
      return value;
    });
    return new GenerationResultService(observed, gate, results, tasks, fetcher, media, config);
  }

  static String lease(String table, long id) {
    return str("select cast(unix_timestamp(lease_until)*1000 as signed) from " + table
        + " where id=?", id);
  }

  static GenerationDispatchService observe(GenerationDispatchService dispatch) {
    return watch(GenerationDispatchService.class, dispatch, call -> {
      String m = call.getMethod().getName();
      Object value = call.proceed();
      if (m.startsWith("claimDue")) {
        for (Object item : (List<?>) value) {
          var c = (AttemptClaim) item;
          event(m, c.taskId() + "/" + c.generation() + "/" + c.attemptKey() + "/"
              + c.owner() + "/" + lease("provider_attempt", c.attemptId()) + "/" + c.state());
          if (first && s.startsWith("F1")) {
            pause();
          }
        }
      }
      return value;
    });
  }

  static void race(GenerationSettlementTransactions tx) throws Exception {
    var ids = db.queryForList(tasks + " order by id", Long.class);
    check(ids.size() == 10);
    try (var workers = Executors.newFixedThreadPool(4)) {
      var futures = new java.util.ArrayList<Future<Void>>();
      for (int i = 0; i < 4; i++) {
        int lane = i;
        futures.add(workers.submit(() -> {
          signal(role + lane);
          await("go");
          event("race", lane);
          for (long id : ids) {
            var result = first ? tx.consume(id) : tx.recover(id);
            event("settled", id + "/" + lane + "/" + result.settled());
          }
          return null;
        }));
      }
      for (var f : futures) {
        f.get();
      }
    }
  }

  static void run(AnnotationConfigApplicationContext ctx) throws Exception {
    var service = observe(ctx.getBean(GenerationDispatchService.class));
    var dispatch = new GenerationDispatchScheduler(service, props);
    var poll = new GenerationPollingScheduler(service, props);
    var results = ctx.getBean(GenerationResultService.class);
    boolean race = s.equals("F4b");
    int n = race ? 10 : 1;
    try {
      signal(role + "ready");
      if (first) {
        await("Bready");
        for (int i = 0; i < n; i++) {
          var form = new GenerationTaskForm();
          form.setApplicationId(1L);
          form.setApplicationVersion(1);
          form.setOutputCount(1);
          form.setRequestKey("T3-" + s + "-" + java.util.UUID.randomUUID());
          form.setPrompt("T3");
          ctx.getBean(GenerationTaskServiceImpl.class).submit(930000, form);
          event("frozen", i);
        }
        dispatch.scan();
        if (!s.startsWith("F4")) {
          dispatch.shutdown();
          if (s.startsWith("F2")) {
            check(count("provider_attempt" + own + " and state='RECONCILING'"
                + " and provider_task_id is null") == 1);
            check(count("generation_task where user_id=930000 and state='RECONCILING'") == 1);
            event("uncertain", count("simulated_provider_job"));
            signal("paused");
          }
          return;
        }
      } else {
        await("start");
      }
      if (first || !race) {
        long deadline = System.nanoTime() + 60000000000L;
        while (true) {
          check(System.nanoTime() < deadline);
          if (!s.equals("F4a") || first) {
            dispatch.scan();
            poll.scan();
          }
          if (count("generation_result" + own) == n) {
            results.processBatch();
          }
          if (race && count("generation_result" + own + " and state='SAVED'") == n) {
            check(count("generation_settlement" + own) == 0);
            event("saved", n);
            signal("paused");
            break;
          }
          String state = str("select group_concat(concat(state,'/',accounting_state)"
              + " separator '|') from generation_task where user_id=930000");
          if (!race && List.of("REVIEW/FROZEN", "FAILED/RELEASED",
              "SUCCEEDED/CONSUMED").contains(state)) {
            event("complete", state);
            break;
          }
          Thread.sleep(40);
        }
      }
      if (race) {
        race(ctx.getBean(GenerationSettlementTransactions.class));
      }
    } finally {
      dispatch.shutdown();
      poll.shutdown();
    }
  }

  public static void main(String[] args) throws Exception {
    s = args[0];
    role = args[1];
    first = role.equals("A");
    base = "http://127.0.0.1:" + Integer.parseInt(args[2]);
    props.setChannelCode(channel());
    props.setSubmitEnabled(true);
    props.setLeaseSeconds(5);
    props.setUserActiveLimit(20);
    props.setAdaptiveConcurrencyEnabled(false);
    props.setSimulatorDefaultDurationMs(200);
    props.setPollIntervalSeconds(1);
    props.setRetryBaseSeconds(1);
    System.setProperty("app.media.root", Path.of("media").toAbsolutePath().toString());
    System.setProperty("app.messaging.wakeup-enabled", "false");
    open();
    try (var ctx = new AnnotationConfigApplicationContext()) {
      ctx.getEnvironment().setActiveProfiles("test");
      ctx.registerBean(GenerationProperties.class, () -> props);
      ctx.register(Worker.class, GenerationAdaptiveConcurrency.class, SimpleMeterRegistry.class,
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
