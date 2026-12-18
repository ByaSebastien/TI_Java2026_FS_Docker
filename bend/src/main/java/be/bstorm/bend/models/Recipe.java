package be.bstorm.bend.models;

import java.util.List;
import java.util.Map;

public record Recipe(String recipeName, List<String> ingredients, List<String> steps) {

    public static final Map<String, Object> SCHEMA = Map.of(
            "type", "object",
            "properties", Map.of(
                    "recipeName", Map.of("type", "string"),
                    "ingredients", Map.of("type", "array", "items", Map.of("type", "string")),
                    "steps", Map.of("type", "array", "items", Map.of("type", "string"))),
            "required", List.of("recipeName", "ingredients", "steps"));
}
