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
    private final PipelineOrchestrator pipelineOrchestrator;

    public PipelineController(IngestionService ingestionService, PipelineOrchestrator pipelineOrchestrator) {
        this.ingestionService = ingestionService;
        this.pipelineOrchestrator = pipelineOrchestrator;
    }

    @PostMapping("/run")
    public PipelineResult run(@RequestParam("file") MultipartFile file) throws Exception {
        List<DocumentRecord> documents = ingestionService.parse(file.getInputStream(), file.getOriginalFilename());
        return pipelineOrchestrator.run(documents);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public String handleBadRequest(IllegalArgumentException ex) {
        return ex.getMessage();
    }

}
