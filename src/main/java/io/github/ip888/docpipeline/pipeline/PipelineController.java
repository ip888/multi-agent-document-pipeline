package io.github.ip888.docpipeline.pipeline;

import io.github.ip888.docpipeline.document.DocumentRecord;
import io.github.ip888.docpipeline.rag.IngestionService;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/pipeline")
public class PipelineController {

    private final IngestionService ingestionService;
    private final PipelineOrchestrator pipelineOrchestrator;
    private final PipelineRunRepository repository;

    public PipelineController(IngestionService ingestionService, PipelineOrchestrator pipelineOrchestrator,
            PipelineRunRepository repository) {
        this.ingestionService = ingestionService;
        this.pipelineOrchestrator = pipelineOrchestrator;
        this.repository = repository;
    }

    @PostMapping("/run")
    public ResponseEntity<Map<String, UUID>> run(@RequestParam("file") MultipartFile file) throws Exception {
        List<DocumentRecord> documents = ingestionService.parse(file.getInputStream(), file.getOriginalFilename());
        PipelineRun run = pipelineOrchestrator.submit(documents);
        return ResponseEntity.accepted()
                .location(URI.create("/api/pipeline/runs/" + run.getId()))
                .body(Map.of("id", run.getId()));
    }

    @GetMapping(value = "/runs/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> get(@PathVariable UUID id) {
        return repository.findState(id)
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    @ExceptionHandler(RejectedExecutionException.class)
    @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
    public String handleBusy(RejectedExecutionException ex) {
        return "Pipeline queue is full, try again later";
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public String handleBadRequest(IllegalArgumentException ex) {
        return ex.getMessage();
    }

}
