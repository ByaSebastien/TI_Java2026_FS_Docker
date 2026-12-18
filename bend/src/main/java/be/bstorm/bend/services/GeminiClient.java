package be.bstorm.bend.services;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.genai.Client;
import com.google.genai.types.GenerateContentConfig;
import com.google.genai.types.GenerateContentResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.Map;

@Service
public class GeminiClient {

    private final Client client;
    private final String model;
    private final ObjectMapper mapper;

    public GeminiClient(@Value("${gemini.api-key}") String apiKey,
                        @Value("${gemini.model}") String model,
                        ObjectMapper mapper) {
        this.client = Client.builder().apiKey(apiKey).build();
        this.model = model;
        this.mapper = mapper;
    }

    // Envoie le prompt avec le schéma et transforme le JSON en objet Java
    public <T> T generate(String prompt, Map<String, Object> schema, Class<T> type)
            throws JsonProcessingException {

        GenerateContentConfig config = GenerateContentConfig.builder()
                .responseMimeType("application/json")
                .responseJsonSchema(schema)
                .build();

        GenerateContentResponse response = client.models.generateContent(model, prompt, config);

        String json = response.text();
        if (json == null) {
            throw new IllegalStateException("Réponse Gemini vide (filtre de sécurité ?)");
        }
        return mapper.readValue(json, type);
    }
}
