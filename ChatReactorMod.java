package com.chatreactor;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.minecraft.client.MinecraftClient;
import net.minecraft.text.Text;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.regex.*;

public class ChatReactorMod implements ClientModInitializer {

    public static final String MOD_ID = "chatreactor";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    // ── Detection patterns ──────────────────────────────────────────────────
    /** "Type the word tripwire" */
    private static final Pattern TYPE_WORD = Pattern.compile(
        "Type the word\\s+['\"]?([\\w]+)['\"]?",
        Pattern.CASE_INSENSITIVE
    );

    /** "Type the missing letters in the word ___ru_" */
    private static final Pattern MISSING_LETTERS = Pattern.compile(
        "Type the missing letters in the word\\s+([_a-zA-Z]+)",
        Pattern.CASE_INSENSITIVE
    );

    /** "Unscramble the word: prwtiei" or "Unscramble: prwtiei" */
    private static final Pattern UNSCRAMBLE = Pattern.compile(
        "Unscramble(?:\\s+the\\s+word)?[:\\s]+([a-zA-Z]+)",
        Pattern.CASE_INSENSITIVE
    );

    /** "What is 4 + 7?" / "Calculate: 3 * 9" / "Solve the expression 10 + 89" */
    private static final Pattern MATH = Pattern.compile(
        "(?:What is|Calculate|Solve the expression)[:\\s]+([-\\d]+)\\s*([+\\-*/xX×÷])\\s*([-\\d]+)",
        Pattern.CASE_INSENSITIVE
    );

    /** "First letter of 'elephant'?" or "What letter does banana start with?" */
    private static final Pattern FIRST_LETTER = Pattern.compile(
        "(?:First letter of|What letter does)\\s+['\"]?([a-zA-Z]+)['\"]?\\s*(?:start with)?",
        Pattern.CASE_INSENSITIVE
    );

    /** Catch-all: any line that looks like a Reaction plugin prompt */
    private static final Pattern REACTION_GENERIC = Pattern.compile(
        "Reaction\\s*.",
        Pattern.CASE_INSENSITIVE
    );

    // ── State ────────────────────────────────────────────────────────────────
    private String openAiKey = "";
    private long lastResponseTime = 0;
    private static final long COOLDOWN_MS = 2500;

    // ── Init ─────────────────────────────────────────────────────────────────
    @Override
    public void onInitializeClient() {
        loadConfig();

        ClientReceiveMessageEvents.CHAT.register((message, signedMessage, sender, params, receptionTimestamp) ->
            handleMessage(message.getString()));

        ClientReceiveMessageEvents.GAME.register((message, overlay) -> {
            if (!overlay) handleMessage(message.getString());
        });

        LOGGER.info("[ChatReactor] Loaded! OpenAI key present: {}", !openAiKey.isEmpty());
    }

