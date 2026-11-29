package com.techcompare.ai;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.util.List;
import java.util.Map;

@Service
public class AiOverviewService {

    private final RestClient restClient;
    private final String apiKey;
    private final String configuredModel;

    public AiOverviewService(
            RestClient.Builder restClientBuilder,
            @Value("${app.gemini.api-key:}") String apiKey,
            @Value("${app.gemini.model:gemini-3.6-flash}") String model
    ) {
        SimpleClientHttpRequestFactory requestFactory =
                new SimpleClientHttpRequestFactory();

        requestFactory.setConnectTimeout(Duration.ofSeconds(10));
        requestFactory.setReadTimeout(Duration.ofSeconds(90));

        this.restClient = restClientBuilder
                .baseUrl("https://generativelanguage.googleapis.com")
                .requestFactory(requestFactory)
                .build();

        this.apiKey = apiKey == null ? "" : apiKey.trim();

        this.configuredModel =
                model == null || model.isBlank()
                        ? "gemini-3.6-flash"
                        : model.trim();
    }

    public String createOverview(AiOverviewRequest request) {

        validateRequest(request);

        if (apiKey.isBlank()) {
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "Gemini API key is not configured."
            );
        }

        String prompt = buildPrompt(request);

        Map<String, Object> body = Map.of(
                "contents", List.of(
                        Map.of(
                                "parts",
                                List.of(
                                        Map.of("text", prompt)
                                )
                        )
                ),
                "generationConfig", Map.of(
                        "temperature", 0.3,
                        "maxOutputTokens", 1200,
                        "thinkingConfig", Map.of(
                                "thinkingLevel", "low"
                        )
                )
        );

        /*
         * Сначала используем модель из application.yml.
         * Затем пробуем более стабильную 3.6.
         * И только потом 3.8.
         */
        List<String> models = List.of(
                configuredModel,
                "gemini-3.6-flash",
                "gemini-3.8-flash"
        );

        String lastError = "";

        for (String model : models) {

            if (model == null || model.isBlank()) {
                continue;
            }

            /*
             * Не запускаем одну и ту же модель несколько раз.
             */
            if (models.indexOf(model) != models.lastIndexOf(model)) {
                continue;
            }

            for (int attempt = 1; attempt <= 3; attempt++) {

                try {

                    JsonNode response = restClient.post()
                            .uri(
                                    "/v1beta/models/{model}:generateContent",
                                    model
                            )
                            .header(
                                    "x-goog-api-key",
                                    apiKey
                            )
                            .header(
                                    "Content-Type",
                                    "application/json"
                            )
                            .body(body)
                            .retrieve()
                            .body(JsonNode.class);

                    String text = extractText(response);

                    if (!text.isBlank()) {
                        return text;
                    }

                    lastError =
                            "Gemini returned an empty response.";

                } catch (RestClientResponseException exception) {

                    int status =
                            exception.getStatusCode().value();

                    lastError =
                            "Gemini " + model +
                            " returned HTTP " + status;

                    /*
                     * Неверный ключ или права.
                     * Переключение модели здесь бессмысленно.
                     */
                    if (status == 401 || status == 403) {

                        throw new ResponseStatusException(
                                HttpStatus.BAD_GATEWAY,
                                "Gemini rejected the API key or permissions."
                        );
                    }

                    /*
                     * 404 означает, что модель недоступна.
                     * Сразу пробуем следующую модель.
                     */
                    if (status == 404) {
                        break;
                    }

                    /*
                     * Временная ошибка.
                     * Делаем ещё одну попытку.
                     */
                    if (isTransient(status)
                            && attempt < 3) {

                        sleep(attempt);
                        continue;
                    }

                    /*
                     * После трёх попыток переходим
                     * к следующей модели.
                     */
                    break;

                } catch (Exception exception) {

                    lastError =
                            "Gemini connection error: "
                                    + exception.getMessage();

                    if (attempt < 3) {
                        sleep(attempt);
                        continue;
                    }

                    break;
                }
            }
        }

