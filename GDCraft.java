package gdcraft;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.server.MinecraftServer;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;

public class GDCraft implements ModInitializer {
    private static final int BASE_Y = 100;

    record Obj(int x, int y, char kind) {}

    private final Queue<String> inbox = new ConcurrentLinkedQueue<>();
    private final List<Obj> incoming = new ArrayList<>();
    private List<Obj> level = new ArrayList<>();
    private final Set<String> placed = new HashSet<>();
    private final Set<Long> solids = new HashSet<>();
    private MinecraftServer current;
    private boolean ready, dead;
    private int next, floorX;

    @Override
    public void onInitialize() {
        Thread t = new Thread(this::listen, "gdcraft-udp");
        t.setDaemon(true);
        t.start();
        ServerTickEvents.END_SERVER_TICK.register(this::tick);
    }

    private void listen() {
        try (DatagramSocket socket = new DatagramSocket(25599, InetAddress.getByName("127.0.0.1"))) {
            socket.setReceiveBufferSize(4 << 20);
            byte[] buf = new byte[65535];
            while (true) {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                socket.receive(p);
                inbox.add(new String(p.getData(), 0, p.getLength(), StandardCharsets.US_ASCII));
            }
        } catch (Exception e) {
            System.err.println("[GDCraft] " + e);
        }
    }

    private void run(String command) {
        current.getCommands().performPrefixedCommand(
                current.createCommandSourceStack().withSuppressedOutput(), command);
    }

    private void tick(MinecraftServer server) {
        if (server != current) {
            current = server;
            ready = false;
            level = new ArrayList<>();
            placed.clear();
        }
        if (server.getPlayerList().getPlayers().isEmpty()) return;

        String player = null;
        String msg;
        while ((msg = inbox.poll()) != null) {
            if (msg.equals("S")) incoming.clear();
            else if (msg.startsWith("O ")) read(msg);
            else if (msg.equals("E")) load();
            else if (msg.startsWith("P ")) player = msg;
        }
        if (player != null) move(player);
    }

    private void read(String msg) {
        String[] parts = msg.substring(2).split(" ");
        for (String part : parts) {
            String[] v = part.split(",");
            int x = Math.floorDiv(Integer.parseInt(v[0]), 30);
            int y = BASE_Y + Math.floorDiv(Integer.parseInt(v[1]) - 90, 30);
            if (y >= BASE_Y && y < 300) incoming.add(new Obj(x, y, v[2].charAt(0)));
        }
    }

    private void load() {
        incoming.sort(Comparator.comparingInt(Obj::x).thenComparingInt(Obj::y));
        if (ready && sameLevel()) return; // restart: keep what is already built
        if (!ready) setup();
        for (String pos : placed) {
            loadChunk(Integer.parseInt(pos.split(" ")[0]));
            run("setblock " + pos + " air");
        }
        placed.clear();
        run("kill @e[tag=gdspike]");
        run("forceload remove all");
        level = new ArrayList<>(incoming);
        next = 0;
        floorX = -20;

        solids.clear();
        for (Obj o : level) if (o.kind() == 's') solids.add(cell(o.x(), o.y()));

        // keep the whole level loaded, so nothing is lost when the camera jumps back
        int end = level.isEmpty() ? 100 : level.get(level.size() - 1).x() + 64;
        for (int x = -32; x < end; x += 2048) {
            run("forceload add " + x + " 0 " + Math.min(x + 2047, end) + " 0");
        }
    }

    /** Move triggers shift some objects between attempts, so compare loosely. */
    private boolean sameLevel() {
        Set<Obj> old = new HashSet<>(level);
        long matches = incoming.stream().filter(old::contains).count();
        return !incoming.isEmpty() && matches > incoming.size() * 0.7;
    }

    private static long cell(int x, int y) {
        return ((long) x << 32) | y;
    }

    private void loadChunk(int x) {
        current.overworld().getChunk(x >> 4, 0);
    }

    private void setup() {
        ready = true;
        run("kill @e[tag=gdbot]");
        run("gamemode spectator @a");
        run("time set noon");
        run("tp @a 4 103 12 180 0");
        run("summon block_display 0 100 0 {Tags:[\"gdbot\",\"gdcube\"],teleport_duration:2,"
                + "block_state:{Name:\"minecraft:gold_block\"}}");
        run("summon block_display 4 103 12 {Tags:[\"gdbot\",\"gdcam\"],teleport_duration:2,Rotation:[180f,0f]}");
        run("spectate @e[tag=gdcam,limit=1] @a[limit=1]");
    }

    private void move(String msg) {
        if (!ready) return;
        String[] v = msg.split(" ");
        double x = Double.parseDouble(v[1]) / 30.0;
        double y = BASE_Y + (Double.parseDouble(v[2]) - 90) / 30.0;
        boolean isDead = v[3].equals("1");

        run(String.format(Locale.ROOT, "tp @e[tag=gdcube] %.3f %.3f 0", x - 0.5, y - 0.5));
        double camY = Math.max(BASE_Y + 3, y);
        run(String.format(Locale.ROOT, "tp @e[tag=gdcam] %.3f %.3f 12 180 0", x + 4, camY));
        if (isDead != dead) {
            dead = isDead;
            run("data merge entity @e[tag=gdcube,limit=1] {block_state:{Name:\"minecraft:"
                    + (dead ? "redstone_block" : "gold_block") + "\"}}");
        }
        build((int) x + 40);
    }

    /** Builds only what is close to the player, so chunks are already loaded. */
    private void build(int untilX) {
        int budget = 200;
        while (floorX < untilX && budget-- > 0) {
            place(floorX++, BASE_Y - 1, "blue_concrete");
        }
        while (next < level.size() && level.get(next).x() < untilX && budget-- > 0) {
            Obj o = level.get(next++);
            loadChunk(o.x());
            if (o.kind() == 'h') {
                boolean hanging = solids.contains(cell(o.x(), o.y() + 1))
                        && !solids.contains(cell(o.x(), o.y() - 1));
                run("summon block_display " + o.x() + " " + o.y() + " 0 {Tags:[\"gdspike\"],"
                        + "block_state:{Name:\"minecraft:pointed_dripstone\","
                        + "Properties:{vertical_direction:\"" + (hanging ? "down" : "up") + "\",thickness:\"tip\"}}}");
            } else {
                place(o.x(), o.y(), switch (o.kind()) {
                    case 'p' -> "slime_block";
                    case 'r' -> "glowstone";
                    case 'g' -> "purple_stained_glass";
                    default -> "black_concrete";
                });
            }
        }
    }

    private void place(int x, int y, String block) {
        loadChunk(x);
        String pos = x + " " + y + " 0";
        run("setblock " + pos + " " + block);
        placed.add(pos);
    }
}