    // ── Message handler ───────────────────────────────────────────────────────
    private void handleMessage(String raw) {
        long now = System.currentTimeMillis();
        if (now - lastResponseTime < COOLDOWN_MS) return;

        // Strip Minecraft §-color/format codes so patterns match regardless of styling
        raw = raw.replaceAll("§[0-9a-fk-orA-FK-OR]", "").trim();

        // Debug: log every message that contains "Reaction" so we can verify detection
        if (raw.contains("Reaction")) {
            LOGGER.info("[ChatReactor] Raw message: '{}'", raw);
        }

        // 1. Math — solve locally, no AI needed
        Matcher mathM = MATH.matcher(raw);
        if (mathM.find()) {
            lastResponseTime = now;
            String result = solveMath(mathM.group(1), mathM.group(2), mathM.group(3));
            LOGGER.info("[ChatReactor] Math: {} {} {} = {}", mathM.group(1), mathM.group(2), mathM.group(3), result);
            scheduleChat(result);
            return;
        }

        // 2. First letter — solve locally
        Matcher flM = FIRST_LETTER.matcher(raw);
        if (flM.find()) {
            lastResponseTime = now;
            String letter = String.valueOf(flM.group(1).charAt(0)).toLowerCase();
            LOGGER.info("[ChatReactor] First letter of '{}': {}", flM.group(1), letter);
            scheduleChat(letter);
            return;
        }

        // 3. Determine game type for AI
        String gameType = null;
        String hint = null;

        Matcher twM = TYPE_WORD.matcher(raw);
        Matcher mlM = MISSING_LETTERS.matcher(raw);
        Matcher usM = UNSCRAMBLE.matcher(raw);

        if (twM.find()) {
            gameType = "TYPE_WORD";
            hint = twM.group(1);
        } else if (mlM.find()) {
            gameType = "MISSING_LETTERS";
            hint = mlM.group(1);
        } else if (usM.find()) {
            gameType = "UNSCRAMBLE";
            hint = usM.group(1);
        } else if (REACTION_GENERIC.matcher(raw).find()) {
            gameType = "UNKNOWN";
            hint = "";
        }

        if (gameType == null) return;

        lastResponseTime = now;

        if (openAiKey.isEmpty()) {
            notifyNoKey();
            return;
        }

        final String gt = gameType;
        final String ht = hint;
        askOpenAI(raw, gt, ht);
    }

