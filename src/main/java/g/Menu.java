package g;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

public class Menu extends Screen {
    static String user = "", seconds = "60";

    Menu() { super(Component.literal("Stream Giveaway")); }

    private EditBox box(int x, int y, int w, String value, java.util.function.Consumer<String> save) {
        EditBox b = new EditBox(font, x, y, w, 18, Component.empty());
        b.setValue(value);
        b.setResponder(save);
        return addRenderableWidget(b);
    }

    private void button(String label, int x, int y, int w, Runnable action) {
        addRenderableWidget(Button.builder(Component.literal(label), b -> action.run()).bounds(x, y, w, 20).build());
    }

    @Override
    protected void init() {
        int x = width / 2 - 150, y = 40;
        box(x + 80, y, 130, user, v -> user = v);
        button("Connect", x + 215, y - 1, 85, () -> Twitch.connect(user));
        box(x + 80, y + 24, 60, String.valueOf(Mod.count), v -> {
            if (v.matches("\\d{1,3}")) Mod.count = Math.max(1, Integer.parseInt(v));
        });
        box(x + 220, y + 24, 80, Mod.prize, v -> {
            if (v.matches("\\d+(\\.\\d+)?[kKmMbB]?")) Mod.prize = v;
        });
        button("Open / close entries", x, y + 48, 148, () -> Mod.open = !Mod.open);
        button("Clear entries", x + 152, y + 48, 148, Mod::reset);
        button("Wheel", x, y + 72, 73, () -> Mod.start("wheel"));
        button("Guess", x + 76, y + 72, 73, () -> Mod.start("guess"));
        button("Draw guess", x + 152, y + 72, 73, Mod::drawGuess);
        button("Race", x + 228, y + 72, 72, () -> Mod.start("race"));
        box(x + 80, y + 98, 60, seconds, v -> seconds = v);
        button("Start / end auction", x + 152, y + 97, 148, () -> {
            if (Mod.auctionEnd > 0) Mod.endAuction();
            else if (seconds.matches("\\d{1,4}")) {
                Mod.bids.clear();
                Mod.auctionEnd = System.currentTimeMillis() + Long.parseLong(seconds) * 1000;
            }
        });
        // Fills the chat box only. You press Enter yourself.
        button("Next payout", x, y + 122, 148, () -> {
            if (!Mod.payouts.isEmpty()) minecraft.gui.setScreen(new ChatScreen(Mod.payouts.poll(), false));
        });
        button("Test dono", x + 152, y + 122, 148, () -> Mod.alert("TestViewer", 1_000_000));
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mx, int my, float delta) {
        super.extractRenderState(g, mx, my, delta);
        int x = width / 2 - 150;
        g.centeredText(font, title, width / 2, 14, 0xFFFFFFFF);
        g.centeredText(font, Twitch.status, width / 2, 26, 0xFFAAAAAA);
        g.text(font, "Twitch user", x, 45, 0xFFFFFFFF);
        g.text(font, "Winners", x, 69, 0xFFFFFFFF);
        g.text(font, "$ each", x + 165, 69, 0xFFFFFFFF);
        g.text(font, "Auction secs", x, 143, 0xFFFFFFFF);
        g.text(font, "Entries: " + Mod.entries.size() + "   Payouts waiting: " + Mod.payouts.size(), x, 188, 0xFF55FF55);
    }

    @Override
    public boolean isPauseScreen() { return false; }
}
