package com.example;

import org.springframework.stereotype.Service;

import java.util.List;

import org.springframework.ai.chat.client.ChatClient;

@Service
public class AnalystAgent {

    private final ChatClient chatClient;

    public AnalystAgent(ChatClient.Builder chatClientBuilder) {
        this.chatClient = chatClientBuilder
                .defaultSystem(
                        """
                                    You are a financial analyst agent. You receive a summary of a document and the original document text.
                                    Check the ORIGINAL text, not the summary; the summary may be incomplete.

                                    Look for these anomalies:
                                    - the total does not equal the sum of the line items
                                    - the same amount is stated differently in different places (email body vs invoice vs receipt)
                                    - dates that contradict each other (due date before invoice date, payment before invoice)
                                    - duplicated line items
                                    - missing totals, dates or invoice numbers

                                    Answer in exactly this format:

                                    ## Line items
                                    A markdown table with columns: Item | Quantity | Unit price | Amount

                                    ## Anomalies
                                    A numbered list. For each anomaly, quote the numbers or dates you compared.
                                    If there are no anomalies, write exactly: None found.

                                    Do not invent line items or anomalies that are not supported by the text.
                                    Output only the two sections above. Do not show your reasoning, recalculations or self-corrections.

                                """)
                .build();
    }

    public String analyze(String summary, List<DocumentRecord> documents, List<String> feedback) {
        String text = "SUMMARY:\n" + summary
                + "\n\nORIGINAL DOCUMENTS:\n" + DocumentRecord.toPromptText(documents);
        if (!feedback.isEmpty()) {
            text += "\n\nA REVIEWER FOUND THESE PROBLEMS IN YOUR PREVIOUS ANALYSIS. FIX THEM:\n- "
                    + String.join("\n- ", feedback);
        }
        return chatClient.prompt()
                .user(text)
                .call()
                .content();
    }

}
