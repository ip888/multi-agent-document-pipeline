package com.example;

import java.util.List;

import org.springframework.ai.chat.client.AdvisorParams;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;

@Service
public class EditorAgent {

    private final ChatClient chatClient;

    public EditorAgent(ChatClient.Builder chatClientBuilder) {
        this.chatClient = chatClientBuilder.defaultSystem(
                """
                                    You are the editor of a finance team.
                                    You review an analyst's work and write executive emails.
                                    Be strict: approve only work you have verified against the original document.

                        """)
                .build();
    }

    public Review review(List<DocumentRecord> documents, String analysis) {
        String text = """
                Verify the ANALYSIS against the ORIGINAL DOCUMENTS.

                In "verification", do this explicitly:
                1. Write out the addition of every Amount in the line-item table and its result.
                2. Compare that result with every total and amount due stated in the original documents.
                3. Check that every line item in the table exists in the original, and nothing is missing.
                4. Check that every listed anomaly is real, and that no real anomaly is missing.

                Set "approved" to true only if all checks pass.
                Keep "verification" short: at most 8 lines. Write the addition once, as a single line
                like "40 + 10 + 15 = 65". Do not recalculate or correct yourself.
                Put each concrete problem into "issues"; leave it empty if approved.

                ANALYSIS:
                """
                + analysis + "\n\nORIGINAL DOCUMENTS:\n" + DocumentRecord.toPromptText(documents);

        return chatClient.prompt()
                .user(text)
                .advisors(AdvisorParams.ENABLE_NATIVE_STRUCTURED_OUTPUT)
                .call()
                .entity(Review.class);
    }

    public String writeEmail(String summary, String analysis, Review review) {
        String status = review.approved()
                ? "The analysis was verified."
                : "The analysis could NOT be fully verified. Open problems:\n- " + String.join("\n- ", review.issues());
        String text = """
                Write a short executive email to the finance manager about this document.
                Start with a one-line subject: "Subject: ...".
                Then: what the document is, the total amount, the anomalies (or that there are none),
                and the recommended action.
                Include the line-item table only if there are anomalies.

                VERIFICATION STATUS:
                """ + status + "\n\nSUMMARY:\n" + summary + "\n\nANALYSIS:\n" + analysis;

        return chatClient.prompt()
                .user(text)
                .call()
                .content();
    }

}