        /*
         * Ни одна модель не ответила.
         */
        throw new ResponseStatusException(
                HttpStatus.SERVICE_UNAVAILABLE,
                "AI service is temporarily unavailable. " +
                        "Gemini did not return a response. " +
                        lastError
        );
    }

    private String extractText(JsonNode response) {

        if (response == null) {
            return "";
        }

        JsonNode candidates =
                response.path("candidates");

        if (!candidates.isArray()
                || candidates.isEmpty()) {
            return "";
        }

        JsonNode parts =
                candidates
                        .path(0)
                        .path("content")
                        .path("parts");

        if (!parts.isArray()) {
            return "";
        }

        StringBuilder result =
                new StringBuilder();

        for (JsonNode part : parts) {

            JsonNode text =
                    part.get("text");

            if (text != null
                    && !text.asText().isBlank()) {

                if (!result.isEmpty()) {
                    result.append("\n");
                }

                result.append(text.asText());
            }
        }

        return result.toString().trim();
    }

    private boolean isTransient(int status) {

        return status == 429
                || status == 500
                || status == 502
                || status == 503
                || status == 504;
    }

    private void sleep(int attempt) {

        try {

            Thread.sleep(attempt * 1500L);

        } catch (InterruptedException exception) {

            Thread.currentThread().interrupt();

            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "AI request was interrupted."
            );
        }
    }

    private void validateRequest(AiOverviewRequest request) {

        if (request == null) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Request body is required."
            );
        }

        if (request.deviceType() == null
                || request.deviceType().isBlank()) {

            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "deviceType is required."
            );
        }

        if (!request.deviceType()
                .equalsIgnoreCase("laptop")
                && !request.deviceType()
                .equalsIgnoreCase("smartphone")) {

            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "deviceType must be laptop or smartphone."
            );
        }

        if (request.results() == null
                || request.results().size() < 2
                || request.results().size() > 10) {

            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "results must contain between 2 and 10 devices."
            );
        }

        if (request.categoryWeights() == null
                || request.categoryWeights().isEmpty()) {

            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "categoryWeights are required."
            );
        }

        int totalWeight = 0;

        for (Map.Entry<String, Integer> entry
                : request.categoryWeights().entrySet()) {

            if (entry.getKey() == null
                    || entry.getValue() == null
                    || entry.getValue() < 0
                    || entry.getValue() > 100) {

                throw new ResponseStatusException(
                        HttpStatus.BAD_REQUEST,
                        "Weights must be between 0 and 100."
                );
            }

            totalWeight += entry.getValue();
        }

        if (totalWeight != 100) {

            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Category weights must add up to 100."
            );
        }

        if (request.results().stream().anyMatch(
                result ->
                        result == null
                                || result.deviceId() == null
                                || result.deviceName() == null
        )) {

            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Each result must contain device ID and device name."
            );
        }

        long uniqueIds =
                request.results()
                        .stream()
                        .map(AiDeviceResult::deviceId)
                        .distinct()
                        .count();

        if (uniqueIds != request.results().size()) {

            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Device IDs must be unique."
            );
        }
    }

    private String buildPrompt(AiOverviewRequest request) {

        String data = """
                Device type: %s
                User-selected category weights: %s
                Calculated comparison results: %s
                """.formatted(
                request.deviceType(),
                request.categoryWeights(),
                request.results()
        );

        return """
                You are TechCompare's comparison assistant.

                Explain the supplied comparison results
                in simple language for a general user.

                Use ONLY the supplied scores and data.

                Do not invent specifications,
                prices, benchmarks or other facts.

                Do not change the calculated scores.

                Explain:
                1. Which device is ranked first.
                2. Why it ranked first.
                3. The most important category differences.
                4. How the selected weights affected the result.

                Make the explanation clear and concise.
                Aim for 120-200 words.

                Return only the explanation.
                Do not return JSON.

                DATA:
                %s
                """.formatted(data);
    }
}
