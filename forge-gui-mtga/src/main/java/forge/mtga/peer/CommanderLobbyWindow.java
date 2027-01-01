package forge.mtga.peer;

import forge.gui.GuiBase;
import forge.mtga.art.ArtServer;
import forge.localinstance.properties.ForgeConstants;
import forge.model.FModel;
import forge.mtga.fd.DeckStore;
import forge.mtga.forge.CardDb;
import forge.mtga.forge.HeadlessGui;
import forge.mtga.net.MatchDoorServer;
import forge.mtga.draft.TableLink;

import javax.swing.*;
import javax.swing.table.DefaultTableCellRenderer;
import javax.swing.table.DefaultTableModel;
import java.awt.BorderLayout;
import java.awt.FlowLayout;
import java.awt.Toolkit;
import java.awt.datatransfer.StringSelection;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.awt.event.MouseEvent;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Callable;

/** Opt-in launcher dialog. Arena still owns the entire game interface. */
public final class CommanderLobbyWindow {
    private static final String DIRECT_LAN = "Direct LAN";
    private static final String INTERNET = "Internet relay";
    private final JFrame frame = new JFrame("MTGA Forge · Private Commander");
    private final JTextField name;
    private final JSpinner lobbyPort = new JSpinner(new SpinnerNumberModel(30710, 1024, 65535, 1));
    private final JSpinner gamePort = new JSpinner(new SpinnerNumberModel(30711, 1024, 65535, 1));
    private final JSpinner grace = new JSpinner(new SpinnerNumberModel(120, 1, 3600, 1));
    private final JComboBox<String> connection = new JComboBox<>(new String[]{"This computer", INTERNET, DIRECT_LAN, "Encrypted tunnel"});
    private final JLabel addressLabel = new JLabel("Host IPv4");
    private final JLabel lobbyPortLabel = new JLabel("Lobby port");
    private final JLabel gamePortLabel = new JLabel("Game port");
    private final JTextField hostAddress = new JTextField(13);
    private final DefaultTableModel rows = new DefaultTableModel(
            new String[]{"Slot", "Player", "Type", "Connection", "Commander deck", "Readiness"}, 0) {
        @Override public boolean isCellEditable(int row, int column) { return false; }
    };
    private final JTable seats = new JTable(rows) {
        @Override public String getToolTipText(MouseEvent event) {
            int row = rowAtPoint(event.getPoint());
            int column = columnAtPoint(event.getPoint());
            if (row < 0 || column < 0) return null;
            Object value = getValueAt(row, column);
            return value == null ? null : " " + value;
        }
    };
    private final JLabel status = new JLabel("Create a lobby for solo or multiplayer, or join with an invitation.");
    private final JButton create = new JButton("Create lobby");
    private final JButton join = new JButton("Join lobby");
    private final JButton configure = new JButton("Configure slot");
    private final JButton invite = new JButton("Show invitation");
    private final JButton gather = new JButton("Gather invited players");
    private final JButton deck = new JButton("Select deck");
    private final JButton ready = new JButton("Ready");
    private final JButton start = new JButton("Start match");
    private final JButton launch = new JButton("Launch Arena");
    private final JButton leave = new JButton("Close lobby");
    private final Path client;
    private final Path data;
    private final CardDb db;
    private final CommanderDecks decks;
    private final String fingerprint;
    private CommanderLobby host;
    private CommanderLobbyClient guest;
    private CommanderLobby.View view;
    private Process arena;
    private MatchDoorServer door;
    private ArtServer art;
    private int forwardedGamePort;
    private boolean busy;
    private boolean polling;
    private CommanderRelay relay;
    private TableLink.Ticket gathering;
    private CommanderRelay.Invite guestInvitation;
    private CommanderDecks.Choice preparedDeck;
    private String roomCode, gatheringStatus;
    private Instant gatheringSince;
    private Map<Integer, String> invited = Map.of();
    private Path arenaInterruption;
    private boolean guestReconnecting;
    private boolean interrupted;
    private java.util.concurrent.atomic.AtomicBoolean arenaCompleted;
    private Instant retryGuestAfter = Instant.EPOCH;

