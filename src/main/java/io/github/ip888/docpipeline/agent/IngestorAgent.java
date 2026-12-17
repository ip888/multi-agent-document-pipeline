package io.github.ip888.docpipeline.agent;

import io.github.ip888.docpipeline.document.DocumentRecord;

import java.util.List;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;

@Service
public class IngestorAgent {

    private final ChatClient chatClient;

    public IngestorAgent(ChatClient.Builder chatClientBuilder) {
        this.chatClient = chatClientBuilder
                .defaultSystem("""
                        You are a document ingestion agent.
                        Summarize the documents concisely: who sent it, what it is, key facts, amounts and dates.
                        Several documents may describe the same thing (an email body and its PDF attachments); \
                        treat them as one item, do not count it twice.
                        Do not invent facts that are not in the text.
                        """)
                .build();
    }

    public String summarize(List<DocumentRecord> documents) {
        String text = DocumentRecord.toPromptText(documents);
        return chatClient.prompt()
                .user(text)
                .call()
                .content();
    }

}
