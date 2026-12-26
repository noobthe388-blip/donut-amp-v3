package dev.donutamp.client;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.scores.DisplaySlot;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.PlayerScoreEntry;
import net.minecraft.world.scores.PlayerTeam;
import net.minecraft.world.scores.Scoreboard;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Client-only Donut SMP helper. It listens to visible server chat/system messages;
 * it does not send commands or modify server data.
 */
public final class DonutAmpClient implements ClientModInitializer {
    private static final String MOD_ID = "donutamp";
    private static final long ALERT_DURATION_MS = 6_200L;
    private static final long DEDUPE_WINDOW_MS = 1_200L;

    private static final Pattern MONEY_PATTERN = Pattern.compile(
            "(?i)\\$\\s*([0-9]+(?:,[0-9]{3})*(?:\\.[0-9]+)?)\\s*([kmb])?"
    );
    private static final Pattern AMOUNT_VALUE_PATTERN = Pattern.compile(
            "(?i)\\$?\\s*([0-9]+(?:,[0-9]{3})*(?:\\.[0-9]+)?)\\s*([kmb])?"
    );

    private static final String AMOUNT_GROUP = "(?<amount>\\$?\\s*[0-9][0-9,]*(?:\\.[0-9]+)?\\s*[kmb]?)";
    private static final String NAME_GROUP = "(?<sender>[A-Za-z0-9_]{2,16})";
    private static final Pattern[] PAYMENT_PATTERNS = new Pattern[] {
            // Put receiver-first messages before the generic sender-first rule to avoid false matches on "been".
            // Example: You received $1.2m from PlayerName
            Pattern.compile("(?i)\\byou\\s+(?:have\\s+)?(?:received|got)\\s+" + AMOUNT_GROUP + "\\s+(?:from|by)\\s+" + NAME_GROUP),
            // Example: You've been paid $1.2m by PlayerName
            Pattern.compile("(?i)\\byou(?:'ve| have)\\s+been\\s+(?:paid|sent)\\s+" + AMOUNT_GROUP + "\\s+by\\s+" + NAME_GROUP),
            // Example: You were paid $1.2m by PlayerName
            Pattern.compile("(?i)\\byou\\s+were\\s+(?:paid|sent)\\s+" + AMOUNT_GROUP + "\\s+by\\s+" + NAME_GROUP),
            // Example: Payment received: $1.2m from PlayerName
            Pattern.compile("(?i)\\b(?:payment|money)\\s+(?:received|incoming)\\s*:?\\s*" + AMOUNT_GROUP + "\\s+(?:from\\s+)?" + NAME_GROUP),
            // Example: PlayerName paid you $1.2m / PlayerName sent you $250k
            Pattern.compile("(?i)\\b" + NAME_GROUP + "\\s+(?:has\\s+)?(?:paid|sent|transferred|gave)\\s+(?:you\\s+)?" + AMOUNT_GROUP),
            // Example: +$1.2m from PlayerName
            Pattern.compile("(?i)\\+\\s*" + AMOUNT_GROUP + "\\s+from\\s+" + NAME_GROUP)
    };

    private static KeyMapping toggleKey;
    private static KeyMapping previewKey;
    private static boolean enabled = true;
    private static PaymentAlert activeAlert;
    private static long alertEndsAt;
    private static String lastHandledMessage = "";
    private static long lastHandledAt;
    private static double lastKnownBalance;