    public static void main(String[] args) throws Exception {
        Path client = Path.of(args[1]).toRealPath();
        Path data = Path.of(args[2]).toAbsolutePath();
        Path state = client.resolve("forge-patch/state.json");
        if (!Files.isRegularFile(state))
            throw new IOException("Prepare a separate MTGA Forge client before opening the Commander lobby");
        var patchState = CommanderLobby.JSON.fromJson(Files.readString(state).replaceFirst("^\uFEFF", ""), com.google.gson.JsonObject.class);
        var originalBuild = CommanderLobby.JSON.fromJson(patchState.get("fingerprint").getAsString(), com.google.gson.JsonObject.class);
        String core = originalBuild.get("coreSha256").getAsString();
        if (!core.matches("[0-9a-fA-F]{64}") || !patchState.getAsJsonObject("steps").getAsJsonObject("patch").get("ok").getAsBoolean())
            throw new IOException("Prepare a current patched MTGA Forge client before opening the Commander lobby");
        File database = CardDb.findDatabase(client.toFile());
        if (database == null || !database.isFile()) throw new IOException("Prepared client card database is missing");
        // Legacy development traces can contain private cards. The launcher keeps host warnings on stderr.
        System.setOut(new java.io.PrintStream(java.io.OutputStream.nullOutputStream()));
        GuiBase.setInterface(new HeadlessGui(new File(args[0])));
        FModel.initialize(null, null);
        String fingerprint = PeerGuest.fingerprint(database) + ":" + core.toLowerCase(java.util.Locale.ROOT);
        var db = new CardDb(database);
        SwingUtilities.invokeLater(() -> new CommanderLobbyWindow(client, data, db, fingerprint, args[3]).show());
    }

    private CommanderLobbyWindow(Path client, Path data, CardDb db, String fingerprint, String name) {
        this.client = client;
        this.data = data;
        this.db = db;
        this.fingerprint = fingerprint;
        this.name = new JTextField(name, 14);
        decks = new CommanderDecks(db);
    }

    private CommanderLobby.Cosmetics selectedCosmetics() {
        var profile = new forge.mtga.fd.ProfileApi(new forge.mtga.profile.FileProfileStore(data.toFile()),
                forge.mtga.profile.CosmeticCatalog.load(client.toFile()));
        return CommanderLobby.Cosmetics.from(profile.self());
    }

