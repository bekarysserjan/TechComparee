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
    private final String model;

    public AiOverviewService(
            RestClient.Builder restClientBuilder,
            @Value("${app.gemini.api-key:}") String apiKey,
            @Value("${app.gemini.model:gemini-3.6-flash}") String model
    ) {
        SimpleClientHttpRequestFactory requestFactory =
                new SimpleClientHttpRequestFactory();

        // Время подключения к Gemini
        requestFactory.setConnectTimeout(Duration.ofSeconds(10));

        // Gemini иногда отвечает дольше обычного
        requestFactory.setReadTimeout(Duration.ofSeconds(120));

        this.restClient = restClientBuilder
                .baseUrl("https://generativelanguage.googleapis.com")
                .requestFactory(requestFactory)
                .build();

        this.apiKey = apiKey == null ? "" : apiKey.trim();

        this.model = (model == null || model.isBlank())
                ? "gemini-3.6-flash"
                : model.trim();
    }

    public String createOverview(AiOverviewRequest request) {

        validateRequest(request);

        if (apiKey.isBlank()) {
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "Gemini is not configured. Set the GEMINI_API_KEY environment variable."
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

                        // Достаточно для короткого AI overview
                        "maxOutputTokens", 1200,

                        // Не заставляем модель долго рассуждать
                        "thinkingConfig",
                        Map.of(
                                "thinkingLevel", "low"
                        )
                )
        );

        RestClientResponseException lastProviderException = null;

        /*
         * Gemini иногда временно возвращает:
         * 429, 500, 502, 503 или 504.
         *
         * Поэтому делаем несколько попыток.
         */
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

                throw new ResponseStatusException(
                        HttpStatus.BAD_GATEWAY,
                        "Gemini returned an empty overview."
                );

            } catch (RestClientResponseException exception) {

                lastProviderException = exception;

                int status =
                        exception.getStatusCode().value();

                /*
                 * Если ошибка временная,
                 * пробуем ещё раз.
                 */
                if (!isTransient(status) || attempt == 3) {
                    throw providerError(status);
                }

                sleepBeforeRetry(attempt);

            } catch (ResponseStatusException exception) {

                throw exception;

            } catch (Exception exception) {

                /*
                 * Например:
                 * timeout
                 * connection error
                 */
                if (attempt == 3) {

                    throw new ResponseStatusException(
                            HttpStatus.BAD_GATEWAY,
                            "Could not generate the AI overview. " +
                                    "Check the Gemini API configuration and backend logs."
                    );
                }

                sleepBeforeRetry(attempt);
            }
        }

        int status =
                lastProviderException == null
                        ? 502
                        : lastProviderException
                        .getStatusCode()
                        .value();

        throw providerError(status);
    }

    /*
     * Получаем текст из ответа Gemini.
     */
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

    /*
     * Какие ошибки считаем временными.
     */
    private boolean isTransient(int status) {

        return status == 429
                || status == 500
                || status == 502
                || status == 503
                || status == 504;
    }

    /*
     * Преобразуем ошибку Gemini
     * в понятную ошибку для frontend.
     */
    private ResponseStatusException providerError(int status) {

        if (status == 401 || status == 403) {

            return new ResponseStatusException(
                    HttpStatus.BAD_GATEWAY,
                    "Gemini rejected the API key or its permissions. " +
                            "Check GEMINI_API_KEY."
            );
        }

        if (status == 429) {

            return new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "Gemini rate limit or quota was reached. " +
                            "Please try again in a moment."
            );
        }

        if (status == 500
                || status == 502
                || status == 503
                || status == 504) {

            return new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "Gemini is temporarily unavailable. " +
                            "Please try the AI overview again."
            );
        }

        return new ResponseStatusException(
                HttpStatus.BAD_GATEWAY,
                "Gemini rejected the AI overview request. " +
                        "Check the backend configuration."
        );
    }

    /*
     * Небольшая пауза между попытками.
     */
    private void sleepBeforeRetry(int attempt) {

        try {

            Thread.sleep(attempt * 1000L);

        } catch (InterruptedException exception) {

            Thread.currentThread().interrupt();

            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "AI request was interrupted."
            );
        }
    }

    /*
     * Проверяем входные данные.
     */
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
                    "deviceType must be 'laptop' or 'smartphone'."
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
                        "Category names must be present and " +
                                "weights must be integers from 0 to 100."
                );
            }

            totalWeight += entry.getValue();
        }

        if (totalWeight != 100) {

            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Category weights must add up to exactly 100."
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
                    "Each result must contain a device ID and device name."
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
                    "Device IDs in results must be unique."
            );
        }
    }

    /*
     * Формируем запрос для Gemini.
     */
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
                You are TechCompare's technical comparison explainer.

                Explain the supplied comparison data in clear,
                concise language for a general audience.

                Treat all device scores, ranks, category scores,
                weights, and availability values as fixed facts
                calculated by the application.

                Never recalculate, modify, infer, or contradict them.

                Do not choose a different winner.

                If a result has a null overall score or rank,
                explain that there is insufficient score coverage
                rather than treating it as zero.

                Explain:
                - the top-ranked device under the selected weights;
                - the most important category differences;
                - how the selected weights influence the ranking.

                Mention that these are model-based scores,
                not a guarantee of real-world performance.

                Do not invent hardware specifications,
                benchmark values, prices, or facts that are
                not present in the supplied data.

                Use short paragraphs and, where helpful,
                a few bullet points.

                Aim for 120-200 words.

                Return only the explanation text,
                without JSON or markdown code fences.

                DATA:

                %s
                """.formatted(data);
    }
}