    @Override
    public void onInitializeClient() {
        KeyMapping.Category category = KeyMapping.Category.register(
                Identifier.fromNamespaceAndPath(MOD_ID, "main")
        );

        // Z toggles Donut AMP. F8 previews the visual alert without contacting the server.
        toggleKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.donutamp.toggle",
                InputConstants.Type.KEYBOARD,
                InputConstants.KEY_Z,
                category
        ));
        previewKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.donutamp.preview",
                InputConstants.Type.KEYBOARD,
                297, // GLFW_KEY_F8
                category
        ));

        ClientTickEvents.END_CLIENT_TICK.register(DonutAmpClient::onClientTick);
        ClientReceiveMessageEvents.GAME.register((message, overlay) -> handleIncomingText(message.getString()));
        ClientReceiveMessageEvents.CHAT.register((message, playerChatMessage, sender, boundChatType, timeStamp) ->
                handleIncomingText(message.getString())
        );

        HudElementRegistry.addLast(
                Identifier.fromNamespaceAndPath(MOD_ID, "premium_payment_alert"),
                DonutAmpClient::renderHud
        );
    }

    private static void onClientTick(Minecraft client) {
        while (toggleKey.consumeClick()) {
            enabled = !enabled;
            if (!enabled) {
                activeAlert = null;
            }
            if (client.player != null) {
                client.player.sendSystemMessage(Component.literal(
                        "Donut AMP 3.0 " + (enabled ? "enabled" : "disabled")
                ));
            }
        }

        while (previewKey.consumeClick()) {
            if (enabled) {
                MoneyMatch balance = findMoneyOnSidebar(client);
                double amount = balance == null ? 33_500_000D : balance.amount();
                Tier tier = Tier.fromAmount(amount);
                activeAlert = new PaymentAlert("TestPlayer", "$125,000", amount, tier);
                alertEndsAt = System.currentTimeMillis() + ALERT_DURATION_MS;
            }
        }

        if (client.player == null || client.level == null) {
            lastKnownBalance = 0D;
            return;
        }

        MoneyMatch balance = findMoneyOnSidebar(client);
        if (balance != null) {
            lastKnownBalance = balance.amount();
        }

        if (activeAlert != null && System.currentTimeMillis() >= alertEndsAt) {
            activeAlert = null;
        }
    }

    private static void handleIncomingText(String rawText) {
        if (!enabled || rawText == null || rawText.isBlank()) {
            return;
        }

        String message = rawText.replaceAll("(?i)§[0-9A-FK-OR]", " ").replaceAll("\\s+", " ").trim();
        long now = System.currentTimeMillis();
        if (message.equals(lastHandledMessage) && now - lastHandledAt < DEDUPE_WINDOW_MS) {
            return;
        }

        PaymentMatch payment = parsePayment(message);
        if (payment == null) {
            return;
        }

        lastHandledMessage = message;
        lastHandledAt = now;

        Minecraft client = Minecraft.getInstance();
        MoneyMatch scoreboardBalance = findMoneyOnSidebar(client);
        double currentBalance = scoreboardBalance == null ? lastKnownBalance : scoreboardBalance.amount();
        // Prefer the live sidebar balance; only estimate from the payment when the scoreboard is not readable yet.
        double projectedBalance = currentBalance > 0D
                ? currentBalance
                : (lastKnownBalance > 0D ? lastKnownBalance + payment.amount() : payment.amount());
        Tier tier = Tier.fromAmount(projectedBalance);

        activeAlert = new PaymentAlert(payment.sender(), payment.visibleAmount(), projectedBalance, tier);
        alertEndsAt = now + ALERT_DURATION_MS;
        lastKnownBalance = Math.max(currentBalance, projectedBalance);
    }

    private static PaymentMatch parsePayment(String message) {
        for (Pattern pattern : PAYMENT_PATTERNS) {
            Matcher matcher = pattern.matcher(message);
            if (!matcher.find()) {
                continue;
            }
            String sender = matcher.group("sender");
            String amountText = matcher.group("amount").trim();
            Double amount = parseAmount(amountText);
            if (amount == null || amount <= 0D) {
                continue;
            }
            return new PaymentMatch(sender, amountText.startsWith("$") ? amountText : "$" + amountText, amount);
        }
        return null;
    }

    private static Double parseAmount(String text) {
        Matcher matcher = AMOUNT_VALUE_PATTERN.matcher(text.replace(" ", ""));
        if (!matcher.find()) {
            return null;
        }
        try {
            BigDecimal base = new BigDecimal(matcher.group(1).replace(",", ""));
            String suffix = matcher.group(2) == null ? "" : matcher.group(2).toLowerCase(Locale.ROOT);
            BigDecimal multiplier = switch (suffix) {
                case "k" -> BigDecimal.valueOf(1_000L);
                case "m" -> BigDecimal.valueOf(1_000_000L);
                case "b" -> BigDecimal.valueOf(1_000_000_000L);
                default -> BigDecimal.ONE;
            };
            return base.multiply(multiplier).doubleValue();
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static MoneyMatch findMoneyOnSidebar(Minecraft client) {
        if (client.level == null) {
            return null;
        }
        Scoreboard scoreboard = client.level.getScoreboard();
        Objective sidebar = scoreboard.getDisplayObjective(DisplaySlot.SIDEBAR);
        if (sidebar == null) {
            return null;
        }

        Collection<PlayerScoreEntry> rows = scoreboard.listPlayerScores(sidebar);
        for (PlayerScoreEntry row : rows) {
            if (row.isHidden()) {
                continue;
            }

            MoneyMatch match = parseBalanceCandidate(row.owner());
            if (match != null) return match;

            match = parseBalanceCandidate(row.ownerName().getString());
            if (match != null) return match;

            if (row.display() != null) {
                match = parseBalanceCandidate(row.display().getString());
                if (match != null) return match;
            }

            PlayerTeam team = scoreboard.getPlayersTeam(row.owner());
            if (team != null) {
                String decorated = team.getPlayerPrefix().getString()
                        + row.ownerName().getString()
                        + team.getPlayerSuffix().getString();
                match = parseBalanceCandidate(decorated);
                if (match != null) return match;
            }
        }
        return null;
    }

    private static MoneyMatch parseBalanceCandidate(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        Matcher matcher = MONEY_PATTERN.matcher(text.replaceAll("(?i)§[0-9A-FK-OR]", ""));
        if (!matcher.find()) {
            return null;
        }
        Double amount = parseAmount(matcher.group());
        return amount == null ? null : new MoneyMatch(amount, matcher.group());
    }

    private static void renderHud(GuiGraphicsExtractor graphics) {
        if (!enabled || activeAlert == null) {
            return;
        }

        long now = System.currentTimeMillis();
        long remaining = alertEndsAt - now;
        if (remaining <= 0L) {
            activeAlert = null;
            return;
        }

        Minecraft client = Minecraft.getInstance();
        if (client.player == null) {
            return;
        }

        int width = graphics.guiWidth();
        int height = graphics.guiHeight();
        int centerX = width / 2;
        double fade = remaining < 550L ? Math.max(0D, remaining / 550D) : 1D;
        int alpha = (int) (238D * fade);
        int panel = withAlpha(0x101A2B, alpha);
        int panelInner = withAlpha(0x17243A, alpha);
        int gold = withAlpha(0xFFC94A, alpha);
        int mint = withAlpha(0x62FFC2, alpha);
        int white = withAlpha(0xFFFFFF, alpha);
        int soft = withAlpha(0xBFCDE0, alpha);
        float pulse = (float) (0.5D + 0.5D * Math.sin(now / 170D));
        int pulseGold = withAlpha(0xFFC94A, (int) (100D + 130D * pulse) * alpha / 238);

        switch (activeAlert.tier()) {
            case BASIC -> renderBasic(graphics, width, panel, panelInner, soft, alpha);
            case LOW -> renderLow(graphics, width, panel, panelInner, gold, mint, white, soft, pulseGold);
            case MIDDLE -> renderMiddle(graphics, width, centerX, panel, panelInner, gold, mint, white, soft, pulseGold);
            case FULL -> renderFull(graphics, width, height, centerX, panel, panelInner, gold, mint, white, soft, pulseGold, alpha);
        }

        // Keep balance and sender visible on every tier.
        String amountLine = activeAlert.visibleAmount();
        String senderLine = "FROM  " + activeAlert.sender();
        if (activeAlert.tier() == Tier.BASIC) {
            int panelWidth = Math.min(300, width - 24);
            int center = width - panelWidth / 2 - 18;
            graphics.centeredText(client.font, "PAYMENT ALERT", center, 35, white);
            graphics.centeredText(client.font, amountLine + "  •  " + activeAlert.sender(), center, 53, soft);
        } else if (activeAlert.tier() == Tier.LOW) {
            int panelWidth = Math.min(360, width - 24);
            int center = width - panelWidth / 2 - 18;
            graphics.centeredText(client.font, "PAYMENT RECEIVED", center, 43, white);
            graphics.centeredText(client.font, amountLine, center, 64, mint);
            graphics.centeredText(client.font, senderLine, center, 84, soft);
        } else if (activeAlert.tier() == Tier.MIDDLE) {
            graphics.centeredText(client.font, "DONUT AMP  /  PAYMENT RECEIVED", centerX, 68, white);
            graphics.centeredText(client.font, amountLine, centerX, 101, mint);
            graphics.centeredText(client.font, senderLine, centerX, 132, soft);
            graphics.centeredText(client.font, "MIDDLE CUTSCENE  •  BALANCE " + formatBalance(activeAlert.projectedBalance()), centerX, 158, gold);
        } else {
            graphics.centeredText(client.font, "DONUT AMP 3.0  •  INCOMING PAYMENT", centerX, height / 2 - 77, white);
            graphics.centeredText(client.font, amountLine, centerX, height / 2 - 30, mint);
            graphics.centeredText(client.font, senderLine, centerX, height / 2 + 14, soft);
            graphics.centeredText(client.font, "FULL SCREEN  •  BALANCE " + formatBalance(activeAlert.projectedBalance()), centerX, height / 2 + 53, gold);
        }
    }

    // Payments below $1m still get a compact alert, but no money-tier cutscene.
    private static void renderBasic(GuiGraphicsExtractor graphics, int width, int panel, int inner,
                                    int soft, int alpha) {
        int panelWidth = Math.min(300, width - 24);
        int left = width - panelWidth - 18;
        int top = 20;
        graphics.fill(left, top, left + panelWidth, top + 66, panel);
        graphics.fill(left + 4, top + 4, left + panelWidth - 4, top + 62, inner);
        graphics.fill(left + 4, top + 4, left + 7, top + 62, withAlpha(0x8D9AAF, alpha));
        graphics.fill(left + 16, top + 55, left + panelWidth - 16, top + 57, soft);
    }

    private static void renderLow(GuiGraphicsExtractor graphics, int width, int panel, int inner,
                                  int gold, int mint, int white, int soft, int pulseGold) {
        int panelWidth = Math.min(360, width - 24);
        int left = width - panelWidth - 18;
        int top = 26;
        graphics.fill(left - 2, top - 2, left + panelWidth + 2, top + 86, pulseGold);
        graphics.fill(left, top, left + panelWidth, top + 82, panel);
        graphics.fill(left + 4, top + 4, left + panelWidth - 4, top + 78, inner);
        graphics.fill(left + 4, top + 4, left + 8, top + 78, gold);
        graphics.fill(left + 16, top + 68, left + panelWidth - 16, top + 70, soft);
    }

    private static void renderMiddle(GuiGraphicsExtractor graphics, int width, int centerX, int panel, int inner,
                                     int gold, int mint, int white, int soft, int pulseGold) {
        int panelWidth = Math.min(520, width - 32);
        int left = centerX - panelWidth / 2;
        int top = 44;
        graphics.fill(left - 3, top - 3, left + panelWidth + 3, top + 126, pulseGold);
        graphics.fill(left, top, left + panelWidth, top + 120, panel);
        graphics.fill(left + 5, top + 5, left + panelWidth - 5, top + 115, inner);
        graphics.fill(left + 5, top + 5, left + panelWidth - 5, top + 9, gold);
        graphics.fill(left + 22, top + 99, left + panelWidth - 22, top + 101, soft);
        graphics.fill(left + 22, top + 15, left + 25, top + 96, mint);
    }

    private static void renderFull(GuiGraphicsExtractor graphics, int width, int height, int centerX,
                                   int panel, int inner, int gold, int mint, int white, int soft,
                                   int pulseGold, int alpha) {
        graphics.fill(0, 0, width, height, withAlpha(0x070D18, alpha * 192 / 238));
        int panelWidth = Math.min(680, width - 36);
        int panelHeight = 210;
        int left = centerX - panelWidth / 2;
        int top = height / 2 - panelHeight / 2;
        graphics.fill(0, height / 2 - 2, width, height / 2 + 2, withAlpha(0xFFC94A, 90));
        graphics.fill(left - 4, top - 4, left + panelWidth + 4, top + panelHeight + 4, pulseGold);
        graphics.fill(left, top, left + panelWidth, top + panelHeight, panel);
        graphics.fill(left + 6, top + 6, left + panelWidth - 6, top + panelHeight - 6, inner);
        graphics.fill(left + 6, top + 6, left + panelWidth - 6, top + 11, gold);
        graphics.fill(left + 34, top + 163, left + panelWidth - 34, top + 166, soft);
        graphics.fill(left + 20, top + 20, left + 24, top + panelHeight - 20, mint);
        graphics.fill(left + panelWidth - 24, top + 20, left + panelWidth - 20, top + panelHeight - 20, mint);
    }

    private static int withAlpha(int rgb, int alpha) {
        return ((Math.max(0, Math.min(255, alpha)) & 0xFF) << 24) | (rgb & 0x00FFFFFF);
    }

    private static String formatBalance(double amount) {
        if (amount >= 1_000_000_000D) return String.format(Locale.US, "$%.2fB", amount / 1_000_000_000D);
        if (amount >= 1_000_000D) return String.format(Locale.US, "$%.2fM", amount / 1_000_000D);
        if (amount >= 1_000D) return String.format(Locale.US, "$%.1fK", amount / 1_000D);
        return String.format(Locale.US, "$%,.0f", amount);
    }

    private record PaymentMatch(String sender, String visibleAmount, double amount) {}
    private record PaymentAlert(String sender, String visibleAmount, double projectedBalance, Tier tier) {}
    private record MoneyMatch(double amount, String visibleText) {}

    private enum Tier {
        BASIC, LOW, MIDDLE, FULL;

        private static Tier fromAmount(double amount) {
            if (amount >= 90_000_000D) return FULL;
            if (amount >= 30_000_000D) return MIDDLE;
            if (amount >= 1_000_000D) return LOW;
            return BASIC;
        }
    }
}
