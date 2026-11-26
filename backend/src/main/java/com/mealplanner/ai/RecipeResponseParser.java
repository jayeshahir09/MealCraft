package com.mealplanner.ai;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mealplanner.dto.AiRecipeDTO;
import com.mealplanner.exception.AIServiceException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
@Slf4j
public class RecipeResponseParser {

    private final ObjectMapper objectMapper;

    public RecipeResponseParser(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public List<AiRecipeDTO> parse(String rawResponse) {
        String cleaned = extractJson(rawResponse);
        try {
            // If the model wrapped the array in a root object (e.g. {"recipes": [...]})
            if (cleaned.startsWith("{")) {
                com.fasterxml.jackson.databind.JsonNode rootNode = objectMapper.readTree(cleaned);
                com.fasterxml.jackson.databind.JsonNode arrayNode = rootNode.has("recipes") ? rootNode.get("recipes") :
                        rootNode.has("suggestions") ? rootNode.get("suggestions") :
                        rootNode.has("data") ? rootNode.get("data") : null;
                if (arrayNode != null && arrayNode.isArray()) {
                    cleaned = arrayNode.toString();
                }
            }

            List<AiRecipeDTO> recipes = objectMapper.readValue(cleaned, new TypeReference<>() {});
            if (recipes == null || recipes.isEmpty()) {
                throw new AIServiceException("LLM returned empty recipe list");
            }
            // Validate and polish each recipe
            for (AiRecipeDTO recipe : recipes) {
                if (recipe.getTitle() == null || recipe.getTitle().isBlank()) {
                    throw new AIServiceException("Recipe missing title in LLM response");
                }
                if (recipe.getSteps() == null || recipe.getSteps().isEmpty()) {
                    throw new AIServiceException("Recipe missing steps in LLM response");
                }
                recipe.setSteps(cleanSteps(recipe.getSteps()));
            }
            return recipes;
        } catch (JsonProcessingException e) {
            log.error("Failed to parse LLM JSON response: {}", cleaned, e);
            throw new AIServiceException("Failed to parse recipe suggestions from AI response");
        }
    }

    private List<String> cleanSteps(List<String> rawSteps) {
        if (rawSteps == null) return List.of();
        return rawSteps.stream()
                .filter(s -> s != null && !s.isBlank())
                .map(s -> {
                    String clean = s.trim();
                    clean = clean.replaceFirst("^(?i)(step\\s*\\d+[:.]?\\s*|\\d+[.)-]\\s*)", "").trim();
                    if (clean.isEmpty()) return "";
                    clean = Character.toUpperCase(clean.charAt(0)) + clean.substring(1);
                    if (!clean.endsWith(".") && !clean.endsWith("!") && !clean.endsWith("?")) {
                        clean = clean + ".";
                    }
                    return clean;
                })
                .filter(s -> !s.isBlank())
                .collect(java.util.stream.Collectors.toList());
    }

    private String extractJson(String rawResponse) {
        if (rawResponse == null) throw new AIServiceException("LLM returned null response");
        String cleaned = rawResponse.trim();

        // 1. Check if enclosed in markdown code fences anywhere in the string
        java.util.regex.Pattern fencePattern = java.util.regex.Pattern.compile("```(?:json)?\\s*([\\s\\S]*?)\\s*```", java.util.regex.Pattern.CASE_INSENSITIVE);
        java.util.regex.Matcher fenceMatcher = fencePattern.matcher(cleaned);
        if (fenceMatcher.find()) {
            String fencedContent = fenceMatcher.group(1).trim();
            if (fencedContent.contains("[") || fencedContent.contains("{")) {
                cleaned = fencedContent;
            }
        }

        // 2. Look for '[' followed by '{' (array of recipe objects, avoiding string arrays like ["Tomato", "Onion"])
        java.util.regex.Pattern arrayPattern = java.util.regex.Pattern.compile("\\[\\s*\\{");
        java.util.regex.Matcher arrayMatcher = arrayPattern.matcher(cleaned);
        int start = -1;
        if (arrayMatcher.find()) {
            start = arrayMatcher.start();
        } else {
            // Check if model wrapped it in an object like {"recipes": [...]}
            int objStart = cleaned.indexOf('{');
            if (objStart != -1 && (cleaned.contains("\"recipes\"") || cleaned.contains("\"title\""))) {
                start = objStart;
            } else {
                // Fallback: look for any '['
                start = cleaned.indexOf('[');
            }
        }

        if (start == -1) {
            throw new AIServiceException("LLM response does not contain a JSON array");
        }
        return sanitizeJson(cleaned.substring(start));
    }

    /**
     * Strips non-ASCII / non-printable characters that LLMs sometimes hallucinate
     * into numeric fields (e.g. "estimatedTimeMinutes": η90).
     * Keeps printable ASCII (0x20–0x7E) plus standard whitespace (\t \n \r).
     * Also repairs truncated arrays (LLM cut off mid-object).
     */
    private String sanitizeJson(String json) {
        // Remove any character outside printable ASCII range
        String sanitized = json.replaceAll("[^\\x20-\\x7E\\t\\n\\r]", "");
        // Fix dangling non-numeric prefix on number values, e.g. ": η90" → ": 90"
        sanitized = sanitized.replaceAll("(?<=[:,\\[\\s])\\s*[^0-9\\-\\.\"\\[\\{\\]\\}trfn\\s]+([0-9])", "$1");
        // Repair truncated array (LLM response cut off mid-object)
        sanitized = repairTruncatedJson(sanitized);
        return sanitized;
    }

    /**
     * Walks the JSON string character-by-character (respecting strings and escape
     * sequences) to find the position of every fully-closed top-level object '{}'.
     * Trims the array at the last complete object and appends ']', so a response
     * truncated mid-object is recovered instead of failing the whole request.
     */
    private String repairTruncatedJson(String json) {
        int depth = 0;
        int lastCompleteObjectEnd = -1;
        boolean inString = false;
        boolean escape = false;

        for (int i = 0; i < json.length(); i++) {
            char c = json.charAt(i);
            if (escape)          { escape = false; continue; }
            if (c == '\\' && inString) { escape = true;  continue; }
            if (c == '"')        { inString = !inString; continue; }
            if (inString)        { continue; }

            if      (c == '{') { depth++; }
            else if (c == '}') {
                depth--;
                if (depth == 0) lastCompleteObjectEnd = i;
            }
        }

        if (lastCompleteObjectEnd == -1) {
            // No complete top-level object found — return as-is and let Jackson report the error
            return json;
        }

        // Keep everything up to and including the last '}', then close the array
        String repaired = json.substring(0, lastCompleteObjectEnd + 1).trim();
        if (repaired.endsWith(",")) {
            repaired = repaired.substring(0, repaired.length() - 1);
        }
        if (!repaired.endsWith("]")) {
            repaired = repaired + "]";
        }
        return repaired;
    }
}
