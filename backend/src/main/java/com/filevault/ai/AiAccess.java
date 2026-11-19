package com.filevault.ai;

import com.filevault.common.ApiException;
import com.filevault.file.FileMapper;
import com.filevault.user.UserMapper;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Service
@ConditionalOnWebApplication
@ConditionalOnProperty(name = "filevault.ai.enabled", havingValue = "true")
class AiAccess {
    private static final long MAX_DOCUMENT = 10L * 1024 * 1024;
    private final AiRepository jobs;
    private final DocPilotClient client;
    private final FileMapper files;
    private final UserMapper users;
    private final JsonMapper json;
    private final MeterRegistry meters;

    AiAccess(AiRepository jobs, DocPilotClient client, FileMapper files, UserMapper users, JsonMapper json, MeterRegistry meters) {
        this.jobs = jobs;
        this.client = client;
        this.files = files;
        this.users = users;
        this.json = json;
        this.meters = meters;
    }

    record JobView(String id, String state, int attempts, String error, Integer chunks, String indexVersion) {
        static JobView of(AiRepository.IndexJob job) {
            return job == null ? null : new JobView(job.id(),job.state(),job.attempts(),job.error(),job.chunks(),job.indexVersion());
        }
    }

    record Document(String fileId,String name,long size,boolean supported,JobView job) { }

    JobView queue(String username, UUID id, boolean rebuild) {
        long owner = owner(username);
        var file = live(owner,id.toString());
        if (!supported(file)) throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT,"UNSUPPORTED_DOCUMENT",
                "AI indexing supports PDF, TXT, Markdown and CSV files up to 10 MiB.");
        var ref = new AiRepository.Ref(file.id(), file.sha256());
        jobs.enqueue(UUID.randomUUID().toString(),owner,ref,rebuild);
        return JobView.of(jobs.version(owner,ref));
    }

    JobView job(String username, UUID id) {
        long owner = owner(username);
        var job = jobs.ownJob(owner,id.toString());
        if (job == null) throw missing();
        live(owner,job.fileId());
        return JobView.of(job);
    }

    List<Document> documents(String username, int page) {
        long owner = owner(username);
        if (page < 0) throw new ApiException(HttpStatus.BAD_REQUEST,"INVALID_PAGE","Page cannot be negative.");
        return files.list(owner,30,(long) page * 30).stream().map(file -> new Document(file.id(),file.displayName(),
                file.sizeBytes(),supported(file), JobView.of(jobs.version(owner,new AiRepository.Ref(file.id(),file.sha256()))))).toList();
    }

    JsonNode search(String username, List<UUID> ids, String query, int topK) {
        long owner = owner(username);
        var refs = scope(owner,ids);
        JsonNode result = meters.timer("filevault.ai.search").record(
                () -> client.post("/internal/search",Map.of("owner",owner,"refs",refs,"query",query,"topK",topK)));
        verify(owner,refs);
        return withSources(owner,refs,result);
    }

    long owner(String username) {
        var user = users.find(username);
        if (user == null) throw missing();
        return user.id();
    }

    List<AiRepository.Ref> scope(long owner, List<UUID> ids) {
        if (ids.isEmpty()) return jobs.indexed(owner);
        var refs = new ArrayList<AiRepository.Ref>();
        for (UUID id : new LinkedHashSet<>(ids)) {
            var file = live(owner,id.toString());
            refs.add(new AiRepository.Ref(file.id(),file.sha256()));
        }
        verify(owner,refs);
        return refs;
    }

    void verify(long owner,List<AiRepository.Ref> refs) {
        for (var ref : refs) {
            var file = live(owner,ref.fileId());
            var job = jobs.version(owner,ref);
            if (!file.sha256().equals(ref.version()) || job == null || !job.state().equals("SUCCEEDED")) {
                throw new ApiException(HttpStatus.CONFLICT,"INDEX_REQUIRED","Index the current document version first.");
            }
        }
    }

    JsonNode withSources(long owner,List<AiRepository.Ref> refs,JsonNode result) {
        var names = new java.util.HashMap<AiRepository.Ref,String>();
        refs.forEach(ref -> names.put(ref,live(owner,ref.fileId()).displayName()));
        annotate(names,result);
        return result;
    }

    private void annotate(Map<AiRepository.Ref,String> names,JsonNode result) {
        if (result.isObject()) {
            if (result.has("chunkId")) {
                boolean page = result.path("page").asInt() > 0;
                int start = result.path("lineStart").asInt();
                if (!result.path("chunkId").asText().matches("[a-f0-9]{64}") || !result.path("text").isTextual()
                        || !page && (start <= 0 || result.path("lineEnd").asInt() < start)) {
                    throw new ApiException(HttpStatus.BAD_GATEWAY,"INVALID_CITATION","A source citation was invalid.");
                }
                String name = names.get(new AiRepository.Ref(result.path("fileId").asText(),result.path("version").asText()));
                if (name == null) throw missing();
                ((tools.jackson.databind.node.ObjectNode) result).put("fileName",name);
            }
            result.forEach(node -> annotate(names,node));
        } else if (result.isArray()) {
            result.forEach(node -> annotate(names,node));
        }
    }

    FileMapper.StoredFile live(long owner,String id) {
        var file=files.find(owner,id);
        if (file == null) throw missing();
        return file;
    }

    private static boolean supported(FileMapper.StoredFile file) {
        return file.sizeBytes() <= MAX_DOCUMENT && !AiIndexer.format(file).isEmpty();
    }

    static ApiException missing() {
        return new ApiException(HttpStatus.NOT_FOUND,"AI_RESOURCE_NOT_FOUND","The AI resource is unavailable.");
    }
}
