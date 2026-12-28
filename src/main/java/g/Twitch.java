package g;

import java.io.*;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import net.minecraft.client.Minecraft;

/** Read-only anonymous Twitch chat. No password or token needed. */
public class Twitch {
    private static volatile Socket socket;
    public static volatile String status = "not connected";

    public static void connect(String channel) {
        String ch = channel.trim().toLowerCase().replace("#", "");
        if (!ch.matches("\\w{3,25}")) { status = "bad username"; return; }
        try { if (socket != null) socket.close(); } catch (IOException ignored) {}
        Thread t = new Thread(() -> {
            try (Socket s = new Socket("irc.chat.twitch.tv", 6667)) {
                socket = s;
                var in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                var out = new PrintWriter(new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8), true);
                out.print("NICK justinfan48213\r\nJOIN #" + ch + "\r\n");
                out.flush();
                status = "connected to " + ch;
                String line;
                while ((line = in.readLine()) != null) {
                    if (line.startsWith("PING")) { out.print("PONG :tmi.twitch.tv\r\n"); out.flush(); continue; }
                    int p = line.indexOf(" PRIVMSG #"), bang = line.indexOf('!');
                    if (p < 0 || bang < 1) continue;
                    int colon = line.indexOf(" :", p);
                    if (colon < 0) continue;
                    String user = line.substring(1, bang), msg = line.substring(colon + 2).trim();
                    Minecraft.getInstance().execute(() -> Mod.chat(user, msg));
                }
                if (socket == s) status = "disconnected, press Connect";
            } catch (IOException e) {
                status = "connection lost, press Connect";
            }
        });
        t.setDaemon(true);
        t.start();
    }
}
