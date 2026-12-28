package g;

import com.mojang.blaze3d.platform.InputConstants;
import java.util.*;
import java.util.regex.*;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundEvent;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.minecraft.ChatFormatting;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.resources.Identifier;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;

public class Mod implements ClientModInitializer {
    // Anchored at the start, so a player typing "x paid you" in chat doesn't count.
    static final Pattern PAID = Pattern.compile("^(\\.?\\w{3,16}) paid you \\$\\s?([\\d,]+(?:\\.\\d+)?)\\s?([KMBT]?)", Pattern.CASE_INSENSITIVE);

    static final Map<String, String> entries = new LinkedHashMap<>(); // twitch user -> ign
    static final Map<String, Integer> guesses = new LinkedHashMap<>();
    static final Map<String, Double> bids = new LinkedHashMap<>();
    static final Deque<String> payouts = new ArrayDeque<>();
    static final List<String> winners = new ArrayList<>();
    static boolean open;
    static String game = "", word = "", prize = "1M", banner = "", sub = "";
    static int count = 1, secret;
    static long bannerAt, spinAt, auctionEnd;
    record Alert(String title, String text, double amount, int tier) {}
    static final Deque<Alert> alerts = new ArrayDeque<>();
    static Alert current;
    static List<String> wheel = new ArrayList<>();
    static final Random random = new java.security.SecureRandom();

