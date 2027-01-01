package io.github.ip888.docpipeline.agent;

import io.github.ip888.docpipeline.document.DocumentRecord;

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

                Arithmetic has already been checked by code. Anomalies marked [verified by code] are facts:
                do not recompute any sums and do not dispute them.

                In "verification", briefly:
                1. Check that every line item in the table exists in the original, and nothing is missing.
                2. Check that every listed anomaly is real, and that no real anomaly is missing.

                Set "approved" to true only if both checks pass.
                Do not report duplicate or overlapping anomalies, wording or style as issues.
                Report only line items or anomalies that are invented or missing.

                Compare numeric values, not their textual formatting: 0.8 and 0.80,
                or 0 and 0.00, are equal. An equal zero tax is not an anomaly.
                Do not invent a requirement for a separate tax line item when the
                source only has a tax footer.
                A real different quantity, unit price, amount, missing/extra item,
                or unsupported anomaly remains a rejection even if totals match.
                For every alleged discrepancy identify the field or line item,
                quote the source value and the analysis value (or state which is
                missing), and explain the difference. Do not approve unresolved
                discrepancies; if verification is impossible, say why.

                Keep "verification" short: at most 5 lines.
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
                : "The analysis could NOT be fully verified. Open problems:\n- "
                        + String.join("\n- ", review.issues());
        String text = """
                Write a short executive email to the finance manager about this document.
                Start with a one-line subject: "Subject: ...".
                Then: what the document is, the total amount, the anomalies (or that there are none),
                and the recommended action.
                Include the line-item table only if there are anomalies.
                Use only numbers that appear in the ANALYSIS. Do not calculate any new numbers.

                VERIFICATION STATUS:
                """ + status + "\n\nSUMMARY:\n" + summary + "\n\nANALYSIS:\n" + analysis;

        return chatClient.prompt()
                .user(text)
                .call()
                .content();
    }

}
