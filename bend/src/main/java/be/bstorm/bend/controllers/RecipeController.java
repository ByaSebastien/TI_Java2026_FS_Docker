package be.bstorm.bend.controllers;

import be.bstorm.bend.models.Recipe;
import be.bstorm.bend.models.RecipeRequest;
import be.bstorm.bend.services.GeminiClient;
import com.fasterxml.jackson.core.JsonProcessingException;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/recipe")
public class RecipeController {

    private final GeminiClient gemini;

    public RecipeController(GeminiClient gemini) {
        this.gemini = gemini;
    }

    @PostMapping("/extract")
    public Recipe extract(@RequestBody RecipeRequest r) throws JsonProcessingException {
        return gemini.generate("Extrais la recette de cette page :\n" + r.url(), Recipe.SCHEMA, Recipe.class);
    }
}
