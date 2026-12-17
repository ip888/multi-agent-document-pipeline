package io.github.ip888.docpipeline.rag;

import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import reactor.core.publisher.Flux;

@RestController
@RequestMapping("/api/chat")
public class ChatController {

    public record ChatRequest(String conversationId, String message) {
    }

    public record ChatResponse(String conversationId, String answer) {
    }

    public record ChatChunk(String text) {
    }

    private final ChatService chatService;

    public ChatController(ChatService chatService) {
        this.chatService = chatService;
    }

    @PostMapping
    public ChatResponse chat(@RequestBody ChatRequest request) {
        if (request.message() == null || request.message().isBlank()) {
            throw new IllegalArgumentException("message must not be empty");
        }
        String conversationId = resolveConversationId(request);
        String answer = chatService.ask(conversationId, request.message());
        return new ChatResponse(conversationId, answer);
    }

    @PostMapping(path = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<Flux<ChatChunk>> chatStream(@RequestBody ChatRequest request) {
        String conversationId = resolveConversationId(request);
        return ResponseEntity.ok()
                .header("X-Conversation-Id", conversationId)
                .body(chatService.askStream(conversationId, request.message()).map(ChatChunk::new));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public String handleIllegalArgumentBadRequest(IllegalArgumentException ex) {
        return ex.getMessage();
    }

    private String resolveConversationId(ChatRequest request) {
        if (request.message() == null || request.message().isBlank()) {
            throw new IllegalArgumentException("message must not be empty");
        }
        String id = request.conversationId();
        if (id == null || id.isBlank()) {
            return UUID.randomUUID().toString();
        }
        try {
            return UUID.fromString(id).toString();
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("conversationId must be a UUID");
        }

    }

}