    @Override
    public void onInitializeClient() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, ctx) -> dispatcher.register(
            ClientCommands.literal("test").then(ClientCommands.literal("dono")
                .then(ClientCommands.argument("amount", StringArgumentType.word()).executes(c -> {
                    String a = StringArgumentType.getString(c, "amount");
                    if (!a.matches("\\d{1,6}(\\.\\d+)?[kKmMbBtT]?")) {
                        c.getSource().sendError(Component.literal("Use an amount like 500, 100k or 2.5m"));
                        return 0;
                    }
                    String unit = a.substring(a.length() - 1).matches("\\d") ? "" : a.substring(a.length() - 1);
                    alert("TestViewer", parse(a.substring(0, a.length() - unit.length()), unit));
                    return 1;
                })))));
        KeyMapping key = KeyMappingHelper.registerKeyMapping(new KeyMapping("Giveaway menu",
                InputConstants.KEY_RSHIFT, KeyMapping.Category.MISC));
        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            while (key.consumeClick()) mc.gui.setScreen(new Menu());
            if (auctionEnd > 0 && System.currentTimeMillis() >= auctionEnd) endAuction();
        });
        ClientReceiveMessageEvents.GAME.register((message, overlay) -> {
            if (overlay) return;
            Matcher m = PAID.matcher(ChatFormatting.stripFormatting(message.getString()));
            if (m.find()) {
                dono(m.group(1), parse(m.group(2), m.group(3)));
            }
        });
        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("streamgiveaway", "hud"), (g, delta) -> hud(g));
    }

    static String money(double v) {
        String[] s = {"", "K", "M", "B", "T"};
        int i = 0;
        while (v >= 1000 && i < 4) { v /= 1000; i++; }
        return java.math.BigDecimal.valueOf(v).setScale(2, java.math.RoundingMode.DOWN)
                .stripTrailingZeros().toPlainString() + s[i];
    }

    static double parse(String number, String unit) {
        double mult = switch (unit.toUpperCase()) {
            case "K" -> 1e3; case "M" -> 1e6; case "B" -> 1e9; case "T" -> 1e12; default -> 1;
        };
        return Double.parseDouble(number.replace(",", "")) * mult;
    }

    static void show(String title, String text) {
        alerts.add(new Alert(title, text, 0, 2));
    }

    static int tier(double v) { return v >= 1e12 ? 8 : v >= 1e11 ? 7 : v >= 1e10 ? 6 : v >= 1e9 ? 5 : v >= 1e7 ? 4 : v >= 1e6 ? 3 : v >= 1e5 ? 2 : 1; }

    /** Milestone reached, in billions: 1-9, 10-90 or 100-900. */
    static int billions(double v) {
        double unit = 1e9;
        while (v >= unit * 10 && unit < 1e11) unit *= 10;
        return (int) (v / unit) * (int) (unit / 1e9);
    }

    /** 0 for 1B up to 26 for 900B, then 27 for 1T. */
    static int level(double v) {
        if (v >= 1e12) return 27;
        int b = billions(v), mag = 0;
        while (b >= 10) { b /= 10; mag++; }
        return mag * 9 + b - 1;
    }

    /** Visual only: never counts as a bid or queues a payment. */
    static void alert(String ign, double amount) {
        String[] titles = {"DONO!", "BIG DONO!", "HUGE DONO!!", "LEGENDARY DONO!!!"};
        int t = tier(amount);
        String title = t < 5 ? titles[t - 1] : t == 8 ? "1 TRILLION DONO" : billions(amount) + " BILLION DONO";
        alerts.add(new Alert(title, ign, amount, t));
    }

    static void play(SoundEvent sound, float pitch) {
        Minecraft.getInstance().getSoundManager().play(SimpleSoundInstance.forUI(sound, pitch));
    }

    static void dono(String ign, double amount) {
        if (auctionEnd > 0) {
            double top = bids.values().stream().mapToDouble(d -> d).max().orElse(0);
            double total = bids.merge(ign, amount, Double::sum);
            if (total > top) {
                auctionEnd = Math.max(auctionEnd, System.currentTimeMillis() + 10_000);
                alerts.add(new Alert("NEW TOP BID", ign, total, tier(total)));
                return;
            }
        }
        alert(ign, amount);
    }

    static List<Map.Entry<String, Double>> ranked() {
        return bids.entrySet().stream().sorted((a, b) -> Double.compare(b.getValue(), a.getValue())).toList();
    }

    static void endAuction() {
        auctionEnd = 0;
        var r = ranked();
        if (r.isEmpty()) { show("AUCTION OVER", "no bids"); return; }
        // Everyone except the winner gets a refund queued.
        for (var e : r.subList(1, r.size())) payouts.add("/pay " + e.getKey() + " " + money(e.getValue()));
        show("SOLD!", r.get(0).getKey() + " for $" + money(r.get(0).getValue()));
        bids.clear();
    }

    static void chat(String user, String msg) {
        String[] p = msg.split("\\s+");
        if (p.length == 2 && p[0].equalsIgnoreCase("!join") && open) {
            String ign = p[1];
            if (ign.matches("\\.?\\w{3,16}") && entries.values().stream().noneMatch(ign::equalsIgnoreCase))
                entries.putIfAbsent(user, ign);
        }
        if (!entries.containsKey(user)) return;
        if (game.equals("guess") && p.length == 2 && p[0].equalsIgnoreCase("!guess") && p[1].matches("\\d{1,3}"))
            guesses.putIfAbsent(user, Integer.parseInt(p[1]));
        if (game.equals("race") && msg.equalsIgnoreCase(word) && !winners.contains(entries.get(user))) {
            winners.add(entries.get(user));
            if (winners.size() >= Math.min(count, entries.size())) finish();
        }
    }

    static void start(String type) {
        if (entries.isEmpty()) { show("NO ENTRIES", "viewers type !join (ign)"); return; }
        if (!game.isEmpty() || spinAt > 0) return;
        open = false; winners.clear(); guesses.clear(); game = type;
        if (type.equals("wheel")) {
            List<String> pool = new ArrayList<>(entries.values());
            Collections.shuffle(pool, random);
            winners.addAll(pool.subList(0, Math.min(count, pool.size())));
            wheel = new ArrayList<>(pool.subList(0, Math.min(24, pool.size())));
            Collections.shuffle(wheel, random);
            spinAt = System.currentTimeMillis();
            Minecraft.getInstance().gui.setScreen(null);
        } else if (type.equals("guess")) {
            secret = 1 + random.nextInt(100);
            show("GUESS 1-100", "type !guess (number), then streamer presses Draw");
        } else {
            word = "go" + (1000 + random.nextInt(9000));
            show("REACTION RACE", "first to type " + word + " wins");
        }
    }

    static void drawGuess() {
        if (!game.equals("guess") || guesses.isEmpty()) return;
        guesses.entrySet().stream().sorted(Comparator.comparingInt(e -> Math.abs(e.getValue() - secret)))
                .limit(count).forEach(e -> winners.add(entries.get(e.getKey())));
        finish();
    }

    static void finish() {
        for (String w : winners) payouts.add("/pay " + w + " " + prize);
        show("WINNERS  $" + prize + " each", String.join(", ", winners));
        game = "";
    }

    static void reset() {
        entries.clear(); guesses.clear(); winners.clear(); game = ""; spinAt = 0; open = false;
    }

    /** 1B+: blackout, turning gold rays, shockwaves and a title that slams down. */
    static void billion(GuiGraphicsExtractor g, long age) {
        var font = Minecraft.getInstance().font;
        int w = g.guiWidth(), h = g.guiHeight(), tier = current.tier(), level = level(current.amount());
        int theme = java.awt.Color.HSBtoRGB(0.13f + level * 0.137f, 0.85f, 1f) & 0xFFFFFF;
        g.fill(0, 0, w, h, (int) (190 * Math.min(1, age / 600.0)) << 24);
        for (int i = 0; i < 12 + level / 2; i++) { // sun rays
            g.pose().pushMatrix();
            g.pose().translate(w / 2f, h / 2f);
            g.pose().rotate(i * (float) (Math.PI * 2) / (12 + level / 2) + age / (1500f - level * 35));
            for (int step = 0; step < 24; step++)
                g.fill(step * w / 32, -step, (step + 1) * w / 32, step, tier == 8
                        ? java.awt.Color.HSBtoRGB(i / 16f + age / 2000f, 1f, 1f) & 0x60FFFFFF
                        : 0x40000000 | theme);
            g.pose().popMatrix();
        }
        for (int ring = 0; ring < 4; ring++) { // shockwaves
            long a = (age + ring * 400L) % 1600;
            for (int i = 0; i < 90; i++) {
                int x = w / 2 + (int) (Math.cos(i * Math.PI / 45) * a * w / 2000);
                int y = h / 2 + (int) (Math.sin(i * Math.PI / 45) * a * w / 2000);
                g.fill(x, y, x + 3, y + 3, 0xFF000000 | theme);
            }
        }
        for (int i = 0; i < 50 + level * 6; i++) { // falling gold bars
            int x = (i * 113 + 7) % w;
            int y = (int) ((age * (0.1 + (i % 5) * 0.03) + i * 71) % (h + 20)) - 10;
            g.fill(x, y, x + 14, y + 7, 0xFFB8860B);
            g.fill(x + 2, y + 1, x + 12, y + 4, 0xFFFFDF4D);
        }
        if (tier >= 6) for (int i = 0; i < 12; i++) { // 10B: meteors with fire trails
            long a = (age + i * 260L) % 1800;
            int mx = (int) ((i * 149L) % w + a * w / 4000), my = (int) (a * h / 1500) - 20;
            for (int k = 8; k >= 0; k--)
                g.fill(mx - k * 4, my - k * 6, mx - k * 4 + 9 - k, my - k * 6 + 9 - k, k == 0 ? 0xFFFFFFFF : 0xFFFF0000 | (200 - k * 22) << 8);
        }
        if (tier >= 7 && age % 900 < 220) { // 100B: lightning strikes
            for (int bolt = 0; bolt < 3; bolt++) {
                int lx = (int) ((age / 900 * 211 + bolt * 307) % w);
                for (int ly = 0; ly < h; ly += 12) {
                    lx += (int) (Math.sin(ly * 7.3 + bolt + age / 900) * 14);
                    g.fill(lx, ly, lx + 4, ly + 13, 0xFFCCF6FF);
                }
            }
        }
        if (tier == 8) { // 1T: fireworks everywhere and a giant crown
            for (int b = 0; b < 40; b++) {
                long a = age - b * 250L;
                if (a < 0 || a > 1000) continue;
                int cx = (b * 173 + 40) % w, cy = (b * 89 + 30) % h;
                int color = java.awt.Color.HSBtoRGB(b * 0.17f, 0.9f, 1f);
                for (int i = 0; i < 30; i++) {
                    int x = cx + (int) (Math.cos(i * Math.PI / 15) * a / 11);
                    int y = cy + (int) (Math.sin(i * Math.PI / 15) * a / 11);
                    g.fill(x, y, x + 3, y + 3, color);
                }
            }
            int cx = w / 2, base = h / 2 - 55 + (int) (Math.sin(age / 250.0) * 4);
            for (int dx = -40; dx <= 40; dx++) { // three-point crown
                int peak = 14 + Math.abs(Math.abs(dx) - 20);
                if (Math.abs(dx) > 30) peak = 14 + (Math.abs(dx) - 30) * 2 + 10;
                g.fill(cx + dx, base - peak, cx + dx + 1, base, 0xFFFFD700);
            }
            for (int j = -1; j <= 1; j++) g.fill(cx + j * 22 - 3, base - 10, cx + j * 22 + 3, base - 4, 0xFFFF2255);
        }
        // Orbiting gems: 2B has two, 500B has five, and so on
        int gems = tier == 8 ? 10 : (level % 9) + 1;
        for (int i = 0; i < gems; i++) {
            double a = age / 500.0 + i * Math.PI * 2 / gems;
            int gx = w / 2 + (int) (Math.cos(a) * w * 0.4), gy = h / 2 + (int) (Math.sin(a) * h * 0.38);
            for (int d = -8; d <= 8; d++)
                g.fill(gx - (8 - Math.abs(d)), gy + d, gx + (8 - Math.abs(d)) + 1, gy + d + 1, 0xFF000000 | theme);
        }
        float big = Math.min(4f, w / 130f);
        float slam = big + (float) Math.max(0, 1 - age / 350.0) * 10;
        int shake = age > 350 && age < 1600 ? (int) (Math.sin(age / 12.0) * 6 * (1600 - age) / 1250) : 0;
        g.pose().pushMatrix();
        g.pose().translate(w / 2f + shake, h / 2f - 30 + shake);
        g.pose().scale(slam, slam);
        g.centeredText(font, current.title(), 0, -4, age / 150 % 2 == 0 ? 0xFFFFD700 : 0xFFFFFFFF);
        g.pose().popMatrix();
        g.pose().pushMatrix();
        g.pose().translate(w / 2f, h / 2f + 14);
        g.pose().scale(2, 2);
        g.centeredText(font, current.text(), 0, 0, 0xFFFFFFFF);
        g.centeredText(font, "$" + money(current.amount() * Math.min(1, age / 3000.0)), 0, 12, 0xFF55FF55);
        g.pose().popMatrix();
        if (age < 500) g.fill(0, 0, w, h, (int) (255 * (1 - age / 500.0)) << 24 | 0xFFFFFF);
    }

    static void hud(GuiGraphicsExtractor g) {
        var font = Minecraft.getInstance().font;
        int w = g.guiWidth(), h = g.guiHeight();
        long now = System.currentTimeMillis();
        if (open) g.text(font, "Type !join (ign)  -  " + entries.size() + " entered", 6, 6, 0xFF55FF55);
        if (auctionEnd > 0) {
            g.text(font, "AUCTION " + Math.max(0, (auctionEnd - now) / 1000) + "s", 6, 20, 0xFFFFAA00);
            var r = ranked();
            for (int i = 0; i < Math.min(3, r.size()); i++)
                g.text(font, (i + 1) + ". " + r.get(i).getKey() + " $" + money(r.get(i).getValue()), 6, 32 + i * 11, 0xFFFFFFFF);
        }
        if (spinAt > 0) {
            double t = Math.min(1, (now - spinAt) / 6000.0);
            float slice = 360f / wheel.size();
            float target = 360 * 6 - (wheel.indexOf(winners.get(0)) + 0.5f) * slice;
            float angle = (float) (target * (1 - Math.pow(1 - t, 3)));
            int r = Math.min(w, h) / 3;
            g.pose().pushMatrix();
            g.pose().translate(w / 2f, h / 2f);
            for (int d = 0; d < 360; d += 2) {
                int i = Math.min(wheel.size() - 1, (int) (d / slice));
                g.pose().pushMatrix();
                g.pose().rotate((float) Math.toRadians(d + angle - 90));
                g.fill(0, -2, r, 2, java.awt.Color.HSBtoRGB(i * 0.618f, 0.7f, 0.8f));
                g.pose().popMatrix();
            }
            for (int i = 0; i < wheel.size(); i++) {
                double a = Math.toRadians((i + 0.5) * slice + angle - 90);
                g.centeredText(font, wheel.get(i), (int) (Math.cos(a) * r * 0.75), (int) (Math.sin(a) * r * 0.75), 0xFFFFFFFF);
            }
            g.centeredText(font, "▼", 0, -r - 10, 0xFFFFFF55);
            g.pose().popMatrix();
            if (now - spinAt > 7500) { spinAt = 0; finish(); }
        }
        long age = now - bannerAt;
        if (!alerts.isEmpty() && (current == null || age > (current.tier() >= 5 ? 10000 + (current.tier() - 5) * 2000 : 3000))) {
            current = alerts.poll();
            bannerAt = now;
            age = 0;
            play(switch (current.tier()) {
                case 1 -> SoundEvents.EXPERIENCE_ORB_PICKUP;
                case 2 -> SoundEvents.PLAYER_LEVELUP;
                case 3 -> SoundEvents.UI_TOAST_CHALLENGE_COMPLETE;
                case 4 -> SoundEvents.ENDER_DRAGON_DEATH;
                default -> SoundEvents.WITHER_SPAWN;
            }, 1f);
        }
        if (current == null) return;
        int t = current.tier();
        long length = t >= 5 ? 10000 + (t - 5) * 2000 : 3500 + t * 1000L;
        if (age > length) { current = null; return; }
        if (t >= 5) { billion(g, age); return; }

        // Coins rain down, more for bigger donos
        for (int i = 0; i < t * 40; i++) {
            int x = (i * 97 + 13) % w;
            int y = (int) ((age * (0.08 + (i % 7) * 0.015) + i * 53) % h);
            int half = 1 + (int) Math.abs(3 * Math.sin(age / 90.0 + i)); // spinning coin
            g.fill(x - half, y, x + half, y + 7, 0xFFFFC400);
            g.fill(x - half / 2, y + 2, x + half / 2 + 1, y + 5, 0xFFFFF080);
        }
        // Fireworks
        if (t >= 3) for (int b = 0; b < t * 2; b++) {
            long a = age - b * 450L;
            if (a < 0 || a > 900) continue;
            int cx = (b * 131 + 60) % w, cy = h / 6 + (b * 67) % (h / 2);
            double r = 70 * (1 - Math.pow(1 - a / 900.0, 2));
            int color = java.awt.Color.HSBtoRGB(b * 0.21f, 0.9f, 1f);
            for (int i = 0; i < 36; i++) {
                int x = cx + (int) (Math.cos(i * Math.PI / 18) * r);
                int y = cy + (int) (Math.sin(i * Math.PI / 18) * r + a * a / 40000.0);
                g.fill(x, y, x + 3, y + 3, color);
            }
        }
        // Flashing rainbow border and white flash for the biggest
        if (t == 4) {
            int c = java.awt.Color.HSBtoRGB(age / 400f, 1f, 1f);
            g.fill(0, 0, w, 5, c);
            g.fill(0, h - 5, w, h, c);
            g.fill(0, 0, 5, h, c);
            g.fill(w - 5, 0, w, h, c);
            if (age < 600) g.fill(0, 0, w, h, (int) (150 * (1 - age / 600.0)) << 24 | 0xFFFFFF);
        }
        // Banner bounces in, shakes on big ones, amount counts up
        double p = Math.min(1, age / 500.0) - 1;
        double bounce = 1 + 2.7 * p * p * p + 1.7 * p * p;
        int shake = t >= 3 && age < 1200 ? (int) (Math.sin(age / 15.0) * t) : 0;
        int y = (int) (-60 + 100 * bounce), x = w / 2 + shake;
        g.fill(x - 150, y - 10, x + 150, y + 40, 0xDD000000);
        g.fill(x - 150, y - 10, x + 150, y - 8, 0xFFFFD700);
        g.fill(x - 150, y + 38, x + 150, y + 40, 0xFFFFD700);
        float scale = 1.6f + t * 0.3f + 0.15f * (float) Math.sin(age / 100.0);
        g.pose().pushMatrix();
        g.pose().translate(x, y);
        g.pose().scale(scale, scale);
        g.centeredText(font, current.title(), 0, 0, java.awt.Color.HSBtoRGB(age / 1000f, 0.6f, 1f));
        g.pose().popMatrix();
        String line = current.amount() > 0
                ? current.text() + "  $" + money(current.amount() * Math.min(1, age / 1200.0))
                : current.text();
        g.centeredText(font, line, x, y + 26, 0xFFFFFFFF);
    }
}
