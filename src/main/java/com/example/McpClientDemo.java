package com.example;

import java.util.List;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.mcp.client.DefaultMcpClient;
import dev.langchain4j.mcp.client.McpClient;
import dev.langchain4j.mcp.client.transport.stdio.StdioMcpTransport;
import dev.langchain4j.service.tool.ToolExecutionResult;

public class McpClientDemo {
    public static void main(String[] args) throws Exception {
        String classpath = System.getProperty("java.class.path");
        String javaBin = System.getProperty("java.home") + "/bin/java";

        StdioMcpTransport transport = new StdioMcpTransport.Builder()
                .command(List.of(javaBin, "-cp", classpath, "com.example.McpDocumentServer"))
                .logEvents(false)
                .build();

        try (McpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .build()) {

            System.out.println("Discovered tools:");
            client.listTools().forEach(t -> System.out.println("  " + t.name() + " -> " + t.description()));

            String query = args.length > 0 ? String.join(" ", args) : "How much did I pay and when?";
            ToolExecutionRequest request = ToolExecutionRequest.builder()
                    .id("1")
                    .name("search")
                    .arguments("{\"query\":\"" + query.replace("\"", "\\\"") + "\"}")
                    .build();

            ToolExecutionResult result = client.executeTool(request);
            System.out.println();
            System.out.println("Result (error=" + result.isError() + "):");
            System.out.println(result.resultText());
        }
    }
}
