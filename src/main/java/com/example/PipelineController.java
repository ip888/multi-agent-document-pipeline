package com.example;

import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ExceptionHandler;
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
    private final IngestorAgent ingestorAgent;
    private final AnalystAgent analystAgent;

    public PipelineController(IngestionService ingestionService, IngestorAgent ingestorAgent,
            AnalystAgent analystAgent) {
        this.ingestionService = ingestionService;
        this.ingestorAgent = ingestorAgent;
        this.analystAgent = analystAgent;
    }

    @PostMapping("/run")
    public PipelineResult run(@RequestParam("file") MultipartFile file) throws Exception {
        List<DocumentRecord> documents = ingestionService.parse(file.getInputStream(), file.getOriginalFilename());
        String summary = ingestorAgent.summarize(documents);
        String analysis = analystAgent.analyze(summary, documents);
        return new PipelineResult(summary, analysis);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public String handleBadRequest(IllegalArgumentException ex) {
        return ex.getMessage();
    }

}
