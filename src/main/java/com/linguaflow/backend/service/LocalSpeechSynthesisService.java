package com.linguaflow.backend.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

@Service
public class LocalSpeechSynthesisService {
    private static final String BASE = "https://api.elevenlabs.io/v1";
    private static final String VOICE_ID = "JBFqnCBsd6RMkjVDRZzb"; // premade voice; available on free API plan
    private final String apiKey;
    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();

    public LocalSpeechSynthesisService(@Value("${app.elevenlabs.api-key:}") String apiKey) {
        this.apiKey = apiKey;

    }

    public byte[] synthesize(String text, String targetLanguage) {
        String cleanText = text == null ? "" : text.trim();
        if (cleanText.isEmpty() || cleanText.length() > 450) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "El texto debe tener entre 1 y 450 caracteres.");
        }
        if (apiKey == null || apiKey.isBlank()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Configura ELEVENLABS_API_KEY para usar la voz gratuita.");
        }
        try {
            HttpRequest subscriptionRequest = HttpRequest.newBuilder(URI.create(BASE + "/user/subscription"))
                    .timeout(Duration.ofSeconds(20)).header("xi-api-key", apiKey).GET().build();
            HttpResponse<String> subscriptionResponse = client.send(subscriptionRequest, HttpResponse.BodyHandlers.ofString());
            if (subscriptionResponse.statusCode() / 100 != 2) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "No se pudo comprobar el saldo gratuito de ElevenLabs.");
            }
            JsonNode subscription = mapper.readTree(subscriptionResponse.body());
            String tier = subscription.path("tier").asText("");
            long used = subscription.path("character_count").asLong(Long.MAX_VALUE);
            long limit = subscription.path("character_limit").asLong(0);
            boolean canExtend = subscription.path("can_extend_character_limit").asBoolean(true);
            JsonNode extension = subscription.path("max_credit_limit_extension");
            boolean extensionDisabled = extension.isNumber() && extension.asLong() == 0;
            if (!"free".equalsIgnoreCase(tier) || canExtend || !extensionDisabled) {
                throw new ResponseStatusException(HttpStatus.PAYMENT_REQUIRED, "La voz está limitada al plan gratuito y a sus créditos incluidos; desactiva los excesos de pago en ElevenLabs.");
            }
            if (limit <= 0 || used + cleanText.length() > limit) {
                throw new ResponseStatusException(HttpStatus.PAYMENT_REQUIRED, "No quedan suficientes créditos gratuitos de ElevenLabs para esta voz.");
            }

            String languageCode = (targetLanguage == null || targetLanguage.isBlank()) ? "en" : targetLanguage;
            String requestBody = mapper.writeValueAsString(Map.of(
                    "text", cleanText,
                    "model_id", "eleven_multilingual_v2",
                    "language_code", languageCode,
                    "voice_settings", Map.of("stability", 0.5, "similarity_boost", 0.75)
            ));
            HttpRequest ttsRequest = HttpRequest.newBuilder(URI.create(BASE + "/text-to-speech/" + VOICE_ID + "?output_format=mp3_44100_128"))
                    .timeout(Duration.ofSeconds(60)).header("xi-api-key", apiKey)
                    .header("Content-Type", "application/json").header("Accept", "audio/mpeg")
                    .POST(HttpRequest.BodyPublishers.ofString(requestBody)).build();
            HttpResponse<byte[]> ttsResponse = client.send(ttsRequest, HttpResponse.BodyHandlers.ofByteArray());
            if (ttsResponse.statusCode() / 100 != 2 || ttsResponse.body().length == 0) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "ElevenLabs no pudo generar la voz. Revisa el estado de la cuenta gratuita.");
            }
            return ttsResponse.body();
        } catch (ResponseStatusException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Se interrumpió la solicitud de voz.");
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "No se pudo conectar con ElevenLabs para generar la voz.");
        }
    }
}