    // ── OpenAI call ───────────────────────────────────────────────────────────
    private void askOpenAI(String fullMessage, String gameType, String hint) {
        CompletableFuture.runAsync(() -> {
            try {
                String prompt = buildPrompt(fullMessage, gameType, hint);

                String jsonBody = String.format(
                    "{\"model\":\"gpt-4o-mini\"," +
                    "\"messages\":[" +
                      "{\"role\":\"system\",\"content\":\"You are a Minecraft chat mini-game solver. " +
                      "Reply ONLY with the single answer word. No punctuation, no explanation, nothing else.\"}," +
                      "{\"role\":\"user\",\"content\":\"%s\"}" +
                    "],\"max_tokens\":15,\"temperature\":0}",
                    escapeJson(prompt)
                );

                HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(java.time.Duration.ofSeconds(5))
                    .build();

                HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create("https://api.openai.com/v1/chat/completions"))
                    .timeout(java.time.Duration.ofSeconds(8))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + openAiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8))
                    .build();

                HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

                if (response.statusCode() == 200) {
                    String answer = parseOpenAIResponse(response.body());
                    LOGGER.info("[ChatReactor] AI answer ({}) for '{}': '{}'", gameType, hint, answer);
                    if (!answer.isEmpty()) {
                        scheduleChat(answer);
                    }
                } else {
                    LOGGER.error("[ChatReactor] OpenAI HTTP {}: {}", response.statusCode(), response.body());
                    // Fallback for TYPE_WORD: just send the word directly
                    if (!hint.isEmpty() && gameType.equals("TYPE_WORD")) {
                        scheduleChat(hint);
                    }
                }

            } catch (Exception e) {
                LOGGER.error("[ChatReactor] Exception calling OpenAI: {}", e.getMessage());
                if (!hint.isEmpty() && gameType.equals("TYPE_WORD")) {
                    scheduleChat(hint);
                }
            }
        });
    }

    // ── Prompt builder ────────────────────────────────────────────────────────
    private String buildPrompt(String fullMessage, String gameType, String hint) {
        return switch (gameType) {
            case "TYPE_WORD" ->
                "A Minecraft chat game says: \"" + fullMessage + "\"\n" +
                "The player must type the exact word shown. The word is: " + hint + "\n" +
                "Reply with just that word.";

            case "MISSING_LETTERS" ->
                "A Minecraft chat game says: \"" + fullMessage + "\"\n" +
                "The pattern is: " + hint + "\n" +
                "Underscores (_) are missing letters, other letters are already revealed in their correct positions.\n" +
                "What is the complete English word? Reply with ONLY the complete word, no underscores.";

            case "UNSCRAMBLE" ->
                "A Minecraft chat game says: \"" + fullMessage + "\"\n" +
                "The scrambled letters are: " + hint + "\n" +
                "Unscramble them into a common English word. Reply with ONLY the unscrambled word.";

            default ->
                "A Minecraft Reaction chat mini-game prompt says: \"" + fullMessage + "\"\n" +
                "What single word should the player type in chat to answer correctly? Reply with ONLY that word.";
        };
    }

    // ── Local math solver ─────────────────────────────────────────────────────
    private String solveMath(String aStr, String op, String bStr) {
        try {
            double a = Double.parseDouble(aStr);
            double b = Double.parseDouble(bStr);
            double result = switch (op.toLowerCase()) {
                case "+", "plus"       -> a + b;
                case "-"               -> a - b;
                case "*", "x", "×"    -> a * b;
                case "/", "÷"         -> a / b;
                default                -> 0;
            };
            if (result == Math.floor(result) && !Double.isInfinite(result)) {
                return String.valueOf((long) result);
            }
            return String.format("%.2f", result);
        } catch (Exception e) {
            return "0";
        }
    }

    // ── Chat sender ───────────────────────────────────────────────────────────
    private void scheduleChat(String word) {
        // Fast: 10–1000ms
        long delay = 10 + (long)(Math.random() * 990);
        try {
            Thread.sleep(delay);
        } catch (InterruptedException ignored) {}

        MinecraftClient mc = MinecraftClient.getInstance();
        mc.execute(() -> {
            if (mc.player != null) {
                String clean = word.trim()
                    .replaceAll("[\\r\\n]+", "")
                    .replaceAll("\\s+", " ");
                mc.player.networkHandler.sendChatMessage(clean);
                LOGGER.info("[ChatReactor] Sent '{}' after {}ms delay", clean, delay);
            }
        });
    }

    // ── Utilities ─────────────────────────────────────────────────────────────
    private String parseOpenAIResponse(String json) {
        Pattern p = Pattern.compile("\"content\"\\s*:\\s*\"([^\"\\\\]*(?:\\\\.[^\"\\\\]*)*)\"");
        Matcher m = p.matcher(json);
        if (m.find()) {
            return m.group(1)
                .replace("\\n", "")
                .replace("\\r", "")
                .replace("\\\"", "\"")
                .trim();
        }
        return "";
    }

    private String escapeJson(String s) {
        return s.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\t", "\\t");
    }

    private void notifyNoKey() {
        LOGGER.warn("[ChatReactor] No OpenAI key set! Edit config/chatreactor.properties");
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc.player != null) {
            mc.player.sendMessage(
                Text.literal("§c[ChatReactor] No OpenAI key! Edit config/chatreactor.properties"),
                false
            );
        }
    }

    // ── Config ────────────────────────────────────────────────────────────────
    private void loadConfig() {
        try {
            Path configDir = Path.of("config");
            Files.createDirectories(configDir);
            Path configFile = configDir.resolve("chatreactor.properties");

            if (!Files.exists(configFile)) {
                Properties defaults = new Properties();
                defaults.setProperty("openai_key", "sk-YOUR_KEY_HERE");
                try (OutputStream out = Files.newOutputStream(configFile)) {
                    defaults.store(out,
                        "ChatReactor Config\n" +
                        "# Get your key: https://platform.openai.com/api-keys\n" +
                        "# Supported: Type the word | Missing letters | Unscramble | Math | First letter"
                    );
                }
                LOGGER.info("[ChatReactor] Config created — add your OpenAI key to config/chatreactor.properties");
                return;
            }

            Properties props = new Properties();
            try (InputStream in = Files.newInputStream(configFile)) {
                props.load(in);
            }

            openAiKey = props.getProperty("openai_key", "").trim();
            if (openAiKey.equals("sk-YOUR_KEY_HERE")) openAiKey = "";

        } catch (IOException e) {
            LOGGER.error("[ChatReactor] Failed to load config: {}", e.getMessage());
        }
    }
}
