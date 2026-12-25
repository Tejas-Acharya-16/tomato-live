package com.tomato.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Minimal client for any OpenAI-compatible chat API (Gemini, Groq, OpenAI). */
@Component
public class LlmClient {
    /** The provider is overloaded for a moment. Worth one more try. */
    public static class Busy extends IOException {
        Busy() {
            super("LLM is busy (HTTP 503)");
        }
    }

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final ObjectMapper json;
    private final String apiKey;
    private final String baseUrl;
    private final String model;

    public LlmClient(ObjectMapper json, @Value("${app.llm.api-key}") String apiKey,
                     @Value("${app.llm.base-url}") String baseUrl, @Value("${app.llm.model}") String model) {
        this.json = json;
        this.apiKey = apiKey;
        this.baseUrl = baseUrl;
        this.model = model;
    }

    public boolean configured() {
        return !apiKey.isBlank();
    }

    /** Returns the assistant message, which either answers or asks for tool calls. */
    public JsonNode chat(ArrayNode messages, ArrayNode tools, Duration timeout) throws IOException, InterruptedException {
        ObjectNode body = json.createObjectNode();
        body.put("model", model);
        body.set("messages", messages);
        body.set("tools", tools);
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/chat/completions"))
                .timeout(timeout)
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() == 503) throw new Busy();
        if (response.statusCode() != 200) throw new IOException("LLM returned HTTP " + response.statusCode());
        JsonNode message = json.readTree(response.body()).path("choices").path(0).path("message");
        if (message.isMissingNode()) throw new IOException("LLM returned no message");
        return message;
    }
}
