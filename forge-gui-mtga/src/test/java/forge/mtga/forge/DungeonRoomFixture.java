package forge.mtga.forge;

import com.wizards.mtga.gre.AnnotationType;
import com.wizards.mtga.gre.ClientMessageType;
import com.wizards.mtga.gre.ClientToGREMessage;
import com.wizards.mtga.gre.GREToClientMessage;
import com.wizards.mtga.gre.IdType;
import com.wizards.mtga.gre.MatchServiceToClientMessage;
import forge.StaticData;
import forge.card.GamePieceType;
import forge.game.GameRules;
import forge.game.GameStage;
import forge.game.GameType;
import forge.game.Match;
import forge.game.card.CardFactory;
import forge.game.player.RegisteredPlayer;
import forge.game.spellability.SpellAbility;
import forge.game.trigger.WrappedAbility;
import forge.game.zone.ZoneType;
import forge.gui.GuiBase;
import forge.model.FModel;
import forge.mtga.net.MatchSession;
import forge.player.GamePlayerUtil;

import java.io.File;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** A room prompt must name the same visible dungeon as the state used to render it. */
public final class DungeonRoomFixture {
    public static void main(String[] args) throws Exception {
        GuiBase.setInterface(new HeadlessGui(new File(args[0])));
        FModel.initialize(null, null);
        var db = new CardDb(CardDb.findDatabase(new File(args[1])));
        checkDungeon(db, "undercity");
        checkDungeon(db, "lost_mine_of_phandelver");
    }

    private static void checkDungeon(CardDb db, String token) throws Exception {
        var lands = Map.of("Forest", 60);
        var deck = ForgeSmoke.deck("Dungeon fixture", lands);
        var a = new RegisteredPlayer(deck).setPlayer(GamePlayerUtil.createAiPlayer("Venturer", 1, ""));
        var b = new RegisteredPlayer(deck).setPlayer(GamePlayerUtil.createAiPlayer("Opponent", 1, ""));
        var game = new Match(new GameRules(GameType.Constructed), List.of(a, b), "Dungeon fixture").createGame();
        var players = List.copyOf(game.getPlayers());
        var venturer = players.get(0);
        game.setAge(GameStage.Play);
        game.getPhaseHandler().setPlayerTurn(venturer);

        var paper = Objects.requireNonNull(StaticData.instance().getAllTokens().getToken(token));
        var dungeon = CardFactory.getCard(paper, venturer, game);
        dungeon.setGamePieceType(GamePieceType.DUNGEON);
        venturer.getZone(ZoneType.Command).add(dungeon);
        var triggers = dungeon.getTriggers();
        dungeon.setCurrentRoom(triggers.get(0).getOverridingAbility().getParam("RoomName"));
        List<SpellAbility> rooms = List.of(
                new WrappedAbility(triggers.get(1), triggers.get(1).getOverridingAbility(), venturer),
                new WrappedAbility(triggers.get(2), triggers.get(2).getOverridingAbility(), venturer));
        var projection = new StateSync(game, venturer, players, db, Map.of(), "dungeon-fixture");
        var info = StateSync.matchInfo(1, 1, 60);
        projection.setInfo(info);
        var initial = projection.full(info).build();
        var status = initial.getPersistentAnnotationsList().stream()
                .filter(a1 -> a1.getTypeList().contains(AnnotationType.AnnotationType_DungeonStatus)).findFirst().orElseThrow();
        int dungeonId = status.getDetailsList().stream().filter(d -> d.getKey().equals("CurrentDungeonZCID"))
                .findFirst().orElseThrow().getValueInt32(0);
        int dungeonGrp = db.grpId(dungeon.getName());
        check(initial.getGameObjectsList().stream().anyMatch(o -> o.getInstanceId() == dungeonId && o.getGrpId() == dungeonGrp),
                "dungeon status names a visible card");

        var backend = new ForgeBackend(db, lands, lands);
        setField(backend, "sync", projection);
        var roomIds = rooms.stream().map(room -> db.roomAbility(dungeonGrp, room.getParam("RoomName"))).toList();
        check(roomIds.stream().allMatch(id -> id != 0), "both room abilities exist in Arena's database");
        for (int i = 0; i < rooms.size(); i++) {
            int selected = i;
            setField(backend, "session", new MatchSession() {
                @Override
                public void send(MatchServiceToClientMessage.Builder message, int requestId) {
                    var request = message.getGreToClientEvent().getGreToClientMessagesList().stream()
                            .filter(GREToClientMessage::hasSelectNReq).findFirst().orElseThrow();
                    var selection = request.getSelectNReq();
                    check(selection.getSourceId() == dungeonId, "room picker references the visible dungeon instance");
                    check(selection.getIdType() == IdType.IdType_AbilityGrpId && selection.getIdsList().equals(roomIds),
                            "room picker offers both legal ability IDs");
                    var reply = ClientToGREMessage.newBuilder().setType(ClientMessageType.ClientMessageType_SelectNResp);
                    reply.getSelectNRespBuilder().addIds(roomIds.get(selected));
                    backend.onClientMessage(this, reply.build());
                }
            });
            check(backend.askRoom(rooms) == rooms.get(i), "the requested room is returned to Forge");
        }
        System.out.println("PASS " + dungeon.getName() + " room choices");
    }

    private static void setField(ForgeBackend backend, String name, Object value) throws ReflectiveOperationException {
        var field = ForgeBackend.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(backend, value);
    }

    private static void check(boolean pass, String description) {
        if (!pass) throw new AssertionError(description);
    }
}
