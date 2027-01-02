package io.github.ip888.docpipeline.agent;

import io.github.ip888.docpipeline.document.DocumentRecord;

import java.util.List;

import org.springframework.ai.chat.client.AdvisorParams;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;

@Service
public class AnalystAgent {

    private final ChatClient chatClient;

    public AnalystAgent(ChatClient.Builder chatClientBuilder) {
        this.chatClient = chatClientBuilder
                .defaultSystem(
                        """
                                You are a financial analyst agent. You receive a summary of a document and the original document text.
                                Check the ORIGINAL text, not the summary; the summary may be incomplete.

                                Extract:
                                - lineItems: every line item exactly as written in the document (item, quantity, unit price, amount).
                                - statedTotal: the "Total" exactly as written in the document. Do not calculate it. Use null if there is none.
                                - statedAmountDue: the "Amount due" exactly as written in the document. Do not calculate it. Use null if there is none.
                                - anomalies: a list of problems. For each, quote the numbers or dates you compared. Empty list if none.

                                Look for these anomalies:
                                - the same amount is stated differently in different places (email body vs invoice vs receipt)
                                - dates that contradict each other (due date before invoice date, payment before invoice)
                                - duplicated line items
                                - missing totals, dates or invoice numbers

                                Do not add up line items or compare totals with them; code does that.
                                Do not invent line items or anomalies that are not supported by the text.
                                When an email, invoice and receipt show identical charges for one transaction, count them once, not once per copy.
                                Preserve distinct actual repeated rows in a single table and preserve all decimal digits in unit prices.
                                A zero tax is not itself an anomaly; do not invent missing tax.
                                """)
                .build();
    }

    public Analysis analyze(String summary, List<DocumentRecord> documents, List<String> feedback) {
        String text = "SUMMARY:\n" + summary
                + "\n\nORIGINAL DOCUMENTS:\n" + DocumentRecord.toPromptText(documents);
        if (!feedback.isEmpty()) {
            text += "\n\nA REVIEWER FOUND THESE PROBLEMS IN YOUR PREVIOUS ANALYSIS. FIX THEM:\n- "
                    + String.join("\n- ", feedback);
        }
        return chatClient.prompt()
                .user(text)
                .advisors(AdvisorParams.ENABLE_NATIVE_STRUCTURED_OUTPUT)
                .call()
                .entity(Analysis.class);
    }

}
