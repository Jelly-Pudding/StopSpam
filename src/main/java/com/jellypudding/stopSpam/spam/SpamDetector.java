package com.jellypudding.stopSpam.spam;

import com.jellypudding.stopSpam.config.PluginConfig;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.entity.Player;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public class SpamDetector {

    private static final long FORGET_VIOLATIONS_AFTER = 4L * 60 * 60 * 1000;
    private static final long MINUTE = 60_000L;

    private final PluginConfig config;
    private final Random random = new Random();

    private final Map<UUID, Long> lastMessageTime = new ConcurrentHashMap<>();
    private final Map<UUID, Integer> violationCount = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastViolationTime = new ConcurrentHashMap<>();
    private final Map<UUID, Long> timeoutUntil = new ConcurrentHashMap<>();
    private final Map<UUID, LinkedList<MessageEntry>> recentMessages = new ConcurrentHashMap<>();

    public SpamDetector(PluginConfig config) {
        this.config = config;
    }

    public String extractMessageFromCommand(String command) {
        int space = command.indexOf(' ');
        if (space < 0) return null;

        // "/minecraft:me" runs the same command as "/me".
        String name = command.substring(1, space).toLowerCase();
        name = name.substring(name.indexOf(':') + 1);

        switch (name) {
            // Emote and reply commands: everything after the command word is the message.
            // The Goodnight plugin broadcasts the text given to its command.
            case "me", "r", "reply", "goodnight", "gn":
                return command.substring(space + 1);
            // Private message commands: the message is what follows the target word.
            case "msg", "tell", "w", "t":
                String[] parts = command.split(" ", 3);
                return parts.length >= 3 ? parts[2] : null;
            default:
                return null;
        }
    }

    /**
     * Returns true if the player is currently timed out and sends them the remaining-time message.
     */
    public boolean checkTimeout(Player player, UUID playerId, long currentTime) {
        Long timeoutEnd = timeoutUntil.get(playerId);
        if (timeoutEnd == null) return false;

        if (currentTime < timeoutEnd) {
            long remaining = (timeoutEnd - currentTime) / 1000;
            player.sendMessage(Component.text("You are muted for " + remaining + " more seconds.", NamedTextColor.RED));
            return true;
        }

        timeoutUntil.remove(playerId);
        return false;
    }

    /**
     * Checks for spam and applies a violation if detected.
     * Returns true if the message should be cancelled.
     */
    public boolean checkSpamAndApplyViolation(Player player, UUID playerId, String messageContent, long currentTime, String source) {
        LinkedList<MessageEntry> playerMessages = recentMessages.computeIfAbsent(playerId, k -> new LinkedList<>());

        // Chat arrives off the server thread. Whispers and the cleanup run on it.
        synchronized (playerMessages) {
            return checkSpam(player, playerId, messageContent, currentTime, source, playerMessages);
        }
    }

    private boolean checkSpam(Player player, UUID playerId, String messageContent, long currentTime, String source,
                              LinkedList<MessageEntry> playerMessages) {
        long expiryTime = currentTime - longestWindow();
        playerMessages.removeIf(entry -> entry.timestamp() < expiryTime);
        String letters = lettersOf(messageContent);

        if (config.isRateLimitEnabled()) {
            int burst = 1 + sentWithin(playerMessages, currentTime, config.getRateLimitTimeWindow() * 1000L);
            int steady = 1 + sentWithin(playerMessages, currentTime, MINUTE);
            int perMinute = config.getMaxMessagesPerMinute();

            if (burst > config.getRateLimitMaxMessages() || perMinute > 0 && steady > perMinute) {
                sendRandomWarning(player);
                applyViolation(player, playerId, currentTime, "sending " + source + " too quickly");
                return true;
            }
        }

        if (config.isSimilarityEnabled() && !playerMessages.isEmpty()) {
            if (isSimilarSpam(letters, playerMessages, currentTime)) {
                sendRandomWarning(player);
                applyViolation(player, playerId, currentTime, "repetitive " + source);
                return true;
            }
        }

        if (lastMessageTime.containsKey(playerId)) {
            long timeSinceLastMessage = currentTime - lastMessageTime.get(playerId);
            if (timeSinceLastMessage < config.getMessageCooldown()) {
                sendRandomWarning(player);
                applyViolation(player, playerId, currentTime, null);
                return true;
            }
        }

        lastMessageTime.put(playerId, currentTime);
        playerMessages.addFirst(new MessageEntry(letters, currentTime));
        while (playerMessages.size() > config.getRecentMessagesToCheck()) {
            playerMessages.removeLast();
        }

        return false;
    }

    /**
     * Removes expired timeouts and stale violation/message records (call every few hours).
     */
    public void cleanupExpiredData(long currentTime) {
        timeoutUntil.entrySet().removeIf(entry -> currentTime > entry.getValue());

        long fourHoursAgo = currentTime - FORGET_VIOLATIONS_AFTER;
        lastMessageTime.entrySet().removeIf(entry -> entry.getValue() < fourHoursAgo);
        lastViolationTime.entrySet().removeIf(entry -> entry.getValue() < fourHoursAgo);
        violationCount.keySet().retainAll(lastViolationTime.keySet());
        recentMessages.entrySet().removeIf(entry -> !lastMessageTime.containsKey(entry.getKey()));
    }

    /**
     * Removes individual messages that have aged out of the similarity window (call every minute).
     */
    public void cleanupOldMessages(long currentTime) {
        long expiryTime = currentTime - longestWindow();
        for (LinkedList<MessageEntry> messages : recentMessages.values()) {
            synchronized (messages) {
                messages.removeIf(entry -> entry.timestamp() < expiryTime);
            }
        }
    }

    private long longestWindow() {
        return Math.max(MINUTE, 1000L * Math.max(config.getSimilarityTimeWindow(), config.getRateLimitTimeWindow()));
    }

    private static int sentWithin(LinkedList<MessageEntry> playerMessages, long currentTime, long window) {
        int sent = 0;
        for (MessageEntry entry : playerMessages) {
            if (entry.timestamp() > currentTime - window) sent++;
        }
        return sent;
    }

    // A spam client varies the capitals and doubles letters and adds numbers to slip past a comparison.
    // A message with no letters is compared as it is.
    private static String lettersOf(String message) {
        String letters = message.toLowerCase(Locale.ROOT)
                .replaceAll("[^\\p{L}\\p{M}]", "")
                .replaceAll("(.)\\1+", "$1");
        return letters.isEmpty() ? message : letters;
    }

    // The new message is compared with each kept one and never the kept ones with each other.
    // That work grew with the square of the history and a whisper pays for it on the server thread.
    private boolean isSimilarSpam(String messageContent, LinkedList<MessageEntry> playerMessages, long currentTime) {
        long windowStart = currentTime - config.getSimilarityTimeWindow() * 1000L;
        int alike = 1;
        for (MessageEntry entry : playerMessages) {
            if (entry.timestamp() >= windowStart
                    && calculateSimilarity(messageContent, entry.content()) >= config.getSimilarityThreshold()) {
                alike++;
            }
        }
        return alike >= config.getRepetitionThreshold();
    }

    private void applyViolation(Player player, UUID playerId, long currentTime, String reason) {
        // A slip from hours ago does not make this one a repeat offence.
        Long last = lastViolationTime.put(playerId, currentTime);
        if (last != null && currentTime - last > FORGET_VIOLATIONS_AFTER) {
            violationCount.remove(playerId);
        }
        int violations = violationCount.merge(playerId, 1, Integer::sum);
        int capped = Math.min(violations, 8);
        int duration = config.getTimeoutDurations().get(capped);
        timeoutUntil.put(playerId, currentTime + (duration * 1000L));

        String message = reason != null
                ? "You have been muted for " + duration + " seconds due to " + reason + "."
                : "You have been muted for " + duration + " seconds.";
        player.sendMessage(Component.text(message, NamedTextColor.RED));
    }

    private void sendRandomWarning(Player player) {
        List<String> warnings = config.getWarningMessages();
        player.sendMessage(Component.text(warnings.get(random.nextInt(warnings.size())), NamedTextColor.RED));
    }

    private double calculateSimilarity(String a, String b) {
        if (a.equals(b)) return 1.0;
        int distance = levenshteinDistance(a, b);
        return 1.0 - (distance / (double) Math.max(a.length(), b.length()));
    }

    private int levenshteinDistance(String a, String b) {
        int[] previous = new int[b.length() + 1];
        int[] current = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) previous[j] = j;
        for (int i = 1; i <= a.length(); i++) {
            current[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                current[j] = Math.min(Math.min(previous[j] + 1, current[j - 1] + 1), previous[j - 1] + cost);
            }
            int[] swap = previous;
            previous = current;
            current = swap;
        }
        return previous[b.length()];
    }
}
