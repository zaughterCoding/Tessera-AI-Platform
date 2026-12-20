package com.aiplatform.generation;

import com.aiplatform.generation.config.GenerationProperties;
import com.aiplatform.generation.service.AttemptClaim;
import com.aiplatform.generation.service.GenerationDispatchService;
import jakarta.annotation.PreDestroy;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 轮询是回调丢失、进程重启与租约接管后的恢复路径；查询在认领事务提交后执行。 */
@Slf4j
@Component
public class GenerationPollingScheduler {
  private final GenerationDispatchService dispatch;
  private final GenerationProperties properties;
  private final AtomicBoolean running = new AtomicBoolean();
  private final Semaphore slots;
  private final ThreadPoolExecutor pollers;

  public GenerationPollingScheduler(GenerationDispatchService dispatch,
      GenerationProperties properties) {
    this.dispatch = dispatch;
    this.properties = properties;
    int size = properties.getPollConcurrency();
    slots = new Semaphore(size);
    // 许可覆盖认领到执行结束，队列只用于线程归还许可后切回取任务的短暂交接。
    pollers = new ThreadPoolExecutor(size, size, 0L, TimeUnit.MILLISECONDS,
        new ArrayBlockingQueue<>(size), Thread.ofPlatform().daemon()
            .name("generation-poll-", 1).factory());
  }

  @Scheduled(fixedDelayString = "${app.generation.poll-scan-interval-ms:2000}")
  public void scan() {
    if (!properties.isPollingEnabled() || pollers.isShutdown()) {
      return;
    }
    if (!running.compareAndSet(false, true)) {
      return;
    }
    int reserved = 0;
    try {
      int limit = Math.min(properties.getPollConcurrency(), properties.getPollBatch());
      while (reserved < limit && slots.tryAcquire()) {
        reserved++;
      }
      if (reserved == 0) {
        return;
      }
      List<AttemptClaim> claims = dispatch.claimDuePolls(reserved);
      slots.release(reserved - claims.size());
      reserved = claims.size();
      for (AttemptClaim claim : claims) {
        try {
          pollers.execute(() -> poll(claim));
        } catch (RejectedExecutionException rejected) {
          slots.release();
          log.warn("轮询任务被拒绝，attemptId={}", claim.attemptId());
        }
        reserved--;
      }
    } catch (RuntimeException failure) {
      log.warn("生成轮询扫描失败，等待下次扫描 {}", failure.getClass().getSimpleName());
    } finally {
      slots.release(reserved);
      running.set(false);
    }
  }

  private void poll(AttemptClaim claim) {
    try {
      dispatch.pollClaim(claim);
    } catch (RuntimeException failure) {
      log.warn("轮询写回失败，attemptId={}，type={}", claim.attemptId(),
          failure.getClass().getSimpleName());
    } finally {
      slots.release();
    }
  }

  @PreDestroy
  public void shutdown() {
    pollers.shutdown();
    try {
      if (!pollers.awaitTermination(10L, TimeUnit.SECONDS)) {
        slots.release(pollers.shutdownNow().size());
      }
    } catch (InterruptedException interrupted) {
      slots.release(pollers.shutdownNow().size());
      Thread.currentThread().interrupt();
    }
  }
}