    private void show() {
        JPanel settings = new JPanel(new FlowLayout(FlowLayout.LEFT));
        settings.add(new JLabel("Player name")); settings.add(name);
        settings.add(connection);
        connection.addActionListener(e -> render(view));
        settings.add(addressLabel); settings.add(hostAddress);
        settings.add(lobbyPortLabel); settings.add(lobbyPort);
        settings.add(gamePortLabel); settings.add(gamePort);
        settings.add(new JLabel("Reconnect seconds")); settings.add(grace);
        JPanel actions = new JPanel(new FlowLayout(FlowLayout.LEFT));
        for (var button : new JButton[]{create, join, configure, gather, invite, deck, ready, start, launch, leave}) actions.add(button);
        JPanel footer = new JPanel(new BorderLayout());
        footer.add(actions, BorderLayout.NORTH);
        status.setBorder(BorderFactory.createEmptyBorder(5, 10, 10, 10));
        footer.add(status, BorderLayout.SOUTH);
        frame.add(settings, BorderLayout.NORTH);
        frame.add(new JScrollPane(seats), BorderLayout.CENTER);
        frame.add(footer, BorderLayout.SOUTH);
        seats.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        var renderer = new DefaultTableCellRenderer();
        renderer.putClientProperty("html.disable", true);
        seats.setDefaultRenderer(Object.class, renderer);
        seats.getColumnModel().getColumn(4).setPreferredWidth(420);
        create.addActionListener(e -> create());
        join.addActionListener(e -> join());
        configure.addActionListener(e -> configure());
        invite.addActionListener(e -> invitation());
        gather.addActionListener(e -> gather());
        deck.addActionListener(e -> selectDeck());
        ready.addActionListener(e -> {
            boolean value = !view.rows().get(guest.slot - 1).ready();
            work(() -> guest.ready(value), this::render);
        });
        start.addActionListener(e -> {
            if (relay != null && JOptionPane.showConfirmDialog(frame,
                    "The relay has a three-hour lifetime including lobby time. Estimated time remaining: "
                            + minutesRemaining() + " minutes. Start the match?", "Relay room lifetime",
                    JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) return;
            work(() -> { host.start(); return host.view(1); }, this::render);
        });
        launch.addActionListener(e -> {
            var setup = view.launch();
            int port = host != null ? host.gamePort() : relay != null ? relay.gamePort() : forwardedGamePort;
            var endpoint = host != null ? host.endpoint() : relay != null ? relayGuestEndpoint() : guest.endpoint();
            work(() -> { launch(setup, endpoint, port); return null; }, unused -> render(view));
        });
        leave.addActionListener(e -> leave());
        frame.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
        frame.addWindowListener(new WindowAdapter() {
            @Override public void windowClosing(WindowEvent e) {
                if (!busy && leave()) frame.dispose();
            }
        });
        Timer timer = new Timer(1000, e -> tick());
        frame.addWindowListener(new WindowAdapter() {
            @Override public void windowClosed(WindowEvent e) {
                timer.stop();
                if (art != null) art.close();
            }
        });
        timer.start();
        frame.setSize(1210, 370);
        frame.setLocationByPlatform(true);
        render(null);
        frame.setVisible(true);
    }

    private void create() {
        String who = name.getText();
        int lobby = (int) lobbyPort.getValue();
        int game = (int) gamePort.getValue();
        Duration timeout = Duration.ofSeconds((int) grace.getValue());
        boolean lan = directLan();
        boolean online = internet();
        String address = hostAddress.getText().strip();
        if (!online && lobby == game) { error("Use different lobby and game ports."); return; }
        work(() -> {
            if (online) CommanderRelay.coordinator();
            var transport = online ? CommanderTransport.relayListener() :
                    lan ? CommanderTransport.lanListener(address) : CommanderTransport.localListener();
            var cosmetics = selectedCosmetics();
            var room = new CommanderLobby(db, fingerprint, who, online ? 0 : lobby, online ? 0 : game, timeout, transport);
            room.setHostCosmetics(cosmetics);
            room.configure(2, CommanderLobby.Kind.AI);
            return room;
        }, room -> { host = room; forwardedGamePort = game; render(room.view(1)); });
    }

    private void join() {
        int lobby = (int) lobbyPort.getValue();
        int game = (int) gamePort.getValue();
        String who = name.getText();
        boolean lan = directLan();
        String address = hostAddress.getText().strip();
        JPasswordField input = new JPasswordField(35);
        if (JOptionPane.showConfirmDialog(frame, input, "Paste your private lobby invitation",
                JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) return;
        String key = new String(input.getPassword()).strip();
        input.setText("");
        if (internet()) {
            try {
                String coordinator = CommanderRelay.coordinator();
                guestInvitation = CommanderRelay.Invite.parse(key, fingerprint);
                enterGathering(coordinator, guestInvitation, false);
            } catch (IllegalArgumentException failure) { error(failure.getMessage()); }
            return;
        }
        work(() -> lan ? CommanderLobbyClient.joinLan(address, lobby, key, fingerprint, who, selectedCosmetics())
                        : new CommanderLobbyClient(CommanderTransport.localEndpoint(), lobby, key, fingerprint, who, null, selectedCosmetics()),
                client -> { guest = client; forwardedGamePort = game; render(guest.view()); });
    }

    private void gather() {
        try {
            String coordinator = CommanderRelay.coordinator();
            var guests = new LinkedHashMap<Integer, String>();
            for (var row : host.view(1).rows()) {
                if (row.slot() > 1 && row.kind() == CommanderLobby.Kind.Human) {
                    host.configure(row.slot(), CommanderLobby.Kind.Human);
                    guests.put(row.slot(), host.invite(row.slot()));
                }
            }
            if (guests.isEmpty()) throw new IllegalArgumentException("Configure at least one human guest or use This computer for solo play.");
            invited = Map.copyOf(guests);
            roomCode = CommanderRelay.roomCode(1 + invited.size());
            enterGathering(coordinator, CommanderRelay.invitation(roomCode, fingerprint, ""), true);
        } catch (IllegalArgumentException failure) { error(failure.getMessage()); }
    }

    private void enterGathering(String coordinator, CommanderRelay.Invite invitation, boolean hosting) {
        gatheringSince = Instant.now();
        gatheringStatus = "Connecting to the private coordinator queue…";
        var started = gatheringSince;
        var expected = invited;
        gathering = CommanderRelay.queue(coordinator, invitation, hosting, count -> SwingUtilities.invokeLater(() -> {
            if (gathering == null || gatheringSince != started) return;
            gatheringStatus = "Gathering players (" + count + "). Older coordinators use timed gathering. "
                    + (hosting ? "Share invitations now." : "You can prepare your deck while waiting.");
            render(view);
        }));
        var pending = gathering;
        pending.result().orTimeout(200, java.util.concurrent.TimeUnit.SECONDS).whenComplete((ticket, failure) ->
                SwingUtilities.invokeLater(() -> {
                    if (gathering != pending) return;
                    if (failure != null) {
                        pending.cancel();
                        failedGathering("The private queue did not form. Check the coordinator and request fresh invitations.");
                        return;
                    }
                    gatheringStatus = "Opening the private relay room…";
                    var owner = host;
                    work(() -> {
                        if (!hosting) return CommanderRelay.guest(ticket, invitation, started);
                        var room = CommanderRelay.host(ticket, expected, owner.port(), owner::gamePort, started);
                        try {
                            owner.relay(room);
                            room.startHost();
                            return room;
                        } catch (IOException problem) {
                            owner.relay(null);
                            room.close();
                            throw problem;
                        }
                    }, room -> {
                        gathering = null;
                        relay = room;
                        if (hosting) render(host.view(1));
                        else connectRelayGuest();
                    }, this::failedGathering);
                }));
        render(view);
    }

    private void failedGathering(String reason) {
        gathering = null;
        gatheringStatus = null;
        roomCode = null;
        if (host == null) guestInvitation = null;
        render(view);
        status.setText(reason);
    }

    private CommanderTransport.Endpoint relayGuestEndpoint() {
        try { return CommanderTransport.relayEndpoint(CommanderTransport.decodeInvitation(guestInvitation.direct()).pin()); }
        catch (IOException failure) { throw new IllegalStateException("Could not verify the host certificate."); }
    }

    private void connectRelayGuest() {
        var room = relay;
        if (room == null || room.ended() || guestReconnecting) return;
        guestReconnecting = true;
        String nickname = name.getText();
        var invitation = CommanderTransport.decodeInvitation(guestInvitation.direct());
        var selection = preparedDeck;
        work(() -> {
            var client = new CommanderLobbyClient(CommanderTransport.relayEndpoint(invitation.pin()),
                    room.lobbyPort(), invitation.credential(), fingerprint, nickname, null, selectedCosmetics());
            try {
                if (selection != null && client.view().launch() == null) client.deck(selection);
                return client;
            } catch (IOException | RuntimeException failure) {
                client.close();
                throw failure;
            }
        }, client -> {
            guest = client;
            guestReconnecting = false;
            retryGuestAfter = Instant.EPOCH;
            render(guest.view());
        }, reason -> {
            guestReconnecting = false;
            if (reason != null && (reason.contains("admission rejected") || reason.contains("TLS check failed"))) {
                disconnect();
                status.setText(reason);
                return;
            }
            retryGuestAfter = Instant.now().plusSeconds(5);
            render(view);
            status.setText(reason);
        });
    }

    private void configure() {
        int slot = selectedSlot();
        if (slot < 2) { error("Select slot 2, 3 or 4."); return; }
        var current = view.rows().get(slot - 1);
        Object value = JOptionPane.showInputDialog(frame, "Setting a slot replaces its deck and revokes its invitation.",
                "Configure slot " + slot, JOptionPane.PLAIN_MESSAGE, null, CommanderLobby.Kind.values(), current.kind());
        if (value instanceof CommanderLobby.Kind kind) {
            host.configure(slot, kind);
            render(host.view(1));
        }
    }

    private void invitation() {
        int slot = selectedSlot();
        String key = slot < 2 ? null : host.invite(slot);
        if (key == null) { error("Select a guest human slot."); return; }
        if (internet()) key = CommanderRelay.invitation(roomCode, fingerprint, key).encode();
        var field = new JTextField(key, Math.min(key.length(), 48));
        field.setEditable(false);
        field.selectAll();
        var panel = new JPanel(new BorderLayout(0, 8));
        panel.add(field, BorderLayout.NORTH);
        var buttons = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
        buttons.add(copyButton("Copy invite", key));
        String legacy = internet() ? null : host.legacyInvite(slot);
        if (legacy != null) buttons.add(copyButton("Copy for older launcher", legacy));
        panel.add(buttons, BorderLayout.SOUTH);
        JOptionPane.showMessageDialog(frame, panel, "Share only with the intended guest", JOptionPane.PLAIN_MESSAGE);
    }

    private JButton copyButton(String label, String invite) {
        var copy = new JButton(label);
        copy.addActionListener(e -> {
            try {
                Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(invite), null);
                copy.setText("Copied");
            } catch (IllegalStateException busy) {
                error("The clipboard is busy. Try copying again.");
            }
        });
        return copy;
    }

    private void selectDeck() {
        int slot = guest == null ? selectedSlot() : guest.slot;
        if (host != null && slot != 1 && (slot < 2 || view.rows().get(slot - 1).kind() != CommanderLobby.Kind.AI)) {
            error("Select the host or an AI slot."); return;
        }
        boolean ai = host != null && slot > 1;
        Object[] modes = ai
                ? new Object[]{"Saved Arena deck", "Forge .dck file", "Forge Commander preset", "Arena text file", "Random Commander Deck"}
                : new Object[]{"Saved Arena deck", "Forge .dck file", "Forge Commander preset", "Arena text file"};
        int mode = JOptionPane.showOptionDialog(frame, "Choose a deck source.", "Select Commander deck", 0,
                JOptionPane.PLAIN_MESSAGE, null, modes, modes[0]);
        if (mode == 0) saved(slot);
        if (mode == 1) {
            var chooser = new JFileChooser(ForgeConstants.DECK_COMMANDER_DIR);
            chooser.setFileFilter(new javax.swing.filechooser.FileNameExtensionFilter("Forge deck (*.dck)", "dck"));
            if (chooser.showOpenDialog(frame) == JFileChooser.APPROVE_OPTION)
                submitDeck(slot, () -> decks.fromFile(chooser.getSelectedFile().toPath()));
        }
        if (mode == 2) presets(slot);
        if (mode == 3) {
            var chooser = new JFileChooser();
            chooser.setFileFilter(new javax.swing.filechooser.FileNameExtensionFilter("Arena deck (*.txt)", "txt"));
            if (chooser.showOpenDialog(frame) == JFileChooser.APPROVE_OPTION)
                submitDeck(slot, () -> {
                    var path = chooser.getSelectedFile().toPath();
                    if (java.nio.file.Files.size(path) > 65536) throw new IllegalArgumentException("Deck exceeds 64 KiB.");
                    return decks.fromArena(java.nio.file.Files.readString(path));
                });
        }
        if (mode == 4 && ai) work(() -> { host.setRandomDeck(slot); return host.view(1); }, this::render);
    }

    private void saved(int slot) {
        var saved = new DeckStore(data.resolve("decks").toFile()).all().stream()
                .filter(decks::hasCommander).toList();
        if (saved.isEmpty()) { error("No saved Arena Commander decks. Import or save one in MTGA Forge, or choose a .dck file."); return; }
        var labels = new ArrayList<String>();
        for (var item : saved) labels.add((labels.size() + 1) + ". " + item.getAsJsonObject("Summary").get("Name").getAsString());
        Object chosen = pick("Saved Arena Commander decks", labels);
        if (chosen != null) submitDeck(slot, () -> decks.fromSaved(saved.get(labels.indexOf(chosen))));
    }

    private void presets(int slot) {
        work(() -> {
            var choices = decks.presets();
            if (choices.isEmpty()) throw new IllegalArgumentException("No installed presets are fully supported by this patched client. Choose a saved deck or .dck file.");
            return choices;
        }, choices -> {
            var labels = choices.stream().map(CommanderDecks.Choice::description).toList();
            Object chosen = pick("Compatible Forge Commander presets", labels);
            if (chosen == null) return;
            var choice = choices.get(labels.indexOf(chosen));
            submitDeck(slot, () -> choice);
        });
    }

    private Object pick(String title, java.util.List<String> entries) {
        var list = new JList<>(entries.toArray(String[]::new));
        list.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        list.setSelectedIndex(0);
        return JOptionPane.showConfirmDialog(frame, new JScrollPane(list), title, JOptionPane.OK_CANCEL_OPTION)
                == JOptionPane.OK_OPTION ? list.getSelectedValue() : null;
    }

    private void submitDeck(int slot, Callable<CommanderDecks.Choice> choice) {
        work(() -> {
            var selected = choice.call();
            if (guest != null) return guest.deck(selected);
            if (host == null) {
                preparedDeck = selected;
                return null;
            }
            host.setDeck(slot, selected);
            return host.view(1);
        }, next -> {
            render(next);
            if (next == null && preparedDeck != null) status.setText(gatheringStatus + " Deck prepared.");
        });
    }

    private void launch(CommanderLobby.Launch setup, CommanderTransport.Endpoint endpoint, int forwardedPort) throws Exception {
        Path logs = Files.createDirectories(data.resolve("logs"));
        Path log = Files.createTempFile(logs, "commander-arena-", ".log");
        Path interruption = log.resolveSibling(log.getFileName() + ".ended");
        var room = relay;
        var completed = new java.util.concurrent.atomic.AtomicBoolean();
        var localDoor = new MatchDoorServer(0,
                () -> new PrivateMatchGuest(endpoint, forwardedPort, setup.seat(), setup.invite(), fingerprint,
                        hostEnded -> {
                            String message = hostEnded ? "The host ended the match."
                                    : "Connection to the private match was lost.";
                            try {
                                Files.writeString(interruption, room != null && room.ended() ? "relay-ended"
                                        : hostEnded ? "host-ended" : "connection-lost");
                            } catch (IOException failure) {
                                System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING, message);
                            }
                            SwingUtilities.invokeLater(() -> status.setText(message));
                        }, () -> completed.set(true)));
        try {
            localDoor.start();
            if (art == null) {
                var service = new ArtServer(db, 0);
                try {
                    service.start();
                    art = service;
                } catch (Exception failure) {
                    service.close();
                    throw failure;
                }
            }
            var process = new ProcessBuilder(client.resolve("MTGA.exe").toString(), "-screen-fullscreen", "0",
                    "-screen-width", "1280", "-screen-height", "720", "-logFile", log.toString())
                    .directory(client.toFile()).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD);
            var env = process.environment();
            env.keySet().removeIf(key -> key.toUpperCase(java.util.Locale.ROOT).startsWith("FORGEBRIDGE_"));
            env.put("FORGEBRIDGE_MODE", "duel");
            env.put("FORGEBRIDGE_HOST", "127.0.0.1");
            env.put("FORGEBRIDGE_PORT", Integer.toString(localDoor.localPort()));
            env.put("FORGEBRIDGE_FDPORT", Integer.toString(localDoor.localPort()));
            env.put("FORGEBRIDGE_ARTPORT", Integer.toString(art.localPort()));
            env.put("FORGEBRIDGE_SOCIAL", "offline");
            env.put("FORGEBRIDGE_DATA", data.toString());
            env.put("FORGEBRIDGE_NAME", setup.players().get(0).name());
            env.put("FORGEBRIDGE_COMMANDER_ROSTER", CommanderLobby.JSON.toJson(setup.players()));
            env.put("FORGEBRIDGE_COMMANDER_INTERRUPTION", interruption.toString());
            if (relay != null) env.put("FORGEBRIDGE_COMMANDER_EXPIRY", Long.toString(relay.expiryEstimate().getEpochSecond()));
            if (host != null) env.put("FORGEBRIDGE_COMMANDER_HOST", "1");
            // Preserve the existing launcher's explicit development input and screenshot options.
            for (String key : new String[]{"FORGEBRIDGE_CLICKS", "FORGEBRIDGE_SHOTS"}) {
                String value = System.getenv(key);
                if (value != null) env.put(key, value);
            }
            if (env.containsKey("FORGEBRIDGE_SHOTS")) env.put("FORGEBRIDGE_SHOT_DIR", logs.toString());
            arena = process.start();
            door = localDoor;
            arenaInterruption = interruption;
            arenaCompleted = completed;
        } catch (Exception failure) {
            localDoor.stop();
            throw failure;
        }
    }

    private void tick() {
        if (!busy && arena != null && !arena.isAlive()) {
            boolean completed = arenaCompleted != null && arenaCompleted.get();
            door.stop();
            arena = null;
            door = null;
            if (completed) { disconnect(); status.setText("Match completed. Create or join another lobby."); return; }
            if (host != null) { disconnect(); status.setText("The host closed Arena. The match ended."); return; }
        }
        if (relay != null && relay.ended()) {
            String reason = relay.endedReason();
            if (arena == null && !busy) { disconnect(); status.setText(reason); }
            else if (!interrupted) {
                interrupted = true;
                if (host != null) host.close();
                if (arenaInterruption != null && (arenaCompleted == null || !arenaCompleted.get())) {
                    try { Files.writeString(arenaInterruption, "relay-ended"); } catch (IOException ignored) { }
                }
                status.setText(reason);
            }
            return;
        }
        if (!busy && host != null) render(host.view(1));
        if (!busy && host == null && relay != null && guest == null && !guestReconnecting
                && !Instant.now().isBefore(retryGuestAfter)) connectRelayGuest();
        if (guest != null && !polling) {
            polling = true;
            var connection = guest;
            new SwingWorker<CommanderLobby.View, Void>() {
                @Override protected CommanderLobby.View doInBackground() throws Exception {
                    return connection.status();
                }
                @Override protected void done() {
                    polling = false;
                    if (guest != connection || busy) return;
                    try { get(); render(connection.view()); } catch (Exception failure) {
                        if (relay != null) { guest.close(); guest = null; render(view); }
                        else if (view == null || view.launch() == null) disconnect();
                        status.setText("Lobby connection lost. Check that the host is still running and the network is reachable.");
                    }
                }
            }.execute();
        }
    }

    private int selectedSlot() { return seats.getSelectedRow() + 1; }
    private boolean directLan() { return DIRECT_LAN.equals(connection.getSelectedItem()); }
    private boolean internet() { return INTERNET.equals(connection.getSelectedItem()); }
    private long minutesRemaining() {
        return Math.max(0, Duration.between(Instant.now(), relay.expiryEstimate()).toMinutes());
    }

    private void render(CommanderLobby.View next) {
        view = next;
        int selected = seats.getSelectedRow();
        rows.setRowCount(0);
        if (next != null) for (var row : next.rows()) rows.addRow(new Object[]{row.slot(), row.name(), row.kind(),
                row.kind() == CommanderLobby.Kind.Human ? row.connected() ? "Connected" : "Waiting" : "",
                row.kind() == CommanderLobby.Kind.Empty ? "" : row.deck(),
                row.kind() == CommanderLobby.Kind.Empty ? "" : row.ready() ? "Ready" : "Waiting"});
        if (rows.getRowCount() != 0) seats.setRowSelectionInterval(Math.max(0, selected), Math.max(0, selected));
        boolean idle = host == null && guest == null && gathering == null && relay == null;
        boolean editable = next != null && next.launch() == null && !"Match ended".equals(next.blocker());
        create.setEnabled(idle && !busy); join.setEnabled(idle && !busy);
        for (var component : new JComponent[]{name, lobbyPort, gamePort, grace, connection, hostAddress})
            component.setEnabled(idle && !busy);
        hostAddress.setVisible(directLan());
        addressLabel.setVisible(directLan());
        lobbyPort.setVisible(!internet()); gamePort.setVisible(!internet());
        lobbyPortLabel.setVisible(!internet()); gamePortLabel.setVisible(!internet());
        configure.setEnabled(host != null && editable && !busy && gathering == null && relay == null);
        gather.setVisible(internet());
        gather.setEnabled(internet() && configure.isEnabled());
        invite.setEnabled(host != null && editable && !busy &&
                (!internet() || gathering != null && gatheringStatus.startsWith("Gathering")));
        deck.setEnabled((editable && (host != null || guest != null)
                || guestInvitation != null && gathering != null && next == null) && !busy);
        ready.setEnabled(guest != null && editable && !busy);
        if (guest != null && next != null) ready.setText(next.rows().get(guest.slot - 1).ready() ? "Unready" : "Ready");
        start.setEnabled(host != null && editable && next.blocker() == null && !busy && (!internet() || relay != null));
        launch.setEnabled(next != null && next.launch() != null && arena == null && !busy);
        leave.setEnabled(!idle && !busy);
        if (gathering != null) status.setText(gatheringStatus);
        else if (relay != null && minutesRemaining() <= 10) status.setText("Relay room may expire soon. Estimated time remaining: " + minutesRemaining() + " minutes.");
        else if (next != null) status.setText(next.launch() != null ? "Roster frozen. Launch Arena on each human's computer."
                : next.blocker() == null ? "All occupied slots are ready." : next.blocker());
        else if (idle) status.setText(switch (String.valueOf(connection.getSelectedItem())) {
            case DIRECT_LAN -> "Enter the host's private IPv4 address. The room invite secures both connections.";
            case INTERNET -> "Create the lobby, configure human slots, then gather invited players.";
            case "Encrypted tunnel" -> "Forward both ports through your authenticated, encrypted tunnel.";
            default -> "This computer uses local ports only.";
        });
    }

    private void disconnect() {
        if (gathering != null) gathering.cancel();
        if (guest != null) guest.close();
        if (host != null) host.close();
        if (relay != null) relay.close();
        if (arena != null && arena.isAlive()) arena.destroy();
        if (door != null) door.stop();
        guest = null; host = null; arena = null; door = null;
        gathering = null; relay = null; guestInvitation = null; roomCode = null;
        preparedDeck = null; arenaInterruption = null; interrupted = false;
        arenaCompleted = null;
        retryGuestAfter = Instant.EPOCH;
        render(null);
    }

    private boolean leave() {
        if (guest != null && arena != null && arena.isAlive()) {
            error("Use Arena's Concede command to leave the match deliberately. Closing Arena without conceding starts the reconnect grace period.");
            return false;
        }
        disconnect();
        return true;
    }

    private <T> void work(Callable<T> task, java.util.function.Consumer<T> done) {
        work(task, done, this::error);
    }

    private <T> void work(Callable<T> task, java.util.function.Consumer<T> done, java.util.function.Consumer<String> failed) {
        busy = true;
        render(view);
        status.setText("Working…");
        new SwingWorker<T, Void>() {
            @Override protected T doInBackground() throws Exception { return task.call(); }
            @Override protected void done() {
                busy = false;
                try { done.accept(get()); }
                catch (Exception failure) {
                    render(view);
                    Throwable cause = failure.getCause() == null ? failure : failure.getCause();
                    failed.accept(cause instanceof IOException && !internet()
                            ? "Connection or file error. Check local ports, tunnel forwarding and selected files."
                            : cause.getMessage());
                }
            }
        }.execute();
    }

    private void error(String message) { JOptionPane.showMessageDialog(frame, message, "Private Commander", JOptionPane.WARNING_MESSAGE); }
}
