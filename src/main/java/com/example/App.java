package com.example;

import dev.langchain4j.model.ollama.OllamaChatModel;
import dev.langchain4j.service.AiServices;

public class App {

    interface Assistant {
        String chat(String userMessage);
    }

    public static void main(String[] args) {
        var model = OllamaChatModel.builder()
                .baseUrl("http://localhost:11434")
                .modelName("llama3.2:1b")
                .build();

        var assistant = AiServices.builder(Assistant.class)
                .chatModel(model)
                .tools(new CalculatorTool())
                .build();

        String prompt = args.length > 0 ? String.join(" ", args) : "I'm calling LLM API";
        System.out.println(assistant.chat(prompt));
    }
}
