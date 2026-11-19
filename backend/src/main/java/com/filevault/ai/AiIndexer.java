package com.filevault.ai;

import com.filevault.common.ApiException;
import com.filevault.file.FileMapper;
import com.filevault.storage.LocalStorage;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.http.HttpRequest;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnWebApplication
@ConditionalOnProperty(name = "filevault.ai.enabled", havingValue = "true")
class AiIndexer {
    private static final Logger LOG = LoggerFactory.getLogger(AiIndexer.class);
    private final AiDeployment deployment;
    private final DocPilotClient client;
    private final FileMapper files;
    private final LocalStorage storage;
    private final ThreadPoolTaskExecutor pool;
    private final MeterRegistry meters;
    private final AtomicBoolean busy = new AtomicBoolean();

    AiIndexer(AiDeployment deployment, DocPilotClient client, FileMapper files, LocalStorage storage,
              @Qualifier("docPilotIndexExecutor") ThreadPoolTaskExecutor pool, MeterRegistry meters) {
        this.deployment = deployment;
        this.client = client;
        this.files = files;
        this.storage = storage;
        this.pool = pool;
        this.meters = meters;
    }

    @Scheduled(initialDelayString = "${filevault.ai.poll-ms}", fixedDelayString = "${filevault.ai.poll-ms}")
    void poll() {
        if (!busy.compareAndSet(false, true)) return;
        try {
            pool.execute(() -> {
                try {
                    deployment.runBatch(jobs -> {
                        for (var job : jobs.deleted()) invalidate(jobs,job);
                        for (var job : jobs.due()) index(jobs,job);
                    });
                } catch (RuntimeException error) {
                    LOG.warn("AI index dispatcher failure: {}", error.getClass().getSimpleName());
                } finally {
                    busy.set(false);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException stopping) {
            busy.set(false);
        }
    }

    private void index(AiRepository jobs, AiRepository.IndexJob job) {
        String token = UUID.randomUUID().toString();
        if (!jobs.claim(job.id(),token)) {
            jobs.exhaust(job.id());
            return;
        }
        int attempt = job.attempts() + 1;
        try {
            var file = files.find(job.owner(),job.fileId());
            if (file == null || !file.sha256().equals(job.version())) {
                jobs.done(job.id(),token,"CANCELLED","FILE_UNAVAILABLE",0,null);
                return;
            }
            var ref = new AiRepository.Ref(file.id(),file.sha256());
            var stream = HttpRequest.BodyPublishers.ofInputStream(() -> {
                try { return storage.open(file.storageKey()); } catch (IOException e) { throw new UncheckedIOException(e); }
            });
            var result = client.send("/internal/index","POST",HttpRequest.BodyPublishers.fromPublisher(stream,file.sizeBytes()),
                    Map.of("Content-Type","application/octet-stream","X-Owner",Long.toString(job.owner()),
                    "X-File",ref.fileId(),"X-Version",ref.version(),"X-Format",format(file)));
            var current = files.find(job.owner(),job.fileId());
            if (current == null) {
                invalidate(jobs,job);
                return;
            }
            if (!current.sha256().equals(job.version())) {
                jobs.done(job.id(),token,"CANCELLED","FILE_UNAVAILABLE",0,null);
                return;
            }
            int chunks = result.path("chunks").asInt();
            String indexVersion = result.path("indexVersion").asText();
            if (chunks < 1 || chunks > 1000 || !indexVersion.matches("[a-f0-9]{16}")) {
                throw new ApiException(org.springframework.http.HttpStatus.BAD_GATEWAY,"INDEX_INVALID_RESPONSE",
                        "DocPilot returned an invalid index result.");
            }
            jobs.done(job.id(), token, "SUCCEEDED", null, chunks, indexVersion);
            meters.counter("filevault.ai.index.outcome","status","succeeded").increment();
            LOG.atInfo().addKeyValue("jobId",job.id()).addKeyValue("chunks",result.path("chunks").asInt()).log("AI index succeeded");
        } catch (ApiException failure) {
            boolean retry = attempt < 3 && (failure.status().is5xxServerError() || failure.status().value()==429);
            meters.counter("filevault.ai.index.outcome","status",retry ? "retry" : "failed").increment();
            jobs.done(job.id(),token,retry ? "PENDING" : "FAILED",failure.code(),0,null);
            LOG.atWarn().addKeyValue("jobId",job.id()).addKeyValue("errorCode",failure.code()).log("AI index failed");
        }
    }

    private void invalidate(AiRepository jobs, AiRepository.IndexJob job) {
        try {
            client.post("/internal/invalidate",Map.of("owner",job.owner(),"refs",List.of(new AiRepository.Ref(job.fileId(),job.version()))));
            jobs.cancelDeleted(job.id(),false);
        } catch (ApiException failure) {
            jobs.cancelDeleted(job.id(),true);
        }
    }

    static String format(FileMapper.StoredFile file) {
        return switch (file.mediaType()) {
            case "application/pdf" -> "pdf";
            case "text/plain" -> "txt";
            case "text/markdown" -> "md";
            case "text/csv" -> "csv";
            default -> "";
        };
    }

    @Configuration
    @ConditionalOnWebApplication
    @ConditionalOnProperty(name = "filevault.ai.enabled", havingValue = "true")
    static class ExecutorConfig {
        @Bean(name = "docPilotIndexExecutor", defaultCandidate = false)
        ThreadPoolTaskExecutor indexExecutor() {
            var executor = new ThreadPoolTaskExecutor();
            executor.setCorePoolSize(1);
            executor.setMaxPoolSize(1);
            executor.setQueueCapacity(1);
            executor.setThreadNamePrefix("ai-index-");
            executor.setWaitForTasksToCompleteOnShutdown(true);
            executor.setAwaitTerminationSeconds(5);
            return executor;
        }
    }
}
